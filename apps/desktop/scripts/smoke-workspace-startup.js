// Load the production renderer and preload, with no production backend or user profile.
const { app, BrowserWindow, ipcMain } = require("electron");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const { setTimeout: wait } = require("node:timers/promises");

app.setPath("userData", fs.mkdtempSync(path.join(os.tmpdir(), "galaxyssi-boot-")));
const src = path.resolve(__dirname, "../src");
const calls = new Set();
const blocked = new Promise(() => {});
const answers = {
  "app:version": require("../package.json").version,
  "i18n:load": {},
  "backend:start": {running: true, messageBridgeReady: true, origin: "fixture"},
  "pairing:status": {clients: []},
  "desktop-memory:list": blocked,
  "agents:detect": blocked,
  "desktop-tasks:list": blocked,
  "peer-messages:list": blocked,
  "desktop-tasks:stream-config": blocked
};
const preload = path.join(src, "preload.js");
const methods = [...fs.readFileSync(preload, "utf8").matchAll(/ipcRenderer\.invoke\("([^"]+)"/g)];
for (const name of new Set(methods.map(match => match[1]))) {
  ipcMain.handle(name, () => {
    calls.add(name);
    return answers[name] ?? {};
  });
}

async function run() {
  const win = new BrowserWindow({show: false, webPreferences: {
    preload, sandbox: true, contextIsolation: true, nodeIntegration: false, backgroundThrottling: false
  }});
  const errors = [];
  win.webContents.on("console-message", details => {
    if (details.level === "error") errors.push(details.message.slice(0, 180));
  });
  await win.loadFile(path.join(src, "renderer", "index.html"));
  const started = Date.now();
  let result;
  do {
    await wait(100);
    result = await win.webContents.executeJavaScript(`({
      hidden: document.querySelector("#startupConnecting").hidden,
      accessible: !document.querySelector("#agentApp").hasAttribute("aria-hidden"),
      prompt: !!document.querySelector("textarea")?.getClientRects().length,
      ready: document.querySelector("#backendBadge").classList.contains("ok")
    })`);
  } while ((!result.hidden || !result.ready) && Date.now() - started < 4000);
  const stream = calls.has("desktop-tasks:stream-config");
  fs.writeSync(1, JSON.stringify({result, stream, calls:[...calls], elapsed: Date.now() - started, errors}) + "\n");
  assert.ok(result.hidden && result.accessible && result.prompt && result.ready && stream);
  assert.ok(!calls.has("desktop-memory:list"));
  assert.deepEqual(errors, []);
}

app.whenReady().then(run).then(() => app.exit(0), error => {
  fs.writeSync(2, String(error) + "\n");
  app.exit(1);
});
