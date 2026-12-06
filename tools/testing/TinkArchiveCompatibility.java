import com.google.crypto.tink.subtle.AesGcmHkdfStreaming;
import java.io.*;
import java.nio.file.*;
import java.util.Arrays;

// Run write and read with separate JVMs/classpaths, one per Tink release.
class TinkArchiveCompatibility {
    public static void main(String[] args) throws Exception {
        Path file = Path.of(args[1]);
        int segment = Integer.parseInt(args[2]);
        byte[] key = new byte[32], aad = {1, 2, 3}, plain = new byte[segment * 2 + 71];
        for (int i = 0; i < plain.length; ++i) plain[i] = (byte) i;
        var cipher = new AesGcmHkdfStreaming(key, "HmacSha256", 32, segment, 0);
        if (args[0].equals("write")) {
            try (var out = cipher.newEncryptingStream(Files.newOutputStream(file), aad)) {
                out.write(plain);
            }
        } else if (args[0].equals("read")) {
            try (var in = cipher.newDecryptingStream(Files.newInputStream(file), aad)) {
                if (!Arrays.equals(plain, in.readAllBytes())) throw new AssertionError("wrong plaintext");
            }
            byte[] damaged = Files.readAllBytes(file);
            damaged[damaged.length - 1] ^= 1;
            try (var in = cipher.newDecryptingStream(new ByteArrayInputStream(damaged), aad)) {
                in.readAllBytes();
                throw new AssertionError("damaged archive accepted");
            } catch (IOException expected) {
                // Authentication failure must not be interpreted as a successful end of file.
            }
        } else throw new IllegalArgumentException("expected write or read");
    }
}
