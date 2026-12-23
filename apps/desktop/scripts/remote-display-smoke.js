// Standalone Electron smoke test. Canvas and Web Audio oscillator only.
"use strict";
const { app, BrowserWindow } = require("electron");
const path = require("node:path");
const fs = require("node:fs");
const os = require("node:os");
const assert = require("node:assert/strict");
const { tailCandidates } = require("../src/desktop_video");
const systemAudio = process.argv.includes("--audio");
app.commandLine.appendSwitch("autoplay-policy", "no-user-gesture-required");
app.setPath("userData", fs.mkdtempSync(path.join(os.tmpdir(), "galaxyssi-video-test-")));

function page(preload) {
  return new BrowserWindow({ show: false, webPreferences: {
    preload, backgroundThrottling: false, sandbox: true, contextIsolation: true, nodeIntegration: false
  } });
}

async function run() {
  const sender = page(path.resolve(__dirname, "../src/remote-video/preload.js")), receiver = page();
  sender.webContents.session.setPermissionRequestHandler((_, __, done) => done(false));
  sender.webContents.session.setDisplayMediaRequestHandler((_, done) => done(null));
  receiver.webContents.setAudioMuted(true);
  await receiver.loadFile(path.resolve(__dirname, "../../android/app/src/main/assets/remote-display.html"));
  await sender.loadFile(path.resolve(__dirname, "../src/remote-video/index.html"));
  const call = (view, expression) => view.webContents.executeJavaScript(expression);
  const offer = await call(receiver, `new Promise((resolve, reject) => {
    const channel = new MessageChannel();
    window.results = [];
    window.rx = channel.port1;
    rx.onmessage = e => {
      const data = JSON.parse(e.data);
      if (data.type === "offer") resolve(data.sdp);
      else results.push(data);
    };
    window.postMessage("${systemAudio ? "init-audio" : "init"}", "*", [channel.port2]);
    setTimeout(() => reject(Error("no offer")), 6000);
  })`);
  assert.match(offer, /a=recvonly/);
  assert.equal(offer.includes("m=audio"), systemAudio);
  await call(sender, `
    const synthetic = async options => {
      if (options.audio !== ${systemAudio} || (!options.audio && options.video.mandatory.chromeMediaSourceId !== "synthetic"))
        throw Error("Unexpected capture constraints");
      const canvas = document.createElement("canvas");
      canvas.width = options.audio ? options.video.width.max : options.video.mandatory.maxWidth;
      canvas.height = options.audio ? options.video.height.max : options.video.mandatory.maxHeight;
      document.body.appendChild(canvas);
      const ctx = canvas.getContext("2d");
      let n = 0;
      window.draw = setInterval(() => {
        ctx.fillStyle = (++n % 20) < 10 ? "#068666" : "#f89339";
        ctx.fillRect(0, 0, canvas.width, canvas.height);
        ctx.fillStyle = "#fff"; ctx.fillRect(n * 11 % (canvas.width - 100), 80, 100, 220);
        ctx.font = "18px sans-serif";
        ctx.fillText("GalaxySSI 0123456789  Sample document", 50, 360);
      }, 1000 / 30);
      const stream = canvas.captureStream(30);
      if (options.audio) {
        const ctx = window.synth = new AudioContext();
        const oscillator = ctx.createOscillator();
        const output = ctx.createMediaStreamDestination();
        oscillator.connect(output);
        oscillator.start();
        await ctx.resume();
        stream.addTrack(output.stream.getAudioTracks()[0]);
      }
      return stream;
    };
    for (const name of ["getUserMedia", "getDisplayMedia"]) {
      Object.defineProperty(navigator.mediaDevices, name, { value: synthetic });
    }
    true`);
  const answer = await new Promise((resolve, reject) => {
    sender.webContents.ipc.once("display:answer", (event, sdp) => {
      if (event.senderFrame !== sender.webContents.mainFrame) return reject(Error("Wrong frame"));
      resolve(sdp);
    });
    sender.webContents.ipc.once("display:ended", () => reject(Error("No answer")));
    sender.webContents.send("display:start", { source: "synthetic", sdp: offer, fps: 30, width: 3840, height: 2160, systemAudio });
  });
  assert.match(answer, /a=sendonly/);
  assert.equal(answer.includes("m=audio"), systemAudio);
  assert.match(answer, /a=fingerprint:sha-256/);
  await call(receiver, "rx.postMessage(" + JSON.stringify(tailCandidates(answer)) + ")");
  const output = await call(receiver, `new Promise((resolve, reject) => {
    const poll = setInterval(() => {
      if (results.some(item => item.type === "ended")) reject(Error("peer closed early"));
      const stats = results.filter(item => item.type === "stats");
      if (stats.length >= 3) {
        clearInterval(poll);
        resolve({ stats, width:document.querySelector("video").videoWidth, height:document.querySelector("video").videoHeight });
      }
    }, 200);
    setTimeout(() => reject(Error("frame timeout")), 16000);
  })`);
  output.sender = await call(sender, "displayPeer.stats");
  output.audioPeak = await call(receiver, `(async () => {
    const audio = document.querySelector("audio");
    if (!audio.srcObject) return 0;
    if (audio.paused || results.some(r => r.type === "audioUnavailable")) throw Error("audio not playing");
    const context = new AudioContext();
    const analyser = context.createAnalyser();
    context.createMediaStreamSource(audio.srcObject).connect(analyser);
    await context.resume();
    await new Promise(resolve => setTimeout(resolve, 500));
    const samples = new Float32Array(analyser.fftSize);
    analyser.getFloatTimeDomainData(samples);
    await context.close();
    return Math.max(...samples);
  })()`);
  console.log(JSON.stringify(output));
  assert.equal(output.audioPeak > 0.01, systemAudio);
  assert.equal(output.width * 9, output.height * 16);
  assert.ok(output.width <= 2560 && output.height >= 720);
  assert.ok(output.stats.every(item => item.fps > 0));
  const disconnectedAt = Date.now();
  await call(sender, "clearInterval(draw); displayPeer.stop()");
  await call(receiver, `new Promise((resolve, reject) => {
    const check = setInterval(() => {
      if (results.at(-1)?.type === "ended") { clearInterval(check); resolve(true); }
    }, 150);
    setTimeout(() => reject(Error("Receiver did not detect loss of sender")), 16000);
  })`);
  console.log(JSON.stringify({ lossDetectedMs: Date.now() - disconnectedAt }));
}
const timeout = setTimeout(() => app.exit(2), 43000);
app.whenReady().then(run).then(() => { clearTimeout(timeout); app.exit(0); }, error => {
  console.error(error.message.slice(0, 150));
  app.exit(1);
});
