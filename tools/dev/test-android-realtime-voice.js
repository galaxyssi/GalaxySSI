const assert = require("node:assert/strict");
const path = require("node:path");
const test = require("node:test");
const { chromium } = require("playwright");

test("late result playback and follow-up never inject an assistant turn into the WebRTC peer", async t => {
  const browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_EXECUTABLE || undefined,
    args: ["--autoplay-policy=no-user-gesture-required", "--mute-audio"],
  });
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.setDefaultTimeout(15000);
  await serveVoice(page);
  await page.addInitScript(() => {
    window.events = [];
    window.frames = [];
    window.GalaxyVoice = {event:(name, value) => events.push([name, value])};
    navigator.mediaDevices.getUserMedia = async () => context.createMediaStreamDestination().stream;
    RTCDataChannel.prototype.send = frame => {
      frames.push(frame);
      throw Error("unsupported data channel write");
    };
  });
  await page.goto("https://codex-voice.galaxyssi.invalid/call");
  await page.waitForFunction(() => events.some(([name]) => name === "offer"));
  const observed = await page.evaluate(async () => {
    const original = pc;
    const output = text => receive({data:JSON.stringify({
      type:"output_transcript.added", item:{text, id:text}
    })});
    output("好的，我们继续聊。");
    // An unavailable local WAV must not take down the original WebRTC session.
    await readResult("a".repeat(32));
    receive({data:JSON.stringify({type:"conversation.item.input_audio_transcription.completed",
      item_id:"caller", transcript:"他说了什么？"})});
    output("清单的最后一项是 657。");
    return {alive:!ended && pc === original && sender.track.enabled,
      writer:typeof rememberDesktopReply, frames, failed:events.some(([n]) => n === "failed"),
      captions:events.filter(([n]) => n === "input" || n === "output").map(([,v]) => JSON.parse(v)[0])};
  });
  assert.deepEqual(observed, {alive:true, writer:"undefined", frames:[], failed:false,
    captions:["好的，我们继续聊。", "他说了什么？", "清单的最后一项是 657。"]});
});

test("speakerphone rejects a stalled audio clock but accepts moving audio again", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  const scope = {};
  require("node:vm").runInNewContext(html.slice(html.indexOf("let phoneClock ="),
    html.indexOf("async function phoneTrack()")), scope);
  assert.equal(scope.phoneClockMoving(0, 0), true);
  assert.equal(scope.phoneClockMoving(0, 1000), true);
  assert.equal(scope.phoneClockMoving(0, 1500), false);
  assert.equal(scope.phoneClockMoving(0, 5000), false);
  assert.equal(scope.phoneClockMoving(0.04, 5040), true);
  assert.equal(scope.phoneClockMoving(0.08, 5080), true);
});

test("phone caption watchdog ignores silence, duplicate commits and ASR progress", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  const scope = {missingPhoneCaption:null};
  require("node:vm").runInNewContext(html.slice(html.indexOf("function phoneCaptionStalled("),
    html.indexOf("function receive(")), scope);
  const commit = (id, ms) => scope.phoneCaptionStalled({type:"input_audio_buffer.committed",item_id:id}, ms);
  assert.equal(commit("a", 0), false);
  assert.equal(commit("b", 90000), false);
  assert.equal(commit("b", 100000), false);
  assert.equal(commit("c", 110000), false);
  scope.phoneCaptionStalled({type:"conversation.item.input_audio_transcription.delta",delta:"word"}, 112000);
  assert.equal(commit("d", 120000), false);
  assert.equal(commit("e", 137000), false);
  assert.equal(commit("e", 150000), false);
  assert.equal(commit("f", 151000), true);
  scope.phoneCaptionStalled({type:"conversation.item.input_audio_transcription.completed"}, 152000);
  assert.equal(commit("g", 153000), false);
});

test("real transport failures still end the call once without exposing raw event content", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  for (const cause of ["event_error", "peer_lost"]) {
    const events = [];
    const scope = {ended:false, meeting:false, serverSpeech:false, pc:{connectionState:"failed"},
      closeVoice() { scope.ended = true; }, send:(name, data) => events.push([name, data])};
    require("node:vm").runInNewContext(
      html.slice(html.indexOf("function fail("), html.indexOf("function muteVoice(")) +
      html.slice(html.indexOf("function receive("), html.indexOf("async function voiceAnswer(")), scope);
    if (cause === "event_error")
      scope.receive({data:JSON.stringify({type:"error", error:{message:"private synthetic body"}})});
    scope.checkConnection();
    scope.checkConnection();
    assert.deepEqual(events, [["failed",cause]]);
  }
});

async function serveVoice(page) {
  const base = "https://codex-voice.galaxyssi.invalid";
  const root = path.resolve(__dirname, "../../apps/android/app/src/main");
  await page.route("**/*", route => {
    const { origin, pathname } = new URL(route.request().url());
    if (origin !== base) return route.abort();
    if (["/call", "/meeting", "/speakerphone", "/skydive"].includes(pathname)) return route.fulfill({
      path: path.join(root, "res/raw/codex_realtime.html"), contentType: "text/html",
    });
    if (!pathname.startsWith("/voice_aec/")) return route.abort();
    return route.fulfill({path:path.join(root,"assets",pathname),
      contentType:pathname.endsWith(".wasm") ? "application/wasm" : "text/javascript"});
  });
}

