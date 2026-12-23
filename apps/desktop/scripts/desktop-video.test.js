"use strict";
const test = require("node:test");
const assert = require("node:assert/strict");
const { matchDisplay, tailCandidates, configureDesktopCapture, videoStatsLine } = require("../src/desktop_video");
const { frameBudget, captureScaler } = require("../src/remote-video/sender");

test("sustained encoder lag reduces pixel load and recovers for text", () => {
  const adapt = frameBudget(30, 1440);
  const lag = { captured: 29, encoded: 8, encodeMs: 45, reason: "cpu", height: 1440, width: 2560 };
  assert.equal(adapt(lag), null);
  assert.equal(adapt(lag), 4 / 3);
  assert.equal(adapt({ ...lag, height: 1080 }), null);
  assert.equal(adapt({ ...lag, height: 1080 }), 2);
  const still = { ...lag, captured: 1, encoded: 1 };
  assert.equal(adapt(still), null);
  assert.equal(adapt(still), 1);
});

test("idle and already scaled streams don't lose detail", () => {
  const adapt = frameBudget(30, 1440);
  const sample = { captured: 8, encoded: 8, encodeMs: 4, reason: "none", height: 1440, width: 2560 };
  for (const stats of [{ ...sample, captured: 30, height: 720 }, { ...sample, captured: 0, encoded: 0 }]) {
    for (let i = 0; i < 8; ++i) assert.equal(adapt(stats), null);
  }
});

const slowSource = { captured: 7, encoded: 7, reason: "none", width: 2560, height: 1440, encodeMs: 8 };
test("probe slow sources once, undo unhelpful resizes and don't flap", () => {
  const adapt = frameBudget(30, 1440);
  assert.equal(adapt(slowSource), null);
  assert.equal(adapt(slowSource), 4 / 3);
  const reduced = { ...slowSource, width: 1920, height: 1080 };
  assert.equal(adapt(reduced), null);
  assert.equal(adapt(reduced), 1);
  for (let i = 0; i < 15; i++) assert.equal(adapt(slowSource), null);
});

test("keep a useful source adjustment until motion stops, then restore full resolution", () => {
  const adapt = frameBudget(30, 1440);
  adapt(slowSource);
  assert.equal(adapt(slowSource), 4 / 3);
  for (let i = 0; i < 8; i++) {
    assert.equal(adapt({ ...slowSource, width: 1920, height: 1080, captured: 29, encoded: 29 }), null);
  }
  const still = { ...slowSource, captured: 0, encoded: 0 };
  assert.equal(adapt(still), null);
  assert.equal(adapt(still), 1);
  assert.equal(adapt(slowSource), null);
  assert.equal(adapt(slowSource), 4 / 3);
});

test("change the source first without touching audio or applying two scales", async () => {
  const constraints = [];
  const track = { applyConstraints: async options => constraints.push(options) };
  const resize = captureScaler(track, null, 30, 2560, 1440);
  await resize(4 / 3);
  await resize(1);
  assert.deepEqual(constraints[0], { width: { max: 1920 }, height: { max: 1080 },
    frameRate: { ideal: 30, max: 30 } });
  assert.equal(constraints[1].width.max, 2560);
});

test("if the capture driver rejects constraints use RTP scaling relative to actual source size", async () => {
  const changes = [];
  const track = { applyConstraints: async () => { throw new Error("not supported"); },
    getSettings: () => ({ width: 1920, height: 1080 }) };
  const sender = { getParameters: () => ({ encodings: [{}] }),
    setParameters: async p => changes.push(p.encodings[0].scaleResolutionDownBy) };
  const resize = captureScaler(track, sender, 30, 2560, 1440);
  await resize(2);
  await resize(1);
  assert.deepEqual(changes, [1.5, 1]);
});

