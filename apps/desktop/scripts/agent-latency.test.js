const assert = require('node:assert/strict');
const test = require('node:test');
const { render } = require('../src/renderer/agent-latency');
const escapeHtml = (value) => String(value).replace(/[&<>"']/g, (c) => `&#${c.charCodeAt(0)};`);

test('timing table contains P50 P95 P99 with counts and no invented samples', () => {
  const html = render({ metrics: { desktop_queue_ms: { count: 10, incomplete: 2, unsuccessful: 1,
    p50_ms: 0, p95_ms: 12.5, p99_ms: 90 } } }, { escapeHtml });
  assert.match(html, /P99 ms/);
  assert.match(html, /Samples 10 \/ Incomplete 2 \/ Failed 1/);
  assert.match(html, /<td>0<\/td><td>12.5<\/td><td>90<\/td>/);
  assert.match(html, /<td>-<\/td>/);
});

test('untrusted metric data cannot create HTML and Chinese labels render', () => {
  const html = render({ metrics: { desktop_queue_ms: { count: '<img src=x>', p95_ms: '<script>' } },
    dropped_events: 2, write_failures: 1 }, { escapeHtml,
    t: (key) => require('../src/renderer/locales/zh-CN.json')[key] || key });
  assert.doesNotMatch(html, /<img|<script/);
  assert.match(html, /任务队列/);
  assert.match(html, /记录丢弃: 2/);
});

test('empty and corrupt statistics remain unavailable', () => {
  const html = render({ metrics: { desktop_queue_ms: { p50_ms: null, p95_ms: NaN, p99_ms: -1 } } }, { escapeHtml });
  assert.doesNotMatch(html, /NaN|null|undefined/);
  assert.match(html, /<td>-<\/td><td>-<\/td><td>-<\/td>/);
});

test('inbound timings distinguish queue, wire preparation and authenticated acceptance', () => {
  const ids = ['ingress_queue', 'route_resolve', 'wire_open', 'wire_prepare',
    'replay_lookup', 'signal_decrypt', 'inbound_accept', 'inbound_validation',
    'inbox_claim', 'inbox_prepare', 'receipt_handling', 'dispatch_to_task'];
  const metrics = Object.fromEntries(ids.map((id) => [`desktop_${id}_ms`,
    { count: 1, incomplete: 0, unsuccessful: 0, p50_ms: 7, p95_ms: 8, p99_ms: 9 }]));
  const html = render({ metrics }, { escapeHtml,
    t: (key) => require('../src/renderer/locales/zh-CN.json')[key] || key });
  for (const label of ['入口工作线程排队', '入口路由查找', '外层信封解密与解析',
    '分片与信封准备', '加密重复包查询', 'Signal 信封解密', '入站消息校验与接纳',
    '解密完成至开始接收处理', '领取待处理消息', '保存输入并准备回执', '电脑本地回执处理', '分发至创建任务',
    '收包至开始 Signal 解密']) assert.ok(html.includes(label));
  assert.equal((html.match(/<td>7<\/td><td>8<\/td><td>9<\/td>/g) || []).length, ids.length);
});

test('recovery stages render measured values and Chinese labels', () => {
  const metrics = Object.fromEntries(['lookup', 'page', 'restore', 'publish'].map((phase) => [
    `desktop_recovery_${phase}_ms`, { count: 1, incomplete: 0, unsuccessful: 1, p50_ms: 2, p95_ms: 3, p99_ms: 4 },
  ]));
  const html = render({ metrics }, { escapeHtml,
    t: (key) => require('../src/renderer/locales/zh-CN.json')[key] || key });
  for (const label of ['恢复状态查询', '恢复结果页读取', '恢复终态归档修复', '恢复响应发布调用']) {
    assert.ok(html.includes(label));
  }
  assert.equal((html.match(/<td>2<\/td><td>3<\/td><td>4<\/td>/g) || []).length, 4);
});
test('mobile task execution is not evidence of reply delivery', () => {
  const row = { created_at: Date.UTC(2026, 11, 16), status: 'completed' };
  const html = render({}, { escapeHtml, voiceTasks: [
    { ...row, delivery: 'pending' }, { ...row, delivery: 'received' }, row,
    { ...row, status: 'running', delivery: 'received' },
    { ...row, status: 'failed', delivery: 'pending' },
  ], t: (key) => require('../src/renderer/locales/zh-CN.json')[key] || key });
  assert.equal((html.match(/手机已回执/g) || []).length, 1);
  assert.equal((html.match(/等待回执/g) || []).length, 2);
  assert.equal((html.match(/已返回结果/g) || []).length, 3);
  assert.match(html, /待核实/);
  assert.match(html, /运行中/);
  assert.match(html, /voice-task-error/);
});

test('only bounded, known voice task metadata renders, older reports still load', () => {
  const row = { created_at: 2000, status: 'queued', prompt: 'private', task_id: 'private-id' };
  const html = render({}, { escapeHtml, voiceTasks: [
    null, { ...row, created_at: Number.MAX_SAFE_INTEGER }, { ...row, status: '<script>' },
    { ...row, status: 'constructor' }, { ...row, status: 'completed', delivery: '<script>' }, row,
  ] });
  assert.doesNotMatch(html, /private|<script>|constructor|Invalid Date/);
  assert.match(html, /Queued for execution/);
  assert.match(html, /Unverified/);
  assert.equal((html.match(/<time /g) || []).length, 2);
  assert.doesNotMatch(render({}, { escapeHtml }), /voice-task-delivery/);
  assert.doesNotMatch(render({}, { escapeHtml, voiceTasks: [] }), /voice-task-delivery/);
});
