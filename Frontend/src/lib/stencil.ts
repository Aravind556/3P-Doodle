import type { Point, StrokeSnapshot } from './whiteboard';

/** One line of the endpoint's JSON response; coordinates are pixels of the image that was sent. */
export interface SketchStroke { points: Point[]; thickness: number; opacity: number }
export interface SketchResult { width: number; height: number; strokes: SketchStroke[] }

/** Where the stencil goes on the board, in world coordinates. */
export interface Rect { x: number; y: number; width: number; height: number }

const MIN_LENGTH = 3;              // board px; shorter lines are only specks
const SIMPLIFY_TOLERANCE = 0.4;    // board px a line may move when points are removed
const MAX_POINTS_PER_PIECE = 200;  // keeps every stroke small enough for one websocket message
const OPACITY_PER_STRENGTH = 1.3;  // how Sketch-Engine turns a line's strength into its opacity
export const MAX_STENCIL_STROKES = 1500;
export const MAX_STENCIL_POINTS = 20_000;

/** Strokes of a stencil are named `<stencilId>:<n>`, so it can be undone as one even after a reload. */
export function newStencilId(): string {
    const bytes = crypto.getRandomValues(new Uint8Array(6));
    return `st-${Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('')}`;
}

export function stencilIdOf(strokeId: string): string | null {
    return /^(st-[0-9a-f]+):\d+$/.exec(strokeId)?.[1] ?? null;
}

/** The lines to show at this detail (0..1). Stronger lines are more opaque, so less detail keeps only those. */
export function withDetail(sketch: SketchResult, detail: number): SketchResult {
    const minOpacity = Math.min(1, (1 - detail) * OPACITY_PER_STRENGTH);
    return { ...sketch, strokes: sketch.strokes.filter((s) => s.opacity >= minOpacity) };
}

/** Turns the endpoint's lines into ordinary pen strokes at the chosen place and size. */
export function toBoardStrokes(sketch: SketchResult, rect: Rect, stencilId: string, userId: string): StrokeSnapshot[] {
    const scale = rect.width / sketch.width;
    const lines = sketch.strokes
        .map((s) => {
            const points = s.points.map((p) => ({ x: rect.x + p.x * scale, y: rect.y + p.y * scale }));
            return { points, length: lengthOf(points), thickness: s.thickness * scale, opacity: s.opacity };
        })
        .filter((l) => l.points.length > 1 && l.length >= MIN_LENGTH)
        .sort((a, b) => b.length - a.length); // if the budget runs out, the smallest details go

    const strokes: StrokeSnapshot[] = [];
    let pointCount = 0;
    for (const line of lines) {
        const points = roundAndDedupe(simplify(line.points, SIMPLIFY_TOLERANCE));
        // Pieces share their end point, so a split line still looks continuous.
        for (let i = 0; i < points.length - 1; i += MAX_POINTS_PER_PIECE - 1) {
            const piece = points.slice(i, i + MAX_POINTS_PER_PIECE);
            if (strokes.length >= MAX_STENCIL_STROKES || pointCount + piece.length > MAX_STENCIL_POINTS) return strokes;
            pointCount += piece.length;
            strokes.push({
                strokeId: `${stencilId}:${strokes.length}`,
                userId,
                points: piece,
                color: `rgba(0,0,0,${Math.round(Math.min(1, Math.max(0, line.opacity)) * 100) / 100})`,
                thickness: Math.max(1, Math.round(line.thickness)), // the backend stores whole numbers
                tool: 'pen',
            });
        }
    }
    return strokes;
}

function lengthOf(points: Point[]): number {
    let sum = 0;
    for (let i = 1; i < points.length; i++) sum += Math.hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y);
    return sum;
}

function roundAndDedupe(points: Point[]): Point[] {
    const out: Point[] = [];
    for (const p of points) {
        const r = { x: Math.round(p.x * 10) / 10, y: Math.round(p.y * 10) / 10 };
        const last = out[out.length - 1];
        if (!last || last.x !== r.x || last.y !== r.y) out.push(r);
    }
    return out;
}

/** Ramer-Douglas-Peucker: drops points that are within `tolerance` of the line without them. */
function simplify(points: Point[], tolerance: number): Point[] {
    if (points.length < 3) return points;
    const keep = new Uint8Array(points.length);
    keep[0] = keep[points.length - 1] = 1;
    const ranges: [number, number][] = [[0, points.length - 1]];
    while (ranges.length > 0) {
        const [from, to] = ranges.pop()!;
        let farthest = 0;
        let index = -1;
        for (let i = from + 1; i < to; i++) {
            const d = distanceToSegment(points[i], points[from], points[to]);
            if (d > farthest) { farthest = d; index = i; }
        }
        if (index >= 0 && farthest > tolerance) {
            keep[index] = 1;
            ranges.push([from, index], [index, to]);
        }
    }
    return points.filter((_, i) => keep[i]);
}

function distanceToSegment(p: Point, a: Point, b: Point): number {
    const dx = b.x - a.x;
    const dy = b.y - a.y;
    const len2 = dx * dx + dy * dy;
    const t = len2 === 0 ? 0 : Math.max(0, Math.min(1, ((p.x - a.x) * dx + (p.y - a.y) * dy) / len2));
    return Math.hypot(p.x - a.x - t * dx, p.y - a.y - t * dy);
}

// ---------- handing a finished stencil from /stencil to the board ----------

export interface PendingStencil {
    roomCode: string;
    sketch: SketchResult;
    /** Object URL of the cut-out photo the lines were made from, same shape as the sketch. Saved stencils have none. */
    photoUrl: string | null;
}

// Kept in memory only: refreshing the page before placing the stencil discards it.
let pending: PendingStencil | null = null;

export function setPendingStencil(stencil: PendingStencil | null): void {
    if (pending?.photoUrl && pending.photoUrl !== stencil?.photoUrl) URL.revokeObjectURL(pending.photoUrl);
    pending = stencil;
}

export function getPendingStencil(roomCode: string): PendingStencil | null {
    return pending?.roomCode === roomCode ? pending : null;
}
