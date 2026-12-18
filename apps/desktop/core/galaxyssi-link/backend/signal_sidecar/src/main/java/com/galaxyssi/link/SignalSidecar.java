package com.galaxyssi.link;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONObject;
import org.signal.libsignal.protocol.IdentityKey;
import org.signal.libsignal.protocol.IdentityKeyPair;
import org.signal.libsignal.protocol.SignalProtocolAddress;
import org.signal.libsignal.protocol.SessionBuilder;
import org.signal.libsignal.protocol.SessionCipher;
import org.signal.libsignal.protocol.ecc.ECKeyPair;
import org.signal.libsignal.protocol.ecc.ECPublicKey;
import org.signal.libsignal.protocol.kem.KEMKeyPair;
import org.signal.libsignal.protocol.kem.KEMPublicKey;
import org.signal.libsignal.protocol.kem.KEMKeyType;
import org.signal.libsignal.protocol.message.CiphertextMessage;
import org.signal.libsignal.protocol.message.PreKeySignalMessage;
import org.signal.libsignal.protocol.message.SignalMessage;
import org.signal.libsignal.protocol.state.KyberPreKeyRecord;
import org.signal.libsignal.protocol.state.PreKeyBundle;
import org.signal.libsignal.protocol.state.PreKeyRecord;
import org.signal.libsignal.protocol.state.SignedPreKeyRecord;
import org.signal.libsignal.protocol.state.impl.InMemorySignalProtocolStore;
import org.signal.libsignal.protocol.util.KeyHelper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.concurrent.Executors;

public final class SignalSidecar {
    private static final int PORT = Integer.parseInt(
            System.getenv().getOrDefault("GALAXYSSI_LINK_PORT", "18766")
    );
    private static final String DEVICE_NAME = "pc";
    private static final int DEVICE_ID = 1;
    private static final int PRE_KEY_ID = 1;
    private static final int SIGNED_PRE_KEY_ID = 1;
    private static final int KYBER_PRE_KEY_ID = 1;

    private final PersistentSignalProtocolStore store;
    private final byte[] ownerToken;
    private final String instance;
    private final SignalReceiveJournal receiveJournal;
    private final SignalSessionTransactions sessions = new SignalSessionTransactions();
    private final PreKeyRecord preKey;
    private final SignedPreKeyRecord signedPreKey;
    private final KyberPreKeyRecord kyberPreKey;

    private SignalSidecar() throws Exception {
        String token = System.getenv().getOrDefault("GALAXYSSI_LINK_TOKEN", "");
        if (!token.matches("[0-9a-f]{64}")) throw new IllegalStateException("Missing sidecar owner token");
        ownerToken = token.getBytes(StandardCharsets.US_ASCII);
        instance = sha256Hex(ownerToken);
        Path storePath = storePath();
        this.store = new PersistentSignalProtocolStore(storePath, storageKey());
        this.receiveJournal = new SignalReceiveJournal(store);
        IdentityKeyPair identity = store.getIdentityKeyPair();

        if (!store.containsPreKey(PRE_KEY_ID)) {
            this.store.storePreKey(PRE_KEY_ID, new PreKeyRecord(PRE_KEY_ID, ECKeyPair.generate()));
        }
        this.preKey = store.loadPreKey(PRE_KEY_ID);

        if (!store.containsSignedPreKey(SIGNED_PRE_KEY_ID)) {
            ECKeyPair signedPreKeyPair = ECKeyPair.generate();
            byte[] signedPreKeySignature = identity.getPrivateKey().calculateSignature(signedPreKeyPair.getPublicKey().serialize());
            this.store.storeSignedPreKey(SIGNED_PRE_KEY_ID, new SignedPreKeyRecord(SIGNED_PRE_KEY_ID, Instant.now().toEpochMilli(), signedPreKeyPair, signedPreKeySignature));
        }
        this.signedPreKey = store.loadSignedPreKey(SIGNED_PRE_KEY_ID);

        if (!store.containsKyberPreKey(KYBER_PRE_KEY_ID)) {
            KEMKeyPair kyberPair = KEMKeyPair.generate(KEMKeyType.KYBER_1024);
            byte[] kyberSignature = identity.getPrivateKey().calculateSignature(kyberPair.getPublicKey().serialize());
            this.store.storeKyberPreKey(KYBER_PRE_KEY_ID, new KyberPreKeyRecord(KYBER_PRE_KEY_ID, Instant.now().toEpochMilli(), kyberPair, kyberSignature));
        }
        this.kyberPreKey = store.loadKyberPreKey(KYBER_PRE_KEY_ID);
    }

