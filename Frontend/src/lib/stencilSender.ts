import type { StrokeSnapshot } from './whiteboard';
import { MAX_POINTS_PER_EVENT, MAX_STROKES_PER_BATCH } from './whiteboard';

/** One STROKES event. */
export interface StencilBatch { stencilId: string; strokes: StrokeSnapshot[]; last: boolean }
export interface SyncProgress { sent: number; total: number }

interface QueuedBatch extends StencilBatch { sentAt: number | null; attempts: number }

// The server allows 200 draw events per second per user and silently drops the rest. Staying at 50
// leaves room for drawing while a stencil syncs.
const BATCHES_PER_SECOND = 50;
const MAX_UNCONFIRMED = 10;
const CONFIRM_TIMEOUT_MS = 5000;
const MAX_ATTEMPTS = 4;
// The server closes the connection on messages that are too long (measured: 9,000 characters pass,
// 20,000 do not). Leave some margin.
const MAX_MESSAGE_CHARS = 6000;
const ENVELOPE_CHARS = 400; // STOMP headers and the event's own fields

interface Options {
    /** Publishes one batch; returns false if there is no connection. */
    send: (batch: StencilBatch) => boolean;
    /** Called with null when everything is confirmed or cancelled. */
    onProgress: (progress: SyncProgress | null) => void;
    /** The server never confirmed a batch, so the rest of this stencil was given up. */
    onFailed: (stencilId: string) => void;
}

/**
 * Sends stencils to the room in paced batches. The room-wide broadcast of a batch is its
 * confirmation; unconfirmed batches are sent again (the server ignores strokes it already has).
 * The batch marked `last` waits until all others are confirmed, because it makes the server save.
 */
export class StencilSender {
    private queue: QueuedBatch[] = [];
    private confirmed = 0;
    private tokens = MAX_UNCONFIRMED;
    private refilledAt = performance.now();
    private timer: number | null = null;
    private online = false;
    private readonly options: Options;

    constructor(options: Options) {
        this.options = options;
    }

    add(stencilId: string, strokes: StrokeSnapshot[]): void {
        const batches = splitIntoBatches(strokes);
        batches.forEach((batch, i) => this.queue.push({
            stencilId, strokes: batch, last: i === batches.length - 1, sentAt: null, attempts: 0,
        }));
        this.reportProgress();
        this.pump();
    }

    /** Call for every STROKES event of this user that comes back from the server. */
    confirm(stencilId: string, firstStrokeId: string | undefined): void {
        const i = this.queue.findIndex((b) => b.sentAt !== null && b.stencilId === stencilId && b.strokes[0].strokeId === firstStrokeId);
        if (i < 0) return;
        this.confirmed += this.queue[i].strokes.length;
        this.queue.splice(i, 1);
        this.reportProgress();
        this.pump();
    }

    cancel(stencilId: string): void {
        this.queue = this.queue.filter((b) => b.stencilId !== stencilId);
        this.reportProgress();
    }

    cancelAll(): void {
        this.queue = [];
        this.reportProgress();
    }

    /** The connection dropped: whatever was not confirmed will be sent again. */
    pause(): void {
        this.online = false;
        this.queue.forEach((b) => { b.sentAt = null; });
        this.stopTimer();
    }

    resume(): void {
        this.online = true;
        this.pump();
    }

    /** The server reported a rate limit: send nothing for about a second. */
    slowDown(): void {
        this.refill();
        this.tokens = -BATCHES_PER_SECOND;
    }

    /** Strokes the server may not have yet. */
    unconfirmedStrokes(): StrokeSnapshot[] {
        return this.queue.flatMap((b) => b.strokes);
    }

    private pump = (): void => {
        this.stopTimer();
        if (!this.online || this.queue.length === 0) return;
        this.refill();
        const now = performance.now();

        for (const batch of [...this.queue]) {
            if (batch.sentAt === null || now - batch.sentAt < CONFIRM_TIMEOUT_MS) continue;
            if (batch.attempts >= MAX_ATTEMPTS) {
                this.cancel(batch.stencilId);
                this.options.onFailed(batch.stencilId);
                return;
            }
            batch.sentAt = null;
        }

        while (this.tokens >= 1 && this.queue.filter((b) => b.sentAt !== null).length < MAX_UNCONFIRMED) {
            const next = this.queue.find((b) => b.sentAt === null
                && (!b.last || !this.queue.some((other) => other !== b && other.stencilId === b.stencilId)));
            if (!next) break;
            if (!this.options.send({ stencilId: next.stencilId, strokes: next.strokes, last: next.last })) return;
            next.sentAt = performance.now();
            next.attempts++;
            this.tokens--;
        }
        this.timer = window.setTimeout(this.pump, 1000 / BATCHES_PER_SECOND);
    };

    private refill(): void {
        const now = performance.now();
        this.tokens = Math.min(MAX_UNCONFIRMED, this.tokens + ((now - this.refilledAt) / 1000) * BATCHES_PER_SECOND);
        this.refilledAt = now;
    }

    private stopTimer(): void {
        if (this.timer !== null) window.clearTimeout(this.timer);
        this.timer = null;
    }

    private reportProgress(): void {
        if (this.queue.length === 0) {
            this.confirmed = 0;
            this.stopTimer();
            this.options.onProgress(null);
            return;
        }
        const waiting = this.queue.reduce((n, b) => n + b.strokes.length, 0);
        this.options.onProgress({ sent: this.confirmed, total: this.confirmed + waiting });
    }
}

export function splitIntoBatches(strokes: StrokeSnapshot[]): StrokeSnapshot[][] {
    const batches: StrokeSnapshot[][] = [];
    let batch: StrokeSnapshot[] = [];
    let chars = ENVELOPE_CHARS;
    let points = 0;
    for (const stroke of strokes) {
        // SockJS sends each message as a JSON string, so every quote is escaped: measure it that way.
        const size = JSON.stringify(JSON.stringify(stroke)).length;
        if (batch.length > 0 && (chars + size > MAX_MESSAGE_CHARS || batch.length >= MAX_STROKES_PER_BATCH
            || points + stroke.points.length > MAX_POINTS_PER_EVENT)) {
            batches.push(batch);
            batch = [];
            chars = ENVELOPE_CHARS;
            points = 0;
        }
        batch.push(stroke);
        chars += size;
        points += stroke.points.length;
    }
    if (batch.length > 0) batches.push(batch);
    return batches;
}
