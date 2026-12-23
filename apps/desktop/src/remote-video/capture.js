"use strict";

window.displaySource?.start(async ({ source, sdp, fps, width, height, systemAudio }) => {
  let stream;
  try {
    const scale = Math.min(1, 2560 / Math.max(width, height), 1600 / Math.min(width, height));
    const maxWidth = Math.floor(width * scale), maxHeight = Math.floor(height * scale);
    stream = systemAudio ? await navigator.mediaDevices.getDisplayMedia({
      audio: true,
      video: { width: { max: maxWidth }, height: { max: maxHeight }, frameRate: { ideal: fps, max: fps } }
    }) : await navigator.mediaDevices.getUserMedia({
      audio: false,
      video: { mandatory: {
        chromeMediaSource: "desktop", chromeMediaSourceId: source,
        maxWidth, maxHeight, maxFrameRate: fps
      } }
    });
    const [track] = stream.getVideoTracks();
    const [audio] = stream.getAudioTracks();
    if (!track || Boolean(audio) !== Boolean(systemAudio)) throw new Error("Display media unavailable");
    window.displayPeer = await sendDisplay(sdp, track, fps, () => window.displaySource.ended(), audio,
      window.displaySource.stats);
    window.displaySource.answer(window.displayPeer.sdp);
  } catch (_) {
    stream?.getTracks().forEach(track => track.stop());
    window.displaySource.ended();
  }
});
