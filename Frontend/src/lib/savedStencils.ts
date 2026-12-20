import { apiRequest } from './api';
import { MAX_STENCIL_POINTS, MAX_STENCIL_STROKES, toBoardStrokes } from './stencil';
import type { SketchResult } from './stencil';
import { drawStroke } from './strokeRenderer';

/** A stencil in the user's list. The lines themselves are only loaded when one is chosen. */
export interface SavedStencil { id: string; preview: string; createdAt: number }
export interface SavedStencilList { stencils: SavedStencil[]; max: number }

const PREVIEW_SIDE = 240; // px

// Saving continues in the background while the board opens, so the list waits for it.
let saving: Promise<unknown> = Promise.resolve();

/** `mask` is a PNG data URL of the sketch's shape: white = the subject, black = the rest. */
export function saveStencil(token: string, sketch: SketchResult, mask: string): Promise<SavedStencil> {
    const request = apiRequest<SavedStencil>('/stencils', {
        method: 'POST', token, body: { ...withinLimits(sketch), mask, preview: paintPreview(sketch) },
    });
    saving = request.catch(() => undefined);
    return request;
}

export async function listStencils(token: string, signal?: AbortSignal): Promise<SavedStencilList> {
    await saving;
    return apiRequest<SavedStencilList>('/stencils', { token, signal });
}

/** `mask` is null for stencils saved before masks were kept. */
export function loadStencil(token: string, id: string): Promise<{ sketch: SketchResult; mask: string | null }> {
    return apiRequest(`/stencils/${id}`, { token });
}

export function deleteStencil(token: string, id: string): Promise<void> {
    return apiRequest<void>(`/stencils/${id}`, { method: 'DELETE', token });
}

/** The server takes no more than a board can hold. Lines come longest first, so the smallest go. */
function withinLimits(sketch: SketchResult): SketchResult {
    let points = 0;
    const strokes = sketch.strokes.slice(0, MAX_STENCIL_STROKES).filter((s) => {
        if (points + s.points.length > MAX_STENCIL_POINTS) return false;
        points += s.points.length;
        return true;
    }).map(({ points: line, thickness, opacity }) => ({ points: line, thickness, opacity }));
    return { width: sketch.width, height: sketch.height, strokes };
}

function paintPreview(sketch: SketchResult): string {
    const scale = PREVIEW_SIDE / Math.max(sketch.width, sketch.height);
    const width = sketch.width * scale;
    const height = sketch.height * scale;
    const canvas = document.createElement('canvas');
    canvas.width = Math.max(1, Math.round(width));
    canvas.height = Math.max(1, Math.round(height));
    const ctx = canvas.getContext('2d')!;
    toBoardStrokes(sketch, { x: 0, y: 0, width, height }, 'st-0', '').forEach((s) => drawStroke(ctx, s));
    return canvas.toDataURL('image/png');
}