test("Skydive sends only approved changing H264 canvas frames and stops independently of voice", async t => {
  const browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_EXECUTABLE || undefined,
    args:["--autoplay-policy=no-user-gesture-required", "--mute-audio"]
  });
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.setDefaultTimeout(12000);
  await serveVoice(page);
  await page.addInitScript(() => {
    window.events = [];
    window.GalaxyVoice = {event:(name, value) => events.push([name, value])};
    navigator.mediaDevices.getUserMedia = async opts => {
      if (opts.video) throw Error("Camera access is not expected");
      return context.createMediaStreamDestination().stream;
    };
    const fetchOther = window.fetch.bind(window);
    window.fetch = async (url, ...args) => {
      if (!String(url).startsWith("/skydive-frame/")) return fetchOther(url, ...args);
      const source = document.createElement("canvas");
      source.width = 360; source.height = 640;
      const g = source.getContext("2d");
      g.fillStyle = window.color;
      g.fillRect(0, 0, 360, 640);
      return new Response(await new Promise(resolve => source.toBlob(resolve, "image/jpeg")));
    };
  });
  await page.goto("https://codex-voice.galaxyssi.invalid/skydive");
  await page.waitForFunction(() => events.some(([name]) => name === "offer") && pc.iceGatheringState === "complete");
  const offer = await page.evaluate(() => pc.localDescription.sdp);
  assert.match(offer, /m=video /);
  assert.match(offer, /H264\/90000/);
  assert.doesNotMatch(offer, /VP[89]\/90000/);
  await page.evaluate(async () => {
    window.receiver = new RTCPeerConnection();
    window.preview = document.createElement("video");
    preview.autoplay = preview.muted = preview.playsInline = true;
    document.body.appendChild(preview);
    receiver.ontrack = e => {
      if (e.track.kind === "video") preview.srcObject = new MediaStream([e.track]);
    };
    await receiver.setRemoteDescription(pc.localDescription);
    await receiver.setLocalDescription(await receiver.createAnswer());
  });
  await page.waitForFunction(() => receiver.iceGatheringState === "complete");
  await page.evaluate(() => voiceAnswer(receiver.localDescription.sdp));
  await page.waitForFunction(() => events.some(([name]) => name === "connected"));
  assert.equal(await page.evaluate(() => screenSender.track), null);
  for (const [color, index] of [["red", 0], ["blue", 2]]) {
    if (index === 2) {
      await page.waitForFunction(() => events.some(([name]) => name === "screen_sending"));
      await page.waitForFunction(() => events.some(([name, value]) =>
        name === "screen_metrics" && Number(value.split(",")[0]) > 0));
      assert.ok(await page.evaluate(() => events.some(([name]) => name === "screen_drawn")));
      assert.equal(await page.evaluate(() => screenTrack.getSettings().frameRate), 15);
      assert.ok(await page.evaluate(() => {
        window.originalAudio = sender.track;
        window.originalVideo = screenTrack;
        originalVideo.dispatchEvent(new Event("ended"));
        return screenRecovering && !screenTrack && !screenCanvas && originalVideo.readyState === "ended";
      }));
    }
    const received = await page.evaluate(async ({color, index}) => {
      window.color = color;
      const pixel = document.createElement("canvas").getContext("2d", {willReadFrequently:true});
      for (let i = 1; i <= 20; i++) {
        await skydiveFrame(i + index * 20);
        await new Promise(resolve => setTimeout(resolve, 160));
        if (preview.readyState < 2) continue;
        pixel.drawImage(preview, 0, 0, 1, 1);
        const rgb = pixel.getImageData(0, 0, 1, 1).data;
        if (rgb[index] > 190 && rgb[2-index] < 65) return true;
      }
      return false;
    }, {color, index});
    assert.ok(received, "Remote peer must decode " + color);
  }
  await page.waitForFunction(() => events.filter(([name]) => name === "screen_sending").length === 2);
  assert.ok(await page.evaluate(() => screenSender.track !== originalVideo && sender.track === originalAudio &&
    !screenRecovering && events.filter(([name]) => name === "offer").length === 1));
  const burst = await page.evaluate(async () => {
    const frames = async (peer, type, key) => {
      const reports = Array.from((await peer.getStats()).values());
      return reports.find(row => row.type === type && row.kind === "video")?.[key] || 0;
    };
    const sent = () => frames(pc, "outbound-rtp", "framesEncoded");
    const received = () => frames(receiver, "inbound-rtp", "framesDecoded");
    const encoded = await sent(), decoded = await received();
    const start = performance.now();
    for (let i = 0; i < 36; ++i) {
      window.color = "hsl(" + i * 29 + ", 90%, 48%)";
      await skydiveFrame(100 + i);
      await new Promise(resolve => setTimeout(resolve, Math.max(0, start + (i + 1) * 67 - performance.now())));
    }
    const seconds = (performance.now() - start) / 1000;
    const delta = (await sent()) - encoded;
    await new Promise(resolve => setTimeout(resolve, 250));
    const delivered = (await received()) - decoded;
    return {encoded:delta, decoded:delivered, encodeFps:+(delta/seconds).toFixed(1),
      decodeFps:+(delivered/seconds).toFixed(1)};
  });
  t.diagnostic("Synthetic local H264 burst: " + JSON.stringify(burst));
  assert.ok(burst.encoded > 1 && burst.decoded > 1, "Changing video must keep reaching the receiver");
  // Freeze the observed encoder counters, not the peer. Idle content must not be counted as a stall.
  assert.ok(await page.evaluate(async () => {
    const video = screenTrack;
    const getStats = screenSender.getStats.bind(screenSender);
    const frozen = await getStats();
    screenSender.getStats = async () => frozen;
    clearInterval(screenProbe);
    const interval = window.setInterval;
    let tick;
    try {
      window.setInterval = callback => { tick = callback; };
      checkScreenSender(video, new Map());
    } finally { window.setInterval = interval; }
    await tick();
    for (let i = 0; i < 8; ++i) await tick();
    if (screenTrack !== video) return false;
    for (let i = 0; i < 6; ++i) {
      window.color = i % 2 === 0 ? "green" : "blue";
      await skydiveFrame(70 + i);
      await tick();
    }
    if (screenTrack || !screenRecovering || video.readyState !== "ended") return false;
    screenSender.getStats = getStats;
    window.color = "green";
    await skydiveFrame(77);
    return screenSender.track === screenTrack && screenTrack.readyState === "live" &&
      sender.track === originalAudio && !events.some(([name]) => name === "screen_failed");
  }));
  await page.waitForFunction(() => !screenRecovering && screenSender.track && !screenClosed);
  await page.evaluate(() => stopSkydiveVideo());
  await page.waitForFunction(() => !screenSender.track);
  assert.ok(await page.evaluate(async () => {
    await skydiveFrame(99);
    return !screenSender.track && !ended && sender.track.readyState === "live" && pc.connectionState === "connected";
  }));
});

test("ordinary calls and Skydive without H264 never negotiate screen media", async t => {
  const browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_EXECUTABLE || undefined,
    args: ["--autoplay-policy=no-user-gesture-required", "--mute-audio"]
  });
  t.after(() => browser.close());
  for (const path of ["call", "meeting", "skydive"]) {
    const page = await browser.newPage();
    await serveVoice(page);
    await page.addInitScript(() => {
      window.events = [];
      window.GalaxyVoice = {event:(name, value) => events.push([name, value])};
      navigator.mediaDevices.getUserMedia = async () =>
        (context || new AudioContext()).createMediaStreamDestination().stream;
      if (location.pathname === "/skydive") RTCRtpSender.getCapabilities = () => ({codecs:[]});
    });
    await page.goto("https://codex-voice.galaxyssi.invalid/" + path);
    await page.waitForFunction(() => events.some(([name]) => name === "offer"), null, {timeout:10000});
    const offer = await page.evaluate(() => pc.localDescription.sdp);
    assert.match(offer, /m=audio /);
    assert.doesNotMatch(offer, /m=video /);
    await page.close();
  }
});

