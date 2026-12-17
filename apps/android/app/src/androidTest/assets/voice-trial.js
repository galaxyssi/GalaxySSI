// Opt-in instrumentation only. No samples, transcripts or identifiers leave this page.
(() => {
    if (meeting || ended || !inputNode || !canceller || !channel || window.voiceTrial) return false;
    const started = context.currentTime;
    const records = [];
    const source = inputNode;
    const capture = mic.getAudioTracks()[0];
    const track = sender.track;
    const gain = playback.gain.value;
    const live = channel.readyState === "open";
    let interrupted = false;
    function checkSetup() {
        if (interrupted) return;
        if (!capture || capture !== mic.getAudioTracks()[0] || capture.readyState !== "live" ||
            capture.muted || !capture.enabled || !track || !track.enabled || track.readyState !== "live" || track !== sender.track ||
            !gain || gain !== playback.gain.value || paused || context.state !== "running" ||
            (live && channel.readyState !== "open") || inputNode !== source) {
            interrupted = true;
            mark("setup_changed");
        }
    }
    let dropped = 0, closed = false;
    function mark(name, at = context.currentTime) {
        if (closed) return;
        if (records.length < 2048) records.push([Math.round((at - started) * 1000), name]);
        else dropped++;
    }
    const types = new Map([
        ["input_audio_buffer.speech_started", "server_vad_on"],
        ["input_audio_buffer.speech_stopped", "server_vad_off"],
        ["input_audio_buffer.committed", "server_audio_commit"],
        ["conversation.item.input_audio_transcription.completed", "input_final"],
        ["conversation.item.input_audio_transcription.failed", "input_failed"],
        ["input_transcript.added", "input_caption"],
        ["output_transcript.added", "output_caption"],
        ["response.output_audio_transcript.done", "output_final"],
        ["response.audio_transcript.done", "output_final"],
        ["response.created", "reply_created"],
        ["response.done", "reply_ended"]
    ]);
    const inputs = new Map();
    function message(e) {
        try {
            const event = JSON.parse(e.data);
            const final = event?.type === "conversation.item.input_audio_transcription.completed" ||
                (event?.type === "input_transcript.added" && event.item?.status === "completed");
            const name = final ? "input_final" : types.get(event?.type);
            if (!name) return;
            mark(name);
            if (!(name.startsWith("input_") || name.startsWith("server_"))) return;
            const id = event.item_id || event.item?.id;
            if (typeof id !== "string" || !id || id.length > 256) return;
            const input = inputs.get(id) || { first:context.currentTime };
            if (!inputs.has(id) && inputs.size >= 256) { dropped++; return; }
            inputs.set(id, input);
            if (name === "server_audio_commit") input.committed = true;
            const text = event.transcript ?? event.item?.text;
            if (final && typeof text === "string" && text.trim()) input.final = true;
            // Date each pair at first observation so an old, late final is not a new interruption.
            if (input.committed && input.final && !input.paired) {
                input.paired = true;
                mark("input_pair", input.first);
            }
        } catch { /* Non-JSON events do not establish a receipt. */ }
    }
    let voice = localSpeech, remote = remoteSpeech;
    function activity({ data }) {
        if (voice !== data.voice) mark(data.voice ? "local_vad_on" : "local_vad_off");
        if (remote !== data.remote) mark(data.remote ? "remote_on" : "remote_off");
        voice = data.voice;
        remote = data.remote;
    }
    channel.addEventListener("message", message);
    canceller.port.addEventListener("message", activity);
    const watch = setInterval(checkSetup, 200);
    mark("start");
    window.voiceTrial = { ready: false, stop() {
        clearInterval(watch);
        checkSetup();
        mark("end");
        closed = true;
        inputs.clear();
        channel.removeEventListener("message", message);
        canceller.port.removeEventListener("message", activity);
        if (this.tap) {
            for (const node of [source, canceller, playback]) {
                try { node.disconnect(this.tap); } catch { /* Capture device already replaced. */ }
            }
            this.tap.port.onmessage = null;
            this.tap.port.postMessage("stop");
            this.tap.disconnect();
        }
        delete window.voiceTrial;
        return { records, dropped, live, gain:Math.round(gain * 10000),
            complete: this.ready && !ended && !interrupted && !dropped };
    }};
    const trial = window.voiceTrial;
    // A silent parallel sink, never inserted in the encoder or playout path.
    const code = `registerProcessor("trial-edges", class extends AudioWorkletProcessor {
        constructor() {
            super();
            this.port.onmessage = () => { this.closed = true; };
        }
        levels = [0, 0, 0];
        until = [0, 0, 0];
        process(inputs) {
            if (this.closed) return false;
            for (let n = 0; n < 3; n++) {
                const samples = inputs[n][0];
                let sum = 0;
                if (samples) for (let i = 0; i < samples.length; i++) sum += samples[i] ** 2;
                if (samples && sum > samples.length * 0.00001) this.until[n] = currentTime + 0.05;
                const on = Number(this.until[n] > currentTime);
                if (this.levels[n] !== on) {
                    this.levels[n] = on;
                    this.port.postMessage([n, on, currentTime]);
                }
            }
            return true;
        }
    });`;
    if (!window.trialModule) {
        const url = URL.createObjectURL(new Blob([code], { type: "text/javascript" }));
        window.trialModule = context.audioWorklet.addModule(url).finally(() => URL.revokeObjectURL(url));
    }
    window.trialModule.then(() => {
        if (closed || ended) return;
        const tap = trial.tap = new AudioWorkletNode(context, "trial-edges", {
            numberOfInputs: 3, numberOfOutputs: 1, outputChannelCount: [1]
        });
        tap.onprocessorerror = () => { trial.ready = false; };
        tap.port.onmessage = ({ data: [i, on, time] }) =>
            mark(["mic", "aec", "playback"][i] + (on ? "_on" : "_off"), time);
        [source, canceller, playback].forEach((node, i) => node.connect(tap, 0, i));
        tap.connect(context.destination);
        trial.ready = true;
        mark("ready");
    }).catch(() => { trial.ready = false; });
    return true;
})();
