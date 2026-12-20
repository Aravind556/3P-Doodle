import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { View } from '../../lib/boardLayer';
import { toBoardStrokes } from '../../lib/stencil';
import type { PendingStencil, Rect } from '../../lib/stencil';
import { drawStroke } from '../../lib/strokeRenderer';
import './StencilOverlay.css';

const START_SIZE = 0.6;       // share of the visible board the stencil first takes up
const MIN_SCREEN_SIZE = 80;   // px, so the handles stay usable
const MAX_BITMAP_SIDE = 2048;
const REPAINT_DELAY_MS = 150; // after the last resize or zoom

const CORNERS = ['nw', 'ne', 'sw', 'se'] as const;
type Corner = typeof CORNERS[number];

interface Props {
    stencil: PendingStencil;
    view: View;
    canPlace: boolean;
    onPlace: (rect: Rect) => void;
    onCancel: () => void;
    /** The board's own wheel handling, so panning and zooming also work over the overlay. */
    onWheel: (e: WheelEvent) => void;
}

/**
 * The stencil before it is placed: move it, resize it by its corners, then place or cancel.
 * Only this user sees it, and nothing is sent until "Place".
 *
 * Dragging bypasses React: the position lives in a ref and goes straight to the element, at most
 * once per frame. The lines are a finished picture that the browser only moves and scales; they are
 * painted again, at the new size, shortly after the last resize or zoom.
 */
