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

  function createTrack({ source, chat, device, api, onText, onLevel, onError }) {
    const id = crypto.randomUUID().replaceAll("-", "");
    const send = (op, fields) => api.desktopVoice({ id, source, op, ...fields });
    const pc = new RTCPeerConnection();
    const events = pc.createDataChannel("oai-events");
    const context = new AudioContext({ sampleRate: 48000, sinkId: { type: "none" } });
    const audio = new Audio();
    let stream, receiver, player, unsubscribe, timer, heartbeat, disconnect, timeout, ready;
    let stopped = false, muted = false, online = false;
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
    function stop() {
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
      return send("stop").catch(() => {});
    }
    function check() {
      if (stopped) return;
      if (["failed", "closed"].includes(pc.connectionState)) return fail("closed");
      if (pc.connectionState === "disconnected") {
        disconnect ??= setTimeout(() => fail("closed"), 8000);
      } else if (pc.connectionState === "connected" && events.readyState === "open") {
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
    events.onclose = () => fail("closed");
    events.onmessage = ({ data }) => {
      if (stopped) return;
      let event;
      try { event = JSON.parse(data); } catch { return; }
      if (event.type === "error") return fail("unavailable");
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
      } catch {
        return fail(source === "system" ? "device" : "mic");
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
          if (!response?.ok) fail("closed");
        }, 15000);
        await connected;
      } catch { fail("unavailable"); }
    }
    return { start, stop, setMuted, send,
      enable() { online = true; setMuted(muted); },
      setVolume(value) { audio.volume = value; } };
  }

  const api = { createTrack, caption, loopbackPlayer };
  if (typeof module !== "undefined") module.exports = api;
  else window.galaxyssiLiveAudio = api;
})();
