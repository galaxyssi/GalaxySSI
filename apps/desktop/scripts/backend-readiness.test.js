const test = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const source = fs.readFileSync(path.join(__dirname, "../src/main.js"), "utf8");
test("the complete Electron entrypoint parses before launching the backend", () => {
  assert.doesNotThrow(() => new vm.Script(source));
});
const functionSource = source.slice(source.indexOf("async function backendStatus()"),
  source.indexOf("function desktopTaskStreamToken()"));

const crypto = require("node:crypto");
const { backendEnv, backendLogger } = require("../src/backend_runtime");
const { desktopIpc, externalLink } = require("../src/window_access");

test("only the local main frame can call the desktop bridge", () => {
  const file = path.resolve("index.html");
  const frame = { url: require("node:url").pathToFileURL(file).href };
  const contents = { mainFrame: frame };
  let invoke;
  const ipc = desktopIpc({ handle: (_, fn) => { invoke = fn; } },
    () => ({ isDestroyed: () => false, webContents: contents }), file);
  ipc.handle("test", (_, value) => value);
  const event = { sender: contents, senderFrame: frame };
  assert.equal(invoke(event, 42), 42);
  assert.throws(() => invoke({ ...event, senderFrame: { ...frame } }));
  assert.throws(() => invoke({ ...event, sender: { ...contents } }));
  frame.url = "https://example.invalid/";
  assert.throws(() => invoke(event));
});

test("external links cannot launch arbitrary local applications", () => {
  assert.equal(externalLink("https://example.invalid/"), "https://example.invalid/");
  for (const url of ["file:///example", "custom:example", "https://name@example.invalid/"]) {
    assert.throws(() => externalLink(url));
  }
});

async function status(payload, key = "production") {
  const context = vm.createContext({
    crypto, AbortSignal, BACKEND_PORT: 8765, desktopTaskStreamToken: () => "production",
    fetch: async url => ({ ok: true, status: 200, json: async () => ({
      ...payload, instance_proof: crypto.createHmac("sha256", key)
        .update("galaxyssi-health-v1:" + new URL(url).searchParams.get("challenge")).digest("hex")
    }) }),
    BACKEND_ORIGIN: "http://127.0.0.1:8765", PAIRING_URL: "pairing", BACKEND_DIR: "backend"
  });
  vm.runInContext(functionSource, context);
  return context.backendStatus();
}

test("another profile cannot pass readiness with a matching service name", async () => {
  const result = await status({ protocol: "GalaxySSI Link Protocol", connector: "GalaxySSI Desktop",
    ready: true }, "temporary");
  assert.equal(result.running, false);
  assert.equal(result.identityMatches, false);
});

test("runtime isolates smoke and ignores inherited Python, key and port overrides", () => {
  const source = { Path: ["C:/local/hermes/bin", "C:/tools"].join(path.delimiter), PYTHONPATH: "foreign",
    VIRTUAL_ENV: "foreign", GALAXYSSI_LINK_PORT: "18766", GALAXYSSI_DATA_DIR: "real",
    GALAXYSSI_LINK_STORAGE_KEY: "real", GALAXYSSI_DATABASE_PATH: "real", CODEX_HOME: "real" };
  const env = backendEnv(source, "runtime/Scripts/python.exe", "fake/user-data", true);
  assert.doesNotMatch(env.PATH, /hermes/);
  assert.equal(env.GALAXYSSI_LINK_PORT, "0");
  assert.equal(env.GALAXYSSI_DISABLE_EXTERNAL_SERVICES, "1");
  assert.doesNotMatch(JSON.stringify(env), /"real"|foreign/);
});

test("incident log preserved and subsequent log growth bounded", () => {
  const root = fs.mkdtempSync(path.join(require("node:os").tmpdir(), "galaxyssi-log-"));
  try {
    const file = path.join(root, "backend.log");
    fs.writeFileSync(file, "previous");
    const log = backendLogger(file, 2);
    for (let i = 0; i < 20; i++) log(Buffer.from(String(i)));
    assert.equal(fs.readFileSync(file, "utf8"), "19");
    assert.equal(fs.readdirSync(root).length, 5);
    assert.equal(fs.readFileSync(path.join(root, fs.readdirSync(root).find(x => x.includes("legacy"))), "utf8"), "previous");
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
});

test("broker connectivity is distinct from encrypted communication readiness", async () => {
  const result = await status({ protocol: "GalaxySSI Link Protocol", connector: "GalaxySSI Desktop",
    ready: false, message_bridge: { connected: true, running: true },
    signal_sidecar: { ready: false, error_code: "signal_runtime_missing" } });
  assert.equal(result.running, true);
  assert.equal(result.messageBridgeConnected, true);
  assert.equal(result.messageBridgeReady, false);
  assert.equal(result.messageBridgeError, "signal_runtime_missing");
});

test("readiness requires an explicit true result rather than a stale older backend field", async () => {
  for (const value of [undefined, false, "true", 1, true]) {
    const result = await status({ protocol: "GalaxySSI Link Protocol", connector: "GalaxySSI Desktop",
      ready: value, message_bridge: { connected: true, running: true } });
    assert.equal(result.messageBridgeReady, value === true);
  }
});

test("workspace badge uses full readiness, not only the broker connection", () => {
  const workspace = fs.readFileSync(path.join(__dirname, "../src/renderer/workspace.js"), "utf8");
  const refresh = workspace.slice(workspace.indexOf("async function refreshBackend()"),
    workspace.indexOf("function renderAgentMemoryGroup("));
  assert.match(refresh, /const online = backendRunning && state\.backend\?\.messageBridgeReady === true/);
});
