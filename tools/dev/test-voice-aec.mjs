import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { runInNewContext } from "node:vm";

// Synthetic acoustic path only. These are not handset, recognition or user trials.
const root = new URL("../../apps/android/app/src/main/assets/voice_aec/", import.meta.url);
const source = readFileSync(new URL("index.js", root));
const wasm = readFileSync(new URL("webrtc-audio-processing.wasm", root));
// Upstream: @ai-ecoverse/wasm-webrtc-audio-processing@2.1.0-2 (index.js and dist/*.wasm).
// npm integrity: sha512-c9BmTi6ibp8CRPEnPfDwVbh5zkpW2urSpxzeS8c5jhgJXrO8Tx3hQ9TaGwSbprAjdhJAmQTPXTZzlbo4OLRrWg==
const digest = data => createHash("sha256").update(data).digest("hex");
assert.equal(digest(source), "6dc18ec3d4e7c03229462717e788ab511cf4a280e5aa76b22cf708424affa00c");
assert.equal(digest(wasm), "3f3e9317a226a11053db4ef8899e08b632e04bfb35cba6fe08f32e7a387f95e7");
const { instantiate } = await import("data:text/javascript;base64," + source.toString("base64"));
const api = instantiate(wasm);
const hz = 48000;

// Drive the same three inputs and 128-sample render quantum as the Android WebView.
function runWorklet(mic, speaker, remote) {
    const events = [];
    let Processor;
    const host = {
        sampleRate: hz, currentTime: 0, currentFrame: 0, Float32Array, instantiate,
        AudioWorkletProcessor: class {
            port = { postMessage: data => events.push({ ...data, at: host.currentTime }) };
        },
        registerProcessor(name, implementation) {
            assert.equal(name, "voice-aec");
            Processor = implementation;
        }
    };
    runInNewContext(readFileSync(new URL("processor.js", root), "utf8"), host);
    const processor = new Processor({ processorOptions: { module: new WebAssembly.Module(wasm) } });
    const samples = new Float32Array(mic.length);
    try {
        for (let i = 0; i < mic.length; i += 128) {
            host.currentTime = i / hz;
            host.currentFrame = i;
            const input = [mic, speaker, remote].map(track => track ? [track.subarray(i, i + 128)] : []);
            assert.equal(processor.process(input, [[samples.subarray(i, i + 128)]]), true);
        }
        const stats = processor.aec.stats();
        assert.equal(stats.errors + stats.nonFiniteSamples + stats.referenceDropped + stats.referenceShort, 0);
        return { events, clean: samples.subarray(processor.aec.latencySamples) };
    } finally {
        processor.aec.destroy();
    }
}

function signal(size, seed) {
    const data = new Float32Array(size);
    let v = 0;
    for (let i = 0; i < size; i++) {
        seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0;
        v = v * 0.85 + (seed / 2 ** 32 - 0.5) * 0.22;
        data[i] = v * (0.65 + 0.35 * Math.sin(i / 2200));
    }
    return data;
}

test("early local readout with a digitally silent microphone is not an interruption", () => {
    const mic = new Float32Array(128 * 384);
    const readout = mic.map((_, i) => 0.125 * Math.sin(2 * Math.PI * 550 * i / hz));
    const { events } = runWorklet(mic, readout);
    assert.deepEqual(events.filter(event => event.voice), []);
});

function rms(data) {
    return Math.sqrt(data.reduce((sum, x) => sum + x*x, 0) / data.length);
}

// Energy alone could be leftover far-end audio. Verify the near-end waveform too.
function similarity(output, original) {
    const dot = output.reduce((sum, sample, i) => sum + sample * original[i], 0);
    return dot / (output.length * rms(output) * rms(original));
}

test("only a local utterance with input text qualifies for direct delegation", () => {
    const html = readFileSync(new URL("../../res/raw/codex_realtime.html", root), "utf8");
    let now = 0;
    const signals = [];
    const scope = {
        performance: { now: () => now }, send: name => signals.push(name),
        paused: false, remoteSpeech: false, localSpeech: false, resultAudio: null,
        playback: { gain: { value: 1 } }
    };
    runInNewContext(html.slice(html.indexOf("let nearStart"), html.indexOf("function endResult")), scope);
    const far = signal(6 * hz, 820);
    far.fill(0, 3 * hz);
    const mic = new Float32Array(far.length);
    for (let i = 0; i < far.length; i++) mic[i] = 0.4 * (far[i - 3456] || 0);
    mic.set(signal(hz / 2, 611), 4 * hz);
    const { events } = runWorklet(mic, far, far);
    for (const event of events) {
        if (now < 3800 && event.at >= 3.8) {
            now = 3800;
            scope.noteSpokenInput("echo", "during-playout", true);
            assert.deepEqual(signals, []);
        }
        now = event.at * 1000;
        scope.localSpeech = event.voice;
        scope.remoteSpeech = event.remote;
        scope.observeNearEnd();
    }
    assert.ok(now > 4000);
    assert.deepEqual(signals, ["input_pending"]);
    now = 6000;
    scope.noteSpokenInput("hello", "near-end", true);
    scope.noteSpokenInput("hello", "near-end", true);
    assert.deepEqual(signals, ["input_pending", "spoken_input", "project_final"]);
});