test("speakerphone meetings stream native PCM without a second mic and flush on pause and stop", async t => {
  const browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_EXECUTABLE || undefined,
    args:["--autoplay-policy=no-user-gesture-required", "--mute-audio"]
  });
  t.after(() => browser.close());
  const page = await browser.newPage();
  await serveVoice(page);
  await page.addInitScript(() => {
    window.events = [];
    window.GalaxyVoice = {event:(name, value) => events.push([name, value])};
    window.captureAttempts = 0;
    navigator.mediaDevices.getUserMedia = async () => {
      ++window.captureAttempts;
      throw Error("unexpected microphone capture");
    };
  });
  await page.goto("https://codex-voice.galaxyssi.invalid/speakerphone");
  await page.waitForFunction(() => events.some(([name]) => ["offer", "failed"].includes(name)));
  // Negotiate a second, browser-local peer. A live sender alone can also mean encoded silence.
  await page.waitForFunction(() => pc.iceGatheringState === "complete", null, {timeout:10000});
  await page.evaluate(async () => {
    window.receiver = new RTCPeerConnection();
    // Chromium reports decoded energy only when an element pulls the inbound track.
    // The test browser runs with --mute-audio; the actual phone page never plays it.
    receiver.ontrack = event => {
      window.monitor = new Audio();
      monitor.srcObject = new MediaStream([event.track]);
      monitor.play();
    };
    receiver.ondatachannel = event => { window.replies = event.channel; };
    await receiver.setRemoteDescription(pc.localDescription);
    await receiver.setLocalDescription(await receiver.createAnswer());
  });
  await page.waitForFunction(() => receiver.iceGatheringState === "complete", null, {timeout:10000});
  await page.evaluate(() => voiceAnswer(receiver.localDescription.sdp));
  await page.waitForFunction(() => events.some(([name]) => name === "connected"), null, {timeout:10000});
  const playUntilReceived = (hz, minimum) => page.evaluate(async ({hz, minimum}) => {
    const tone = new Int16Array(640);
    for (let i = 0; i < tone.length; i++) tone[i] = 12000 * Math.sin(2 * Math.PI * hz * i / 16000);
    const frame = btoa(String.fromCharCode(...new Uint8Array(tone.buffer)));
    const deadline = performance.now() + 10000;
    while (performance.now() < deadline) {
      if (!phoneFrame(frame)) throw Error("Live microphone frame rejected");
      await new Promise(resolve => setTimeout(resolve, 40));
      const stats = [...(await receiver.getStats()).values()];
      const rx = stats.find(row => row.type === "inbound-rtp" && row.kind === "audio");
      if (rx?.totalAudioEnergy > minimum) return rx.totalAudioEnergy;
    }
    throw Error("Receiver did not decode the expected audio");
  }, {hz, minimum});
  const energyBeforeResume = await playUntilReceived(500, 0.001);
  await page.evaluate(async () => {
    window.beforeInterruption = {peer:pc, track:sender.track};
    await context.suspend();
    const rejected = !phoneFrame(btoa(String.fromCharCode(...new Uint8Array(1280))));
    if (!rejected || phoneSources.size !== 0) throw Error("Suspended capture leaked queued audio");
  });
  await page.waitForFunction(() => context.state === "running", null, {timeout:5000});
  await playUntilReceived(900, energyBeforeResume + 0.02);
  assert.ok(await page.evaluate(() => pc === beforeInterruption.peer &&
    sender.track === beforeInterruption.track && !events.some(([name]) => name === "failed")));
  await page.waitForFunction(() => window.replies?.readyState === "open", null, {timeout:10000});
  await page.evaluate(() => {
    replies.send(JSON.stringify({type:"output_transcript.added", item:{id:"a", text:"Assistant reply"}}));
    replies.send(JSON.stringify({type:"input_transcript.added", item:{id:"b", text:"Conference speech"}}));
  });
  await page.waitForFunction(() => events.some(([name]) => name === "input"), null, {timeout:5000});
  assert.deepEqual(await page.evaluate(() => events.filter(([n]) => n === "input" || n === "output")
    .map(([name, value]) => [name, JSON.parse(value)[0]])), [["input", "Conference speech"]]);
  const result = await page.evaluate(() => {
    clearPhoneAudio();
    const bytes = new Uint8Array(1280);
    bytes.set([0, 128, 0, 0, 255, 127]);
    const pcm = btoa(String.fromCharCode(...bytes));
    const remote = sender.track.clone();
    pc.ontrack({track:remote});
    const silent = !remote.enabled && audio.muted && !audio.srcObject;
    remote.stop();
    const outgoing = sender.track === phoneDestination.stream.getAudioTracks()[0];
    const valid = !phoneFrame("AA==") && phoneFrame(pcm);
    const source = [...phoneSources][0];
    const samples = Array.from(source.buffer.getChannelData(0).slice(0, 3));
    muteVoice(true);
    const pausedClean = phoneSources.size === 0 && !phoneFrame(pcm) && !sender.track.enabled;
    muteVoice(false);
    const resumed = sender.track.enabled && phoneFrame(pcm) && !phoneSources.has(source);
    closeVoice();
    monitor.srcObject = null;
    receiver.close();
    return {silent, outgoing, valid, samples, pausedClean, resumed, captureAttempts,
      stopped:!phoneFrame(pcm) && phoneSources.size === 0 && sender.track.readyState === "ended"};
  });
  assert.deepEqual(result, {silent:true, outgoing:true, valid:true, samples:[-1, 0, 32767 / 32768],
    pausedClean:true, resumed:true, captureAttempts:0, stopped:true});
});

test("an assistant overlap yields the same private readout; only the final source can arm a reply", async () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  const events = [], sources = [], timers = new Map();
  let next = 0, now = 0;
  const scope = {
    context: {
      currentTime:0, decodeAudioData:async () => ({duration:6}),
      createBufferSource() {
        const source = {
          connect() {}, disconnect() {}, stop() { this.stopped = true; },
          start(_, offset) { this.offset = offset; }
        };
        sources.push(source);
        return source;
      }
    },
    playback:{gain:{value:0.45}}, replyGate:null, quietAfter:0, performance:{now:() => now},
    serverSpeech:false, localSpeech:false, remoteSpeech:false, ended:false, meeting:false,
    resultTimer:null, resultAudio:null, send:(event, id) => events.push([event, id]),
    fetch:async () => ({ok:true, arrayBuffer:async () => new ArrayBuffer(8)}),
    setTimeout(fn, ms) { timers.set(++next, {fn, ms}); return next; },
    clearTimeout(key) { timers.delete(key); }
  };
  require("node:vm").runInNewContext(
    html.slice(html.indexOf("function endResult"), html.indexOf("function displayText")), scope);
  const step = () => {
    const key = scope.resultTimer, timer = timers.get(key);
    timers.delete(key);
    now += timer.ms;
    timer.fn();
  };
  const id = "1".repeat(32);
  await scope.readResult(id);
  await scope.readResult(id);
  assert.equal(sources.length, 1);
  assert.equal(sources[0].loop, false);
  const lateEnded = sources[0].onended;
  scope.context.currentTime = 2;
  scope.remoteSpeech = true;
  scope.activityChanged();
  assert.equal(sources[0].stopped, true);
  step();
  assert.equal(sources.length, 1);
  scope.remoteSpeech = false;
  scope.activityChanged();
  for (let i = 0; i < 12 && sources.length === 1; i++) step();
  assert.equal(sources[1].buffer, sources[0].buffer);
  assert.equal(sources[1].offset, 2);
  lateEnded();
  assert.deepEqual(events, [["readout_yielded", id], ["readout_resumed", id]]);
  sources[1].onended();
  assert.equal(events.length, 3);
  assert.deepEqual(events[2], ["readout_done", id]);
  assert.equal(timers.size, 0);

  for (const field of ["localSpeech", "serverSpeech"]) {
    now += 2000;
    scope.localSpeech = scope.serverSpeech = scope.remoteSpeech = false;
    const key = field === "localSpeech" ? "2".repeat(32) : "3".repeat(32);
    await scope.readResult(key);
    scope.remoteSpeech = true;
    scope.activityChanged();
    scope[field] = true;
    scope.activityChanged();
    assert.deepEqual(events.at(-1), ["readout_interrupted", key]);
    assert.equal(scope.resultAudio, undefined);
    assert.equal(timers.size, 0);
  }
});

test("barge-in only attenuates the remote reply, leaving user gain and encoder live", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  let next = 0;
  const timers = new Map(), levels = [];
  const scope = {
    context: {currentTime: 0}, ended: false, paused: false, remoteSpeech: true, localSpeech: true,
    serverSpeech: false, interruptedReply: false, duckTimer: undefined, releaseTimer: undefined,
    replyGate: {gain:{cancelScheduledValues() {}, setTargetAtTime(level) { levels.push(level); }}},
    playback: {gain:{value:0.42}}, sender: {track:{enabled:true}},
    setTimeout(fn) { timers.set(++next, fn); return next; }, clearTimeout(id) { timers.delete(id); }
  };
  require("node:vm").runInNewContext(
    html.slice(html.indexOf("function setReplyLevel"), html.indexOf("function activityChanged")), scope);
  scope.updateInterruption();
  scope.localSpeech = false;
  scope.updateInterruption();
  assert.equal(timers.size, 0);
  assert.deepEqual(levels, [1]);
  scope.localSpeech = true;
  scope.updateInterruption();
  timers.get(next)();
  assert.equal(levels.at(-1), 0.28);
  scope.serverSpeech = true;
  scope.updateInterruption();
  assert.equal(levels.at(-1), 0);
  scope.localSpeech = false;
  scope.updateInterruption();
  assert.equal(levels.at(-1), 0);
  scope.remoteSpeech = false;
  scope.updateInterruption();
  assert.equal(levels.at(-1), 1);
  assert.equal(timers.size, 0);
  assert.equal(scope.playback.gain.value, 0.42);
  assert.equal(scope.sender.track.enabled, true);
});

