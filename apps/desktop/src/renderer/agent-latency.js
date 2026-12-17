(function (root) {
  const labels = {
    desktop_recovery_lookup_ms: 'Recovery status lookup',
    desktop_recovery_page_ms: 'Recovery archive page read',
    desktop_recovery_restore_ms: 'Recovery terminal archive repair',
    desktop_recovery_publish_ms: 'Recovery response publish call',
    desktop_transport_queue_ms: 'Transport queue to dispatch',
    desktop_broker_ack_ms: 'Wire send to broker confirmation',
    desktop_peer_receipt_ms: 'Queued to encrypted peer receipt',
    desktop_prepare_ms: 'Receive to task creation',
    desktop_receive_queue_ms: 'Receive to Signal decrypt',
    desktop_ingress_queue_ms: 'Inbound worker queue',
    desktop_route_resolve_ms: 'Inbound route lookup',
    desktop_wire_open_ms: 'Outer envelope decrypt and parse',
    desktop_wire_prepare_ms: 'Fragment and envelope preparation',
    desktop_replay_lookup_ms: 'Encrypted replay lookup',
    desktop_signal_decrypt_ms: 'Signal envelope decrypt',
    desktop_inbound_accept_ms: 'Validate and accept inbound message',
    desktop_inbound_validation_ms: 'Decryption complete to inbox claim',
    desktop_inbox_claim_ms: 'Inbox dispatch claim',
    desktop_inbox_prepare_ms: 'Prepare stored input and receipt',
    desktop_receipt_handling_ms: 'Local receipt handling',
    desktop_dispatch_to_task_ms: 'Dispatch to task creation',
    desktop_decrypt_ms: 'Decrypt and validate',
    desktop_queue_ms: 'Task queue',
    desktop_first_output_ms: 'Execution to first output',
    desktop_execution_ms: 'Execution to completion',
    desktop_finalize_ms: 'First output to completion',
    desktop_response_enqueue_ms: 'Completion to response queued',
    desktop_tool_ms: 'Tool execution',
    desktop_model_submit_ms: 'Model submission',
    desktop_model_first_output_ms: 'Model request to first output',
  };
  const voiceStatuses = new Map(Object.entries({
    accepted: 'Accepted', queued: 'Queued for execution', starting: 'Starting',
    running: 'Running', recovering: 'Recovering', waiting_input: 'Waiting for input',
    waiting_approval: 'Waiting for approval', pausing: 'Pausing', paused: 'Paused',
    takeover: 'Taken over', interrupted: 'Interrupted', completed: 'Codex replied',
    failed: 'Failed', timed_out: 'Timed out', cancelled: 'Cancelled',
  }));
  const terminalStatuses = new Set(['completed', 'failed', 'timed_out', 'cancelled']);
  function renderVoiceTasks(tasks, escape, t) {
    if (!Array.isArray(tasks)) return '';
    const label = (key) => escape(t(key));
    const rows = tasks.slice(0, 8).map((task) => {
      if (!voiceStatuses.has(task?.status) || !Number.isSafeInteger(task.created_at)
          || task.created_at <= 0 || task.created_at > 8640000000000000) return '';
      const date = new Date(task.created_at);
      const digits = (n) => String(n).padStart(2, '0');
      const day = digits(date.getMonth() + 1) + '-' + digits(date.getDate());
      const time = [date.getHours(), date.getMinutes(), date.getSeconds()].map(digits).join(':');
      const terminal = terminalStatuses.has(task.status);
      const received = terminal && task.delivery === 'received';
      const delivery = !terminal ? '-' : received ? label('Phone confirmed')
        : task.delivery === 'pending' ? label('Awaiting receipt') : label('Unverified');
      const failed = task.status === 'failed' || task.status === 'timed_out';
      return `<tr><th scope="row"><time datetime="${date.toISOString()}">${time}<small>${day}</small></time></th>
        <td class="${failed ? 'voice-task-error' : ''}">${label(voiceStatuses.get(task.status))}</td>
        <td class="${received ? 'voice-task-received' : ''}">${delivery}</td></tr>`;
    }).join('');
    if (!rows) return '';
    return `<table class="voice-task-delivery"><caption>${label('Recent mobile voice tasks')}</caption>
      <thead><tr><th scope="col">${label('Desktop accepted')}</th><th scope="col">${label('Codex run')}</th>
      <th scope="col">${label('Reply delivery')}</th></tr></thead><tbody>${rows}</tbody></table>`;
  }
  function render(report, { escapeHtml, t = (value) => value, voiceTasks } = {}) {
    const escape = escapeHtml;
    const metrics = report?.metrics || {};
    const number = (value) => typeof value === 'number' && Number.isFinite(value) && value >= 0
      ? value.toLocaleString('en-US', { maximumFractionDigits: 1 }) : '-';
    const rows = Object.entries(labels).map(([id, label]) => {
      const metric = metrics[id] || {};
      return `<tr><th scope="row">${escape(t(label))}<small>${escape(
        `${t('Samples')} ${number(metric.count)} / ${t('Incomplete')} ${number(metric.incomplete)} / ${t('Failed')} ${number(metric.unsuccessful)}`
      )}</small></th>${['p50_ms', 'p95_ms', 'p99_ms'].map((key) => `<td>${number(metric[key])}</td>`).join('')}</tr>`;
    }).join('');
    return `${renderVoiceTasks(voiceTasks, escape, t)}<h3>${escape(t('Recent stage timings'))}</h3>
      <div class="agent-latency-scroll"><table class="agent-latency-table"><thead><tr><th>${escape(t('Stage'))}</th><th>P50 ms</th><th>P95 ms</th><th>P99 ms</th></tr></thead><tbody>${rows}</tbody></table></div>
      <p class="performance-evidence-note">${report?.loading ? escape(t('Loading measurements')) : ''}
      ${escape(t('Dropped'))}: ${number(report?.dropped_events)} / ${escape(t('Write failures'))}: ${number(report?.write_failures)}</p>`;
  }
  root.GalaxySSIAgentLatency = { render };
  if (typeof module !== 'undefined') module.exports = { render };
})(globalThis);
