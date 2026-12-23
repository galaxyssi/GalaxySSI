const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const source = fs.readFileSync(path.join(__dirname, "../src/renderer/workspace.js"), "utf8");
const start = source.indexOf("function peerDeliveryLabel(");
const end = source.indexOf("function renderPeerConversation(", start);
assert.ok(start >= 0 && end > start);
const translations = JSON.parse(fs.readFileSync(path.join(__dirname, "../src/renderer/locales/zh-CN.json"), "utf8"));
const context = vm.createContext({ t: (text) => translations[text] || text });
vm.runInContext(source.slice(start, end), context);

test("verified stored receipts are shown as delivered, not queued", () => {
  assert.equal(context.peerDeliveryLabel("delivered"), "\u5df2\u9001\u8fbe");
  assert.equal(context.peerDeliveryLabel("read"), "\u5df2\u8bfb");
});

test("legacy sent and failure statuses preserve their existing translations", () => {
  for (const [status, key] of [["sent", "Sent"], ["failed", "Failed"], ["queued", "Queued"]]) {
    assert.equal(context.peerDeliveryLabel(status), translations[key]);
  }
});

test("unknown states never claim successful delivery", () => {
  for (const status of [undefined, "", "uploading", "constructor", "toString"]) {
    assert.equal(context.peerDeliveryLabel(status), translations.Queued);
  }
});

test("contact rendering uses the shared label function", () => {
  assert.match(source.slice(end, source.indexOf("function openPeerConversation", end)),
    /const deliveryLabel = peerDeliveryLabel\(message\.delivery_status\)/);
});

test("a live file placeholder is scoped to its peer and folded into the final attachment", () => {
  const state = {peerFiles: new Map(), activePeerRouteId: "background"};
  const view = vm.createContext({state, t: text => text, escapeHtml: text => text, formatBytes: n => String(n)});
  vm.runInContext(source.slice(source.indexOf("function transferKey("), source.indexOf("function renderPeerAttachments(")), view);
  const file = {client_route_id: "a", direction: "inbound", file_id: "x", size_bytes: 500,
    received_bytes: 250, speed: 100, path: "Tailscale", created_at_ms: 2};
  view.rememberPeerFile(file);
  assert.equal(view.peerFileRows([], "b").length, 0);
  assert.equal(view.peerFileRows([], "a").length, 1);
  assert.match(view.fileProgressHtml(file), /Tailscale .*100\/s.*50%/s);
  const row = {client_route_id: "a", direction: "inbound", attachments: [{transfer_id: "x"}]};
  assert.deepEqual([...view.peerFileRows([row], "a")], [row]);
  assert.match(view.fileProgressHtml({...file, received_bytes: 500}), /Verifying file.*99%/s);
  assert.match(view.fileProgressHtml({...file, received_bytes: 500, complete: true}), /File received.*100%/s);
  view.rememberPeerFile({...file, received_bytes: 0});
  assert.equal([...state.peerFiles.values()][0].received_bytes, 250);
});
