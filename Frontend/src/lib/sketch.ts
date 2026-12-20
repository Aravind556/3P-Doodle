import { ApiError } from './api';
import type { SketchResult } from './stencil';

/** Base URL of the sketch server. A trailing slash or an already included /sketch is fine too. */
const SKETCH_URL = ((import.meta.env.VITE_SKETCH_API_URL as string | undefined) || 'http://localhost:8000').replace(/(\/sketch)?\/*$/, '');

export type SketchResponse = { kind: 'strokes'; sketch: SketchResult } | { kind: 'image'; image: Blob };

/**
 * Sends the photo and its mask (same size, white = keep). The endpoint answers with JSON strokes,
 * which can go on the board, or with an image, which can only be shown and downloaded.
 */
export async function requestSketch(photo: Blob, mask: Blob, cutoff: number, signal: AbortSignal): Promise<SketchResponse> {
    const form = new FormData();
    form.append('photo', photo, 'photo.jpg');
    form.append('mask', mask, 'mask.png');
    const url = new URL(`${SKETCH_URL}/sketch`, window.location.href);
    url.searchParams.set('cutoff', String(cutoff));

    let res: Response;
    try {
        res = await fetch(url, { method: 'POST', body: form, signal });
    } catch (e) {
        if (e instanceof DOMException && e.name === 'AbortError') throw e;
        throw new ApiError(0, 'NETWORK', "Can't reach the sketch service. Check your connection and try again.");
    }
    if (!res.ok) {
        const retryAfter = Number(res.headers.get('Retry-After')) || undefined;
        throw new ApiError(res.status, res.status === 429 ? 'RATE_LIMITED' : 'SKETCH_FAILED', messageFor(res.status), retryAfter);
    }

    if ((res.headers.get('Content-Type') ?? '').startsWith('image/')) return { kind: 'image', image: await res.blob() };
    const sketch: unknown = await res.json().catch(() => null);
    if (!isSketchResult(sketch)) throw new ApiError(res.status, 'SKETCH_FAILED', 'The sketch service sent something unexpected. Please try again.');
    return { kind: 'strokes', sketch };
}

function messageFor(status: number): string {
    if (status === 413) return 'This photo is too large. Try a smaller one.';
    if (status === 400 || status === 422) return "The sketch service couldn't read this photo. Try another one.";
    return "The sketch couldn't be made right now. Please try again.";
}

function isSketchResult(value: unknown): value is SketchResult {
    const v = value as SketchResult | null;
    return !!v && v.width > 0 && v.height > 0 && Array.isArray(v.strokes)
        && v.strokes.every((s) => Array.isArray(s?.points) && Number.isFinite(s.thickness) && Number.isFinite(s.opacity)
            && s.points.every((p) => Number.isFinite(p?.x) && Number.isFinite(p?.y)));
}