test("partial ASR is display-only and completed captions carry a final marker", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  const events = [];
  const scope = {send: (name, json) => events.push([name, JSON.parse(json)]),
    paused:false, meeting:true, speakerphone:false, ended:false};
  require("node:vm").runInNewContext(
    html.slice(html.indexOf("const metered ="), html.indexOf("function checkConnection(")), scope);
  const asr = (kind, data) => scope.receive({data: JSON.stringify({
    type:"conversation.item.input_audio_transcription." + kind, item_id:"turn", ...data
  })});
  asr("delta", {delta:"Wait"});
  assert.deepEqual(events, [["caption_preview", ["turn","Wait"]]]);
  asr("completed", {transcript:"Wait here."});
  assert.deepEqual(events.at(-1), ["input", ["Wait here.", null, null, "turn", true]]);
  const count = events.length;
  scope.paused = true;
  asr("delta", {delta:"Muted"});
  assert.equal(events.length, count);
});

test("a missing VAD stop only releases the matching playback gate, never an approval", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  const events = [];
  const scope = {send: name => events.push(name), performance: {now: () => 0},
    paused:false, localSpeech:true, remoteSpeech:false, serverSpeech:false,
    playback:{gain:{value:1}}, meeting:false, ended:false, resultAudio:null, activityChanged() {}};
  require("node:vm").runInNewContext(
    html.slice(html.indexOf("let nearStart"), html.indexOf("function endResult")) +
    html.slice(html.indexOf("const metered ="), html.indexOf("function checkConnection(")), scope);
  const emit = (event, item_id) => scope.receive({data: JSON.stringify({type: "input_audio_buffer." + event, item_id})});
  emit("speech_started", "old");
  emit("speech_started", "new");
  emit("speech_stopped", "old");
  emit("committed", "old");
  assert.equal(scope.serverSpeech, true);
  emit("committed", "new");
  assert.equal(scope.serverSpeech, false);
  assert.equal(scope.localSpeech, true);
  emit("speech_started", "final");
  scope.receive({data: JSON.stringify({type: "conversation.item.input_audio_transcription.completed",
    item_id: "final", transcript: "hello"})});
  assert.equal(scope.serverSpeech, false);
  assert.equal(events.includes("mail_answer"), false);
});

test("late cleanup cannot stop another task or disarm its question", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  const first = "1".repeat(32), next = "2".repeat(32);
  const events = [];
  const scope = {send: (...args) => events.push(args), performance: {now: () => 0},
    paused:false, meeting:false, ended:false, resultAudio:{id:next}, resultTimer:1, clearTimeout() {}};
  const context = require("node:vm").createContext(scope);
  require("node:vm").runInContext(html.slice(html.indexOf("let nearStart"),
    html.indexOf("function setReplyLevel")), context);
  scope.endResult("interrupted", first);
  assert.equal(scope.resultAudio.id, next);
  assert.equal(events.length, 0);
  scope.endResult("done", next);
  assert.deepEqual(events, [["readout_done", next]]);
  assert.equal(scope.armMailAnswer(next), true);
  scope.armMailAnswer("", first);
  assert.equal(require("node:vm").runInContext("mailAnswer.id", context), next);
  scope.armMailAnswer("", next);
  assert.equal(require("node:vm").runInContext("mailAnswer", context), null);
  scope.paused = true;
  assert.equal(scope.armMailAnswer(first), false);
});

test("mail consent needs fresh near-end input after the question; no delegation or prefix approval", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  let now = 0, timer;
  const events = [];
  const scope = {send: (name, value) => events.push([name, value]), performance: {now: () => now},
    setTimeout: fn => { timer = fn; return 1; }, clearTimeout: () => { timer = undefined; },
    paused:false, localSpeech:false, remoteSpeech:false, serverSpeech:false,
    playback:{gain:{value:1}}, meeting:false, ended:false, resultAudio:null, activityChanged() {}};
  require("node:vm").runInNewContext(
    html.slice(html.indexOf("let nearStart"), html.indexOf("function endResult")) +
    html.slice(html.indexOf("const metered ="), html.indexOf("function checkConnection(")), scope);
  const caption = (id, text, role = "input") => scope.receive({data: JSON.stringify({
    type: role + "_transcript.added", item: {id, text}
  })});
  const speak = () => {
    now += 100;
    scope.localSpeech = true;
    scope.observeNearEnd();
    now += 450;
    scope.localSpeech = false;
    scope.observeNearEnd();
  };
  const votes = () => events.filter(([name]) => name === "mail_answer").map(([, raw]) => JSON.parse(raw));
  const key = "a".repeat(32);
  const commit = item_id => scope.receive({data: JSON.stringify({type:"input_audio_buffer.committed", item_id})});
  const final = (item_id, transcript) => scope.receive({data: JSON.stringify({
    type:"conversation.item.input_audio_transcription.completed", item_id, transcript
  })});
  commit("late-prior");
  caption("old", "同意查询");
  speak();
  scope.armMailAnswer(key);
  caption("before", "同意查询");
  scope.remoteSpeech = true;
  speak();
  scope.remoteSpeech = false;
  caption("echo", "同意查询");
  assert.equal(timer, undefined);
  speak();
  caption("old", "同意查询");
  caption("late-prior", "同意查询");
  caption("assistant", "同意查询", "output");
  assert.equal(timer, undefined);
  commit("fresh");
  caption("unrelated", "同意查询");
  assert.equal(timer, undefined);
  caption("fresh", "同意查询");
  scope.serverSpeech = true;
  timer();
  assert.deepEqual(votes(), []);
  scope.serverSpeech = false;
  timer();
  assert.deepEqual(votes(), [], "neither the audio commit nor the apparent pause approves a prefix");
  caption("fresh", "，等等，先别查");
  final("fresh", "同意查询，等等，先别查");
  timer();
  assert.deepEqual(votes(), [[key, "同意查询，等等，先别查"]]);
  caption("later", "同意查询");
  timer();
  assert.equal(votes().length, 1);
  scope.armMailAnswer("b".repeat(32));
  speak();
  caption("cancel", "同意查询");
  const late = timer;
  scope.armMailAnswer("");
  late();
  assert.equal(votes().length, 1);
  scope.armMailAnswer("c".repeat(32));
  speak();
  commit("yes");
  scope.receive({data: JSON.stringify({type:"conversation.item.input_audio_transcription.completed",
    item_id:"yes", transcript:"同意查询。"})});
  timer();
  assert.deepEqual(votes()[1], ["c".repeat(32), "同意查询。"]);
  // A recognizer can emit the first syllable before the local speech window qualifies.
  // That prefix alone is never permission. Only a later complete, matching item can count.
  const quick = "d".repeat(32);
  scope.armMailAnswer(quick);
  now += 20;
  scope.localSpeech = true;
  scope.observeNearEnd();
  now += 50;
  caption("quick", "同");
  assert.equal(timer, undefined);
  now += 330;
  scope.localSpeech = false;
  scope.observeNearEnd();
  commit("quick");
  scope.receive({data: JSON.stringify({type:"conversation.item.input_audio_transcription.completed",
    item_id:"quick", transcript:"同意查询。"})});
  assert.equal(typeof timer, "function");
  timer();
  assert.deepEqual(votes()[2], [quick, "同意查询。"]);
  scope.armMailAnswer("e".repeat(32));
  speak();
  caption("quick", "同意查询");
  assert.equal(timer, undefined);
  // A sub-threshold sound cannot borrow a later utterance's speech evidence.
  scope.armMailAnswer("f".repeat(32));
  now += 25;
  scope.localSpeech = true;
  scope.observeNearEnd();
  caption("noise", "同");
  now += 50;
  scope.localSpeech = false;
  scope.observeNearEnd();
  speak();
  commit("noise");
  scope.receive({data: JSON.stringify({type:"conversation.item.input_audio_transcription.completed",
    item_id:"noise", transcript:"同意查询。"})});
  assert.equal(timer, undefined);
  assert.equal(votes().length, 3);
  // A commit from an earlier item must not claim the next question.
  scope.armMailAnswer("1".repeat(32));
  commit("late-prior");
  speak();
  commit("fresh-late");
  caption("fresh-late", "同意查询");
  const firstCandidate = timer;
  caption("fresh-late", "，不要查了");
  firstCandidate();
  assert.equal(votes().length, 3);
  final("fresh-late", "同意查询，不要查了");
  timer();
  assert.equal(votes()[3][1], "同意查询，不要查了");
  // Don't accept an earlier prefix while near-end follow-up speech is still awaiting ASR.
  scope.armMailAnswer("2".repeat(32));
  speak();
  caption("revoked", "同意查询");
  speak();
  timer();
  assert.equal(votes()[4][1], "");
  scope.armMailAnswer("3".repeat(32));
  speak();
  caption("too-long", "同意查询" + " ".repeat(100) + "不查了");
  timer();
  assert.equal(votes()[5][1], "");
  scope.armMailAnswer("4".repeat(32));
  const boundary = suffix => scope.receive({data: JSON.stringify({
    type:"input_audio_buffer.speech_" + suffix, item_id:"delayed-commit"
  })});
  boundary("started");
  speak();
  caption("delayed-commit", "同意查询");
  boundary("stopped");
  timer();
  assert.equal(votes().length, 6);
  commit("delayed-commit");
  timer();
  assert.equal(votes().length, 6, "a committed audio buffer may still have a provisional transcript");
  final("delayed-commit", "同意查询");
  timer();
  assert.deepEqual(votes()[6], ["4".repeat(32), "同意查询"]);
  // The same listener handles a result excerpt. A provisional whole-reply
  // caption must not override the final line choice or become another task.
  const excerpt = "5".repeat(32);
  scope.armMailAnswer(excerpt);
  speak();
  commit("excerpt");
  caption("excerpt", "whole reply");
  const stale = timer;
  timer();
  assert.equal(votes().length, 7);
  final("excerpt", "line two");
  stale();
  timer();
  assert.deepEqual(votes().slice(7), [[excerpt, "line two"]]);
  scope.armMailAnswer("6".repeat(32));
  speak();
  final("excerpt", "whole reply");
  assert.equal(votes().length, 8);
  assert.equal(timer, undefined, "an old final cannot select text for the next task");
  assert.equal(events.filter(([name]) => name === "spoken_input").length, 0);
});

