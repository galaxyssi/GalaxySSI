"use strict";

// Changed frames, not the refresh rate of a motionless desktop, measure overload.
function frameBudget(fps, shortestSide) {
  const factors = [1, 4 / 3, 2].filter(scale => scale === 1 || shortestSide / scale >= 720);
  let level = 0, slow = 0, fast = 0, quiet = 0;
  let baseline = 0, samples = 0, tried = false;
  return ({ captured, encoded, encodeMs, reason, height, width }) => {
    const limited = reason === "cpu" || reason === "bandwidth";
    const busy = captured >= fps * 0.7 || (encoded >= 4 && limited);
    // Chromium may have already adapted. Don't stack a second reduction on top.
    const fullSize = Math.min(height, width) >= shortestSide / factors[level] * 0.96;
    // A slow source can look identical to a low-rate animation. Probe once per
    // motion burst, and restore detail if fewer pixels didn't actually help.
    const probe = !tried && !level && captured >= 4 && captured < fps * 0.7 &&
      encoded >= captured - 2 && !limited;
    slow = (busy || probe) && fullSize && encoded < fps * 0.7 ? slow + 1 : 0;
    fast = encoded >= fps * 0.9 && reason === "none" && encodeMs < 800 / fps ? fast + 1 : 0;
    quiet = captured <= 2 && encoded <= 2 ? quiet + 1 : 0;
    if (quiet >= 2) {
      tried = false;
      baseline = 0;
      if (!level) return null;
      level = 0;
    } else if (baseline) {
      if (++samples < 2) return null;
      const improved = encoded >= baseline + Math.max(3, baseline * 0.25);
      baseline = 0;
      if (improved || limited) return null;
      level = 0;
    } else if (slow >= 2 && level + 1 < factors.length) {
      if (probe) {
        baseline = encoded;
        samples = 0;
        tried = true;
      }
      level++;
    } else if (fast >= 4 && level && !tried) level--;
    else return null;
    slow = fast = quiet = 0;
    return factors[level];
  };
}

function captureScaler(track, sender, fps, width, height) {
  let useSource = !!track.applyConstraints;
  return async factor => {
    if (useSource) {
      try {
        await track.applyConstraints({
          width: { max: Math.floor(width / factor) }, height: { max: Math.floor(height / factor) },
          frameRate: { ideal: fps, max: fps }
        });
        return;
      } catch (_) {
        // Some Chromium capturers only support resizing the RTP encoding.
        useSource = false;
      }
    }
    const next = sender.getParameters();
    const size = track.getSettings();
    const current = Math.min(size.width / width, size.height / height);
    next.encodings[0].scaleResolutionDownBy = Math.max(1, factor * current);
    await sender.setParameters(next);
  };
}

// The input channel remains the paired Desktop executor. Media only flows to the phone.
async function sendDisplay(offer, track, fps, ended, audio = null, reportStats = null) {
  const peer = new RTCPeerConnection({ iceServers: [] });
  let stopped = false;
  let grace, monitor;
  function stop() {
    if (stopped) return;
    stopped = true;
    clearTimeout(grace);
    clearTimeout(monitor);
    peer.close();
    track.stop();
    audio?.stop();
    ended();
  }
  peer.onconnectionstatechange = () => {
    if (peer.connectionState === "disconnected") grace = setTimeout(stop, 5000);
    if (peer.connectionState === "connected") clearTimeout(grace);
    if (["failed", "closed"].includes(peer.connectionState)) stop();
  };
  track.onended = stop;
  if (audio) audio.onended = stop;
  try {
    await peer.setRemoteDescription({ type: "offer", sdp: offer });
    const transceivers = peer.getTransceivers();
    if (transceivers.length !== (audio ? 2 : 1) || transceivers[0].receiver.track.kind !== "video" ||
        (audio && transceivers[1].receiver.track.kind !== "audio")) {
      throw new Error("Unexpected media");
    }
    const video = transceivers[0];
    video.direction = "sendonly";
    const smooth = fps >= 20;
    track.contentHint = smooth ? "motion" : "text";
    await video.sender.replaceTrack(track);
    if (audio) {
      transceivers[1].direction = "sendonly";
      await transceivers[1].sender.replaceTrack(audio);
    }
    await peer.setLocalDescription(await peer.createAnswer());
    const params = video.sender.getParameters();
    if (params.encodings.length) {
      params.degradationPreference = smooth ? "maintain-framerate" : "maintain-resolution";
      params.encodings[0].maxFramerate = fps;
      params.encodings[0].maxBitrate = 16000000;
      await video.sender.setParameters(params);
    }
    if (peer.iceGatheringState !== "complete") {
      await new Promise(resolve => {
        peer.onicegatheringstatechange = () => { if (peer.iceGatheringState === "complete") resolve(); };
        setTimeout(resolve, 2500);
      });
    }
    const session = { peer, sdp: peer.localDescription.sdp, stop };
    const { width, height } = track.getSettings();
    const adapt = frameBudget(fps, Math.min(width, height));
    const resize = captureScaler(track, video.sender, fps, width, height);
    let previous;
    async function sample() {
      if (stopped) return;
      try {
        const report = await peer.getStats();
        const out = [...report.values()].find(s => s.type === "outbound-rtp" && s.kind === "video");
        if (!out || stopped) return;
        const source = report.get(out.mediaSourceId);
        const last = previous;
        previous = { out, source };
        if (!last || last.out.id !== out.id) return;
        const seconds = (out.timestamp - last.out.timestamp) / 1000;
        const frames = out.framesEncoded - last.out.framesEncoded;
        if (seconds <= 0 || frames < 0) return;
        const transport = report.get(out.transportId);
        const pair = transport && report.get(transport.selectedCandidatePairId);
        const stats = {
          target: fps,
          captured: Math.round(Number.isFinite(source?.frames - last.source?.frames)
            ? (source.frames - last.source.frames) / seconds : source?.framesPerSecond),
          encoded: Math.round(frames / seconds),
          sent: Math.round((out.framesSent - last.out.framesSent) / seconds),
          codec: report.get(out.codecId)?.mimeType?.split("/")[1],
          hardware: out.powerEfficientEncoder,
          kbps: Math.round((out.bytesSent - last.out.bytesSent) * 8 / seconds / 1000),
          rttMs: Math.round(pair?.currentRoundTripTime * 1000),
          encodeMs: frames ? Math.round(1000 * (out.totalEncodeTime - last.out.totalEncodeTime) / frames) : 0,
          reason: out.qualityLimitationReason, width: out.frameWidth, height: out.frameHeight
        };
        session.stats = stats;
        const scale = smooth && adapt(stats);
        reportStats?.(stats);
        if (scale) await resize(scale);
      } catch (_) {
        // Optional statistics or dynamic scaling may not be supported by the encoder.
      } finally {
        if (!stopped) monitor = setTimeout(sample, 2000);
      }
    }
    sample();
    return session;
  } catch (error) {
    stop();
    throw error;
  }
}

if (typeof module !== "undefined") module.exports = { frameBudget, captureScaler };
