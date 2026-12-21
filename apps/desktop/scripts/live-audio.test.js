const test = require("node:test");
const assert = require("node:assert/strict");
const { interpreter, loopbackPlayer } = require("../src/renderer/live-audio");
const notes = require("../src/renderer/meeting-notes");
const { readDraft } = require("../src/desktop_voice");

test("local notes accept Q/A, bilingual headings, and unstructured text without sending a whole file", () => {
  const library = notes.index("## 音频延迟\n对齐时钟。\n\nQ: Cooking\nA: A private recipe.\n## Testing\nRead the results.");
  assert.equal(library.records.length, 3);
  assert.deepEqual(notes.search(library, "How did you address this? 怎样解决音频延迟？").map(n => n.heading), ["音频延迟"]);
  assert.deepEqual(notes.search(library, "What can you tell me about hiring?"), []);
  assert.equal(notes.index("First paragraph.\r\n\r\nSecond paragraph.").records.length, 2);
  assert.ok(notes.index("a".repeat(3000)).records.every(n => n.excerpt.length <= 1400));
});

test("meeting drafts discard late replies, coalesce corrections, and never send microphone input", async t => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const sent = [], shown = [], resolvers = [], canceled = [];
  const library = notes.index("## Latency\nMeasure onset.\n## Private\nOther content.");
  const queue = notes.scheduler({
    send: payload => { sent.push(payload); return new Promise(resolve => resolvers.push(resolve)); },
    preview() {}, show: (_, result) => shown.push(result.english), fail: () => assert.fail(),
    cancel: task => canceled.push(task.payload.topic)
  });
  const observe = (ordinal, text, who = "system") => queue.observe({ who, ordinal, text }, library);
  observe(0, "A microphone secret?", "mic");
  t.mock.timers.tick(1000);
  observe(1, "Latency?");
  t.mock.timers.tick(200);
  observe(2, "Turn a draft into");
  observe(2, "Turn a draft into a plan?");
  t.mock.timers.tick(200);
  observe(1, "Late correction?");
  assert.equal(sent.length, 2);
  assert.deepEqual(canceled, ["Latency?"]);
  assert.equal(sent[0].context, "");
  assert.deepEqual(sent[0].notes, ["Latency\nMeasure onset."]);
  resolvers.shift()({ english: "late", chinese: "old" });
  await Promise.resolve();
  assert.equal(sent[1].topic, "Turn a draft into a plan?");
  assert.equal(sent[1].context, "Latency?");
  assert.deepEqual(sent[1].notes, []);
  resolvers.shift()({ english: "current", chinese: "current" });
  await Promise.resolve();
  observe(3, "We should discuss staffing.");
  t.mock.timers.tick(800);
  queue.clear();
  resolvers.shift()({ english: "after stop", chinese: "stopped" });
  await Promise.resolve();
  assert.deepEqual(shown, ["current"]);
});

test("explicit answers require an exact unique question; use only a finished caption translation", t => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const library = notes.index("Q: How did it work?\nA: We compared timestamps.\nQ: Other?\nA: First.\nQ: Other?\nA: Second.");
  const tasks = [];
  const queue = notes.scheduler({
    send: () => new Promise(() => {}), preview: task => tasks.push(task)
  });
  const row = { who: "system", ordinal: 1, text: "How did it work", translation: "怎么做的？",
    translatedTarget: "zh", target: "zh" };
  queue.observe(row, library);
  t.mock.timers.tick(25);
  assert.equal(tasks.length, 0);
  queue.observe({ ...row, sourceFinal: true, translationFinal: true }, library);
  t.mock.timers.tick(1);
  assert.equal(tasks[0].exact, "We compared timestamps.");
  assert.equal(tasks[0].payload.topicTranslation, row.translation);
  queue.observe({ ...row, ordinal: 2, text: "Other?" }, library);
  t.mock.timers.tick(1);
  assert.ok(!tasks[1].exact && !tasks[1].payload.topicTranslation);
  queue.observe({ ...row, ordinal: 3, text: "How did it work yesterday?" }, library);
  t.mock.timers.tick(1);
  assert.ok(!tasks[2].exact);
  queue.clear();
});