test("handoff needs local post-AEC speech and an input transcript, never output alone", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  let now = 0;
  const events = [];
  const scope = { send: name => events.push(name), performance: {now: () => now}, paused: false,
    localSpeech: false, remoteSpeech: true, serverSpeech: false, playback: {gain:{value:1}}, meeting:false,
    ended:false, resultAudio:null, activityChanged() {} };
  require("node:vm").runInNewContext(
    html.slice(html.indexOf("let nearStart"), html.indexOf("function endResult")) +
    html.slice(html.indexOf("const metered ="), html.indexOf("function checkConnection(")), scope);
  const caption = (role = "input", id = "abc") => scope.receive({ data: JSON.stringify({
    type: role + "_transcript.added", item: {id, text:"hello"}
  })});
  const admitted = () => events.filter(name => name === "spoken_input").length;
  scope.localSpeech = true;
  scope.observeNearEnd();
  now += 600;
  caption();
  assert.equal(admitted(), 0);
  scope.remoteSpeech = false;
  scope.observeNearEnd();
  now += 400;
  scope.localSpeech = false;
  scope.observeNearEnd();
  caption("output");
  assert.equal(admitted(), 0);
  caption(); // Delayed duplicate of the earlier item observed during playout.
  assert.equal(admitted(), 0);
  caption("input", "fresh");
  caption("input", "fresh");
  assert.equal(admitted(), 1);
  scope.resultAudio = {source:{}};
  scope.localSpeech = true;
  scope.observeNearEnd();
  now += 500;
  caption();
  assert.equal(admitted(), 1);
  scope.resultAudio = null;
  scope.observeNearEnd();
  now += 200;
  scope.localSpeech = false;
  scope.observeNearEnd();
  now += 9000;
  caption();
  assert.equal(admitted(), 1);
  assert.equal(events.filter(name => name === "input").length, 6);
});

test("a native caption without a final marker unlocks only ordinary handoff after local speech ends", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  let now = 0;
  const evidence = [];
  const scope = { send: (name, value) => {
    if (name === "spoken_input") evidence.push([name, undefined]);
    if (["project_final", "desktop_caption"].includes(name)) evidence.push([name, value]);
  }, performance: { now: () => now }, paused: false, localSpeech: false, remoteSpeech: false, serverSpeech: false,
    playback: { gain: { value: 1 } }, meeting: false, ended: false, resultAudio: null, activityChanged() {} };
  require("node:vm").runInNewContext(
    html.slice(html.indexOf("let nearStart"), html.indexOf("function endResult")) +
    html.slice(html.indexOf("const metered ="), html.indexOf("function checkConnection(")), scope);
  const say = on => {
    scope.localSpeech = on;
    scope.observeNearEnd();
    now += 450;
  };
  const emit = (type, id, status, text = "Ask the computer to check today's mail") => scope.receive({ data: JSON.stringify({
    type, item: { id, status, text }
  }) });
  const commit = item_id => scope.receive({ data: JSON.stringify({ type: "input_audio_buffer.committed", item_id }) });
  const native = "input_transcript.added";
  const proof = [["spoken_input", undefined], ["desktop_caption", "Ask the computer to check today's mail"]];
  emit(native, "old");
  scope.remoteSpeech = true;
  say(true);
  say(false);
  emit(native, "echo");
  assert.deepEqual(evidence, []);
  scope.remoteSpeech = false;
  say(true);
  emit(native, "old");
  emit("output_transcript.added", "not-the-caller");
  emit(native, "first");
  assert.deepEqual(evidence, proof.slice(0, 1));
  say(false);
  emit(native, "first");
  emit(native, "first");
  assert.deepEqual(evidence.splice(0), proof);
  // A missing native item ID cannot authorize a project, answer, correction, or stop.
  for (const status of [undefined, "completed"]) {
    say(true);
    say(false);
    emit(native, undefined, status);
    emit(native, undefined, status);
    assert.deepEqual(evidence.splice(0), proof);
  }
  say(true);
  say(false);
  now += 8200;
  emit(native, "expired");
  assert.deepEqual(evidence, []);
  // The first matching caption is timely, but the user keeps speaking for another 12 seconds.
  say(true);
  emit(native, "long", undefined, "发送");
  now += 12000;
  emit(native, "long", undefined, "到电脑，整理今天的消息");
  assert.deepEqual(evidence.splice(0), proof.slice(0, 1));
  say(false);
  assert.deepEqual(evidence.splice(0), [["desktop_caption", "发送到电脑，整理今天的消息"]]);
  // A later fragment updates the same evidence, not the utterance timestamp or the claim count.
  for (const id of ["split", undefined]) {
    say(true);
    say(false);
    emit(native, id, undefined, "发送");
    emit(native, id, undefined, "发送到电脑，查一下今天的邮件");
    assert.deepEqual(evidence.splice(0), [...proof.slice(0, 1), ["desktop_caption", "发送"],
      ["desktop_caption", "发送到电脑，查一下今天的邮件"]]);
  }
  say(true);
  emit(native, "commit-first", "in_progress");
  commit("commit-first");
  assert.deepEqual(evidence.splice(0), proof.slice(0, 1));
  say(false);
  assert.deepEqual(evidence.splice(0), proof.slice(1));
  say(true);
  say(false);
  emit(native, "commit-late", "in_progress");
  commit("commit-first");
  assert.deepEqual(evidence.splice(0), proof.slice(0, 1));
  commit("commit-late");
  commit("commit-late");
  assert.deepEqual(evidence.splice(0), proof.slice(1));
  say(true);
  emit(native, "very-long");
  now += 45001;
  say(false);
  assert.deepEqual(evidence.splice(0), proof.slice(0, 1));
  say(true);
  say(false);
  emit(native, "partial", "in_progress");
  assert.deepEqual(evidence.splice(0), proof.slice(0, 1));
  scope.paused = true;
  emit(native, "partial");
  assert.deepEqual(evidence, []);
});