    public static void main(String[] args) throws Exception {
        // On Windows our immediate parent is the .bat launcher, not the owning backend.
        long ownerPid = Long.parseLong(System.getenv("GALAXYSSI_LINK_OWNER_PID"));
        ProcessHandle owner = ProcessHandle.of(ownerPid).orElseThrow();
        owner.onExit().thenRun(() -> System.exit(0));
        SignalSidecar app = new SignalSidecar();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", PORT), 0);
        server.createContext("/health", app.owned(app::health));
        server.createContext("/bundle", app.owned(app::bundle));
        server.createContext("/decrypt", app.owned(app::decrypt));
        server.createContext("/receive-stored", app.owned(app::receiveStored));
        server.createContext("/encrypt", app.owned(app::encrypt));
        server.createContext("/replace-peer", app.owned(app::replacePeer));
        server.createContext("/remove-peer", app.owned(app::removePeer));
        server.createContext("/sign", app.owned(app::sign));
        server.createContext("/verify", app.owned(app::verify));
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("GalaxySSI Link sidecar listening on 127.0.0.1:" + PORT);
    }

    private HttpHandler owned(HttpHandler handler) {
        return exchange -> {
            String token = exchange.getRequestHeaders().getFirst("X-GalaxySSI-Instance");
            if (token == null || !MessageDigest.isEqual(ownerToken, token.getBytes(StandardCharsets.US_ASCII))) {
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
                return;
            }
            handler.handle(exchange);
        };
    }

    private static Path storePath() throws IOException {
        String configured = System.getenv().getOrDefault("GALAXYSSI_LINK_STORE_PATH", "").trim();
        Path storePath = configured.isEmpty()
                ? Path.of(System.getProperty("user.home"), ".galaxyssi", "signal_state_v3.db")
                : Path.of(configured);
        Files.createDirectories(storePath.getParent());
        return storePath;
    }

    private static byte[] storageKey() {
        String encoded = System.getenv().getOrDefault("GALAXYSSI_LINK_STORAGE_KEY", "").trim();
        if (encoded.isEmpty()) {
            throw new IllegalStateException("GALAXYSSI_LINK_STORAGE_KEY is required");
        }
        byte[] decoded = Base64.getUrlDecoder().decode(
                encoded + "=".repeat((4 - encoded.length() % 4) % 4)
        );
        if (decoded.length != 32) {
            throw new IllegalStateException("GALAXYSSI_LINK_STORAGE_KEY must contain 32 bytes");
        }
        return decoded;
    }

    private void health(HttpExchange exchange) throws IOException {
        writeJson(exchange, new JSONObject()
                .put("ok", true)
                .put("protocol", "galaxyssi-link")
                .put("instance", instance)
                .put("apiVersion", 1)
                .put("device", DEVICE_NAME)
                .put("port", PORT)
                .put("removePeer", true)
                .put("identitySigning", true)
                .put("sessionTransactions", true)
                .put("atomicReceive", true)
                .put("encryptedStorage", true));
    }

    private void bundle(HttpExchange exchange) throws IOException {
        try {
            writeJson(exchange, currentBundleJson());
        } catch (Exception exc) {
            writeError(exchange, exc);
        }
    }

    private void decrypt(HttpExchange exchange) throws IOException {
        try {
            JSONObject req = readJson(exchange);
            SignalProtocolAddress address = address(req);
            byte[] body = b64d(req.getString("body"));
            String type = req.optString("type", "prekey");
            var receipt = sessions.withPeer(address.getName(), () -> receiveJournal.decrypt(
                    req.getString("linkScope"), address,
                    "prekey".equals(type) || req.optInt("messageType", -1) == CiphertextMessage.PREKEY_TYPE,
                    body, desktopIdentityId(store.getIdentityKeyPair())));
            writeJson(exchange, new JSONObject()
                    .put("ok", true)
                    .put("plaintext", receipt.plaintext())
                    .put("receiveDigest", receipt.digest())
                    .put("contentHash", receipt.contentHash())
                    .put("replay", receipt.replay()));
        } catch (Exception exc) {
            writeError(exchange, exc);
        }
    }

