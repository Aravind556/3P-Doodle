import type { Point, StrokeSnapshot } from './whiteboard';
import { isShapeTool } from './whiteboard';

/**
 * Draws one stroke in world coordinates (the caller sets the view transform).
 * Shapes are defined by their first and last point; any points in between (sent while the
 * shape was being dragged) are ignored, so a shape renders the same live and after reload.
 */
export function drawStroke(ctx: CanvasRenderingContext2D, stroke: StrokeSnapshot): void {
    const pts = stroke.points;
    if (pts.length === 0) return;

    ctx.save();
    ctx.lineWidth = stroke.thickness;
    ctx.lineCap = 'round';
    ctx.lineJoin = 'round';

    if (stroke.tool === 'eraser') {
        ctx.globalCompositeOperation = 'destination-out';
        ctx.strokeStyle = '#000';
        ctx.fillStyle = '#000';
    } else {
        ctx.strokeStyle = stroke.color;
        ctx.fillStyle = stroke.color;
    }

    if (isShapeTool(stroke.tool)) {
        drawShape(ctx, stroke.tool, pts[0], pts[pts.length - 1], stroke.thickness);
    } else {
        drawFreehand(ctx, pts, stroke.thickness);
    }
    ctx.restore();
}

function drawFreehand(ctx: CanvasRenderingContext2D, pts: Point[], thickness: number): void {
    if (pts.length === 1) {
        ctx.beginPath();
        ctx.arc(pts[0].x, pts[0].y, thickness / 2, 0, Math.PI * 2);
        ctx.fill();
        return;
    }
    ctx.beginPath();
    ctx.moveTo(pts[0].x, pts[0].y);
    if (pts.length === 2) {
        ctx.lineTo(pts[1].x, pts[1].y);
    } else {
        for (let i = 1; i < pts.length - 1; i++) {
            const midX = (pts[i].x + pts[i + 1].x) / 2;
            const midY = (pts[i].y + pts[i + 1].y) / 2;
            ctx.quadraticCurveTo(pts[i].x, pts[i].y, midX, midY);
        }
        const last = pts[pts.length - 1];
        ctx.lineTo(last.x, last.y);
    }
    ctx.stroke();
}

function drawShape(ctx: CanvasRenderingContext2D, tool: string, a: Point, b: Point, thickness: number): void {
    const w = b.x - a.x;
    const h = b.y - a.y;
    if (Math.abs(w) < 1 && Math.abs(h) < 1) return; // degenerate (a click without a drag)

    ctx.beginPath();
    switch (tool) {
        case 'rectangle': {
            const x = Math.min(a.x, b.x);
            const y = Math.min(a.y, b.y);
            const rw = Math.abs(w);
            const rh = Math.abs(h);
            const r = Math.min(16, rw / 4, rh / 4);
            if (typeof ctx.roundRect === 'function') {
                ctx.roundRect(x, y, rw, rh, r);
            } else {
                ctx.rect(x, y, rw, rh);
            }
            break;
        }
        case 'ellipse':
            ctx.ellipse(a.x + w / 2, a.y + h / 2, Math.abs(w) / 2, Math.abs(h) / 2, 0, 0, Math.PI * 2);
            break;
        case 'diamond': {
            const cx = a.x + w / 2;
            const cy = a.y + h / 2;
            ctx.moveTo(cx, a.y);
            ctx.lineTo(b.x, cy);
            ctx.lineTo(cx, b.y);
            ctx.lineTo(a.x, cy);
            ctx.closePath();
            break;
        }
        case 'line':
            ctx.moveTo(a.x, a.y);
            ctx.lineTo(b.x, b.y);
            break;
        case 'arrow': {
            ctx.moveTo(a.x, a.y);
            ctx.lineTo(b.x, b.y);
            const len = Math.hypot(w, h);
            const head = Math.min(len / 2, 14 + thickness * 2);
            const angle = Math.atan2(h, w);
            const spread = Math.PI / 7;
            ctx.moveTo(b.x, b.y);
            ctx.lineTo(b.x - head * Math.cos(angle - spread), b.y - head * Math.sin(angle - spread));
            ctx.moveTo(b.x, b.y);
            ctx.lineTo(b.x - head * Math.cos(angle + spread), b.y - head * Math.sin(angle + spread));
            break;
        }
    }
    ctx.stroke();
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