test("a later turn can wait for its own caption without reusing the first task or an orphaned VAD id", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  let now = 0;
  const events = [];
  const scope = { send: (name, value) => events.push([name, value]), performance: {now: () => now},
    paused: false, meeting: false, ended: false, localSpeech: false, remoteSpeech: false, serverSpeech: false,
    resultAudio: null, playback: {gain: {value: 1}}, activityChanged() {} };
  require("node:vm").runInNewContext(
    html.slice(html.indexOf("let nearStart"), html.indexOf("function endResult")) +
    html.slice(html.indexOf("const metered ="), html.indexOf("function checkConnection(")), scope);
  const receive = event => scope.receive({ data: JSON.stringify(event) });
  const hear = (id, text) => receive({type: "input_transcript.added", item: {id, text}});
  const speak = (on, ms) => { now += ms; scope.localSpeech = on; scope.observeNearEnd(); };
  const markers = name => events.filter(([kind]) => kind === name).map(([, id]) => id);
  speak(true, 100);
  speak(false, 600);
  hear("first", "Check today's messages");
  receive({type: "input_audio_buffer.committed", item_id: "no-caption"});
  speak(true, 105000);
  speak(false, 2200);
  const second = markers("input_pending").at(-1);
  assert.ok(second && second !== markers("spoken_input")[0]);
  hear("first", "Check today's messages");
  receive({type: "output_transcript.added", item: {id: "out", text: "I'll do it."}});
  assert.equal(markers("spoken_input").length, 1);
  now += 1200;
  hear("second", "Return that text here");
  hear("second", "Return that text here");
  assert.equal(markers("spoken_input").length, 2);
  assert.equal(markers("spoken_input")[1], second);
  assert.deepEqual(markers("desktop_caption"), ["Check today's messages", "Return that text here"]);
  speak(true, 90000);
  speak(false, 800);
  now += 8100;
  hear("late", "Too late");
  assert.equal(markers("spoken_input").length, 2);
  speak(true, 100);
  speak(false, 550);
  hear("late", "Too late");
  assert.equal(markers("spoken_input").length, 2);
});

test("project admission needs fresh local speech and a final ASR for the same item", () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  let now = 0;
  const intents = [];
  const scope = { send: (name, value) => { if (name === "project_final") intents.push(value); },
    performance: { now: () => now }, paused: false, localSpeech: false, remoteSpeech: false, serverSpeech: false,
    playback: { gain: { value: 1 } }, meeting: false, ended: false, resultAudio: null, activityChanged() {} };
  require("node:vm").runInNewContext(
    html.slice(html.indexOf("let nearStart"), html.indexOf("function endResult")) +
    html.slice(html.indexOf("const metered ="), html.indexOf("function checkConnection(")), scope);
  const emit = (type, item_id, transcript) =>
    scope.receive({data:JSON.stringify({type, item_id, transcript, item:{id:item_id, text:transcript}})});
  const final = "conversation.item.input_audio_transcription.completed";
  const goal = "Continue the fix and run tests";
  emit(final, "old", goal);
  scope.localSpeech = true;
  scope.observeNearEnd();
  emit("input_audio_buffer.speech_started", "fresh");
  now = 500;
  scope.localSpeech = false;
  scope.observeNearEnd();
  emit("input_audio_buffer.committed", "fresh");
  emit("input_transcript.added", "fresh", "Continue");
  emit("output_transcript.added", "assistant", goal);
  emit(final, "old", goal);
  assert.deepEqual(intents, []);
  emit(final, "fresh", goal);
  emit(final, "fresh", goal);
  assert.deepEqual(intents, [goal]);
});

test("voice metering separates ASR, ignores duplicate IDs and sends only reported counts", () => {
  const source = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  const samples = [];
  const scope = { send: (event, value) => { if (event === "meter") samples.push(JSON.parse(value)); },
    ended: false, meeting: true, speakerphone: false };
  require("node:vm").runInNewContext(source.slice(source.indexOf("const metered ="),
    source.indexOf("function checkConnection(")), scope);
  for (let i = 0; i < 2; i++) {
    scope.receive({ data: JSON.stringify({ type: "response.done", response: {
      id: "private", status: "cancelled", usage: { input_tokens: 17, output_tokens: 6,
        input_token_details: { audio_tokens: 10, text_tokens: 7, cached_tokens: 12 },
        output_token_details: { audio_tokens: 6, text_tokens: 0 } }
    } }) });
    scope.receive({ data: JSON.stringify({ type: "conversation.item.input_audio_transcription.completed",
      item_id: "private", content_index: 2, transcript: "not usage", usage: { type: "duration", seconds: 1.21 } }) });
  }
  assert.deepEqual(samples, [[false, 10, 6, 7, 0, 17, 6, null], [true, null, null, null, null, null, null, 1210]]);
  scope.meeting = false;
  scope.reportUsage({type: "response.done", response: {id: "conversation", usage: {input_tokens: 5}}});
  assert.equal(samples.length, 2);
});

test("microphone loss keeps the same processed sender through delayed recovery and respects mute", async () => {
  const html = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/main/res/raw/codex_realtime.html"), "utf8");
  const delays = [], events = [], bound = [];
  const old = {readyState:"ended", muted:true}, replacement = {readyState:"live", muted:false};
  const stream = track => ({ getAudioTracks: () => [track], getTracks: () => [track] });
  const sender = {track:{name:"aec"}};
  let attempts = 0;
  const scope = {
    ended:false, meeting:false, replacing:false, inputLost:false, paused:false, sender, mic:stream(old),
    armMailAnswer() {}, rememberInput() {}, serverUtterance:null, send:name => events.push(name),
    fail() { events.push("failed"); },
    setTimeout(fn, ms) { delays.push(ms); queueMicrotask(fn); }, clearTimeout() {},
    bindMic(next) { bound.push(next.getAudioTracks()[0]); },
    async capture() {
      if (++attempts <= 6) throw Object.assign(Error(), {name:"NotFoundError"});
      return stream(replacement);
    },
  };
  require("node:vm").runInNewContext(
    html.slice(html.indexOf("function setInputLost"), html.indexOf("const metered =")), scope);
  scope.paused = true;
  scope.checkMicrophone();
  assert.deepEqual(events, ["capture_lost"]);
  assert.equal(attempts, 0);
  scope.paused = false;
  await scope.replaceMicrophone();
  assert.deepEqual(delays, [350, 1200, 2500, 5000, 15000, 15000]);
  assert.deepEqual(bound, [replacement]);
  assert.deepEqual(events, ["capture_lost", "capture_restored"]);
  assert.equal(scope.sender.track.name, "aec");
  replacement.muted = true;
  replacement.onmute();
  assert.equal(attempts, 7);
  replacement.muted = false;
  replacement.onunmute();
  assert.deepEqual(events.slice(-2), ["capture_lost", "capture_restored"]);
});

