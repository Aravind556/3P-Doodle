import type { Point, StrokeSnapshot } from './whiteboard';
import { isShapeTool } from './whiteboard';

interface StrokeShape {
    path: Path2D;
    /** A single tap is a filled dot, everything else is an outline. */
    fill: boolean;
    left: number; top: number; right: number; bottom: number;
}

// Shapes of finished strokes, which never change again.
const finishedShapes = new WeakMap<StrokeSnapshot, StrokeShape>();

interface DrawOptions {
    /** The stroke will not change any more, so its shape can be remembered. */
    finished?: boolean;
    /** Visible part of the board in world coordinates; strokes outside it are skipped. */
    visible?: { left: number; top: number; right: number; bottom: number };
}

/**
 * Draws one stroke in world coordinates (the caller sets the view transform).
 * Shapes are defined by their first and last point; any points in between (sent while the
 * shape was being dragged) are ignored, so a shape renders the same live and after reload.
 */
export function drawStroke(ctx: CanvasRenderingContext2D, stroke: StrokeSnapshot, options: DrawOptions = {}): void {
    if (stroke.points.length === 0) return;
    let shape = options.finished ? finishedShapes.get(stroke) : undefined;
    if (!shape) {
        shape = buildShape(stroke);
        if (options.finished) finishedShapes.set(stroke, shape);
    }
    const v = options.visible;
    if (v && (shape.right < v.left || shape.left > v.right || shape.bottom < v.top || shape.top > v.bottom)) return;

    const erase = stroke.tool === 'eraser';
    if (erase) ctx.globalCompositeOperation = 'destination-out';
    if (shape.fill) {
        ctx.fillStyle = erase ? '#000' : stroke.color;
        ctx.fill(shape.path);
    } else {
        ctx.lineWidth = stroke.thickness;
        ctx.lineCap = 'round';
        ctx.lineJoin = 'round';
        ctx.strokeStyle = erase ? '#000' : stroke.color;
        ctx.stroke(shape.path);
    }
    if (erase) ctx.globalCompositeOperation = 'source-over';
}

function buildShape(stroke: StrokeSnapshot): StrokeShape {
    const pts = stroke.points;
    const path = new Path2D();
    const isShape = isShapeTool(stroke.tool);
    if (isShape) addShape(path, stroke.tool, pts[0], pts[pts.length - 1], stroke.thickness);
    else addFreehand(path, pts, stroke.thickness);

    let left = Infinity, top = Infinity, right = -Infinity, bottom = -Infinity;
    for (const p of pts) {
        left = Math.min(left, p.x); right = Math.max(right, p.x);
        top = Math.min(top, p.y); bottom = Math.max(bottom, p.y);
    }
    // An arrow's head can reach past its two points by at most its own length (14 + 2 * thickness).
    const margin = stroke.thickness + (stroke.tool === 'arrow' ? 14 + stroke.thickness * 2 : 0);
    return {
        path, fill: !isShape && pts.length === 1,
        left: left - margin, top: top - margin, right: right + margin, bottom: bottom + margin,
    };
}

function addFreehand(path: Path2D, pts: Point[], thickness: number): void {
    if (pts.length === 1) {
        path.arc(pts[0].x, pts[0].y, thickness / 2, 0, Math.PI * 2);
        return;
    }
    path.moveTo(pts[0].x, pts[0].y);
    if (pts.length === 2) {
        path.lineTo(pts[1].x, pts[1].y);
        return;
    }
    for (let i = 1; i < pts.length - 1; i++) {
        const midX = (pts[i].x + pts[i + 1].x) / 2;
        const midY = (pts[i].y + pts[i + 1].y) / 2;
        path.quadraticCurveTo(pts[i].x, pts[i].y, midX, midY);
    }
    const last = pts[pts.length - 1];
    path.lineTo(last.x, last.y);
}

function addShape(path: Path2D, tool: string, a: Point, b: Point, thickness: number): void {
    const w = b.x - a.x;
    const h = b.y - a.y;
    if (Math.abs(w) < 1 && Math.abs(h) < 1) return; // degenerate (a click without a drag)

    switch (tool) {
        case 'rectangle': {
            const x = Math.min(a.x, b.x);
            const y = Math.min(a.y, b.y);
            const rw = Math.abs(w);
            const rh = Math.abs(h);
            const r = Math.min(16, rw / 4, rh / 4);
            if (typeof path.roundRect === 'function') {
                path.roundRect(x, y, rw, rh, r);
            } else {
                path.rect(x, y, rw, rh);
            }
            break;
        }
        case 'ellipse':
            path.ellipse(a.x + w / 2, a.y + h / 2, Math.abs(w) / 2, Math.abs(h) / 2, 0, 0, Math.PI * 2);
            break;
        case 'diamond': {
            const cx = a.x + w / 2;
            const cy = a.y + h / 2;
            path.moveTo(cx, a.y);
            path.lineTo(b.x, cy);
            path.lineTo(cx, b.y);
            path.lineTo(a.x, cy);
            path.closePath();
            break;
        }
        case 'line':
            path.moveTo(a.x, a.y);
            path.lineTo(b.x, b.y);
            break;
        case 'arrow': {
            path.moveTo(a.x, a.y);
            path.lineTo(b.x, b.y);
            const len = Math.hypot(w, h);
            const head = Math.min(len / 2, 14 + thickness * 2);
            const angle = Math.atan2(h, w);
            const spread = Math.PI / 7;
            path.moveTo(b.x, b.y);
            path.lineTo(b.x - head * Math.cos(angle - spread), b.y - head * Math.sin(angle - spread));
            path.moveTo(b.x, b.y);
            path.lineTo(b.x - head * Math.cos(angle + spread), b.y - head * Math.sin(angle + spread));
            break;
        }
    }
}

/**
 * Shift-constraint while dragging a shape: squares/circles for box shapes, 15° steps for
 * lines and arrows. Returns the point to use (and send) instead of the raw pointer.
 */
export function constrainShapePoint(tool: string, anchor: Point, p: Point): Point {
    const dx = p.x - anchor.x;
    const dy = p.y - anchor.y;
    if (tool === 'line' || tool === 'arrow') {
        const len = Math.hypot(dx, dy);
        const step = Math.PI / 12;
        const angle = Math.round(Math.atan2(dy, dx) / step) * step;
        return { x: anchor.x + len * Math.cos(angle), y: anchor.y + len * Math.sin(angle) };
    }
    const size = Math.max(Math.abs(dx), Math.abs(dy));
    return { x: anchor.x + Math.sign(dx || 1) * size, y: anchor.y + Math.sign(dy || 1) * size };
}
