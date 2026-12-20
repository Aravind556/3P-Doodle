import type { MaskGrid } from './mask';

/**
 * Lets SAM2 improve an earlier answer instead of starting over: the previous mask is turned into an
 * extra layer that is added to the photo's embedding. SAM2 does this inside its prompt encoder, but the
 * ONNX export we use leaves the mask input out, so this is that part of it (three small convolutions).
 *
 * Weights: `prompt_encoder.mask_embed` and `no_mask_embed` of facebook/sam2.1-hiera-small (Apache-2.0).
 * They belong to exactly that model; another SAM2 size needs its own.
 */
const GRID = 256;              // side of the masks SAM2 takes and returns
const CHANNELS = 256;          // of the embedding, which is a quarter as wide: 64x64
const MAX_SCORE = 32;          // SAM2 clamps its mask scores to this before reusing them
const NORM_EPSILON = 1e-6;

export class MaskPrompt {
    private offset = 0;
    private readonly weights: Float32Array;
    private readonly steps: ((input: Float32Array) => Float32Array)[];
    private readonly noMask: Float32Array;

    constructor(weights: Float32Array) {
        this.weights = weights;
        this.steps = [
            this.convolution(1, 4, 2, GRID), this.normalization(4), gelu,
            this.convolution(4, 16, 2, GRID / 2), this.normalization(16), gelu,
            this.convolution(16, CHANNELS, 1, GRID / 4),
        ];
        this.noMask = this.take(CHANNELS);
        if (this.offset !== weights.length) throw new Error('These are not the weights of the mask prompt');
    }

    /** The embedding to use in place of `embedding` (256 x 64 x 64), so that the next answer builds on `previous`. */
    apply(embedding: Float32Array, previous: MaskGrid): Float32Array {
        const layer = this.steps.reduce<Float32Array>(
            (values, step) => step(values), previous.data.map((v) => Math.max(-MAX_SCORE, Math.min(MAX_SCORE, v))));
        const cells = layer.length / CHANNELS;
        // The decoder itself adds `noMask`, its stand-in for "no previous mask": take that out again.
        return layer.map((v, i) => embedding[i] + v - this.noMask[Math.floor(i / cells)]);
    }

    private take(count: number): Float32Array {
        this.offset += count;
        return this.weights.subarray(this.offset - count, this.offset);
    }

    /** A convolution whose stride equals its kernel size, so every input cell is used once. */
    private convolution(inputs: number, outputs: number, kernel: number, inputSide: number) {
        const weight = this.take(outputs * inputs * kernel * kernel);
        const bias = this.take(outputs);
        const side = inputSide / kernel;
        return (input: Float32Array) => {
            const output = new Float32Array(outputs * side * side);
            let w = 0;
            for (let o = 0; o < outputs; o++) {
                const plane = output.subarray(o * side * side, (o + 1) * side * side).fill(bias[o]);
                for (let i = 0; i < inputs; i++) {
                    for (let ky = 0; ky < kernel; ky++) {
                        for (let kx = 0; kx < kernel; kx++, w++) {
                            const factor = weight[w];
                            for (let y = 0; y < side; y++) {
                                const row = (i * inputSide + y * kernel + ky) * inputSide + kx;
                                for (let x = 0; x < side; x++) plane[y * side + x] += factor * input[row + x * kernel];
                            }
                        }
                    }
                }
            }
            return output;
        };
    }

    /** Layer normalization over the channels of each cell. */
    private normalization(channels: number) {
        const scale = this.take(channels);
        const shift = this.take(channels);
        return (input: Float32Array) => {
            const output = new Float32Array(input.length);
            const cells = input.length / channels;
            for (let cell = 0; cell < cells; cell++) {
                let mean = 0;
                for (let c = 0; c < channels; c++) mean += input[c * cells + cell] / channels;
                let variance = 0;
                for (let c = 0; c < channels; c++) variance += (input[c * cells + cell] - mean) ** 2 / channels;
                const factor = 1 / Math.sqrt(variance + NORM_EPSILON);
                for (let c = 0; c < channels; c++) output[c * cells + cell] = (input[c * cells + cell] - mean) * factor * scale[c] + shift[c];
            }
            return output;
        };
    }
}

const gelu = (input: Float32Array) => input.map((v) => 0.5 * v * (1 + erf(v / Math.SQRT2)));

/** Abramowitz & Stegun 7.1.26; off by at most 1.5e-7. */
function erf(x: number): number {
    const t = 1 / (1 + 0.3275911 * Math.abs(x));
    const tail = ((((1.061405429 * t - 1.453152027) * t + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * Math.exp(-x * x);
    return x < 0 ? tail - 1 : 1 - tail;
}
