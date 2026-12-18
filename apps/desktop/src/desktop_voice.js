const { execFile, spawn } = require("node:child_process");
const { createInterface } = require("node:readline");
const { pathToFileURL } = require("node:url");
const path = require("node:path");
const fs = require("node:fs/promises");

// NUL was not a valid character in legacy text libraries.
const linkPrefix = "meeting-library-v2\0";
async function readLibrary(selected, previous) {
  try {
    const stat = await fs.lstat(selected);
    if (!stat.isFile() || !/\.(md|txt)$/i.test(selected) || stat.size > 1024 * 1024) return { error: "invalid" };
    const stamp = [stat.ino, stat.size, stat.mtimeMs, stat.ctimeMs].join(":");
    if (previous === stamp) return { unchanged: true };
    const data = await fs.readFile(selected);
    if (data.length > 1024 * 1024) return { error: "invalid" };
    const text = new TextDecoder("utf-8", { fatal: true }).decode(data);
    if (text.includes("\0") || !require("./renderer/meeting-notes").index(text).records.length) return { error: "invalid" };
    return { path: selected, stamp, text };
  } catch {
    return { error: "invalid" };
  }
}

// Only the native picker can grant a file link. Never accept a path from the renderer.
async function meetingLibrary(op, contents, link) {
  const { app, safeStorage, powerMonitor, dialog, BrowserWindow } = require("electron");
  const file = path.join(app.getPath("userData"), "meeting-notes.enc");
  const locked = () => powerMonitor.getSystemIdleState(1) === "locked";
  try {
    if (process.platform !== "win32" || locked()) return { error: "locked" };
    if (op === "refreshNotes") {
      if (!link.path) return { unchanged: true };
      const result = await readLibrary(link.path, link.stamp);
      if (!result.unchanged) link.stamp = result.stamp;
      return result.error ? { error: "unavailable", path: link.path } : result;
    }
    if (!await safeStorage.isAsyncEncryptionAvailable()) return { error: "storage" };
    if (op === "loadNotes") {
      link.path = link.stamp = undefined;
      const decrypted = await safeStorage.decryptStringAsync(await fs.readFile(file));
      if (!decrypted.result.startsWith(linkPrefix)) return { text: decrypted.result };
      link.path = decrypted.result.slice(linkPrefix.length);
      const result = await readLibrary(link.path);
      link.stamp = result.stamp;
      return result.error ? { error: "unavailable", path: link.path } : result;
    }
    const choice = await dialog.showOpenDialog(BrowserWindow.fromWebContents(contents), {
      properties: ["openFile"], defaultPath: link.path,
      filters: [{ name: "Markdown / Text", extensions: ["md", "txt"] }]
    });
    if (choice.canceled || locked()) return { canceled: true };
    const result = await readLibrary(choice.filePaths[0]);
    if (result.error) return result;
    const encrypted = await safeStorage.encryptStringAsync(linkPrefix + result.path);
    await fs.writeFile(file + ".tmp", encrypted, { mode: 0o600 });
    await fs.rename(file + ".tmp", file);
    link.path = result.path;
    link.stamp = result.stamp;
    return result;
  } catch (error) {
    return op === "loadNotes" && error.code === "ENOENT" ? { text: "" } : { error: "storage" };
  }
}

async function readDraft(body, preview) {
  let buffer = "";
  for await (const chunk of body.pipeThrough(new TextDecoderStream())) {
    buffer += chunk;
    const lines = buffer.split("\n");
    buffer = lines.pop();
    for (const line of lines) {
      const update = JSON.parse(line);
      if (update.result) return update.result;
      if (typeof update.sentence === "string" && update.sentence.length <= 1600) preview(update.sentence);
    }
    if (buffer.length > 65536) break;
  }
  return { error: "backend" };
}

function installDesktopVoice({ ipcMain, contents, entry, findPython, backend, origin, token, startBackend }) {
  const page = pathToFileURL(entry).href;
  const helper = path.join(backend, "desktop_loopback.py");
  const sessions = new Map();
  let capture;
  let notesIdle = Promise.resolve();
  const link = {};
  let draft, draftOrder = 0;

  async function signal(request, stream) {
    try {
      const timeout = AbortSignal.timeout(["start", "translate", "suggest", "warmDraft"].includes(request.op) ? 45000 : 5000);
      const response = await fetch(origin + "/api/desktop-voice", {
        method: "POST", redirect: "error", body: JSON.stringify(stream
          ? { ...request, stream: true, draftOrder: ++draftOrder } : request),
        headers: { "Content-Type": "application/json", "X-GalaxySSI-Token": token() },
        signal: stream ? AbortSignal.any([stream.controller.signal, timeout]) : timeout
      });
      if (response.ok && stream && response.headers.get("content-type")?.includes("application/x-ndjson")) {
        return await readDraft(response.body, sentence => {
          if (draft === stream && !stream.controller.signal.aborted && !contents.isDestroyed() &&
              contents.mainFrame.url === page && sessions.get("system") === request.id) {
            contents.send("desktop-draft", { key: stream.key, sentence });
          }
        });
      }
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
    if (source === "system") draft?.controller.abort();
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
    if (["loadNotes", "importNotes", "refreshNotes"].includes(op)) {
      const result = notesIdle.then(() => meetingLibrary(op, contents, link));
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
    if (sessions.get(source) !== id) return { error: "closed" };
    if (["translate", "alive"].includes(op) || (source === "system" && op === "warmDraft")) return signal(request);
    if (source !== "system" || !/^[a-f0-9]{32}$/.test(request.draftKey)) return { error: "invalid" };
    if (op === "cancelDraft") {
      if (draft?.key === request.draftKey) draft.controller.abort();
      return { ok: true };
    }
    if (op !== "suggest") return { error: "invalid" };
    draft?.controller.abort();
    const stream = draft = { key: request.draftKey, controller: new AbortController() };
    try {
      return await signal(request, stream);
    } finally {
      if (draft === stream) draft = null;
    }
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

module.exports = { installDesktopVoice, readDraft };
