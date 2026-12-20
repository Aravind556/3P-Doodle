/// <reference lib="webworker" />
import { AutoProcessor, RawImage, Sam2Model, Tensor } from '@huggingface/transformers';
import type { Processor, ProgressInfo } from '@huggingface/transformers';
import { MaskPrompt } from './maskPrompt';
import type { Prompt, Sam2Request, Sam2Response } from './sam2';

// SAM2.1 hiera-small, exported to ONNX (56-92 MB, depending on the precision). Weights are downloaded once and kept in the browser's cache.
const MODEL_ID = 'onnx-community/sam2.1-hiera-small-ONNX'; // sam2MaskPrompt.bin belongs to this model
const INPUT_SIZE = 1024; // the model sees every photo stretched to 1024x1024
const LAST_EMBEDDING = 'image_embeddings.2'; // the one the decoder adds a previous mask to

type Device = 'webgpu' | 'wasm';
type Embeddings = Record<string, Tensor>;

let device: Device = 'wasm';
let model: Sam2Model;
let processor: Processor;
let maskPrompt: MaskPrompt;
let embeddings: Embeddings | null = null;

const reply = (message: Sam2Response, transfer: Transferable[] = []) => self.postMessage(message, { transfer });

async function pickDevice(): Promise<{ device: Device; dtype: 'fp16' | 'q4' | 'q8' }> {
    const gpu = (navigator as Navigator & { gpu?: { requestAdapter(): Promise<{ features: Set<string> } | null> } }).gpu;
    const adapter = await gpu?.requestAdapter().catch(() => null);
    if (!adapter) return { device: 'wasm', dtype: 'q8' };
    return { device: 'webgpu', dtype: adapter.features.has('shader-f16') ? 'fp16' : 'q4' };
}

async function loadModel(choice: { device: Device; dtype: 'fp16' | 'q4' | 'q8' }) {
    const files = new Map<string, { loaded: number; total: number }>();
    device = choice.device;
    model = await Sam2Model.from_pretrained(MODEL_ID, {
        ...choice,
        progress_callback: (info: ProgressInfo) => {
            if (info.status !== 'progress') return;
            files.set(info.file, { loaded: info.loaded, total: info.total });
            let loaded = 0, total = 0;
            files.forEach((f) => { loaded += f.loaded; total += f.total; });
            // Small files are announced first; wait for the big one or the percentage jumps back.
            if (total > 20_000_000) reply({ type: 'progress', loaded, total });
        },
    }) as Sam2Model;
}

async function loadMaskPrompt() {
    const response = await fetch(new URL('./sam2MaskPrompt.bin', import.meta.url));
    if (!response.ok) throw new Error(`The mask prompt could not be loaded (${response.status})`);
    maskPrompt = new MaskPrompt(new Float32Array(await response.arrayBuffer()));
}

async function load() {
    await loadMaskPrompt();
    processor = await AutoProcessor.from_pretrained(MODEL_ID);
    const choice = await pickDevice();
    try {
        await loadModel(choice);
    } catch (e) {
        if (choice.device === 'wasm') throw e;
        console.warn('SAM2 could not start on WebGPU, using the CPU instead', e);
        await loadModel({ device: 'wasm', dtype: 'q8' });
    }
    reply({ type: 'ready', device });
}

/** The slow part, run once per photo. */
async function encode(id: number, image: ImageData) {
    const raw = new RawImage(new Uint8ClampedArray(image.data), image.width, image.height, 4);
    const { pixel_values } = await processor(raw);
    const run = () => model.get_image_embeddings({ pixel_values }) as Promise<Embeddings>;
    let next: Embeddings;
    try {
        next = await run();
    } catch (e) {
        if (device === 'wasm') throw e;
        console.warn('SAM2 failed on WebGPU, using the CPU instead', e);
        await loadModel({ device: 'wasm', dtype: 'q8' });
        next = await run();
    }
    if (embeddings) Object.values(embeddings).forEach((t) => t.dispose());
    embeddings = next;
    reply({ type: 'encoded', id });
}

/** The fast part, run for every click or box. selection.ts chooses between the answers. */
async function segment(id: number, { points, box, previous }: Prompt) {
    if (!embeddings) throw new Error('No photo has been prepared');
    const inputs: Record<string, Tensor> = { ...embeddings };
    if (points.length > 0) {
        const coordinates = Float32Array.from(points.flatMap((p) => [p.x * INPUT_SIZE, p.y * INPUT_SIZE]));
        inputs.input_points = new Tensor('float32', coordinates, [1, 1, points.length, 2]);
        inputs.input_labels = new Tensor('int64', BigInt64Array.from(points, (p) => (p.keep ? 1n : 0n)), [1, 1, points.length]);
    }
    if (box) {
        const corners = Float32Array.of(box.left, box.top, box.right, box.bottom).map((v) => v * INPUT_SIZE);
        inputs.input_boxes = new Tensor('float32', corners, [1, 1, 4]);
    }
    if (previous) {
        const embedding = embeddings[LAST_EMBEDDING];
        inputs[LAST_EMBEDDING] = new Tensor('float32', maskPrompt.apply(embedding.data as Float32Array, previous), embedding.dims);
    }
    const output = await model(inputs);
    const [height, width] = output.pred_masks.dims.slice(-2) as [number, number];
    const size = width * height;
    const masks = output.pred_masks.data as Float32Array;
    const candidates = Array.from(output.iou_scores.data as Float32Array, (score, i) => (
        { score, mask: { data: masks.slice(i * size, (i + 1) * size), width, height } }));
    reply({ type: 'masks', id, candidates }, candidates.map((c) => c.mask.data.buffer));
}

// One request at a time: the model cannot run two at once.
let work: Promise<void> = Promise.resolve();
self.onmessage = (event: MessageEvent<Sam2Request>) => {
    const request = event.data;
    work = work.then(async () => {
        try {
            if (request.type === 'load') await load();
            else if (request.type === 'encode') await encode(request.id, request.image);
            else await segment(request.id, request.prompt);
        } catch (e) {
            console.error(`SAM2 ${request.type} failed`, e);
            reply({ type: 'error', id: request.type === 'load' ? null : request.id });
        }
    });
};
