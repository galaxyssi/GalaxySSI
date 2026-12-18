const { execFile, spawn } = require("node:child_process");
const { createInterface } = require("node:readline");
const { pathToFileURL } = require("node:url");
const path = require("node:path");
const fs = require("node:fs/promises");

// Only the dedicated Windows store may retain a library between launches.
// Neither paths from the renderer nor a plaintext fallback are accepted.
async function meetingLibrary(op, text) {
  const { app, safeStorage, powerMonitor } = require("electron");
  const file = path.join(app.getPath("userData"), "meeting-notes.enc");
  try {
    if (process.platform !== "win32" || powerMonitor.getSystemIdleState(1) === "locked") return { error: "locked" };
    if (op === "forgetNotes") {
      await fs.rm(file, { force: true });
      await fs.rm(file + ".tmp", { force: true });
      return { ok: true };
    }
    if (!await safeStorage.isAsyncEncryptionAvailable()) return { error: "storage" };
    if (op === "loadNotes") {
      const decrypted = await safeStorage.decryptStringAsync(await fs.readFile(file));
      return { text: decrypted.result };
    }
    if (typeof text !== "string" || !text.trim() || Buffer.byteLength(text) > 1024 * 1024) return { error: "invalid" };
    await fs.writeFile(file + ".tmp", await safeStorage.encryptStringAsync(text), { mode: 0o600 });
    await fs.rename(file + ".tmp", file);
    return { ok: true };
  } catch (error) {
    return op === "loadNotes" && error.code === "ENOENT" ? { text: "" } : { error: "storage" };
  }
}

function installDesktopVoice({ ipcMain, contents, entry, findPython, backend, origin, token, startBackend }) {
  const page = pathToFileURL(entry).href;
  const helper = path.join(backend, "desktop_loopback.py");
  const sessions = new Map();
  let capture;
  let notesIdle = Promise.resolve();

  async function signal(request) {
    try {
      const response = await fetch(origin + "/api/desktop-voice", {
        method: "POST", redirect: "error", body: JSON.stringify(request),
        headers: { "Content-Type": "application/json", "X-GalaxySSI-Token": token() },
        signal: AbortSignal.timeout(["start", "translate", "suggest"].includes(request.op) ? 45000 : 5000)
      });
      if (response.ok) return await response.json();
    } catch { /* keep backend errors and private data out of the renderer */ }
    return { error: "backend" };
  }

  function stop(source, id, reason) {
    if (source === "system" && capture?.id === id) {
      const old = capture;
      capture = null;
      old.child.stdin.end();
      old.child.kill();
    }
    if (sessions.get(source) !== id) return { ok: true };
    sessions.delete(source);
    if (!sessions.size && !contents.isDestroyed()) contents.setBackgroundThrottling(true);
    return signal({ op: "stop", source, id, reason });
  }

  function startLoopback(id, device) {
    if (capture || process.platform !== "win32" || !/^[0-9a-f]{64}$/.test(device)) {
      return { error: "device" };
    }
    return new Promise(resolve => {
      const child = spawn(findPython(), ["-I", "-u", helper, device], {
        stdio: ["pipe", "pipe", "ignore"], windowsHide: true
      });
      capture = { child, id };
      let rate;
      const failed = () => {
        clearTimeout(timer);
        if (capture?.child === child) {
          stop("system", id, "device");
          if (!contents.isDestroyed()) contents.send("desktop-audio", { id, error: "device" });
        }
        resolve({ error: "device" });
      };
      const timer = setTimeout(failed, 10000);
      child.once("error", failed);
      child.once("exit", failed);
      child.stdin.on("error", failed);
      createInterface({ input: child.stdout }).on("line", line => {
        if (capture?.child !== child || contents.isDestroyed()) return;
        if (!rate) {
          rate = Number(line);
          if (!Number.isInteger(rate) || rate < 8000 || rate > 384000) return failed();
          clearTimeout(timer);
          resolve({ rate });
        } else {
          contents.send("desktop-audio", { id, rate, pcm: Buffer.from(line, "base64") });
        }
      });
    });
  }

  ipcMain.handle("desktop-voice", async (event, request = {}) => {
    if (event.sender !== contents || event.senderFrame !== contents.mainFrame ||
        event.senderFrame.url !== page) return { error: "invalid" };
    const { op, source, id } = request;
    if (["loadNotes", "saveNotes", "forgetNotes"].includes(op)) {
      const result = notesIdle.then(() => meetingLibrary(op, request.text));
      notesIdle = result.then(() => {});
      return result;
    }
    if (op === "outputs") {
      if (process.platform !== "win32") return { error: "windows" };
      return new Promise(resolve => {
        execFile(findPython(), [helper, "list"], { windowsHide: true, timeout: 10000 }, (error, out) => {
          try {
            if (!error) return resolve({ devices: JSON.parse(out) });
          } catch { /* no usable device list */ }
          resolve({ error: "device" });
        });
      });
    }
    if (!["mic", "system"].includes(source) || !/^[a-f0-9]{32}$/.test(id)) return { error: "invalid" };
    if (op === "stop") return stop(source, id, request.reason);
    if (op === "capture" && source === "system") return startLoopback(id, request.device);
    if (op === "start") {
      if (sessions.has(source) || (source === "system" && (capture?.id !== id || request.mode !== "meeting"))) {
        return { error: "busy" };
      }
      sessions.set(source, id);
      contents.setBackgroundThrottling(false);
      try {
        if ((await startBackend())?.running === false) throw new Error("Backend not verified");
      } catch { stop(source, id); return { error: "backend" }; }
      if (sessions.get(source) !== id) return { error: "closed" };
      const reply = await signal(request);
      if (reply.error) stop(source, id);
      return reply;
    }
    if (sessions.get(source) !== id ||
        !(["translate", "alive"].includes(op) || (source === "system" && op === "suggest"))) return { error: "closed" };
    return signal(request);
  });
  function release() {
    if (capture) stop("system", capture.id);
    for (const [source, id] of sessions) stop(source, id);
  }
  contents.on("render-process-gone", release);
  contents.on("did-start-navigation", (_event, url, inPlace, mainFrame) => {
    if (mainFrame && !inPlace) release();
  });
  contents.once("destroyed", () => {
    release();
    ipcMain.removeHandler("desktop-voice");
  });
}

module.exports = { installDesktopVoice };