test("isolated draft transport handles split UTF-8 and delivers the first sentence before completion", async () => {
  let feed;
  const body = new ReadableStream({ start(controller) { feed = controller; } });
  const sentence = "It’s a shorter queue.";
  const frame = Buffer.from(JSON.stringify({ sentence }) + "\n");
  const first = Promise.withResolvers();
  const result = readDraft(body, first.resolve);
  feed.enqueue(frame.subarray(0, 17));
  feed.enqueue(frame.subarray(17));
  assert.equal(await first.promise, sentence);
  feed.enqueue(Buffer.from(JSON.stringify({ result: { english: sentence, chinese: "队列更短了。" } }) + "\n"));
  feed.close();
  assert.equal((await result).chinese, "队列更短了。");
});

test("a new caption cannot retarget or discard a deliberate redraft", async t => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const sent = [], shown = [], resolvers = [];
  const queue = notes.scheduler({
    send: payload => { sent.push(payload); return new Promise(resolve => resolvers.push(resolve)); },
    preview() {}, show: (task, reply) => shown.push({ task, reply }), fail: () => assert.fail()
  });
  const library = notes.index("## Latency\nReduce queueing.");
  const row = { who: "system", ordinal: 1, text: "Latency?" };
  const finish = async english => {
    resolvers.shift()({ english, chinese: "translation" });
    await Promise.resolve();
  };
  queue.observe(row, library);
  t.mock.timers.tick(200);
  await finish("First");
  row.text = "Changed since the first answer";
  queue.redraft(shown[0].task, "First", notes.index("## Latency\nNew data."));
  queue.observe({ who: "system", ordinal: 2, text: "Hiring?" }, library);
  t.mock.timers.tick(200);
  assert.deepEqual(sent[1], { topic: "Latency?", context: "", previousAnswer: "First", notes: ["Latency\nNew data."] });
  await finish("Alternative");
  assert.equal(sent[2].topic, "Hiring?");
  assert.equal(sent[2].previousAnswer, undefined);
  await finish("New topic");
  queue.redraft(shown[2].task, "New topic", library);
  queue.clear();
  await finish("Canceled");
  assert.deepEqual(shown.map(s => s.reply.english), ["First", "Alternative", "New topic"]);
});

function renderEndpoint(online = true) {
  const frames = [];
  const context = {
    currentTime: 0,
    createMediaStreamDestination: () => ({ stream: {} }),
    createConstantSource: () => ({
      offset: { value: 1 },
      connect(dest) { this.dest = dest; },
      start() { assert.equal(this.offset.value, 0); context.clock = this; }
    }),
    createBuffer(_, size, rate) {
      const pcm = new Float32Array(size);
      return { duration: size / rate, getChannelData: () => pcm };
    },
    createBufferSource() {
      return {
        playbackRate: { value: 1 },
        connect() {},
        start(at) { this.at = at; frames.push(this); },
        stop() { this.stopped = true; }
      };
    }
  };
  const player = loopbackPlayer(context, online);
  function packet(id, ms = 40) { player.push(new Int16Array(ms * 48).fill(id), 48000); }
  const audible = () => frames.filter(frame => !frame.stopped).map(frame => frame.buffer.getChannelData()[0] * 32768);
  return { context, packet, player, frames, audible };
}

test("the system track has a continuous silent source even between WASAPI bursts", () => {
  const { context, player, packet } = renderEndpoint();
  assert.equal(context.clock.dest.stream, player.stream);
  packet(500);
  player.clear();
  assert.equal(context.clock.offset.value, 0);
  assert.equal(context.clock.dest.stream, player.stream);
});

test("a render burst after each pause retains the first phoneme in order", () => {
  const { context, packet, frames, audible } = renderEndpoint();
  const expected = [];
  for (let n = 0; n < 10; n++) {
    context.currentTime += 3;
    for (let i = 1; i <= 12; i++) {
      const id = n * 12 + i;
      expected.push(id);
      packet(id);
    }
    assert.deepEqual(audible(), expected);
    for (let i = frames.length - 11; i < frames.length; i++)
      assert.ok(Math.abs(frames[i].at - frames[i - 1].at - 0.04 / frames[i - 1].playbackRate.value) < 1e-6);
    for (const node of frames.slice(-12)) node.onended();
  }
});

const word = (id, text, status, reply = false) => ({
  type: (reply ? "output" : "input") + "_transcript.added", item: { id, text, status }
});
const turn = (type, id, transcript, role = "user") => ({ type: "turn." + type, turn: { id, role, transcript } });

test("connection lead-in is bounded, flushed once and discarded on mute", () => {
  const { packet, player, audible } = renderEndpoint(false);
  for (let i = 0; i < 50; i++) packet(100 + i);
  assert.deepEqual(audible(), []);
  player.enable();
  assert.deepEqual(audible(), Array.from({ length: 37 }, (_, i) => i + 113));
  player.clear();
  packet(50);
  assert.deepEqual(audible(), [50]);
  const paused = renderEndpoint(false);
  paused.packet(1);
  paused.player.clear();
  paused.packet(2);
  paused.player.enable();
  assert.deepEqual(paused.audible(), [2]);
});