test("WebView uses an independent AEC3 track and keeps meetings isolated", async (t) => {
  const browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_EXECUTABLE || undefined,
    args: ["--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream", "--mute-audio", "--autoplay-policy=no-user-gesture-required"],
  });
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.setDefaultTimeout(10000);
  const base = "https://codex-voice.galaxyssi.invalid";
  await serveVoice(page);
  const rejectsPhoneInput = () => page.evaluate(() => {
    const original = sender.track;
    const accepted = phoneFrame(btoa(String.fromCharCode(...new Uint8Array(1280))));
    return !accepted && phoneSources.size === 0 && sender.track === original && original.enabled;
  });
  await page.addInitScript(() => {
    window.events = [];
    window.modes = [];
    window.GalaxyVoice = { event: name => events.push(name) };
    const open = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
    navigator.mediaDevices.getUserMedia = options => {
      const mode = options.audio.echoCancellation;
      modes.push(mode);
      if (mode?.exact) return Promise.reject(new DOMException("not supported", "OverconstrainedError"));
      return open(options);
    };
  });
  await page.goto(base + "/call");
  await page.waitForFunction(() => events.includes("offer"));
  assert.ok(await rejectsPhoneInput());
  const trial = require("node:fs").readFileSync(path.resolve(__dirname,
    "../../apps/android/app/src/androidTest/assets/voice-trial.js"), "utf8");
  assert.equal(await page.evaluate(() => typeof window.voiceTrial), "undefined");
  await page.evaluate(() => { window.originalTrack = sender.track; });
  for (let run = 0; run < 2; run++) {
    assert.equal(await page.evaluate(trial), true);
    await page.waitForFunction(() => window.voiceTrial?.ready);
    const result = await page.evaluate(async () => {
      const beep = context.createOscillator();
      beep.connect(playback);
      beep.start();
      beep.stop(context.currentTime + 0.2);
      for (const type of ["input_audio_buffer.committed", "input_transcript.added",
        "conversation.item.input_audio_transcription.completed", "conversation.item.input_audio_transcription.completed",
        "response.created", "secret"]) {
        channel.dispatchEvent(new MessageEvent("message", {
          data: JSON.stringify({type, transcript:"secret", item_id:"secret"})
        }));
      }
      await new Promise(resolve => setTimeout(resolve, 500));
      return window.voiceTrial.stop();
    });
    assert.ok(result.complete);
    const names = result.records.map(row => row[1]);
    for (const name of ["playback_on", "playback_off", "server_audio_commit", "input_caption",
      "input_final", "reply_created", "end"])
      assert.ok(names.includes(name), name);
    assert.equal(JSON.stringify(result).includes("secret"), false);
    assert.equal(names.filter(name => name === "input_pair").length, 1);
    assert.ok(await page.evaluate(() => !window.voiceTrial && sender.track === originalTrack &&
      sender.track.readyState === "live"));
  }
  await page.evaluate(() => {
    window.encoderTrack = sender.track;
    const track = mic.getAudioTracks()[0];
    track.stop();
    track.dispatchEvent(new Event("ended"));
  });
  await page.waitForFunction(() => events.filter(e => e === "captured").length === 2 &&
    sender.track.readyState === "live");
  assert.deepEqual(await page.evaluate(() => modes), [false, false]);
  assert.ok(await page.evaluate(() => sender.track === encoderTrack && sender.track !== mic.getAudioTracks()[0]));
  await page.evaluate(() => closeVoice());
  await page.goto(base + "/meeting");
  await page.waitForFunction(() => events.includes("offer"));
  assert.ok(await rejectsPhoneInput());
  assert.equal(await page.evaluate(trial), false);
  assert.deepEqual(await page.evaluate(() => modes), [true]);
  assert.ok(await page.evaluate(() => !events.includes("captured") && audio.muted));
});

test("a corrupt offline AEC never opens a raw chat microphone or issues an offer", async t => {
  const browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_EXECUTABLE || undefined,
    args: ["--autoplay-policy=no-user-gesture-required"],
  });
  t.after(() => browser.close());
  const page = await browser.newPage();
  await serveVoice(page);
  await page.route("**/*.wasm", route => route.fulfill({contentType:"application/wasm", body:"bad"}));
  await page.addInitScript(() => {
    window.events = [];
    window.GalaxyVoice = { event: name => events.push(name) };
    navigator.mediaDevices.getUserMedia = () => {
      events.push("mic");
      return Promise.reject(new Error("unexpected capture"));
    };
  });
  await page.goto("https://codex-voice.galaxyssi.invalid/call");
  await page.waitForFunction(() => events.includes("failed"));
  assert.deepEqual(await page.evaluate(() => events), ["failed"]);
  assert.ok(await page.evaluate(() => pc.connectionState === "closed" && !sender));
});

async function createReadoutPage(t, scene) {
  const browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_EXECUTABLE || undefined,
    args: ["--autoplay-policy=no-user-gesture-required", "--mute-audio"],
  });
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.setDefaultTimeout(12000);
  await serveVoice(page);
  const wav = Buffer.alloc(44 + 32000);
  wav.write("RIFF"); wav.writeUInt32LE(wav.length - 8, 4); wav.write("WAVEfmt ", 8);
  wav.writeUInt32LE(16, 16); wav.writeUInt16LE(1, 20); wav.writeUInt16LE(1, 22);
  wav.writeUInt32LE(16000, 24); wav.writeUInt32LE(32000, 28);
  wav.writeUInt16LE(2, 32); wav.writeUInt16LE(16, 34);
  wav.write("data", 36); wav.writeUInt32LE(32000, 40);
  for (let i = 0; i < 16000; i++) wav.writeInt16LE(6000 * Math.sin(i * 0.2), 44 + i * 2);
  await page.route("**/readout/*", route => route.fulfill({body:wav, contentType:"audio/wav"}));
  await page.addInitScript(() => {
    window.events = [];
    window.GalaxyVoice = { event: (name, id) => events.push([name, id]) };
    navigator.mediaDevices.getUserMedia = async () => context.createMediaStreamDestination().stream;
  });
  await page.goto("https://codex-voice.galaxyssi.invalid/" + scene);
  await page.waitForFunction(() => events.some(([event]) => event === "offer"));
  return page;
}

test("Skydive notice plays once, respects mute and stops when its prompt closes", async t => {
  const page = await createReadoutPage(t, "skydive");
  await page.evaluate(async () => {
    muteVoice(false, false, 25);
    const id = "a".repeat(32);
    await Promise.all([readResult(id), readResult(id)]);
  });
  await page.waitForFunction(() => events.some(([name]) => name === "readout_done"));
  await page.evaluate(async () => {
    muteVoice(false, true);
    await readResult("b".repeat(32));
    muteVoice(false, false, 25);
    await readResult("c".repeat(32));
  });
  await page.waitForFunction(() => !!resultAudio?.source);
  await page.evaluate(() => endResult("interrupted", "c".repeat(32)));
  assert.ok(await page.evaluate(() => !resultAudio && !ended && sender.track.enabled));
  assert.deepEqual(await page.evaluate(() => events.filter(([name]) => name.startsWith("readout_"))), [
    ["readout_done", "a".repeat(32)], ["readout_interrupted", "b".repeat(32)],
    ["readout_interrupted", "c".repeat(32)],
  ]);
});

