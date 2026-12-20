/// <reference lib="webworker" />
import { AutoProcessor, RawImage, Sam2Model, Tensor } from '@huggingface/transformers';
import type { Processor, ProgressInfo } from '@huggingface/transformers';
import type { Sam2Request, Sam2Response } from './sam2';

// SAM2.1 hiera-small, exported to ONNX (56-92 MB, depending on the precision). Weights are downloaded once and kept in the browser's cache.
const MODEL_ID = 'onnx-community/sam2.1-hiera-small-ONNX';
const INPUT_SIZE = 1024; // the model sees every photo stretched to 1024x1024
const CLEAR_POINTS = 3;  // from this many clicks on, the model's own ranking of its answers is reliable

type Device = 'webgpu' | 'wasm';
type Embeddings = Record<string, Tensor>;

let device: Device = 'wasm';
let model: Sam2Model;
let processor: Processor;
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

async function load() {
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

/** The fast part, run for every click. */
async function segment(id: number, points: { x: number; y: number; keep: boolean }[]) {
    if (!embeddings) throw new Error('No photo has been prepared');
    const coordinates = Float32Array.from(points.flatMap((p) => [p.x * INPUT_SIZE, p.y * INPUT_SIZE]));
    const labels = BigInt64Array.from(points, (p) => (p.keep ? 1n : 0n));
    const output = await model({
        ...embeddings,
        input_points: new Tensor('float32', coordinates, [1, 1, points.length, 2]),
        input_labels: new Tensor('int64', labels, [1, 1, points.length]),
    });
    // Three candidate masks come back, e.g. a shirt, a person's upper body and the whole person. After one
    // or two clicks the model's favourite is often only a part, so take the largest: on 71 objects from
    // COCO that cut the bad selections (IoU < 0.5) of a first click from 44% to 17%.
    const [height, width] = output.pred_masks.dims.slice(-2) as [number, number];
    const size = width * height;
    const masks = output.pred_masks.data as Float32Array;
    const scores = Array.from(output.iou_scores.data as Float32Array);
    const ranking = points.length < CLEAR_POINTS
        ? scores.map((_, i) => masks.subarray(i * size, (i + 1) * size).reduce((n, v) => n + (v > 0 ? 1 : 0), 0))
        : scores;
    const best = ranking.indexOf(Math.max(...ranking));
    const data = masks.slice(best * size, (best + 1) * size);
    reply({ type: 'mask', id, mask: { data, width, height } }, [data.buffer]);
}

// One request at a time: the model cannot run two at once.
let work: Promise<void> = Promise.resolve();
self.onmessage = (event: MessageEvent<Sam2Request>) => {
    const request = event.data;
    work = work.then(async () => {
        try {
            if (request.type === 'load') await load();
            else if (request.type === 'encode') await encode(request.id, request.image);
            else await segment(request.id, request.points);
        } catch (e) {
            console.error(`SAM2 ${request.type} failed`, e);
            reply({ type: 'error', id: request.type === 'load' ? null : request.id });
        }
    });
};