export function StencilOverlay({ stencil, view, canPlace, onPlace, onCancel, onWheel }: Props) {
    const { sketch } = stencil;
    const aspect = sketch.width / sketch.height;
    const [start] = useState<Rect>(() => centered(aspect, view));
    const [painted, setPainted] = useState({ width: start.width, zoom: view.zoom }); // what the picture was painted for
    const [showPhoto, setShowPhoto] = useState(false);
    const boxRef = useRef<HTMLDivElement>(null);
    const artRef = useRef<HTMLDivElement>(null);
    const canvasRef = useRef<HTMLCanvasElement>(null);
    const sizeRef = useRef<HTMLSpanElement>(null);
    const rectRef = useRef<Rect>(start); // in world coordinates
    const frameRef = useRef(0);
    const repaintRef = useRef(0);
    const dragRef = useRef<{ corner: Corner | null; startX: number; startY: number; rect: Rect } | null>(null);

    const show = useCallback(() => {
        const box = boxRef.current, art = artRef.current, size = sizeRef.current;
        if (!box || !art || !size) return;
        const { x, y, width, height } = rectRef.current;
        box.style.transform = `translate(${x * view.zoom + view.x}px, ${y * view.zoom + view.y}px)`;
        box.style.width = `${width * view.zoom}px`;
        box.style.height = `${height * view.zoom}px`;
        art.style.transform = `scale(${(width * view.zoom) / (painted.width * painted.zoom)})`;
        size.textContent = `${Math.round(width)} × ${Math.round(height)}`;
    }, [painted, view]);

    // Also when the board is panned or zoomed under the stencil.
    useLayoutEffect(show, [show]);

    const repaintSoon = useCallback(() => {
        window.clearTimeout(repaintRef.current);
        repaintRef.current = window.setTimeout(() => {
            const width = rectRef.current.width;
            setPainted((p) => (p.width === width && p.zoom === view.zoom ? p : { width, zoom: view.zoom }));
        }, REPAINT_DELAY_MS);
    }, [view.zoom]);

    useEffect(() => {
        if (!dragRef.current) repaintSoon();
        return () => window.clearTimeout(repaintRef.current);
    }, [repaintSoon]);

    useEffect(() => () => cancelAnimationFrame(frameRef.current), []);

    // Exactly the strokes that placing would create at this size.
    const strokes = useMemo(
        () => toBoardStrokes(sketch, { x: 0, y: 0, width: painted.width, height: painted.width / aspect }, 'st-0', ''),
        [sketch, painted.width, aspect]);

    useLayoutEffect(() => {
        const canvas = canvasRef.current;
        const ctx = canvas?.getContext('2d');
        if (!canvas || !ctx) return;
        const height = painted.width / aspect;
        // One canvas pixel per screen pixel; more would only cost time.
        const scale = Math.min(painted.zoom * (window.devicePixelRatio || 1), MAX_BITMAP_SIDE / Math.max(painted.width, height));
        canvas.width = Math.ceil(painted.width * scale);
        canvas.height = Math.ceil(height * scale);
        ctx.scale(scale, scale);
        strokes.forEach((s) => drawStroke(ctx, s));
    }, [strokes, painted, aspect]);

    const place = useCallback(() => { if (canPlace) onPlace(rectRef.current); }, [canPlace, onPlace]);

    useEffect(() => {
        const onKeyDown = (e: KeyboardEvent) => {
            if (e.key === 'Escape') onCancel();
            else if (e.key === 'Enter' && !(e.target instanceof HTMLButtonElement)) place();
        };
        window.addEventListener('keydown', onKeyDown);
        return () => window.removeEventListener('keydown', onKeyDown);
    }, [onCancel, place]);

    useEffect(() => {
        const box = boxRef.current;
        if (!box) return;
        box.addEventListener('wheel', onWheel, { passive: false });
        return () => box.removeEventListener('wheel', onWheel);
    }, [onWheel]);

    const startDrag = (e: React.PointerEvent, corner: Corner | null) => {
        if (e.button !== 0) return;
        e.stopPropagation();
        boxRef.current?.setPointerCapture(e.pointerId);
        window.clearTimeout(repaintRef.current);
        dragRef.current = { corner, startX: e.clientX, startY: e.clientY, rect: rectRef.current };
    };

    const drag = (e: React.PointerEvent) => {
        const from = dragRef.current;
        if (!from) return;
        rectRef.current = dragged(from.rect, from.corner, (e.clientX - from.startX) / view.zoom, (e.clientY - from.startY) / view.zoom,
            MIN_SCREEN_SIZE / view.zoom);
        if (frameRef.current) return;
        frameRef.current = requestAnimationFrame(() => {
            frameRef.current = 0;
            show();
        });
    };

    const endDrag = () => {
        if (!dragRef.current) return;
        dragRef.current = null;
        repaintSoon();
    };

    return (
        <>
            <div
                ref={boxRef}
                className="stencil-box"
                onPointerDown={(e) => startDrag(e, null)}
                onPointerMove={drag}
                onPointerUp={endDrag}
                onPointerCancel={endDrag}
            >
                <div ref={artRef} className="stencil-art" style={{ width: painted.width * painted.zoom, height: (painted.width / aspect) * painted.zoom }}>
                    {showPhoto && stencil.photoUrl && <img src={stencil.photoUrl} alt="" draggable={false} />}
                    <canvas ref={canvasRef} />
                </div>
                {CORNERS.map((c) => (
                    <span key={c} className={`stencil-handle stencil-handle-${c}`} data-corner={c} onPointerDown={(e) => startDrag(e, c)} />
                ))}
            </div>
            <div className="wb-island stencil-bar" role="toolbar" aria-label="Place stencil">
                <span className="stencil-hint">Drag to move, pull a corner to resize</span>
                <span ref={sizeRef} className="stencil-size" />
                {stencil.photoUrl && (
                    <label className="stencil-toggle">
                        <input type="checkbox" checked={showPhoto} onChange={(e) => setShowPhoto(e.target.checked)} /> Photo
                    </label>
                )}
                <button className="wb-btn" title="Cancel — Esc" onClick={onCancel}>Cancel</button>
                <button className="wb-btn stencil-place" title="Place — Enter" disabled={!canPlace} onClick={place}>
                    {canPlace ? 'Place' : 'Connecting…'}
                </button>
            </div>
        </>
    );
}

/** The rectangle after the pointer moved by (dx, dy), holding the middle (corner = null) or a corner. */
function dragged(from: Rect, corner: Corner | null, dx: number, dy: number, minSide: number): Rect {
    if (!corner) return { ...from, x: from.x + dx, y: from.y + dy };
    // The opposite corner stays where it is; the larger movement decides the size.
    const aspect = from.width / from.height;
    const west = corner.endsWith('w');
    const north = corner.startsWith('n');
    const wanted = Math.max(from.width + (west ? -dx : dx), (from.height + (north ? -dy : dy)) * aspect);
    const width = Math.max(minSide * Math.max(1, aspect), wanted);
    const height = width / aspect;
    return {
        x: west ? from.x + from.width - width : from.x,
        y: north ? from.y + from.height - height : from.y,
        width, height,
    };
}

function centered(aspect: number, view: View): Rect {
    const visibleWidth = window.innerWidth / view.zoom;
    const visibleHeight = window.innerHeight / view.zoom;
    const width = Math.min(visibleWidth * START_SIZE, visibleHeight * START_SIZE * aspect);
    const height = width / aspect;
    return {
        x: -view.x / view.zoom + (visibleWidth - width) / 2,
        y: -view.y / view.zoom + (visibleHeight - height) / 2,
        width, height,
    };
}
