const assert = require("node:assert/strict");
const path = require("node:path");
const test = require("node:test");
const { chromium } = require("playwright");

test("Android chat replaces an ended microphone on the existing WebRTC connection", async (t) => {
  const browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_EXECUTABLE || undefined,
    args: ["--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream", "--mute-audio"],
  });
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.setDefaultTimeout(10000);
  const url = "https://codex-voice.galaxyssi.invalid/call";
  const html = path.resolve(__dirname, "../../apps/android/app/src/main/res/raw/codex_realtime.html");
  await page.route("**/*", route => route.request().url() === url
    ? route.fulfill({ path: html, contentType: "text/html" }) : route.abort());
  await page.addInitScript(() => {
    window.events = [];
    window.GalaxyVoice = { event: name => events.push(name) };
  });
  await page.goto(url);
  await page.waitForFunction(() => events.includes("offer") && pc.iceGatheringState === "complete");
  await page.evaluate(async () => {
    window.remote = new RTCPeerConnection();
    remote.ondatachannel = e => { window.echo = e.channel; };
    await remote.setRemoteDescription(pc.localDescription);
    await remote.setLocalDescription(await remote.createAnswer());
    window.waitForAudio = async total => {
      for (let i = 0; i < 100; i++) {
        const stats = await remote.getStats();
        const count = Array.from(stats.values()).filter(s => s.type === "inbound-rtp")
          .reduce((n, s) => n + s.packetsReceived, 0);
        if (count >= total) return count;
        await new Promise(resolve => setTimeout(resolve, 80));
      }
      throw Error("Missing inbound RTP after changing microphone");
    };
    // MediaStreamTrack.stop() alone does not fire the hardware-removal event.
    window.unplug = () => {
      const track = sender.track;
      track.stop();
      track.dispatchEvent(new Event("ended"));
      return track;
    };
  });
  await page.waitForFunction(() => remote.iceGatheringState === "complete");
  await page.evaluate(() => voiceAnswer(remote.localDescription.sdp));
  await page.waitForFunction(() => events.includes("connected") && !!window.echo);
  const before = await page.evaluate(async () => {
    window.firstPeer = pc;
    const count = await waitForAudio(12);
    window.firstTrack = unplug();
    return count;
  });
  await page.waitForFunction(() => sender.track !== firstTrack && sender.track.readyState === "live");
  const after = await page.evaluate(n => waitForAudio(n + 24), before);
  for (const [micOff, quiet] of [[false, true], [true, true], [true, false], [false, false]]) {
    assert.deepEqual(await page.evaluate(([input, output]) => {
      muteVoice(input, output);
      return [sender.track.enabled, audio.muted];
    }, [micOff, quiet]), [!micOff, quiet]);
  }
  await page.evaluate(() => {
    muteVoice(true, true);
    window.secondTrack = unplug();
  });
  assert.ok(await page.evaluate(() => sender.track === secondTrack && !sender.track.enabled));
  await page.evaluate(() => muteVoice(false, true));
  await page.waitForFunction(() => sender.track !== secondTrack && sender.track.enabled);
  assert.ok(await page.evaluate(() => audio.muted));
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
    return track.readyState === "ended" && pc.connectionState === "closed";
  }));
});