for (const localReadout of [true, false]) {
    test("worklet keeps both near-end onsets during " + (localReadout ? "task readout" : "remote reply"), () => {
        const speaker = signal(8 * hz, 410);
        speaker.fill(0, 6 * hz);
        const remote = localReadout ? undefined : speaker.slice();
        const mic = new Float32Array(speaker.length);
        const lag = 72 * 48;
        for (let i = 0; i < mic.length; i++) {
            if (i >= 3 * hz) speaker[i] *= 0.35;
            mic[i] = 0.45 * (speaker[i - lag] || 0) + 0.12 * (speaker[i - lag - 420] || 0);
        }
        const near = signal(14400, 811);
        const starts = [4 * hz, 4.5 * hz, 6 * hz];
        for (const start of starts)
            for (let i = 0; i < near.length; i++) mic[start + i] += near[i];
        const { clean, events } = runWorklet(mic, speaker, remote);
        assert.equal(events.some(event => event.remote), !localReadout);
        assert.ok(!events.at(-1)?.remote);
        assert.ok(events.some(event => event.voice && event.at >= 4 && event.at < 4.3));
        for (const start of starts) {
            const onset = clean.subarray(start, start + 3840);
            assert.ok(similarity(onset, near.subarray(0, onset.length)) > 0.5);
            assert.ok(similarity(clean.subarray(start, start + near.length), near) > 0.6);
        }
        assert.ok(rms(clean.subarray(2 * hz, 3 * hz)) < rms(mic.subarray(2 * hz, 3 * hz)) / 4);
        assert.ok(rms(clean.subarray(7 * hz)) < 0.0001);
    });
}

for (const delay of [30, 72, 160]) {
    test("echo alone never interrupts task readout or starts speech in the next 10 s at " + delay + " ms", () => {
        const speaker = signal(13 * hz, 410);
        speaker.fill(0, 3 * hz);
        const mic = new Float32Array(speaker.length);
        const lag = delay * 48;
        for (let i = lag; i < mic.length; i++)
            mic[i] = 0.45 * speaker[i - lag] + 0.12 * (speaker[i - lag - 420] || 0);
        const { events, clean } = runWorklet(mic, speaker);
        assert.deepEqual(events.filter(event => event.voice), []);
        assert.ok(rms(clean.subarray(4 * hz)) < 0.0001);
    });
}

for (const delay of [30, 90, 160]) {
    test("full duplex: delayed echo, overlapping repeated signal and tail at " + delay + " ms", () => {
        const echo = api.create({ sampleRate: hz, noiseSuppression: "low" });
        try {
            const reference = signal(7 * hz, 120);
            reference.fill(0, 6 * hz);
            const mic = new Float32Array(reference.length);
            const lag = delay * 48;
            for (let i = lag; i < mic.length; i++) {
                mic[i] = 0.42 * reference[i-lag] + 0.15 * (reference[i-lag-320] || 0);
            }
            const near = signal(hz / 3, 993);
            const starts = [4 * hz, 4.5 * hz, 6 * hz];
            for (const start of starts) {
                for (let i = 0; i < near.length; i++) mic[start+i] += near[i];
            }
            const result = new Float32Array(mic.length);
            for (let i = 0; i < mic.length; i += 128) {
                echo.cancel(mic.subarray(i,i+128), reference.subarray(i,i+128), result.subarray(i,i+128));
            }
            const clean = result.subarray(echo.latencySamples);
            const reduction = 20 * Math.log10(rms(mic.subarray(2*hz,4*hz)) / rms(clean.subarray(2*hz,4*hz)));
            assert.ok(reduction > 12, "insufficient echo attenuation: " + reduction);
            for (const start of starts) {
                // The first 80 ms, not just the middle of the overlapping utterance, must survive.
                const onset = clean.subarray(start, start + 3840);
                assert.ok(rms(onset) > rms(near.subarray(0,3840)) * 0.15);
                const speech = clean.subarray(start, start + near.length);
                assert.ok(rms(speech) > rms(near) * 0.3);
                const opening = similarity(onset, near.subarray(0, onset.length));
                const full = similarity(speech, near);
                assert.ok(opening > 0.5 && full > 0.6, "near-end correlation: " + [start / hz, opening, full]);
            }
            assert.equal(echo.stats().errors, 0);
            console.log("synthetic echo reduction after convergence (dB):", reduction.toFixed(1));
        } finally { echo.destroy(); }
    });
}
