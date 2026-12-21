// Actual renderer and two local WebRTC peers. No devices, account or backend required.
const { app, BrowserWindow, session } = require("electron");
const path = require("node:path");
const fs = require("node:fs");
const os = require("node:os");
const { fileURLToPath } = require("node:url");
const assert = require("node:assert/strict");
const { installDesktopVoice } = require("../src/desktop_voice");

const temp = fs.mkdtempSync(path.join(os.tmpdir(), "galaxyssi-live-voice-"));
const logFile = path.join(temp, "smoke.log");
function report(...args) {
  const line = require("node:util").format(...args) + "\n";
  fs.appendFileSync(logFile, line);
  // A Windows GUI launch can outlive its terminal. Do not enqueue an
  // asynchronous console write that can surface an uncaught EPIPE dialog.
  try {
    fs.writeSync(1, line);
  } catch (error) {
    if (!["EPIPE", "EBADF", "EIO", "EINVAL"].includes(error.code)) throw error;
  }
}
app.setPath("userData", temp);
app.commandLine.appendSwitch("force-device-scale-factor", "1");
app.commandLine.appendSwitch("use-fake-device-for-media-stream");

async function prepare(locale, restored) {
  document.documentElement.lang = "zh-Hans";
  window.galaxyssiDesktopI18n = { translate: key => locale[key] || key };
  for (const node of document.querySelectorAll("[data-i18n]")) node.textContent = locale[node.dataset.i18n] || node.dataset.i18n;
  document.querySelector("#startupConnecting").hidden = true;
  const peers = new Map();
  let push, output, muted, mixer, renderFrame;
  let failing = false;
  const beats = new Map();
  const tick = window.setInterval.bind(window);
  window.setInterval = (fn, delay, ...args) => {
    if (delay !== 15000) return tick(fn, delay, ...args);
    const handle = tick(fn, 120000, ...args);
    beats.set(handle, fn);
    return handle;
  };
  const cancel = window.clearInterval.bind(window);
  window.clearInterval = handle => { beats.delete(handle); cancel(handle); };
  const tracks = [], operations = [];
  const drafts = [];
  const filePath = restored?.path || "C:\\Meeting\\notes.md";
  let saved = restored?.text || "", edited = "", failNext = false, preview, releaseDraft;
  Object.defineProperty(navigator, "mediaDevices", { value: {
    enumerateDevices: async () => [{ kind: "audioinput", deviceId: "usb", label: "USB Microphone" }],
    getUserMedia: async () => {
      mixer = new AudioContext({ sinkId: { type: "none" } });
      const mic = mixer.createMediaStreamDestination();
      const tone = mixer.createOscillator();
      tone.connect(mic);
      tone.start();
      tracks.push(...mic.stream.getTracks());
      return mic.stream;
    }
  } });
  window.galaxyssi = {
    onSensitiveStateClear(fn) { window.clearVoice = fn; },
    onSensitiveStateResume(fn) { window.unlockVoice = fn; },
    onDesktopAudio(fn) { push = fn; return () => { push = null; }; },
    onDesktopDraft(fn) { preview = fn; },
    async desktopVoice(req) {
      operations.push(req.op + "-" + req.source);
      if (req.op === "importNotes") {
        saved = "Q: How did you improve queue latency?\nA: I measured queue time.\n## Cooking\nPrivate recipe.";
        return { text: saved, path: filePath };
      }
      if (req.op === "loadNotes") return { text: saved, path: saved && filePath };
      if (req.op === "refreshNotes") {
        if (!edited) return { unchanged: true };
        saved = edited;
        edited = "";
        return { text: saved, path: filePath };
      }
      if (req.op === "suggest") {
        drafts.push(req);
        if (drafts.length === 1 || drafts.length === 2) {
          if (drafts.length === 2) {
            preview({ key: drafts[0].draftKey, sentence: "Retired answer." });
            preview({ key: req.draftKey, sentence: "Removing that extra wait shortened the queue." });
          }
          await new Promise(resolve => { releaseDraft = resolve; });
        }
        if (failNext) { failNext = false; return { error: "suggestion" }; }
        if (req.previousAnswer) return { english: "Removing that extra wait shortened the queue.",
          chinese: "去掉多余的等待后，排队时间缩短了。", topicTranslation: "你是怎么降低排队延迟的？", source: 1 };
        if (req.notes[0]?.includes("timestamp")) return { english: "I compared timestamps at each stage.",
          chinese: "我对比了各阶段的时间戳。", topicTranslation: "你是怎么降低排队延迟的？", source: 1 };
        if (req.notes.length) return { english: "I measured queue time and removed one unnecessary wait.",
          chinese: "我测量了排队时间，去掉了一次不必要的等待。", topicTranslation: "你是怎么降低排队延迟的？", source: 1 };
        return { english: "I would start with a small pilot.", chinese: "我会先做小范围试点。",
          topicTranslation: "How would you test a prototype?", source: 0 };
      }
      if (req.op === "alive" && failing) return { error: "backend" };
      if (req.op === "outputs") return { devices: [{ name: "USB Headphones", id: "output" }] };
      if (req.op === "capture") {
        const samples = Int16Array.from({ length: 960 }, (_, i) => Math.sin(i * Math.PI / 40) * 22000);
        const pcm = new Uint8Array(samples.buffer);
        renderFrame = () => push?.({ pcm, rate: 48000, id: req.id });
        output = setInterval(renderFrame, 20);
        return { rate: 48000 };
      }
      if (req.op === "start") {
        const peer = new RTCPeerConnection();
        peers.set(req.source, peer);
        peer.ontrack = ({ track }) => {
          peer.meter = mixer.createAnalyser();
          peer.audio = new Audio();
          peer.audio.muted = true;
          peer.audio.srcObject = new MediaStream([track]);
          mixer.createMediaStreamSource(peer.audio.srcObject).connect(peer.meter);
          peer.meter.connect(mixer.destination);
          peer.audio.play();
        };
        peer.ondatachannel = event => { peer.channel = event.channel; };
        await peer.setRemoteDescription({ type: "offer", sdp: req.sdp });
        await peer.setLocalDescription(await peer.createAnswer());
        await until(() => peer.iceGatheringState === "complete");
        return { sdp: peer.localDescription.sdp };
      }
      if (req.op === "stop") {
        peers.get(req.source)?.close();
        if (req.source === "system") clearInterval(output);
        if (req.source === "mic") await mixer.close();
      }
      return { ok: true };
    }
  };
  const el = id => document.getElementById("live" + id);
  const change = (id, value) => {
    el(id).value = value;
    el(id).dispatchEvent(new Event("change"));
  };
  async function until(predicate) {
    const start = performance.now();
    while (!await predicate()) {
      if (performance.now() - start > 9000) throw new Error(String(predicate) + " / " + el("Status").textContent + " / " + el("Notice").textContent);
      await new Promise(resolve => setTimeout(resolve, 50));
    }
  }
  function say(source, id, text, reply = false) {
    peers.get(source).channel.send(JSON.stringify({ type: (reply ? "output" : "input") + "_transcript.added",
      item: { id, text, status: "completed" } }));
  }
  window.exercise = async () => {
    el("VoiceButton").click();
    change("Scene", "phone");
    await until(() => !el("Start").disabled);
    if (!el("Copy").hidden || el("Start").textContent !== locale.Begin ||
        el("Hints").textContent.trim() !== locale.Hints || el("Pin")) throw new Error("Meeting controls");
    el("Start").click();
    await until(() => el("Status").textContent === "正在转写" && peers.get("system")?.channel?.readyState === "open");
    for (const source of ["mic", "system"]) {
      const stats = async () => [...(await peers.get(source).getStats()).values()].find(stat => stat.type === "inbound-rtp");
      try {
        await until(async () => {
          const samples = new Float32Array(1024);
          peers.get(source).meter.getFloatTimeDomainData(samples);
          return (await stats())?.packetsReceived > 0 && samples.some(value => Math.abs(value) > 0.01);
        });
      } catch {
        const entry = await stats();
        throw new Error(JSON.stringify({ source, mixer: mixer.state, input: tracks[0].enabled,
          packets: entry?.packetsReceived, bytes: entry?.bytesReceived, energy: entry?.totalAudioEnergy, samples: entry?.totalSamplesReceived,
          meters: [...document.querySelectorAll("#liveVoice meter")].map(m => m.value) }));
      }
    }
    // WASAPI can go completely idle between utterances. Exercise the remote
    // WebRTC receiver, not just the timing of the local AudioBufferSourceNodes.
    clearInterval(output);
    const meter = peers.get("system").meter;
    const values = new Float32Array(meter.fftSize);
    const audible = () => {
      meter.getFloatTimeDomainData(values);
      return values.some(value => Math.abs(value) > 0.05);
    };
    const onsets = [];
    for (let i = 0; i < 6; i++) {
      await until(() => !audible());
      await new Promise(resolve => setTimeout(resolve, 420));
      const start = performance.now();
      output = setInterval(renderFrame, 20);
      await until(audible);
      onsets.push(Math.round(performance.now() - start));
      clearInterval(output);
    }
    const send = (source, event) => peers.get(source).channel.send(JSON.stringify(event));
    const word = (id, text, reply = false) => send("system", {
      type: (reply ? "output" : "input") + "_transcript.added", item: { id, text }
    });
    say("mic", "1", "我能聽到。");
    say("mic", "1", "我能聽到。");
    word("1", "Let's look");
    word("1", "我们先", true);
    await until(() => el("Rows").innerText.includes("我们先"));
    say("mic", "1", "I can hear you.", true);
    word("2", " at the results.");
    send("system", { type: "turn.done", turn: { role: "user" } });
    word("2", "看一下研究結果。", true);
    word("2", "看一下研究結果。", true);
    send("system", { type: "turn.done", turn: { role: "assistant" } });
    say("system", "hidden", "assistant is silent in meetings", true);
    await until(() => el("Rows").innerText.includes("研究结果") && el("Rows").innerText.includes("hear you"));
    change("Language", "zh");
    const chinese = el("Rows").innerText;
    if (!chinese.includes("我能听到") || !chinese.includes("研究结果") || /hear you|Let's look/.test(chinese)) throw new Error("Chinese only");
    change("Language", "both");
    if (!el("Rows").querySelector(".mic").innerText.includes("hear you") ||
        !el("Rows").querySelector(".system").innerText.includes("研究结果")) throw new Error("Mixed captions");
    return { lines: el("Rows").children.length, translated: el("Rows").innerText, operations, onsets };
  };
  const last = selector => Array.from(el("History").lastElementChild?.querySelectorAll(selector) || []).at(-1)?.textContent || "";
  function checkLibrary() {
    const start = el("Start").getBoundingClientRect(), button = el("Import").getBoundingClientRect();
    if (!button.width || !el("Import").closest("footer") || el("Count") || el("Forget") ||
        button.right > start.left || Math.abs((button.top + button.bottom) - (start.top + start.bottom)) > 2 ||
        getComputedStyle(el("Import")).fontSize !== "6.5px" ||
        getComputedStyle(el("Path")).fontSize !== "6px") throw new Error("Library footer");
  }
  function checkSplit(expected) {
    const left = el("Scroll").clientWidth, right = el("Coach").clientWidth;
    const widths = [el("Scroll"), el("Coach")].map(node => node.getBoundingClientRect().width);
    if (Math.abs(widths[0] / (widths[0] + widths[1]) - expected) > 0.002 || !left || !right ||
        el("Coach").scrollWidth > right || el("Voice").scrollWidth > el("Voice").clientWidth) throw new Error("Split " + widths);
  }
  window.checkSplit = checkSplit;
  window.exerciseSuggestions = async () => {
    if (drafts.length) throw new Error("Suggestions enabled without consent");
    checkLibrary();
    el("Hints").click();
    await until(() => !el("Import").disabled);
    checkSplit(0.5);
    for (const [key, expected] of [["End", 0.7], ["Home", 0.3], ["Enter", 0.5]]) {
      el("Split").dispatchEvent(new KeyboardEvent("keydown", { key }));
      checkSplit(expected);
    }
    el("Import").click();
    await until(() => el("Path").textContent === filePath);
    checkLibrary();
    say("mic", "private", "Shall we review the timing?");
    await new Promise(resolve => setTimeout(resolve, 820));
    if (drafts.length) throw new Error("Microphone triggered a draft");
    change("Language", "original");
    say("system", "latency", "How did you improve queue latency?");
    await until(() => el("Partial").textContent.includes("I measured queue time."));
    if (!operations.includes("warmDraft-system") || el("History").childElementCount) throw new Error("Unexpected cold start or unverified history");
    releaseDraft();
    await until(() => last(".lv-answer").includes("queue time"));
    if (drafts.length !== 1 || drafts[0].source !== "system" || drafts[0].notes.length !== 1 ||
        JSON.stringify(drafts).includes("recipe") || JSON.stringify(drafts).includes("review the timing") ||
        JSON.stringify(drafts).includes("notes.md") || !last(".lv-translation").includes("延迟") ||
        !last(".lv-gloss").includes("排队") || el("Coach").querySelector(".lv-origin, details, .lv-coach-bar")) throw new Error("Bad note selection");
    change("Language", "both");
    for (const control of ["Larger", "Smaller"]) {
      el(control).click();
      const size = selector => getComputedStyle(document.querySelector(selector)).fontSize;
      if (size("#liveRows p:not(.secondary)") !== size(".lv-topic") || size(".lv-topic") !== size(".lv-answer") ||
          size("#liveRows .secondary") !== size(".lv-gloss") || size(".lv-gloss") !== size(".lv-translation")) {
        throw new Error("Caption and draft font sizes differ");
      }
    }
    el("Retry").click();
    await until(() => el("Partial").textContent.includes("extra wait"));
    if (el("Partial").textContent.includes("Retired") || last(".lv-answer").includes("extra wait")) throw new Error("Wrong provisional draft");
    releaseDraft();
    await until(() => last(".lv-answer").includes("extra wait"));
    if (el("Partial").textContent) throw new Error("Preview remained after completion");
    if (drafts[1].topic !== drafts[0].topic || !drafts[1].previousAnswer.includes("queue time") ||
        el("History").querySelectorAll(".lv-topic").length !== 1 || !el("History").innerText.includes("queue time")) throw new Error("Lost first draft");
    failNext = true;
    el("Retry").click();
    await until(() => !el("Retry").disabled && el("Progress").textContent);
    if (el("History").querySelectorAll(".lv-response").length !== 2 || !last(".lv-answer").includes("extra wait")) throw new Error("Retry failure lost drafts");
    el("Hints").click();
    el("Hints").click();
    checkSplit(0.5);
    await until(() => !el("Import").disabled);
    if (el("History").querySelectorAll(".lv-response").length !== 2 || el("Path").title !== filePath) throw new Error("Reopen lost drafts or path");
  };
  window.exerciseFallback = async () => {
    edited = "## Queue latency\nCompare timestamps.";
    await until(() => last(".lv-answer").includes("timestamps"));
    if (!drafts.at(-1).notes[0].includes("timestamp") || el("History").children.length !== 1 ||
        el("History").querySelectorAll(".lv-response").length !== 3) throw new Error("Stale notes");
    say("system", "new", "你会怎么测试原型？");
    await until(() => last(".lv-answer").includes("试点"));
    if (drafts.at(-1).notes.length || el("History").children.length !== 2 ||
        !el("History").lastElementChild.contains(el("Retry")) ||
        !last(".lv-gloss").includes("small pilot") || !last(".lv-translation").includes("prototype")) throw new Error("Wrong fallback");
    el("Hints").click();
    if (!el("Coach").hidden || !el("Split").hidden) throw new Error("Failed to hide");
  };
  window.exerciseRestore = async () => {
    el("VoiceButton").click();
    await until(() => el("Path").textContent === filePath);
    if (!el("Coach").hidden || drafts.length) throw new Error("Bad preload");
    checkLibrary();
    el("Hints").click();
    await until(() => !el("Import").disabled);
    if (el("Path").innerText !== filePath || el("Path").scrollWidth > el("Path").clientWidth ||
        operations.some(op => op.startsWith("importNotes-"))) throw new Error("Restored path clipped or picker opened");
  };
  window.exerciseRecovery = async () => {
    const system = peers.get("system"), mic = peers.get("mic");
    const original = el("Rows").innerText;
    el("Larger").click();
    const larger = getComputedStyle(el("Rows").querySelector("p:last-child")).fontSize;
    el("Smaller").click();
    const height = el("Scroll").clientHeight;
    const beat = () => Promise.all([...beats.values()].map(fn => fn()));
    if (beats.size !== 2) throw new Error("Missing heartbeat");
    failing = true;
    await beat();
    failing = false;
    await beat();
    if (operations.some(s => s.startsWith("stop-"))) throw new Error("Single heartbeat ended a track");
    await until(() => el("Time").textContent !== "00:00");
    system.channel.close();
    await until(() => el("Notice").textContent.includes("系统声音重连"));
    say("mic", "during", "恢复时我还在说话。");
    await until(() => el("Rows").innerText.includes("恢复时我还在说话"));
    if (peers.get("mic") !== mic || !tracks[0].enabled) throw new Error("Unaffected mic restarted");
    await until(() => peers.get("system") !== system && peers.get("system").channel?.readyState === "open" && !el("Notice").textContent);
    say("system", "1", "Output recovered.");
    say("system", "1", "系统声音已恢复。", true);
    await until(() => el("Rows").innerText.includes("系统声音已恢复。"));
    const kept = el("Rows").innerText.startsWith(original) && el("Time").textContent >= "00:02";
    const other = peers.get("system");
    mic.channel.close();
    await until(() => el("Notice").textContent.includes("麦克风重连"));
    say("system", "during", "Still on the call.");
    await until(() => el("Rows").innerText.includes("Still on the call."));
    await until(() => peers.get("mic") !== mic && peers.get("mic").channel?.readyState === "open" && !el("Notice").textContent);
    if (peers.get("system") !== other) throw new Error("Unaffected loopback restarted");
    say("mic", "1", "麦克风已恢复。");
    await until(() => el("Rows").innerText.includes("麦克风已恢复"));
    const snapshot = el("Rows").children.length;
    const since = el("Time").textContent;
    failing = true;
    await beat();
    await beat();
    if (beats.size !== 2) throw new Error("Unexpected early reconnect");
    await beat();
    if (beats.size || el("Status").textContent !== "正在重连") throw new Error("Both sources must retry");
    failing = false;
    await until(() => beats.size === 2 && el("Status").textContent === "正在转写" && !el("Notice").textContent);
    if (el("Time").textContent < since || el("Rows").children.length !== snapshot) throw new Error("Lost call on retry");
    window.clearVoice();
    if (beats.size || el("Rows").children.length || el("Voice").open) throw new Error("Capture active while locked");
    window.unlockVoice();
    await until(() => beats.size === 2 && el("Voice").open && !el("Notice").textContent);
    if (el("Rows").children.length !== snapshot) throw new Error("Lost captions on unlock");
    return { larger, height, kept };
  };
  window.exerciseControls = async () => {
    el("Mic").querySelector("button").click();
    muted = !tracks.at(-1).enabled;
    el("Start").click();
    const paused = el("Status").textContent;
    el("Start").click();
    const stillMuted = !tracks.at(-1).enabled;
    change("Language", "original");
    const original = el("Rows").innerText;
    el("Back").click();
    const active = el("VoiceButton").classList.contains("active");
    el("VoiceButton").click();
    const before = el("Rows").children.length;
    for (let n = 0; n < 20; n++) say("system", "line-" + n, "A longer caption that wraps across multiple lines. ".repeat(3));
    await until(() => el("Rows").children.length === before + 20);
    const clipped = el("Rows").lastElementChild.getBoundingClientRect().bottom > el("Scroll").getBoundingClientRect().bottom;
    el("Scroll").scrollTop = 0;
    el("Scroll").dispatchEvent(new Event("scroll"));
    if (!el("Latest").hidden) throw new Error("Latest should stay hidden");
    if (operations.some(op => op.startsWith("translate-"))) throw new Error("Second translation request during meeting");
    change("Scene", "chat");
    await until(() => !el("Start").disabled);
    if (el("Copy").hidden || !el("Library").hidden || el("History").children.length) throw new Error("Unexpected scene state");
    el("Start").click();
    await until(() => el("Status").textContent === "正在聆听");
    say("mic", "ai", "Hello", true);
    await until(() => el("Rows").innerText.includes("GalaxySSI"));
    peers.get("mic").channel.close();
    await until(() => el("Status").textContent === "正在重连");
    el("Stop").click();
    const lastOp = operations.length;
    await new Promise(resolve => setTimeout(resolve, 1300));
    if (lastOp !== operations.length || beats.size) throw new Error("Manual stop did not cancel retries");
    const ended = tracks.every(t => t.readyState === "ended") && !push;
    window.clearVoice();
    return { muted, paused, stillMuted, original, active, clipped, ended, cleared: !el("Rows").children.length, operations };
  };
}

app.whenReady().then(async () => {
  const dir = path.resolve(__dirname, "../src/renderer");
  session.defaultSession.protocol.handle("file", req => {
    const file = fileURLToPath(req.url);
    if (!file.startsWith(dir + path.sep)) return new Response("", { status: 403 });
    if (file.endsWith(".html")) {
      const html = fs.readFileSync(file, "utf8").replace(/<script src=.*?<\/script>/g, "");
      return new Response(html, { headers: { "Content-Type": "text/html; charset=utf-8" } });
    }
    return new Response(fs.readFileSync(file), { headers: { "Content-Type": file.endsWith(".css") ? "text/css" : "image/png" } });
  });
  const win = new BrowserWindow({ show: false, width: 864, height: 576, webPreferences: { backgroundThrottling: false, offscreen: true } });
  let restored;
  if (process.platform === "win32") {
    let invoke;
    const entry = path.join(dir, "index.html");
    await win.loadFile(entry);
    const sender = win.webContents, frame = sender.mainFrame;
    installDesktopVoice({ ipcMain: { handle: (_, fn) => { invoke = fn; }, removeHandler() {} }, contents: sender, entry, backend: temp });
    const local = op => invoke({ sender, senderFrame: frame }, { op, path: "not-a-picker-result.txt" });
    assert.ok((await invoke({ sender, senderFrame: {} }, { op: "loadNotes" })).error);
    const text = "Example: the test library belongs to this isolated profile.";
    const { safeStorage, dialog } = require("electron");
    const store = path.join(temp, "meeting-notes.enc");
    fs.writeFileSync(store, await safeStorage.encryptStringAsync(text));
    assert.equal((await local("loadNotes")).text, text);
    const picked = path.join(temp, "linked.md");
    fs.writeFileSync(picked, "## Latency\nFirst entry");
    const originalPicker = dialog.showOpenDialog;
    try {
      dialog.showOpenDialog = async () => ({ canceled: false, filePaths: [picked] });
      assert.equal((await local("importNotes")).path, picked);
      assert.ok(!fs.readFileSync(store).includes(picked));
      dialog.showOpenDialog = async () => ({ canceled: true });
      assert.ok((await local("importNotes")).canceled);
      dialog.showOpenDialog = async () => ({ canceled: false, filePaths: [store] });
      assert.equal((await local("importNotes")).error, "invalid");
    } finally {
      dialog.showOpenDialog = originalPicker;
    }
    assert.equal((await local("loadNotes")).path, picked);
    assert.ok((await local("refreshNotes")).unchanged);
    fs.writeFileSync(picked + ".new", "## Latency\nUpdated entry");
    fs.renameSync(picked + ".new", picked);
    assert.match((await local("refreshNotes")).text, /Updated/);
    fs.renameSync(picked, picked + ".bak");
    assert.equal((await local("refreshNotes")).error, "unavailable");
    fs.renameSync(picked + ".bak", picked);
    assert.match((await local("refreshNotes")).text, /Updated/);
    assert.equal((await local("forgetNotes")).error, "invalid");
    assert.equal((await local("loadNotes")).path, picked);
    const replacement = path.join(temp, "updated-library.txt");
    fs.writeFileSync(replacement, "## Scheduling\nLatest notes");
    try {
      dialog.showOpenDialog = async (_, options) => {
        assert.equal(options.defaultPath, picked);
        return { canceled: false, filePaths: [replacement] };
      };
      assert.equal((await local("importNotes")).path, replacement);
    } finally {
      dialog.showOpenDialog = originalPicker;
    }
    // Start with a fresh IPC handler and no in-memory link.
    installDesktopVoice({ ipcMain: { handle: (_, fn) => { invoke = fn; }, removeHandler() {} }, contents: sender, entry, backend: temp });
    fs.writeFileSync(replacement, "## Scheduling\nChanged between sessions");
    restored = await local("loadNotes");
    assert.equal(restored.path, replacement);
    assert.match(restored.text, /Changed between sessions/);
    assert.ok(fs.existsSync(picked));
    report("Encrypted Windows library storage round trip passed");
  }
  const run = code => win.webContents.executeJavaScript(code, true);
  const check = async expression => {
    const failure = await run(`(async () => {
      try { await ${expression}; return ""; } catch (e) { return e.stack || String(e); }
    })()`);
    assert.equal(failure, "", expression + ": " + failure);
  };
  async function loadVoice(library = null) {
    await win.loadFile(path.join(dir, "index.html"));
    await run("(" + prepare.toString() + ")(" + fs.readFileSync(path.join(dir, "locales/zh-CN.json"), "utf8") +
      ", " + JSON.stringify(library) + ")");
    for (const file of [require.resolve("opencc-js/t2cn"), path.join(dir, "live-audio.js"), path.join(dir, "meeting-notes.js"),
      path.join(dir, "meeting-coach.js"), path.join(dir, "live-voice.js")])
      await run(fs.readFileSync(file, "utf8"));
  }
  await loadVoice();
  const result = await run("exercise()");
  report("WebRTC system audio onset after idle (ms):", result.onsets);
  assert.ok(Math.max(...result.onsets) < 500);
  assert.equal(result.lines, 2);
  assert.equal(result.translated.split("看一下研究结果").length, 2);
  assert.ok(!result.translated.includes("assistant is silent"));
  assert.ok(result.translated.includes("Let's look at the results."));
  assert.ok(!/[聽結]/.test(result.translated));
  assert.ok(result.translated.includes("我能听到。"));
  await run("new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve(true))))");
  const image = path.join(temp, "meeting.png");
  fs.writeFileSync(image, (await win.webContents.capturePage()).toPNG());
  report(image);
  const measure = () => run(`new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => {
    const row = document.querySelector("#liveRows article");
    resolve([row.clientWidth, document.getElementById("liveScroll").clientHeight]);
  })))`);
  const small = await measure();
  win.setContentSize(1920, 1080);
  const large = await measure();
  assert.ok(large[0] > 1800 && large[1] > 950, JSON.stringify(large));
  report("Caption area:", small, "->", large);
  win.setContentSize(864, 576);
  await measure();
  const recovery = await run("exerciseRecovery()");
  assert.equal(recovery.larger, "19px");
  assert.ok(recovery.kept && recovery.height > 460);
  report("Each track recovered separately; time and captions preserved, caption area height:", recovery.height);
  await check("exerciseSuggestions()");
  await measure();
  const grip = await run('document.getElementById("liveSplit").getBoundingClientRect().toJSON()');
  win.webContents.debugger.attach();
  const mouse = (type, x, y, buttons) => win.webContents.debugger.sendCommand("Input.dispatchMouseEvent", {
    type, x, y, button: "left", buttons, clickCount: 1
  });
  for (const [x, ratio] of [[10, 0.3], [850, 0.7], [432, 0.5]]) {
    const current = await run('document.getElementById("liveSplit").getBoundingClientRect().x');
    const y = Math.round(grip.y + grip.height / 2);
    await mouse("mousePressed", Math.round(current + 8), y, 1);
    await mouse("mouseMoved", x, y, 1);
    await mouse("mouseReleased", x, y, 0);
    await measure();
    await check("checkSplit(" + ratio + ")");
  }
  win.webContents.debugger.detach();
  win.setContentSize(1280, 800);
  await measure();
  await check("checkSplit(0.5)");
  const preview = path.join(temp, "notes.png");
  fs.writeFileSync(preview, (await win.webContents.capturePage()).toPNG());
  report(preview);
  await check("exerciseFallback()");
  report("Meeting notes, microphone isolation, redraft history, split and fallback passed");
  const controls = await run("exerciseControls()");
  assert.equal(controls.paused, "已暂停");
  assert.ok(controls.muted && controls.stillMuted && controls.active && controls.ended && controls.cleared);
  assert.equal(controls.clipped, false);
  assert.ok(!controls.original.includes("研究结果"));
  assert.equal(controls.operations.filter(s => s === "capture-system").length, 4);
  await run(`document.getElementById("liveScene").value = "phone";
    document.getElementById("liveScene").dispatchEvent(new Event("change"))`);
  await loadVoice(restored || { path: "C:\\Meeting\\notes.md", text: "## Scheduling\nRecent notes" });
  assert.equal(await run("document.getElementById('liveScene').value"), "phone");
  assert.equal(await run("document.getElementById('liveVoiceButton').classList.contains('active')"), false);
  await check("exerciseRestore()");
  report("Stored file preloaded on opening phone meeting without a picker; path and compact type verified");
  report("Two-way synthetic media, captions, translation, pause, mute, minimize, switch, stop and clear passed");
  app.exit(0);
}).catch(e => { report(e); app.exit(1); });
