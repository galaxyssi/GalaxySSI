/* A meeting uses two isolated, send-only-in-practice Codex calls, never a mixed recording. */
(() => {
  function caption(event, chat) {
    const type = event.type || "";
    const id = event.item?.id || event.item_id || event.response_id;
    if (type === "input_transcript.added" || (chat && type === "output_transcript.added")) {
      return { text: event.item?.text, reply: type.startsWith("output"), id, fragment: true,
        start: event.start_ms, end: event.end_ms,
        final: event.item?.status === "completed" };
    }
    if (type === "conversation.item.input_audio_transcription.completed") {
      return { text: event.transcript, id, final: true };
    }
    if (chat && /^response\.(output_)?audio_transcript\.(delta|done)$/.test(type)) {
      const delta = type.endsWith(".delta");
      return { text: delta ? event.delta : event.transcript, reply: true, id, delta, final: !delta };
    }
    if (chat && /^response\.(output_)?text\.done$/.test(type)) {
      return { text: event.text, reply: true, id, final: true };
    }
    return null;
  }

  // V3 sends a different ID per word. Translation can start before the
  // source turn ends. Keep the two cursors local to this peer and connection.
  function interpreter(emit) {
    let serial = 0, input, output;
    const seen = new Map();
    return event => {
      if (event.type === "turn.done") {
        if (event.turn?.role === "user" && input) input.inputDone = true;
        if (event.turn?.role === "assistant" && output) {
          output.outputDone = true;
          output = null;
        }
        return;
      }
      if (!["input_transcript.added", "output_transcript.added",
            "conversation.item.input_audio_transcription.completed"].includes(event.type)) return;
      const item = caption(event, true);
      if (typeof item.text !== "string" || !item.text) return;
      const key = item.id && (item.reply ? "out:" : "in:") + item.id;
      const previous = key && seen.get(key);
      if (previous?.final || previous?.text === item.text && !item.final) return;
      let row = previous?.row;
      if (!row && item.reply) {
        row = output || input;
        if (!row || row.outputDone) return;
        output = row;
      } else if (!row) {
        if (!input || input.inputDone || input.outputDone || item.start - input.end > 1500) {
          input = { id: String(++serial), text: "", translation: "" };
        }
        row = input;
      }
      if (key) {
        seen.set(key, { row, text: item.text, final: item.final || event.item?.status == null });
        if (seen.size > 256) seen.delete(seen.keys().next().value);
      }
      const field = item.reply ? "translation" : "text";
      if (previous) {
        if (!row[field].endsWith(previous.text)) return;
        row[field] = row[field].slice(0, -previous.text.length);
      }
      row[field] += item.text;
      if (!item.reply) {
        row.end = item.end;
        if (item.final) row.inputDone = true;
      }
      emit({ pair: true, id: row.id, text: row.text.trim(), translation: row.translation.trim() });
    };
  }

  function loopbackPlayer(context) {
    const dest = context.createMediaStreamDestination();
    dest.channelCount = 1;
    let next = 0;
    const scheduled = new Set();
    function clear() {
      for (const node of scheduled) node.stop();
      scheduled.clear();
      next = 0;
    }
    function push(pcm, rate) {
      const samples = new Int16Array(pcm.buffer, pcm.byteOffset, pcm.byteLength / 2);
      const buffer = context.createBuffer(1, samples.length, rate);
      const values = buffer.getChannelData(0);
      for (let i = 0; i < samples.length; i++) values[i] = samples[i] / 32768;
      const node = context.createBufferSource();
      node.buffer = buffer;
      node.connect(dest);
      const now = context.currentTime;
      if (next > now + 0.32) clear();
      if (next < now) next = now + 0.075;
      scheduled.add(node);
      node.onended = () => scheduled.delete(node);
      node.start(next);
      next += buffer.duration;
    }
    return { stream: dest.stream, clear, push };
  }

  function createTrack({ source, chat, device, api, onText, onLevel, onError, onNetwork }) {
    const id = crypto.randomUUID().replaceAll("-", "");
    const send = (op, fields) => api.desktopVoice({ id, source, op, ...fields });
    const pc = new RTCPeerConnection();
    const events = pc.createDataChannel("oai-events");
    const context = new AudioContext({ sampleRate: 48000, sinkId: { type: "none" } });
    const audio = new Audio();
    const interpret = chat ? null : interpreter(onText);
    let stream, receiver, player, unsubscribe, timer, heartbeat, disconnect, timeout, ready;
    let stopped = false, muted = false, online = false, misses = 0;
    const connected = new Promise(resolve => { ready = resolve; });
    function fail(reason) {
      if (!stopped) onError(reason);
    }
    function setMuted(next) {
      muted = next;
      if (muted) player?.clear();
      for (const track of stream?.getAudioTracks() || []) track.enabled = online && !muted;
      if (muted) onLevel(0);
    }
    function stop(reason) {
      if (stopped) return;
      stopped = true;
      ready();
      clearInterval(timer);
      clearInterval(heartbeat);
      clearTimeout(disconnect);
      clearTimeout(timeout);
      unsubscribe?.();
      player?.clear();
      audio.pause();
      audio.srcObject = null;
      receiver?.stop();
      stream?.getTracks().forEach(track => track.stop());
      pc.close();
      context.close().catch(() => {});
      onLevel(0);
      return send("stop", { reason }).catch(() => {});
    }
    function check() {
      if (stopped) return;
      if (["failed", "closed"].includes(pc.connectionState)) return fail("peer");
      if (pc.connectionState === "disconnected") {
        if (!disconnect) onNetwork(false);
        disconnect ??= setTimeout(() => fail("disconnected"), 8000);
      } else if (pc.connectionState === "connected" && events.readyState === "open") {
        if (disconnect) onNetwork(true);
        clearTimeout(disconnect);
        disconnect = null;
        clearTimeout(timeout);
        ready();
      }
    }
    pc.onconnectionstatechange = check;
    pc.ontrack = event => {
      receiver = event.track;
      if (!chat || stopped) {
        receiver.enabled = false;
        return;
      }
      audio.srcObject = new MediaStream([receiver]);
      audio.play().catch(() => fail("playback"));
    };
    events.onopen = check;
    events.onclose = () => fail("channel");
    events.onmessage = ({ data }) => {
      if (stopped) return;
      let event;
      try { event = JSON.parse(data); } catch { return; }
      if (event.type === "error") return fail("unavailable");
      if (interpret) return interpret(event);
      const item = caption(event, chat);
      if (item && typeof item.text === "string" && item.text) onText(item);
    };
    async function start() {
      timeout = setTimeout(() => fail("timeout"), 55000);
      try {
        if (source === "mic") {
          stream = await navigator.mediaDevices.getUserMedia({ video: false, audio: {
            ...(device && device !== "default" ? { deviceId: { exact: device } } : {}),
            channelCount: 1, echoCancellation: true, noiseSuppression: true, autoGainControl: true
          } });
          if (stopped) return stream.getTracks().forEach(track => track.stop());
        } else {
          player = loopbackPlayer(context);
          stream = player.stream;
          unsubscribe = api.onDesktopAudio(packet => {
            if (packet.id !== id || stopped) return;
            if (packet.error) return fail("device");
            if (!muted && online) player.push(packet.pcm, packet.rate);
          });
          const result = await send("capture", { device });
          if (stopped) return;
          if (!result.rate) return fail("device");
        }
      } catch (error) {
        return fail(source === "system" ? "device" : error.name === "NotAllowedError" ? "permission" : "mic");
      }
      try {
        const track = stream.getAudioTracks()[0];
        track.enabled = false;
        track.onended = () => fail(source === "system" ? "device" : "mic");
        const analyser = context.createAnalyser();
        analyser.fftSize = 1024;
        context.createMediaStreamSource(stream).connect(analyser);
        const values = new Float32Array(analyser.fftSize);
        timer = setInterval(() => {
          if (!online || muted) return;
          analyser.getFloatTimeDomainData(values);
          let peak = 0;
          for (const value of values) peak = Math.max(peak, Math.abs(value));
          onLevel(Math.min(1, Math.sqrt(peak * 2)));
        }, 90);
        pc.addTrack(track, stream);
        await pc.setLocalDescription(await pc.createOffer());
        if (stopped) return;
        const reply = await send("start", { sdp: pc.localDescription.sdp, mode: chat ? "voice" : "meeting" });
        if (stopped) return;
        if (!reply.sdp) return fail(reply.error || "unavailable");
        await pc.setRemoteDescription({ type: "answer", sdp: reply.sdp });
        if (stopped) return;
        heartbeat = setInterval(async () => {
          const response = await send("alive").catch(() => null);
          if (stopped) return;
          if (response?.ok) misses = 0;
          else if (response?.error === "closed") fail("expired");
          else if (++misses >= 3) fail("heartbeat");
        }, 15000);
        await connected;
      } catch { fail("unavailable"); }
    }
    return { start, stop, setMuted, send,
      enable() { online = true; setMuted(muted); },
      setVolume(value) { audio.volume = value; } };
  }

  // A lane outlives its WebRTC peers. Never let a late answer, error or timer
  // from a retired peer replace its successor or stop the other source.
  function createLane(options, factory = createTrack) {
    let { device, muted, volume } = options;
    let generation = 0, failures = 0, connected = false, stopped = false, suspended = false;
    let track, retry, stable, closing = Promise.resolve();
    function release(reason) {
      generation++;
      clearTimeout(retry);
      clearTimeout(stable);
      connected = false;
      if (track) {
        const old = track;
        track = null;
        closing = Promise.resolve(old.stop(reason)).catch(() => {});
      }
      options.onLevel(0);
      return closing;
    }
    async function connect() {
      if (stopped || suspended) return;
      const attempt = ++generation;
      await closing;
      if (attempt !== generation) return;
      const failed = reason => {
        if (attempt !== generation) return;
        release(reason);
        options.onState(reason);
        const delay = ["permission", "login", "unsupported"].includes(reason)
          ? 30000 : Math.min(15000, 1000 * 2 ** Math.min(failures, 4));
        failures++;
        retry = setTimeout(connect, delay);
      };
      try {
        track = factory({ ...options, device, onError: failed,
          onLevel: level => { if (attempt === generation) options.onLevel(level); },
          onText: item => { if (attempt === generation && connected) options.onText(item, attempt); },
          onNetwork: online => {
            if (attempt === generation && connected) options.onState(online ? "live" : "unstable");
          }
        });
        track.setVolume(volume);
        track.setMuted(muted);
        await track.start();
        if (attempt !== generation) return;
        connected = true;
        track.enable();
        stable = setTimeout(() => { failures = 0; }, 30000);
        options.onState("live");
      } catch { failed("unavailable"); }
    }
    return {
      start: connect,
      get ready() { return connected; },
      send(op, fields) { return track?.send(op, fields); },
      setMuted(value) { muted = value; track?.setMuted(value); },
      setVolume(value) { volume = value; track?.setVolume(value); },
      select(id) {
        if (stopped || device === id || !id) return;
        device = id;
        release("switching");
        failures = 0;
        options.onState("switching");
        connect();
      },
      suspend() { suspended = true; release("suspend"); },
      resume() {
        if (!suspended || stopped) return;
        suspended = false;
        connect();
      },
      stop() { stopped = true; return release(); }
    };
  }

  const api = { createTrack, createLane, caption, interpreter, loopbackPlayer };
  if (typeof module !== "undefined") module.exports = api;
  else window.galaxyssiLiveAudio = api;
})();