    private void receiveStored(HttpExchange exchange) throws IOException {
        try {
            JSONObject req = readJson(exchange);
            boolean released = receiveJournal.release(req.getString("linkScope"), address(req),
                    req.getString("receiveDigest"), req.getString("contentHash"));
            writeJson(exchange, new JSONObject().put("ok", true).put("released", released));
        } catch (Exception exc) { writeError(exchange, exc); }
    }

    private void encrypt(HttpExchange exchange) throws IOException {
        try {
            JSONObject req = readJson(exchange);
            SignalProtocolAddress address = address(req);
            byte[] plaintext = req.getString("plaintext").getBytes(StandardCharsets.UTF_8);
            CiphertextMessage message = sessions.withPeer(address.getName(),
                    () -> store.transaction(() -> new SessionCipher(store, localAddress(address.getName()), address).encrypt(plaintext)));
            writeJson(exchange, new JSONObject()
                    .put("ok", true)
                    .put("type", message.getType() == CiphertextMessage.PREKEY_TYPE ? "prekey" : "signal")
                    .put("messageType", message.getType())
                    .put("body", b64e(message.serialize())));
        } catch (Exception exc) {
            writeError(exchange, exc);
        }
    }

    private void replacePeer(HttpExchange exchange) throws IOException {
        try {
            JSONObject req = readJson(exchange);
            String remoteName = req.optString("remoteName", "android");
            int deviceId = req.optInt("remoteDeviceId", 1);
            JSONObject bundleJson = req.getJSONObject("bundle");

            PreKeyBundle bundle = new PreKeyBundle(
                    bundleJson.getInt("registrationId"),
                    bundleJson.optInt("deviceId", deviceId),
                    bundleJson.getInt("preKeyId"),
                    new ECPublicKey(b64d(bundleJson.getString("preKey"))),
                    bundleJson.getInt("signedPreKeyId"),
                    new ECPublicKey(b64d(bundleJson.getString("signedPreKey"))),
                    b64d(bundleJson.getString("signedPreKeySignature")),
                    new IdentityKey(b64d(bundleJson.getString("identityKey"))),
                    bundleJson.getInt("kyberPreKeyId"),
                    new KEMPublicKey(b64d(bundleJson.getString("kyberPreKey"))),
                    b64d(bundleJson.getString("kyberPreKeySignature"))
            );
            sessions.withPeer(remoteName, () -> store.transaction(() -> {
                store.deleteAllSessions(remoteName);
                store.deleteSenderKeys(remoteName);
                store.deleteIdentity(remoteName, deviceId);
                new SessionBuilder(store, new SignalProtocolAddress(remoteName, deviceId), localAddress(remoteName)).process(bundle);
                return null;
            }));
            writeJson(exchange, new JSONObject().put("ok", true).put("remoteName", remoteName).put("remoteDeviceId", deviceId));
        } catch (Exception exc) {
            writeError(exchange, exc);
        }
    }

    private void removePeer(HttpExchange exchange) throws IOException {
        try {
            JSONObject req = readJson(exchange);
            String remoteName = req.getString("remoteName");
            int deviceId = req.optInt("remoteDeviceId", 1);
            sessions.withPeer(remoteName, () -> store.transaction(() -> {
                receiveJournal.forgetPeer(remoteName);
                store.deleteAllSessions(remoteName);
                store.deleteSenderKeys(remoteName);
                store.deleteIdentity(remoteName, deviceId);
                return null;
            }));
            writeJson(exchange, new JSONObject().put("ok", true).put("remoteName", remoteName));
        } catch (Exception exc) {
            writeError(exchange, exc);
        }
    }

    private void sign(HttpExchange exchange) throws IOException {
        try {
            JSONObject req = readJson(exchange);
            byte[] payload = boundedPayload(req);
            IdentityKeyPair identity = store.getIdentityKeyPair();
            byte[] signature = identity.getPrivateKey().calculateSignature(payload);
            writeJson(exchange, new JSONObject()
                    .put("ok", true)
                    .put("signerId", desktopIdentityId(identity))
                    .put("signatureKeyId", sha256Hex(identity.getPublicKey().serialize()))
                    .put("signature", b64e(signature)));
        } catch (Exception exc) {
            writeError(exchange, exc);
        }
    }

