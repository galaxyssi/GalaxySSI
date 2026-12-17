// The reference is the post-gain speaker signal, not the unattenuated remote stream.
class VoiceEchoProcessor extends AudioWorkletProcessor {
    constructor(options) {
        super();
        this.aec = instantiate(options.processorOptions.module).create({
            sampleRate, noiseSuppression: "low", vad: 2
        });
        this.voice = false;
        this.inputUntil = 0;
        this.remote = false;
        this.remoteUntil = 0;
    }

    process(inputs, outputs) {
        const output = outputs[0][0];
        const mic = inputs[0][0];
        // AEC adaptation can flag speech even on a disconnected, all-zero input.
        // Cover its buffered frames without imposing a minimum level on soft speech.
        if (mic) {
            for (let i = 0; i < mic.length; i++) {
                if (mic[i] !== 0) {
                    this.inputUntil = currentTime + 0.2;
                    break;
                }
            }
        }
        if (this.quiet?.length !== output.length) this.quiet = new Float32Array(output.length);
        this.aec.cancel(mic || this.quiet, inputs[1][0] || this.quiet, output);
        // Input 2 excludes our own task readout, unlike the echo reference.
        const peer = inputs[2]?.[0];
        if (peer) {
            let energy = 0;
            for (let i = 0; i < peer.length; i++) energy += peer[i] * peer[i];
            if (energy > 0.00001 * peer.length) this.remoteUntil = currentTime + 0.2;
        }
        if (currentFrame % 512 === 0) {
            const voice = currentTime < this.inputUntil && this.aec.stats().voice === true;
            const remote = currentTime < this.remoteUntil;
            if (voice !== this.voice || remote !== this.remote) {
                this.voice = voice;
                this.remote = remote;
                this.port.postMessage({ voice, remote });
            }
        }
        return true;
    }
}
registerProcessor("voice-aec", VoiceEchoProcessor);
