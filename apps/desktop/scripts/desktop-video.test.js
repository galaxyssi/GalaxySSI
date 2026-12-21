"use strict";
const test = require("node:test");
const assert = require("node:assert/strict");
const { matchDisplay, tailCandidates } = require("../src/desktop_video");
const { frameBudget } = require("../src/remote-video/sender");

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

test("idle, source-limited and already scaled streams don't lose detail", () => {
  const adapt = frameBudget(30, 1440);
  const sample = { captured: 8, encoded: 8, encodeMs: 4, reason: "none", height: 1440, width: 2560 };
  for (const stats of [sample, { ...sample, captured: 30, height: 720 }, { ...sample, captured: 0, encoded: 0 }]) {
    for (let i = 0; i < 8; ++i) assert.equal(adapt(stats), null);
  }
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
