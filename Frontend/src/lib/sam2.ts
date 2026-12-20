import type { MaskGrid } from './mask';

/** A click on the photo, as fractions (0..1) of its width and height. */
export interface ClickPoint { x: number; y: number; keep: boolean }

/** A rectangle on the photo, in the same fractions. */
export interface Box { left: number; top: number; right: number; bottom: number }

/** One question to the model: clicks and/or a box that all describe the same object, and the mask to improve. */
export interface Prompt { points: ClickPoint[]; box?: Box; previous?: MaskGrid }

/** One of the model's three answers, with its own estimate (0..1) of how good it is. */
export interface Candidate { mask: MaskGrid; score: number }

export type Sam2Request =
    | { type: 'load' }
    | { type: 'encode'; id: number; image: ImageData }
    | { type: 'segment'; id: number; prompt: Prompt };

export type Sam2Response =
    | { type: 'progress'; loaded: number; total: number }
    | { type: 'ready'; device: 'webgpu' | 'wasm' }
    | { type: 'encoded'; id: number }
    | { type: 'masks'; id: number; candidates: Candidate[] }
    | { type: 'error'; id: number | null };

/** Runs SAM2 in a web worker, so the page stays responsive while it thinks. */
export class Sam2 {
    private readonly worker = new Worker(new URL('./sam2.worker.ts', import.meta.url), { type: 'module' });
    private readonly waiting = new Map<number, { resolve: (r: Sam2Response) => void; reject: (e: Error) => void }>();
    private nextId = 1;
    private load: { resolve: () => void; reject: (e: Error) => void } | null = null;
    private readonly onProgress: (fraction: number) => void;
    readonly ready: Promise<void>;

    constructor(onProgress: (fraction: number) => void) {
        this.onProgress = onProgress;
        this.ready = new Promise((resolve, reject) => { this.load = { resolve, reject }; });
        this.worker.onmessage = (e: MessageEvent<Sam2Response>) => this.receive(e.data);
        this.worker.onerror = () => this.load?.reject(new Error('The segmentation worker could not start'));
        this.post({ type: 'load' });
    }

    /** Prepares a photo; call once before segmenting it. */
    async encode(image: ImageData): Promise<void> {
        await this.request((id) => ({ type: 'encode', id, image }));
    }

    async segment(prompt: Prompt): Promise<Candidate[]> {
        const response = await this.request((id) => ({ type: 'segment', id, prompt }));
        if (response.type !== 'masks') throw new Error('Unexpected reply');
        return response.candidates;
    }

    dispose(): void {
        this.worker.terminate();
        this.waiting.clear();
    }

    private post(request: Sam2Request) {
        this.worker.postMessage(request);
    }

    private request(build: (id: number) => Sam2Request): Promise<Sam2Response> {
        const id = this.nextId++;
        return new Promise((resolve, reject) => {
            this.waiting.set(id, { resolve, reject });
            this.post(build(id));
        });
    }

    private receive(response: Sam2Response) {
        if (response.type === 'progress') { this.onProgress(response.total > 0 ? response.loaded / response.total : 0); return; }
        if (response.type === 'ready') { this.load?.resolve(); return; }
        if (response.type === 'error' && response.id === null) { this.load?.reject(new Error('The segmentation model could not be loaded')); return; }
        const id = response.id!;
        const waiter = this.waiting.get(id);
        this.waiting.delete(id);
        if (response.type === 'error') waiter?.reject(new Error('Segmentation failed'));
        else waiter?.resolve(response);
    }
}
