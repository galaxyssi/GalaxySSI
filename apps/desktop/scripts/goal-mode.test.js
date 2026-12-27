const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const renderer = path.join(__dirname, "../src/renderer");
const source = fs.readFileSync(path.join(renderer, "workspace.js"), "utf8");
const modes = { guide: "一起定方案", auto: "智能托管", delegated: "全权委托" };

function composer(storage = new Map()) {
  const calls = [];
  const elements = {
    prompt: { value: "", style: {}, scrollHeight: 35 },
    goalModeField: {},
    goalMode: { addEventListener(event, handler) { this[event] = handler; } },
    send: { classList: { toggle() {} } }
  };
  const state = {
    tasks: [], attachments: [], attachmentDetails: new Map(), peerMessages: [],
    currentConversationId: "example", selectedAgentId: "auto",
    taskBudget: { profile: "economy" }, executionMode: "plan_only"
  };
  const context = vm.createContext({
    state, elements, calls,
    localStorage: { getItem: key => storage.get(key), setItem: (key, value) => storage.set(key, value) },
    window: { galaxyssi: {
      async startDesktopTask(payload) { calls.push(payload); return payload; },
      async sendPeerMessage(payload) { calls.push(payload); return { ok: true }; }
    } },
    resolveLanguagePolicy: value => value, t: key => key,
    renderAttachmentTray() { context.updateSendState(); },
    renderHistory() {}, renderConversation() {}, renderPeerConversation() {},
    mergeTaskUpdate() {}, updateSelectedAgent() {}, releaseStagedAttachments() {},
    showToast(message) { assert.fail(message); }
  });
  vm.runInContext(source.slice(source.indexOf("const GOAL_MODES"), source.indexOf("function renderAttachmentTray()")), context);
  vm.runInContext(source.slice(source.indexOf("function requirePeerSendSuccess"), source.indexOf("function newTask(")), context);
  context.bindGoalMode();
  return context;
}

test("goal picker has localized choices, defaults to auto and remembers only the selected mode", () => {
  const html = fs.readFileSync(path.join(renderer, "index.html"), "utf8");
  const zh = JSON.parse(fs.readFileSync(path.join(renderer, "locales/zh-CN.json"), "utf8"));
  const options = html.match(/<select id="goalModeSelect">([\s\S]*?)<\/select>/)[1];
  for (const [mode, label] of Object.entries(modes)) {
    const key = options.match(new RegExp('value="' + mode + '"[^>]*data-i18n="([^"]+)"'))[1];
    assert.equal(zh[key], label);
  }
  const storage = new Map();
  const { goalMode } = composer(storage).elements;
  assert.equal(goalMode.value, "auto");
  goalMode.value = "delegated";
  goalMode.change();
  assert.deepEqual([...storage.values()], ["delegated"]);
  assert.equal(composer(storage).elements.goalMode.value, "delegated");
  storage.set("galaxyssi-desktop-goal-mode", "invalid");
  assert.equal(composer(storage).elements.goalMode.value, "auto");
});

for (const [mode, label] of Object.entries(modes)) {
  test(mode + " sends one goal without changing execution constraints or display text", async () => {
    const c = composer();
    c.elements.goalMode.value = mode;
    const prompt = "/goal Draft a plan\nInclude milestones";
    c.elements.prompt.value = prompt;
    c.updateSendState();
    assert.equal(c.elements.goalModeField.hidden, false);
    const pending = c.sendTask();
    assert.equal(c.elements.goalModeField.hidden, true);
    assert.equal(c.state.tasks[0].prompt, c.calls[0].prompt);
    await c.sendTask();
    await pending;
    assert.equal(c.calls.length, 1);
    assert.equal(c.calls[0].prompt, "/goal " + label + "：Draft a plan\nInclude milestones");
    assert.equal(c.displayTaskPrompt(c.calls[0].prompt), prompt);
    assert.equal(c.calls[0].taskBudget, c.state.taskBudget);
    assert.equal(c.calls[0].executionMode, "plan_only");
  });
}

test("normal text, controls and explicit mode commands bypass the picker and send unchanged", async () => {
  const c = composer();
  for (const prompt of [
    "Explain /goal", "/goals list", "/goal status", "/goal 状态", "/GOAL PAUSE", "/goal 暂停",
    "/goal resume with feedback", "/goal 继续 修改", "/goal stop", "/goal 停止", "/goal help",
    "/goal 帮助", "/goal 全权委托：测试", "/goal 一起定方案 测试", "/goal:智能托管:test"
  ]) {
    c.elements.prompt.value = prompt;
    c.updateSendState();
    assert.equal(c.elements.goalModeField.hidden, true, prompt);
    await c.sendTask();
    assert.equal(c.calls.at(-1).prompt, prompt);
  }
  assert.equal(c.goalTaskPrompt("/goal", "guide"), "/goal");
  assert.equal(c.goalTaskPrompt("/GOAL：测试", "guide"), "/GOAL：一起定方案：测试");
  c.state.activePeerRouteId = "peer";
  c.elements.prompt.value = "/goal example";
  await c.sendTask();
  assert.equal(c.calls.at(-1).content, "/goal example");
});

test("failed sends restore the clean draft for a single retry", async () => {
  const c = composer();
  const send = c.window.galaxyssi.startDesktopTask;
  c.window.galaxyssi.startDesktopTask = async () => { throw new Error("offline"); };
  c.showToast = message => assert.match(message, /offline/);
  c.elements.prompt.value = "/goal test";
  await c.sendTask();
  assert.equal(c.elements.prompt.value, "/goal test");
  assert.equal(c.elements.goalModeField.hidden, false);
  c.window.galaxyssi.startDesktopTask = send;
  await c.sendTask();
  assert.equal(c.calls[0].prompt, "/goal 智能托管：test");
});
