"use strict";

const os = require("node:os");
const path = require("node:path");
const { pathToFileURL } = require("node:url");
const entry = path.join(__dirname, "remote-video", "index.html");

// On Windows 11 24H2+ Chromium can pass WGC frames as shared GPU textures
// instead of reading the full desktop back to the CPU on each capture.
function configureDesktopCapture(commandLine, build = Number(os.release().split(".")[2])) {
  if (!(build >= 26100) || commandLine.hasSwitch("disable-gpu")) return;
  const feature = "WebRtcAllowWgcUsingTexture";
  const enabled = commandLine.getSwitchValue("enable-features");
  const flags = [enabled, commandLine.getSwitchValue("disable-features")].join(",").split(",");
  if (flags.some(flag => flag.trim().split(/[<:]/)[0] === feature)) return;
  commandLine.appendSwitch("enable-features", [enabled, feature].filter(Boolean).join(","));
}

function videoStatsLine(data) {
  // Never persist the offer, device identifiers, addresses or renderer strings.
  const metrics = ["target", "captured", "encoded", "sent", "encodeMs", "width", "height", "kbps", "rttMs"];
  const numbers = metrics.map(key => key + "=" + (Number.isSafeInteger(data?.[key]) ? data[key] : "-"));
  const codec = ["H264", "VP8", "VP9", "AV1", "H265"].includes(data?.codec) ? data.codec : "unknown";
  const limit = ["cpu", "bandwidth", "none", "other"].includes(data?.reason) ? data.reason : "unknown";
  const hardware = typeof data?.hardware === "boolean" ? data.hardware : "unknown";
  return "Remote video " + numbers.join(" ") + " codec=" + codec + " hardware=" + hardware + " limit=" + limit + "\n";
}

function matchDisplay(bounds, displays, toDip, sources) {
  // Fractional scaling rounds Electron's DIP bounds. Converting those back to
  // pixels can grow a 3840x2160 display to 3842x2161. Compare in DIP instead.
  const area = toDip({ x: bounds.left, y: bounds.top, width: bounds.width, height: bounds.height });
  const matches = displays.filter(display => {
    const { nativeOrigin, bounds: dip } = display;
    if (nativeOrigin && (nativeOrigin.x !== bounds.left || nativeOrigin.y !== bounds.top)) return false;
    return area.x === dip.x && area.y === dip.y && area.width === dip.width && area.height === dip.height;
  });
  if (matches.length !== 1) return null;
  const selected = sources.filter(source => source.display_id === String(matches[0].id) &&
    /^screen:\d+:\d+$/.test(source.id));
  return selected.length === 1 ? selected[0].id : null;
}

// mDNS host names do not resolve across a tailnet. Try the local Tailscale
// interface's host candidate first; ICE must still validate the actual path.
function tailCandidates(sdp, interfaces = os.networkInterfaces()) {
  const address = Object.entries(interfaces).filter(([name]) => /^tailscale$/i.test(name))
    .flatMap(([, entries]) => entries || []).find(row => row.family === "IPv4" &&
      /^100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d+\.\d+$/.test(row.address))?.address;
  if (!address) return sdp;
  const lines = sdp.split("\r\n");
  const extra = [];
  for (const line of lines) {
    const fields = line.split(" ");
    if (!line.startsWith("a=candidate:") || fields[2]?.toLowerCase() !== "udp" ||
        fields[7] !== "host" || fields[1] !== "1") continue;
    if (fields[4] === address) return sdp;
    if (fields[4].endsWith(".local") && extra.length < 8) {
      fields[0] = "a=candidate:tail" + extra.length;
      fields[4] = address;
      extra.push(fields.join(" "));
    }
  }
  const index = lines.findIndex(line => line.startsWith("a=candidate:"));
  if (extra.length) lines.splice(index, 0, ...extra);
  return lines.join("\r\n");
}

