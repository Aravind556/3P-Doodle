import { drawStroke } from './strokeRenderer';
import type { StrokeSnapshot } from './whiteboard';

/** View transform: screen = world * zoom + (x, y). Strokes are stored in world coordinates. */
export interface View { x: number; y: number; zoom: number }

/**
 * Keeps the finished strokes painted on an offscreen canvas. While someone draws, only new
 * strokes are painted on it and the result is copied to the screen, so a frame costs about the
 * same with 10 strokes or 1,000. Undo, clear and moving the view repaint it from scratch; on a full
 * board a moving view shifts the painted picture instead and repaints it only every so often.
 */
const FULL_BOARD = 300;         // strokes from which repainting every frame gets slow
const REPAINT_INTERVAL_MS = 120;

export class BoardLayer {
    private readonly canvas = document.createElement('canvas');
    private readonly ctx = this.canvas.getContext('2d')!;
    private painted: StrokeSnapshot[] = [];
    private paintedSize = '';
    private paintedView: View = { x: 0, y: 0, zoom: 1 };
    private paintedAt = 0;
    private repaintTimer = 0;
    private readonly requestRepaint: () => void;

    /** `requestRepaint` must lead to another `paint`; it sharpens the picture after the view moved. */
    constructor(requestRepaint: () => void) {
        this.requestRepaint = requestRepaint;
    }

    dispose(): void {
        window.clearTimeout(this.repaintTimer);
    }

    /** Replaces the content of `target` with the finished strokes and leaves the view transform set. */
    paint(target: CanvasRenderingContext2D, strokes: StrokeSnapshot[], view: View, dpr: number): void {
        const { width, height } = target.canvas;
        const size = [width, height, dpr].join();
        const scale = dpr * view.zoom;
        const old = this.paintedView;
        const moved = view.x !== old.x || view.y !== old.y || view.zoom !== old.zoom;
        const onlyAdded = size === this.paintedSize
            && strokes.length >= this.painted.length
            && this.painted.every((s, i) => s === strokes[i]);

        if (onlyAdded && moved && this.painted.length > FULL_BOARD && performance.now() - this.paintedAt < REPAINT_INTERVAL_MS) {
            const k = view.zoom / old.zoom;
            target.setTransform(1, 0, 0, 1, 0, 0);
            target.clearRect(0, 0, width, height);
            target.drawImage(this.canvas, dpr * (view.x - old.x * k), dpr * (view.y - old.y * k), width * k, height * k);
            target.setTransform(scale, 0, 0, scale, dpr * view.x, dpr * view.y);
            for (let i = this.painted.length; i < strokes.length; i++) drawStroke(target, strokes[i], { finished: true });
            window.clearTimeout(this.repaintTimer);
            this.repaintTimer = window.setTimeout(this.requestRepaint, REPAINT_INTERVAL_MS);
            return;
        }

        if (!onlyAdded || moved) {
            if (this.canvas.width !== width || this.canvas.height !== height) {
                this.canvas.width = width;
                this.canvas.height = height;
            }
            this.ctx.setTransform(1, 0, 0, 1, 0, 0);
            this.ctx.clearRect(0, 0, width, height);
            this.painted = [];
            this.paintedSize = size;
            this.paintedView = { ...view };
            this.paintedAt = performance.now();
            window.clearTimeout(this.repaintTimer);
        }

        if (strokes.length > this.painted.length) {
            const visible = {
                left: -view.x / view.zoom, top: -view.y / view.zoom,
                right: (width / dpr - view.x) / view.zoom, bottom: (height / dpr - view.y) / view.zoom,
            };
            this.ctx.setTransform(scale, 0, 0, scale, dpr * view.x, dpr * view.y);
            for (let i = this.painted.length; i < strokes.length; i++) {
                drawStroke(this.ctx, strokes[i], { finished: true, visible });
            }
            this.painted = strokes.slice();
        }

        target.setTransform(1, 0, 0, 1, 0, 0);
        target.clearRect(0, 0, width, height);
        if (width > 0 && height > 0) target.drawImage(this.canvas, 0, 0);
        target.setTransform(scale, 0, 0, scale, dpr * view.x, dpr * view.y);
    }
}
