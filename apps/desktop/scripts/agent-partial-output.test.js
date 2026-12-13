const assert = require("node:assert/strict");
const test = require("node:test");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const source = fs.readFileSync(path.join(__dirname, "../src/renderer/workspace.js"), "utf8");
const renderSource = source.slice(source.indexOf("function renderTurn(task)"), source.indexOf("function renderConversation("));
const escapeHtml = (value) => String(value).replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`);
const context = vm.createContext({
  TERMINAL_STATES: new Set(["completed", "failed", "cancelled", "timed_out"]),
  escapeHtml, t: (value) => value, renderMarkdown: escapeHtml,
  renderTaskOutput: (_task, text) => escapeHtml(text), renderArtifacts: () => "",
  renderRecoveryActions: () => "", renderLatencySummary: () => "", renderTaskEvent: () => "",
  taskExecutionView: () => ({}), agentName: () => "Codex", statusLabel: (status) => status,
  taskStatusLabel: (task) => task.status, formatDuration: () => "1s", taskElapsed: () => 1,
});
vm.runInContext(renderSource, context);

test("a rejected Codex model keeps the model ID and suggests how to fix it", () => {
  const error = "The 'gpt-6.3-astra' model is not supported when using Codex with a ChatGPT account.";
  const task = { task_id: "turn", status: "failed", agent_id: "desktop", delegate_agent_id: "codex", error };
  assert.match(context.renderTurn(task), /cannot use gpt-6\.3-astra.*Update Codex/);
  assert.equal(context.taskFailureMessage({ ...task, error: "Connection failed" }), "Connection failed");
});

test("completed replies use per-turn receipt and precise elapsed time, never current settings", () => {
  const task = { task_id: "a", status: "completed", result: "Answer", elapsed_ms: 12832 };
  const receipt = { model: "gpt-6.3-astra", effort: "xhigh", source: "dispatch" };
  const html = context.renderTurn({ ...task, reply_model: receipt });
  assert.match(html, /Answer.*Model sent with request.*GPT-6\.3 Astra · Extra high · 12\.8 s.*data-speak-task/);
  assert.match(context.renderTurn(task), /reply-model-meta[^>]*>12\.8 s<\/span>/);
  assert.doesNotMatch(context.renderTurn({ ...task, status: "running", reply_model: receipt }), /reply-model-meta/);
  assert.doesNotMatch(context.renderReplyModel({ reply_model: { model: "<script>" } }), /<script>/);
  assert.match(context.renderReplyModel({ reply_model: { model: "other", source: "reroute" } }), /reroute.*>other</);
});

test("effort can be changed or reset without disturbing model, prompt or unrelated config", () => {
  const command = { value: "codex exec -m gpt-6.3-astra -c other=true -",
    setRangeText(text, start, end) { this.value = this.value.slice(0, start) + text + this.value.slice(end); } };
  const picker = { value: "xhigh" };
  const scope = vm.createContext({ $: id => id === "#cmdCodex" ? command : picker,
    reasoningEffortLabel: context.reasoningEffortLabel });
  vm.runInContext(source.slice(source.indexOf("function codexModelSlot("), source.indexOf("function acpRuntimeConfig(")), scope);
  const initial = command.value;
  scope.applyCodexEffort();
  assert.equal(command.value, 'codex exec -c model_reasoning_effort="xhigh" -m gpt-6.3-astra -c other=true -');
  picker.value = "high";
  scope.applyCodexEffort();
  assert.match(command.value, /effort="high"/);
  picker.value = "";
  scope.applyCodexEffort();
  assert.equal(command.value, initial);
  command.value = 'codex exec --config=model_reasoning_effort="medium" -';
  picker.value = "low";
  scope.applyCodexEffort();
  assert.equal(command.value, 'codex exec --config=model_reasoning_effort="low" -');
  for (const raw of ["wrapper exec -", "codex exec -c model_reasoning_effort=custom -",
    "codex exec -c model_reasoning_effort=low --config model_reasoning_effort=high -"]) {
    command.value = raw;
    scope.applyCodexEffort();
    assert.equal(command.value, raw);
  }
});

test("running turn renders user-visible output before completion without final controls", () => {
  const html = context.renderTurn({ task_id: "a", status: "running", partial_result: { user_visible: true, text: "Early answer" } });
  assert.match(html, /partial-answer/);
  assert.match(html, /Early answer/);
  assert.doesNotMatch(html, /data-speak-task|Task completed/);
});

test("final and failed outcomes replace partial output", () => {
  for (const status of ["completed", "failed", "cancelled", "timed_out"]) {
    const html = context.renderTurn({ task_id: "a", status, result: "Final answer", partial_result: { user_visible: true, text: "Old draft" } });
    assert.match(html, /Final answer/);
    assert.doesNotMatch(html, /Old draft|partial-answer/);
  }
});

test("private progress is not rendered as an answer", () => {
  const html = context.renderTurn({ task_id: "a", status: "running", partial_result: { user_visible: false, text: "Internal data" } });
  assert.doesNotMatch(html, /Internal data|partial-answer/);
});

test("partial output uses existing safe renderer and participates in refresh signature", () => {
  const html = context.renderTurn({ task_id: "a", status: "running", partial_result: { user_visible: true, text: "<script>bad</script>" } });
  assert.doesNotMatch(html, /<script>/);
  const signature = source.slice(source.indexOf("const signature = JSON.stringify(tasks.map"));
  assert.match(signature, /task\.partial_result\?\.sequence/);
  assert.match(signature, /task\.partial_result\?\.text/);
});