function installDesktopVideo({ request, allowed, log }) {
  const { BrowserWindow, desktopCapturer, screen, session } = require("electron");
  const isolated = session.fromPartition("galaxyssi-display-receiver", { cache: false });
  const peers = new Map();
  let disposed = false;
  let timer;
  const permitted = (contents, permission) => permission === "display-capture" && allowed() &&
    contents && contents.getURL() === pathToFileURL(entry).href &&
    [...peers.values()].some(item => item.window?.webContents === contents);
  isolated.setPermissionCheckHandler(permitted);
  isolated.setPermissionRequestHandler((contents, permission, callback) => callback(Boolean(permitted(contents, permission))));
  isolated.setDisplayMediaRequestHandler((request, done) => {
    const item = [...peers.values()].find(it => it.window?.webContents.mainFrame === request.frame);
    if (!item?.audioSource || !request.audioRequested || !request.videoRequested ||
        !permitted(item.window.webContents, "display-capture")) return done(null);
    // Only this offer's isolated main frame may open the selected screen with system output.
    const video = item.audioSource;
    item.audioSource = null;
    done({ video, audio: "loopback" });
  });

  function stop(item, notify = true) {
    if (peers.get(item.id) !== item) return;
    peers.delete(item.id);
    clearTimeout(item.expiry);
    if (item.window && !item.window.isDestroyed()) item.window.destroy();
    if (notify) request({ id: item.id, op: "ended" }).catch(() => {});
  }

  function clear() {
    for (const item of peers.values()) stop(item);
  }

  function renew(item) {
    clearTimeout(item.expiry);
    item.expiry = setTimeout(() => stop(item), 4500);
  }

  async function open(item, offer) {
    const sources = await desktopCapturer.getSources({ types: ["screen"], thumbnailSize: { width: 0, height: 0 } });
    if (peers.get(item.id) !== item || !allowed()) return stop(item);
    const source = matchDisplay(offer.bounds, screen.getAllDisplays(),
      rect => screen.screenToDipRect(null, rect), sources);
    if (!source) return stop(item);
    const win = new BrowserWindow({
      show: false, skipTaskbar: true, focusable: false,
      webPreferences: { partition: "galaxyssi-display-receiver", sandbox: true, nodeIntegration: false,
        contextIsolation: true, backgroundThrottling: false, devTools: false,
        preload: path.join(__dirname, "remote-video", "preload.js") }
    });
    item.window = win;
    const page = win.webContents;
    page.setWindowOpenHandler(() => ({ action: "deny" }));
    page.on("will-navigate", event => event.preventDefault());
    page.on("render-process-gone", () => stop(item));
    win.on("closed", () => stop(item));
    page.ipc.once("display:ended", () => stop(item));
    let lastStats = 0;
    page.ipc.on("display:stats", (event, stats) => {
      if (peers.get(item.id) !== item || event.senderFrame !== page.mainFrame ||
          Date.now() - lastStats < 3500) return;
      lastStats = Date.now();
      log?.(Buffer.from(videoStatsLine(stats)));
    });
    page.ipc.once("display:answer", async (event, sdp) => {
      if (peers.get(item.id) !== item || event.senderFrame !== page.mainFrame ||
          !permitted(page, "display-capture") || typeof sdp !== "string") return stop(item);
      try {
        const result = await request({ id: item.id, op: "answer", sdp: tailCandidates(sdp) });
        if (!result.accepted) stop(item);
      } catch (_) { stop(item); }
    });
    await win.loadFile(entry);
    if (peers.get(item.id) !== item || !allowed()) return stop(item);
    const systemAudio = offer.system_audio === true;
    if (systemAudio) item.audioSource = sources.find(entry => entry.id === source);
    page.send("display:start", { source, sdp: offer.sdp, fps: offer.fps, systemAudio,
      width: offer.bounds.width, height: offer.bounds.height });
  }

  async function poll() {
    if (disposed) return;
    let delay = 1000;
    try {
      if (!allowed()) return clear();
      const { peers: offers } = await request(null, peers.size > 0);
      if (disposed || !allowed()) return clear();
      for (const item of peers.values()) {
        if (!offers.some(offer => offer.id === item.id)) stop(item, false);
      }
      for (const offer of offers) {
        const current = peers.get(offer.id);
        if (current) renew(current);
        else if (offer.sdp) {
          const item = { id: offer.id };
          peers.set(item.id, item);
          renew(item);
          open(item, offer).catch(() => stop(item));
        }
      }
      delay = peers.size ? 700 : 100;
    } catch (_) {
      clear();
    } finally {
      if (!disposed) timer = setTimeout(poll, delay);
    }
  }

  screen.on("display-removed", clear);
  screen.on("display-metrics-changed", clear);
  poll();
  return { clear, close() {
    disposed = true;
    clearTimeout(timer);
    screen.off("display-removed", clear);
    screen.off("display-metrics-changed", clear);
    clear();
  } };
}

module.exports = { configureDesktopCapture, videoStatsLine, installDesktopVideo, matchDisplay, tailCandidates };
