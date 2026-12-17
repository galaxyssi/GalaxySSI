// Actual renderer and two local WebRTC peers. No devices, account or backend required.
const { app, BrowserWindow, session } = require("electron");
const path = require("node:path");
const fs = require("node:fs");
const os = require("node:os");
const { fileURLToPath } = require("node:url");
const assert = require("node:assert/strict");

const temp = fs.mkdtempSync(path.join(os.tmpdir(), "galaxyssi-live-voice-"));
app.setPath("userData", temp);
app.commandLine.appendSwitch("force-device-scale-factor", "1");
app.commandLine.appendSwitch("use-fake-device-for-media-stream");

async function prepare(locale) {
  document.documentElement.lang = "zh-Hans";
  window.galaxyssiDesktopI18n = { translate: key => locale[key] || key };
  for (const node of document.querySelectorAll("[data-i18n]")) node.textContent = locale[node.dataset.i18n] || node.dataset.i18n;
  document.querySelector("#startupConnecting").hidden = true;
  const peers = new Map();
  let push, output, muted, mixer;
  const tracks = [], operations = [];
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
    onDesktopAudio(fn) { push = fn; return () => { push = null; }; },
    async desktopVoice(req) {
      operations.push(req.op + "-" + req.source);
      if (req.op === "outputs") return { devices: [{ name: "USB Headphones", id: "output" }] };
      if (req.op === "capture") {
        const samples = Int16Array.from({ length: 1920 }, (_, i) => Math.sin(i * Math.PI / 40) * 22000);
        const pcm = new Uint8Array(samples.buffer);
        output = setInterval(() => push?.({ pcm, rate: 48000, id: req.id }), 40);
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
      if (req.op === "translate") {
        return { translations: req.lines.map(line => line.target === "en" ? "I can hear you." : "我们先看一下研究结果。") };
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
    el("Start").click();
    await until(() => el("Status").textContent === "正在转写");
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
    say("mic", "1", "我能听到。");
    say("mic", "1", "我能听到。");
    for (const [id, text] of [["1", "Let's look"], ["2", " at the results."]]) {
      peers.get("system").channel.send(JSON.stringify({ type: "input_transcript.added", item: { id, text } }));
    }
    say("system", "hidden", "assistant is silent in meetings", true);
    await until(() => el("Rows").innerText.includes("研究结果") && el("Rows").innerText.includes("hear you"));
    return { lines: el("Rows").children.length, translated: el("Rows").innerText, operations };
  };
  window.exerciseControls = async () => {
    el("Mic").querySelector("button").click();
    muted = !tracks[0].enabled;
    el("Start").click();
    const paused = el("Status").textContent;
    el("Start").click();
    const stillMuted = !tracks[0].enabled;
    change("Language", "original");
    const original = el("Rows").innerText;
    el("Back").click();
    const active = el("VoiceButton").classList.contains("active");
    el("VoiceButton").click();
    for (let n = 0; n < 20; n++) say("system", "line-" + n, "A longer caption that wraps across multiple lines. ".repeat(3));
    await until(() => el("Rows").children.length === 22);
    const clipped = el("Rows").lastElementChild.getBoundingClientRect().bottom > el("Scroll").getBoundingClientRect().bottom;
    change("Scene", "chat");
    await until(() => !el("Start").disabled);
    el("Start").click();
    await until(() => el("Status").textContent === "正在聆听");
    say("mic", "ai", "Hello", true);
    await until(() => el("Rows").innerText.includes("GalaxySSI"));
    el("Stop").click();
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
  const run = code => win.webContents.executeJavaScript(code, true);
  await win.loadFile(path.join(dir, "index.html"));
  await run("(" + prepare.toString() + ")(" + fs.readFileSync(path.join(dir, "locales/zh-CN.json"), "utf8") + ")");
  for (const file of ["live-audio.js", "live-voice.js"]) await run(fs.readFileSync(path.join(dir, file), "utf8"));
  const result = await run("exercise()");
  assert.equal(result.lines, 2);
  assert.ok(result.translated.includes("Let's look at the results."));
  await run("new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve(true))))");
  const image = path.join(temp, "meeting.png");
  fs.writeFileSync(image, (await win.webContents.capturePage()).toPNG());
  console.log(image);
  const controls = await run("exerciseControls()");
  assert.equal(controls.paused, "已暂停");
  assert.ok(controls.muted && controls.stillMuted && controls.active && controls.ended && controls.cleared);
  assert.equal(controls.clipped, false);
  assert.ok(!controls.original.includes("研究结果"));
  assert.equal(controls.operations.filter(s => s === "capture-system").length, 1);
  console.log("Two-way synthetic media, captions, translation, pause, mute, minimize, switch, stop and clear passed");
  app.exit(0);
}).catch(e => { console.error(e); app.exit(1); });
