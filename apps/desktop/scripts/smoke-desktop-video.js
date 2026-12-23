"use strict";

// Isolated Electron loopback. Only synthetic pixels, never a display or audio device.
const { app, BrowserWindow, screen } = require("electron");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
app.setPath("userData", fs.mkdtempSync(path.join(os.tmpdir(), "galaxyssi-video-")));
const windowSource = process.argv.includes("--window");
if (windowSource && process.platform === "win32" && !process.argv.includes("--baseline")) {
  require("../src/desktop_video").configureDesktopCapture(app.commandLine);
}

function animate() {
  const canvas = document.createElement("canvas");
  canvas.width = 2560;
  canvas.height = 1440;
  const ctx = canvas.getContext("2d", { alpha: false });
  document.body.style.margin = "0";
  canvas.style.cssText = "display:block;width:100vw;height:100vh";
  document.body.append(canvas);
  let frame = 0;
  function draw() {
    ctx.fillStyle = "#123";
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    for (let i = 0; i < 80; i++) {
      ctx.fillStyle = i % 2 ? "#60dbad" : "#bbceff";
      ctx.fillRect((frame * 12 + i * 49) % canvas.width, i * 18, 320, 12);
    }
    frame++;
  }
  draw();
  setInterval(draw, 1000 / 30);
  return canvas;
}

async function motionTest(source) {
  const video = document.createElement("video");
  video.muted = true;
  document.body.append(video);
  let stream;
  if (source) {
    if (!/^window:\d+:\d+$/.test(source)) throw new Error("Expected our own synthetic window");
    stream = await navigator.mediaDevices.getUserMedia({
      audio: false, video: { mandatory: { chromeMediaSource: "desktop", chromeMediaSourceId: source,
        maxWidth: 2560, maxHeight: 1440, maxFrameRate: 30 } }
    });
  } else stream = animate().captureStream(30);
  const [track] = stream.getVideoTracks();
  const rx = new RTCPeerConnection({ iceServers: [] });
  const recv = rx.addTransceiver("video", { direction: "recvonly" });
  const codecs = RTCRtpReceiver.getCapabilities("video").codecs;
  recv.setCodecPreferences(codecs.sort((a, b) =>
    Number(b.mimeType === "video/H264") - Number(a.mimeType === "video/H264")));
  rx.ontrack = event => {
    video.srcObject = new MediaStream([event.track]);
    video.play();
  };
  let session;
  try {
    await rx.setLocalDescription(await rx.createOffer());
    const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
    for (let i = 0; i < 50 && rx.iceGatheringState !== "complete"; i++) await wait(50);
    session = await sendDisplay(rx.localDescription.sdp, track, 30, () => {});
    await rx.setRemoteDescription({ type: "answer", sdp: session.sdp });
    await wait(3500);
    const start = performance.now();
    const initial = video.getVideoPlaybackQuality();
    await wait(6500);
    const quality = video.getVideoPlaybackQuality();
    const dropped = quality.droppedVideoFrames - initial.droppedVideoFrames;
    const fps = (quality.totalVideoFrames - initial.totalVideoFrames - dropped) * 1000 / (performance.now() - start);
    if (!session.stats || !video.videoWidth || fps < 1) throw new Error("No moving video");
    return { ...session.stats, shownFps: +fps.toFixed(1), dropped };
  } finally {
    rx.close();
    session?.stop();
    track.stop();
  }
}

app.whenReady().then(async () => {
  let source = null, pattern;
  if (windowSource) {
    const x = Math.min(...screen.getAllDisplays().map(d => d.bounds.x)) - 1800;
    const scale = screen.getPrimaryDisplay().scaleFactor;
    pattern = new BrowserWindow({ frame: false, show: false, focusable: false, skipTaskbar: true,
      width: Math.round(3840 / scale), height: Math.round(2160 / scale), x: x - 3840, y: 0,
      webPreferences: { backgroundThrottling: false, sandbox: true, nodeIntegration: false } });
    await pattern.loadURL("about:blank");
    await pattern.webContents.executeJavaScript("(" + animate.toString() + ")();true");
    const bounds = pattern.getBounds();
    if (bounds.x + bounds.width > x + 1800) throw new Error("No offscreen space for synthetic window");
    pattern.showInactive();
    source = pattern.getMediaSourceId();
    if (!source) throw new Error("Synthetic window not found");
  }
  const win = new BrowserWindow({ show: false, webPreferences: {
    backgroundThrottling: false, sandbox: true, contextIsolation: true, nodeIntegration: false
  } });
  await win.loadFile(path.join(__dirname, "../src/remote-video/index.html"));
  const report = await win.webContents.executeJavaScript(animate.toString() +
    "\n;(" + motionTest.toString() + ")(" + JSON.stringify(source) + ")");
  pattern?.destroy();
  console.log(JSON.stringify(report));
  app.exit(0);
}).catch(error => { console.error(error); app.exit(1); });