test("silence can absorb a backlog without suppressing soft consonants", () => {
  const { packet, audible } = renderEndpoint();
  for (let i = 0; i < 15; i++) packet(0);
  packet(1);
  packet(2);
  assert.ok(audible().length < 17);
  assert.deepEqual(audible().slice(-2), [1, 2]);
});

test("connection noise does not impose a permanent delay on the next speaker", () => {
  const { packet, player, frames, context, audible } = renderEndpoint(false);
  for (let i = 0; i < 72; i++) packet(7, 20);
  player.enable();
  packet(1500, 20);
  assert.ok(frames.at(-1).at <= 0.101);
  assert.deepEqual(audible().slice(-3), [7, 7, 1500]);
  for (let i = 1; i <= 250; i++) {
    context.currentTime = i / 50;
    packet(1500, 20);
  }
  assert.ok(frames.at(-1).at - context.currentTime < 0.05);
});

test("voiced pre-roll catches up without dropping any speech or changing live playback", () => {
  const { packet, player, frames, context, audible } = renderEndpoint(false);
  for (let i = 0; i < 72; i++) packet(1200, 20);
  player.enable();
  for (let i = 0; i < 400; i++) {
    context.currentTime = i / 50;
    packet(i % 200 < 150 ? 1200 : 7, 20);
  }
  assert.equal(audible().filter(value => value === 1200).length, 372);
  assert.ok(frames.every(frame => frame.buffer.getChannelData()[0] * 32768 !== 1200 || frame.playbackRate.value <= 1.05));
  assert.ok(frames.at(-1).at - context.currentTime < 0.06);
  player.clear();
  context.currentTime += 2;
  packet(1200, 20);
  assert.ok(frames.at(-1).at - context.currentTime <= 0.021);
  assert.equal(frames.at(-1).playbackRate.value, 1);
});

test("a revision to the first word does not erase the rest of the sentence or its translation", () => {
  const rows = [];
  const accept = interpreter(row => rows.push(row));
  accept(word("a", "Flight", "in_progress"));
  accept(word("b", " at nine."));
  accept(word("t", "九点的灯。", undefined, true));
  accept(word("a", "Light", "completed"));
  assert.equal(rows.at(-1).text, "Light at nine.");
  assert.equal(rows.at(-1).translation, "九点的灯。");
  assert.equal(new Set(rows.map(row => row.id)).size, 1);
});

test("turn final corrects the opening and a late duplicate cannot replace the next turn", () => {
  const rows = new Map();
  const accept = interpreter(row => rows.set(row.id, row));
  accept(word("1", "Send the draft"));
  accept(turn("created", "first", "Send"));
  accept(word("1", "先保存草稿。", undefined, true));
  accept(turn("done", "first", "Save the draft."));
  accept(turn("done", "reply", "先保存草稿。", "assistant"));
  accept(word("2", "We can start."));
  accept(turn("created", "second", "We"));
  accept(turn("done", "first", "Save the draft."));
  accept(word("3", " Next slide."));
  assert.deepEqual([...rows.values()].map(r => [r.text, r.translation]), [
    ["Save the draft.", "先保存草稿。"], ["We can start. Next slide.", ""]
  ]);
});

test("a missing final transcript never clears a live caption", () => {
  const rows = [];
  const accept = interpreter(row => rows.push(row));
  accept(word("1", "One moment."));
  accept(turn("done", "first", "  "));
  assert.equal(rows.at(-1).text, "One moment.");
});

test("source and translator can finish in different turns without changing speakers", () => {
  const rows = new Map();
  const accept = interpreter(row => rows.set(row.id, row));
  accept(word("1", "On Tuesday."));
  accept(turn("created", "user1", "On"));
  accept(word("1", "周", undefined, true));
  accept(turn("done", "user1", "On Thursday."));
  accept(turn("created", "reply1", "周", "assistant"));
  accept(word("2", "My next point."));
  accept(turn("created", "user2", "My"));
  accept(turn("done", "reply1", "周四。", "assistant"));
  accept(word("2", "下一点。", undefined, true));
  assert.deepEqual([...rows.values()].map(r => [r.text, r.translation]), [
    ["On Thursday.", "周四。"], ["My next point.", "下一点。"]
  ]);
});