    private void verify(HttpExchange exchange) throws IOException {
        try {
            JSONObject req = readJson(exchange);
            byte[] payload = boundedPayload(req);
            byte[] signature = b64d(req.getString("signature"));
            IdentityKeyPair identity = store.getIdentityKeyPair();
            boolean valid = identity.getPublicKey().getPublicKey().verifySignature(payload, signature);
            writeJson(exchange, new JSONObject()
                    .put("ok", true)
                    .put("valid", valid)
                    .put("signerId", desktopIdentityId(identity))
                    .put("signatureKeyId", sha256Hex(identity.getPublicKey().serialize())));
        } catch (Exception exc) {
            writeError(exchange, exc);
        }
    }

    private JSONObject currentBundleJson() throws Exception {
        IdentityKeyPair identity = store.getIdentityKeyPair();
        PreKeyBundle bundle = new PreKeyBundle(
                store.getLocalRegistrationId(),
                DEVICE_ID,
                preKey.getId(),
                preKey.getKeyPair().getPublicKey(),
                signedPreKey.getId(),
                signedPreKey.getKeyPair().getPublicKey(),
                signedPreKey.getSignature(),
                identity.getPublicKey(),
                kyberPreKey.getId(),
                kyberPreKey.getKeyPair().getPublicKey(),
                kyberPreKey.getSignature()
        );
        return new JSONObject()
                .put("version", 1)
                .put("scheme", "signal")
                .put("name", DEVICE_NAME)
                .put("deviceId", DEVICE_ID)
                .put("registrationId", bundle.getRegistrationId())
                .put("identityKey", b64e(bundle.getIdentityKey().serialize()))
                .put("preKeyId", bundle.getPreKeyId())
                .put("preKey", b64e(bundle.getPreKey().serialize()))
                .put("signedPreKeyId", bundle.getSignedPreKeyId())
                .put("signedPreKey", b64e(bundle.getSignedPreKey().serialize()))
                .put("signedPreKeySignature", b64e(bundle.getSignedPreKeySignature()))
                .put("kyberPreKeyId", bundle.getKyberPreKeyId())
                .put("kyberPreKey", b64e(bundle.getKyberPreKey().serialize()))
                .put("kyberPreKeySignature", b64e(bundle.getKyberPreKeySignature()))
                .put("identityKeySha256", sha256Hex(identity.getPublicKey().serialize()))
                .put("identityFingerprint", identity.getPublicKey().getFingerprint());
    }

    private static byte[] boundedPayload(JSONObject req) {
        byte[] payload = b64d(req.getString("payload"));
        if (payload.length == 0 || payload.length > 1024 * 1024) {
            throw new IllegalArgumentException("Signing payload must contain 1 to 1048576 bytes");
        }
        return payload;
    }

    private static String desktopIdentityId(IdentityKeyPair identity) throws Exception {
        return "desktop_" + sha256Hex(identity.getPublicKey().serialize()).substring(0, 16);
    }

    private SignalProtocolAddress localAddress(String peerName) throws Exception {
        return new SignalProtocolAddress(peerName.equals("android") ? "pc" : desktopIdentityId(store.getIdentityKeyPair()), DEVICE_ID);
    }

    private static SignalProtocolAddress address(JSONObject req) {
        String name = req.optString("remoteName", req.optString("name", "android"));
        int deviceId = req.optInt("remoteDeviceId", req.optInt("deviceId", 1));
        return new SignalProtocolAddress(name, deviceId);
    }

    private static JSONObject readJson(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        return new JSONObject(new String(raw, StandardCharsets.UTF_8));
    }

    private static void writeJson(HttpExchange exchange, JSONObject json) throws IOException {
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void writeError(HttpExchange exchange, Exception exc) throws IOException {
        byte[] bytes = new JSONObject()
                .put("ok", false)
                .put("error", exc.getClass().getSimpleName())
                .put("message", exc.getMessage() == null ? "" : exc.getMessage())
                .toString()
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(500, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String b64e(byte[] value) {
        return Base64.getEncoder().encodeToString(value);
    }

    private static byte[] b64d(String value) {
        return Base64.getDecoder().decode(value);
    }

    private static String sha256Hex(byte[] value) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(value);
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) {
            hex.append(String.format("%02x", b & 0xff));
        }
        return hex.toString();
    }
}