test("result audio waits for silence, uses chat gain and can be interrupted or replayed", async t => {
  const page = await createReadoutPage(t, "call");
  await page.evaluate(async () => {
    window.speech = state => receive({data:JSON.stringify({type:"input_audio_buffer.speech_" + state})});
    window.measure = context.createAnalyser();
    playback.connect(measure);
    muteVoice(false, false, 20);
    speech("started");
    await readResult("a".repeat(32));
  });
  assert.ok(await page.evaluate(() => !!resultAudio && !resultAudio.source && sender.track.enabled));
  await page.evaluate(() => speech("stopped"));
  await page.waitForFunction(() => {
    const data = new Float32Array(measure.fftSize);
    measure.getFloatTimeDomainData(data);
    const peak = Math.max(...data);
    return resultAudio?.source && peak > 0.01 && peak < 0.05;
  });
  await page.evaluate(() => speech("started"));
  assert.ok(await page.evaluate(() => !resultAudio && mic.getAudioTracks()[0].enabled && sender.track.enabled));
  await page.evaluate(async () => {
    speech("stopped");
    await readResult("b".repeat(32));
  });
  await page.waitForFunction(() => events.some(([name]) => name === "readout_done"));
  const localUtterance = () => page.evaluate(() => {
    const voice = context.createOscillator();
    const volume = context.createGain();
    voice.type = "sawtooth";
    voice.frequency.value = 160;
    voice.frequency.linearRampToValueAtTime(320, context.currentTime + 0.4);
    volume.gain.value = 0.14;
    voice.connect(volume);
    volume.connect(canceller, 0, 0);
    voice.start();
    voice.stop(context.currentTime + 0.4);
  });
  // Arm only on the playback acknowledgement. The page gets WAV bytes and a nonce, not mail filters.
  await page.evaluate(() => armMailAnswer("f".repeat(32)));
  await localUtterance();
  await page.waitForFunction(() => nearEnded !== null && !localSpeech);
  await page.evaluate(() => receive({data:JSON.stringify({
    type:"conversation.item.input_audio_transcription.completed", item_id:"synthetic-answer", transcript:"同意查询。"
  })}));
  await page.waitForFunction(() => events.some(([name]) => name === "mail_answer"));
  assert.deepEqual(await page.evaluate(() => events.filter(([name]) => name === "mail_answer")
    .map(([, data]) => JSON.parse(data))), [["f".repeat(32), "同意查询。"]]);
  assert.equal(await page.evaluate(() => document.body.innerText.trim()), "");
  assert.ok(await page.evaluate(() => !events.some(([name]) => ["written", "output", "spoken_input"].includes(name))));
  await page.evaluate(() => armMailAnswer(""));
  // Trigger the worklet's near-end VAD directly. No server event or transcript.
  await page.evaluate(() => readResult("d".repeat(32)));
  await page.waitForFunction(() => !!resultAudio?.source);
  await localUtterance();
  await page.waitForFunction(() => events.some(([name, id]) => name === "readout_interrupted" && id === "d".repeat(32)));
  assert.ok(await page.evaluate(() => mic.getAudioTracks()[0].enabled && sender.track.enabled));
  await page.evaluate(async () => {
    muteVoice(false, true);
    await readResult("c".repeat(32));
    closeVoice();
  });
  assert.deepEqual(await page.evaluate(() => events.filter(([name]) => name.startsWith("readout_"))), [
    ["readout_interrupted", "a".repeat(32)], ["readout_done", "b".repeat(32)],
    ["readout_interrupted", "d".repeat(32)],
    ["readout_interrupted", "c".repeat(32)],
  ]);
});

test("Android chat replaces an ended microphone on the existing WebRTC connection", async (t) => {
  const browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_EXECUTABLE || undefined,
    args: ["--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream", "--mute-audio", "--autoplay-policy=no-user-gesture-required"],
  });
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.setDefaultTimeout(10000);
  const url = "https://codex-voice.galaxyssi.invalid/call";
  await serveVoice(page);
  await page.addInitScript(() => {
    window.events = [];
    window.captureModes = [];
    navigator.mediaDevices.getUserMedia = async options => {
      captureModes.push(options.audio.echoCancellation);
      // A deterministic input distinct from the 440 Hz remote reference.
      const input = new AudioContext({sampleRate:48000});
      const tone = input.createOscillator();
      tone.frequency.value = 733;
      const stream = input.createMediaStreamDestination();
      tone.connect(stream);
      tone.start();
      await input.resume();
      return stream.stream;
    };
    window.GalaxyVoice = { event: name => events.push(name) };
  });
  await page.goto(url);
  await page.waitForFunction(() => events.includes("offer") && pc.iceGatheringState === "complete");
  await page.evaluate(async () => {
    window.remote = new RTCPeerConnection();
    window.sink = new Audio();
    remote.ontrack = e => {
      sink.srcObject = new MediaStream([e.track]);
      sink.play();
    };
    remote.ondatachannel = e => { window.echo = e.channel; };
    await remote.setRemoteDescription(pc.localDescription);
    window.source = new AudioContext();
    const tone = source.createOscillator();
    const stream = source.createMediaStreamDestination();
    tone.connect(stream);
    tone.start();
    remote.addTrack(stream.stream.getAudioTracks()[0], stream.stream);
    await remote.setLocalDescription(await remote.createAnswer());
    window.waitForAudio = async total => {
      let baseline;
      for (let i = 0; i < 100; i++) {
        const stats = await remote.getStats();
        const rx = Array.from(stats.values()).find(s => s.type === "inbound-rtp" && s.kind === "audio");
        if (rx) {
          baseline ??= rx.totalAudioEnergy;
          if (rx.packetsReceived >= total && rx.totalAudioEnergy > baseline) return rx.packetsReceived;
        }
        await new Promise(resolve => setTimeout(resolve, 80));
      }
      throw Error("Missing non-silent inbound audio: " + JSON.stringify({
        baseline, state:context.state, events, enabled:sender.track.enabled,
        rx:Array.from((await remote.getStats()).values()).filter(s => s.type==="inbound-rtp")
          .map(s => [s.packetsReceived,s.totalAudioEnergy,s.totalSamplesDuration]),
      }));
    };
    // MediaStreamTrack.stop() alone does not fire the hardware-removal event.
    window.unplug = () => {
      const track = mic.getAudioTracks()[0];
      track.stop();
      track.dispatchEvent(new Event("ended"));
      return track;
    };
  });
  await page.waitForFunction(() => remote.iceGatheringState === "complete");
  await page.evaluate(() => {
    muteVoice(false, false, 10);
    return voiceAnswer(remote.localDescription.sdp);
  });
  await page.waitForFunction(() => events.includes("connected") && !!window.echo);
  assert.equal(await page.evaluate(() => captureModes[0]), false);
  await page.waitForFunction(() => audio.srcObject?.active && !audio.paused);
  assert.equal(await page.evaluate(() => playback.gain.value), Math.fround(0.1));
  for (const percent of [50, 30, 10, 5, 0, 5, 10, 30, 50, 100]) {
    assert.deepEqual(await page.evaluate(level => {
      muteVoice(false, level === 0, level);
      return [Math.round(playback.gain.value * 100)/100, playback.gain.value === 0, sender.track.enabled, audio.srcObject.active];
    }, percent), [percent / 100, percent === 0, true, true]);
  }
  const before = await page.evaluate(async () => {
    window.firstPeer = pc;
    const count = await waitForAudio(12);
    window.firstTrack = unplug();
    return count;
  });
  await page.waitForFunction(() => mic.getAudioTracks()[0] !== firstTrack && sender.track.readyState === "live");
  assert.equal(await page.evaluate(() => captureModes.length), 2);
  assert.equal(await page.evaluate(() => events.filter(e => e === "captured").length), 2);
  const after = await page.evaluate(n => waitForAudio(n + 24), before);
  for (const [micOff, quiet] of [[false, true], [true, true], [true, false], [false, false]]) {
    assert.deepEqual(await page.evaluate(([input, output]) => {
      muteVoice(input, output);
      return [sender.track.enabled, playback.gain.value === 0];
    }, [micOff, quiet]), [!micOff, quiet]);
  }
  await page.evaluate(() => {
    muteVoice(true, true);
    window.secondTrack = unplug();
  });
  assert.ok(await page.evaluate(() => mic.getAudioTracks()[0] === secondTrack && !sender.track.enabled));
  await page.evaluate(() => muteVoice(false, true));
  await page.waitForFunction(() => mic.getAudioTracks()[0] !== secondTrack && sender.track.enabled);
  assert.ok(await page.evaluate(() => playback.gain.value === 0));
  await page.evaluate(n => waitForAudio(n + 24), after);
  await page.evaluate(() => muteVoice(true, false));
  await page.evaluate(() => echo.send(JSON.stringify({
    type: "output_transcript.added", item: { id: "1", text: "Synthetic caption" },
  })));
  await page.waitForFunction(() => events.includes("output"));
  assert.ok(await page.evaluate(() => pc === firstPeer && pc.connectionState === "connected" &&
    events.filter(name => name === "offer").length === 1 && !events.includes("failed")));
  assert.ok(await page.evaluate(() => {
    const track = sender.track;
    closeVoice();
    remote.close();
    sink.srcObject = null;
    source.close();
    return track.readyState === "ended" && pc.connectionState === "closed";
  }));
});