test("GPU texture capture preserves other switches and respects feature opt-out", () => {
  const flags = new Map([["enable-features", "Other"]]);
  const commandLine = { getSwitchValue: k => flags.get(k) || "", hasSwitch: k => flags.has(k),
    appendSwitch: (k, v) => flags.set(k, v) };
  configureDesktopCapture(commandLine, 22631);
  assert.equal(flags.get("enable-features"), "Other");
  flags.set("disable-features", "WebRtcAllowWgcUsingTexture");
  configureDesktopCapture(commandLine, 26100);
  assert.equal(flags.get("enable-features"), "Other");
  flags.clear();
  flags.set("enable-features", "Other");
  configureDesktopCapture(commandLine, 26100);
  configureDesktopCapture(commandLine, 26100);
  assert.equal(flags.get("enable-features"), "Other,WebRtcAllowWgcUsingTexture");
});

test("only bounded sender metrics reach logs", () => {
  const line = videoStatsLine({ captured: 8, sent: 7, codec: "H264", hardware: true,
    reason: "untrusted", address: "untrusted", width: "untrusted", target: 30 });
  assert.match(line, /target=30 captured=8 encoded=- sent=7/);
  assert.match(line, /codec=H264 hardware=true limit=unknown/);
  assert.doesNotMatch(line, /untrusted/);
});

const area = { left: -1920, top: 30, width: 1920, height: 1080 };
const monitor = { id: 7, bounds: { x: -1280, y: 20, width: 1280, height: 720 } };
const toDip = bounds => Object.fromEntries(Object.entries(bounds).map(([key, value]) => [key, value / 1.5]));
const source = { id: "screen:2:0", display_id: "7" };

test("match the selected monitor by physical bounds and display id, not its list index", () => {
  const first = { id: "screen:0:0", display_id: "5" };
  assert.equal(matchDisplay(area, [monitor], toDip, [first, source]), source.id);
  assert.equal(matchDisplay(area, [monitor], toDip, [first]), null);
  assert.equal(matchDisplay({ ...area, top: 0 }, [monitor], toDip, [source]), null);
});

test("fractional Windows scaling matches the physical 4K monitor without a fuzzy rectangle", () => {
  const physical = { left: 0, top: 0, width: 3840, height: 2160 };
  const scaled = { ...monitor, nativeOrigin: { x: 0, y: 0 }, bounds: { x: 0, y: 0, width: 1371, height: 771 } };
  const convert = rect => {
    assert.deepEqual(rect, { x: 0, y: 0, width: 3840, height: 2160 });
    return scaled.bounds;
  };
  assert.equal(matchDisplay(physical, [scaled], convert, [source]), source.id);
  assert.equal(matchDisplay(physical, [scaled], () => ({ ...scaled.bounds, width: 1370 }), [source]), null);
  const other = { ...scaled, nativeOrigin: { x: 1, y: 0 } };
  assert.equal(matchDisplay(physical, [other], convert, [source]), null);
});

test("never guess when a monitor is mirrored or the capture source is a window", () => {
  assert.equal(matchDisplay(area, [monitor, { ...monitor, id: 8 }], toDip, [source]), null);
  assert.equal(matchDisplay(area, [monitor], toDip, [source, source]), null);
  assert.equal(matchDisplay(area, [monitor], toDip, [{ ...source, id: "window:310:0" }]), null);
});

const header = "v=0\r\na=fingerprint:sha-256 01:02\r\n";
const udp = "a=candidate:8 1 udp 2122260223 example.local 40305 typ host\r\n";
const tcp = "a=candidate:9 1 tcp 1518280447 example.local 9 typ host tcptype active\r\n";
const sdp = header + udp + tcp;
const iface = [{ family: "IPv4", address: "100.64.2.3" }];

test("add only a Tailscale host candidate without replacing the original paths or fingerprint", () => {
  const result = tailCandidates(sdp, { Tailscale: iface });
  assert.equal(result, header + "a=candidate:tail0 1 udp 2122260223 100.64.2.3 40305 typ host\r\n" + udp + tcp);
  assert.equal(tailCandidates(result, { Tailscale: iface }), result);
});

test("no overlay candidate without a matching local interface", () => {
  assert.equal(tailCandidates(sdp, {}), sdp);
  assert.equal(tailCandidates(sdp, { Ethernet: iface }), sdp);
  assert.equal(tailCandidates(sdp, { Tailscale: [{ family: "IPv4", address: "100.128.1.2" }] }), sdp);
});
