import { useCallback, useEffect, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { useNavigate, useSearchParams } from 'react-router-dom';
import type { Client, StompSubscription } from '@stomp/stompjs';
import { useAuth } from '../context/AuthContext';
import { useToast } from '../components/Toast';
import { ApiError, apiRequest, API_URL } from '../lib/api';
import { createStompClient, parseStompError, subscribeToErrors } from '../lib/realtime';
import type { RoomStatusEvent, RoomSummary } from '../lib/room';
import { BoardLayer } from '../lib/boardLayer';
import type { View } from '../lib/boardLayer';
import { getPendingStencil, newStencilId, setPendingStencil, stencilIdOf, toBoardStrokes } from '../lib/stencil';
import type { PendingStencil, Rect, SketchResult } from '../lib/stencil';
import { StencilSender } from '../lib/stencilSender';
import type { SyncProgress } from '../lib/stencilSender';
import { constrainShapePoint, drawStroke } from '../lib/strokeRenderer';
import { isShapeTool, MAX_POINTS_PER_EVENT } from '../lib/whiteboard';
import type { DrawEvent, DrawTool, Point, StrokeSnapshot, UiTool, WhiteboardStateResponse } from '../lib/whiteboard';
import {
    ArrowIcon, BackIcon, DiamondIcon, EllipseIcon, EraserIcon, FitIcon, HandIcon, LineIcon, MenuIcon,
    MinusIcon, PenIcon, PlusIcon, RectangleIcon, RedoIcon, StencilIcon, TrashIcon, UndoIcon,
} from '../components/whiteboard/icons';
import { StencilOverlay } from '../components/whiteboard/StencilOverlay';
import { StencilPanel } from '../components/whiteboard/StencilPanel';
import './PlaygroundPage.css';

type Interaction =
    | { kind: 'none' }
    | { kind: 'pan'; startX: number; startY: number; viewX: number; viewY: number }
    | { kind: 'draw' }
    | { kind: 'shape'; anchor: Point; started: boolean };

const MIN_ZOOM = 0.1;
const MAX_ZOOM = 10;
const SHAPE_START_THRESHOLD = 2; // screen px a shape drag must move before it exists

const TOOLS: { tool: UiTool; label: string; key: string; icon: ReactNode }[] = [
    { tool: 'hand', label: 'Hand (pan)', key: 'H', icon: <HandIcon /> },
    { tool: 'pen', label: 'Draw', key: 'P', icon: <PenIcon /> },
    { tool: 'rectangle', label: 'Rectangle', key: 'R', icon: <RectangleIcon /> },
    { tool: 'diamond', label: 'Diamond', key: 'D', icon: <DiamondIcon /> },
    { tool: 'ellipse', label: 'Ellipse', key: 'O', icon: <EllipseIcon /> },
    { tool: 'arrow', label: 'Arrow', key: 'A', icon: <ArrowIcon /> },
    { tool: 'line', label: 'Line', key: 'L', icon: <LineIcon /> },
    { tool: 'eraser', label: 'Eraser', key: 'E', icon: <EraserIcon /> },
];

const COLORS = ['#1e1e1e', '#e03131', '#2f9e44', '#1971c2', '#f08c00'];
const STROKE_WIDTHS = [{ label: 'Thin', value: 2 }, { label: 'Bold', value: 4 }, { label: 'Extra bold', value: 8 }];
const ERASER_SIZES = [{ label: 'S', value: 12 }, { label: 'M', value: 24 }, { label: 'L', value: 48 }];

const round2 = (v: number) => Math.round(v * 100) / 100;

export function PlaygroundPage() {
    const navigate = useNavigate();
    const { user, session } = useAuth();
    const toast = useToast();
    const [searchParams] = useSearchParams();
    const requestedRoom = (searchParams.get('room') || '').toUpperCase();
    const canvasRef = useRef<HTMLCanvasElement>(null);
    const ctxRef = useRef<CanvasRenderingContext2D | null>(null);
    const subscriptionRef = useRef<StompSubscription | null>(null);
    const roomSubscriptionRef = useRef<StompSubscription | null>(null);
    const stompClientRef = useRef<Client | null>(null);

    const [color, setColor] = useState(COLORS[0]);
    const [strokeWidth, setStrokeWidth] = useState(STROKE_WIDTHS[1].value);
    const [eraserSize, setEraserSize] = useState(ERASER_SIZES[1].value);
    const [tool, setTool] = useState<UiTool>('pen');
    const [roomCode, setRoomCode] = useState<string>('');
    const [connected, setConnected] = useState(false);
    const [zoomPercent, setZoomPercent] = useState(100);
    const [menuOpen, setMenuOpen] = useState(false);
    const [confirmClear, setConfirmClear] = useState(false);
    const [canUndoRedo, setCanUndoRedo] = useState({ undo: false, redo: false });
    const [panning, setPanning] = useState(false);

    // A stencil that still has to be placed (from /stencil or the saved ones), and the view it is shown in.
    const [placing, setPlacing] = useState<PendingStencil | null>(() => getPendingStencil(requestedRoom));
    const [placingView, setPlacingView] = useState<View>({ x: 0, y: 0, zoom: 1 });
    const [stencilsOpen, setStencilsOpen] = useState(false);
    const [sync, setSync] = useState<SyncProgress | null>(null);
    const senderRef = useRef<StencilSender | null>(null);

    const layerRef = useRef<BoardLayer | null>(null);
    const frameRef = useRef(0);
    const viewRef = useRef<View>({ x: 0, y: 0, zoom: 1 });
    const interactionRef = useRef<Interaction>({ kind: 'none' });
    const spaceHeldRef = useRef(false);
    const currentStrokeId = useRef<string>('');
    const activeStrokesRef = useRef<Map<string, StrokeSnapshot>>(new Map());
    const strokesRef = useRef<StrokeSnapshot[]>([]);
    const redoStackRef = useRef<StrokeSnapshot[][]>([]); // one entry per undo: a stroke or a whole stencil
    const arrivedWhileLoadingRef = useRef<Set<string> | null>(null);
    const lastVersionRef = useRef<number>(0);
    const moveBufferRef = useRef<Point[]>([]);
    const flushTimerRef = useRef<number | null>(null);
    const lastSentPointRef = useRef<Point | null>(null);

    const userId = user?.id || 'unknown';

    const drawTool: DrawTool | null = tool === 'hand' ? null : tool;
    const thickness = tool === 'eraser' ? eraserSize : strokeWidth;

    const refreshUndoRedo = useCallback(() => {
        setCanUndoRedo({
            undo: strokesRef.current.some((s) => s.userId === userId),
            redo: redoStackRef.current.length > 0,
        });
    }, [userId]);

    // ---------- rendering ----------

    /** Repaints at the next frame, however many changes ask for it until then. */
    const redrawCanvas = useCallback(() => {
        if (frameRef.current) return;
        frameRef.current = requestAnimationFrame(() => {
            frameRef.current = 0;
            const ctx = ctxRef.current;
            if (!ctx || !layerRef.current) return;
            layerRef.current.paint(ctx, strokesRef.current, viewRef.current, window.devicePixelRatio || 1);
            activeStrokesRef.current.forEach((stroke) => drawStroke(ctx, stroke));
        });
    }, []);

    useEffect(() => {
        const layer = new BoardLayer(redrawCanvas);
        layerRef.current = layer;
        return () => {
            layer.dispose();
            cancelAnimationFrame(frameRef.current);
            frameRef.current = 0;
        };
    }, [redrawCanvas]);

    const setView = useCallback((next: View) => {
        viewRef.current = next;
        setZoomPercent(Math.round(next.zoom * 100));
        if (placing) setPlacingView(next);
        redrawCanvas();
    }, [placing, redrawCanvas]);

    /** Zoom to `zoom`, keeping the world point under screen point (sx, sy) fixed. */
    const zoomAt = useCallback((zoom: number, sx: number, sy: number) => {
        const v = viewRef.current;
        const z = Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, zoom));
        const ratio = z / v.zoom;
        setView({ zoom: z, x: sx - (sx - v.x) * ratio, y: sy - (sy - v.y) * ratio });
    }, [setView]);

    const zoomFromCenter = useCallback((factor: number) => {
        const canvas = canvasRef.current;
        if (!canvas) return;
        zoomAt(viewRef.current.zoom * factor, canvas.clientWidth / 2, canvas.clientHeight / 2);
    }, [zoomAt]);

    const resetView = useCallback(() => setView({ x: 0, y: 0, zoom: 1 }), [setView]);

    // ---------- state changes from local or remote events ----------

    const applyClear = useCallback(() => {
        strokesRef.current = [];
        activeStrokesRef.current.clear();
        redoStackRef.current = [];
        redrawCanvas();
        refreshUndoRedo();
    }, [redrawCanvas, refreshUndoRedo]);

    const applyUndo = useCallback((strokeId?: string, authorUserId?: string, stencilId?: string) => {
        if (stencilId) {
            strokesRef.current = strokesRef.current.filter((s) => s.userId !== authorUserId || stencilIdOf(s.strokeId) !== stencilId);
        } else if (strokeId) {
            strokesRef.current = strokesRef.current.filter((s) => s.strokeId !== strokeId || (authorUserId && s.userId !== authorUserId));
            activeStrokesRef.current.delete(strokeId);
        } else {
            for (let i = strokesRef.current.length - 1; i >= 0; i--) {
                if (!authorUserId || strokesRef.current[i].userId === authorUserId) {
                    strokesRef.current.splice(i, 1);
                    break;
                }
            }
        }
        redrawCanvas();
        refreshUndoRedo();
    }, [redrawCanvas, refreshUndoRedo]);

    const loadWhiteboardState = useCallback(async (roomCodeValue: string) => {
        if (!session) return;
        let data: WhiteboardStateResponse;
        const arrived = new Set<string>();
        arrivedWhileLoadingRef.current = arrived;
        try {
            data = await apiRequest<WhiteboardStateResponse>(
                `/whiteboard/state?roomCode=${encodeURIComponent(roomCodeValue)}`, { token: session.access_token });
        } catch (e) {
            toast.showError(e); // board stays as is; reconnecting reloads it
            return;
        }
        // The answer can miss stencil strokes that arrived after the server prepared it, and our own
        // that are still being sent.
        const strokes = data.strokes || [];
        const known = new Set(strokes.map((s) => s.strokeId));
        const missing = [...strokesRef.current.filter((s) => arrived.has(s.strokeId)), ...(senderRef.current?.unconfirmedStrokes() ?? [])];
        for (const s of missing) {
            if (!known.has(s.strokeId)) { known.add(s.strokeId); strokes.push(s); }
        }
        arrivedWhileLoadingRef.current = null;
        strokesRef.current = strokes;
        activeStrokesRef.current.clear();
        lastVersionRef.current = data.version || 0;
        redrawCanvas();
        refreshUndoRedo();
    }, [redrawCanvas, refreshUndoRedo, session, toast]);

    const handleIncomingDrawEvent = useCallback((event: DrawEvent) => {
        const { strokeId, eventType, x, y, points, color: c, thickness: t, tool: tl } = event;

        // Version guard only for destructive / state-reset events. Live stroke events from
        // different users can legitimately arrive with lower version numbers.
        if (eventType === 'CLEAR' || eventType === 'UNDO') {
            if (event.version && event.version <= lastVersionRef.current) return;
        }
        if (event.version) lastVersionRef.current = event.version;

        if (eventType === 'CLEAR') {
            if (event.userId !== userId) senderRef.current?.cancelAll();
            applyClear();
            return;
        }
        if (eventType === 'UNDO') { applyUndo(strokeId, event.userId, event.stencilId); return; }
        if (eventType === 'STROKES') {
            const batch = event.strokes ?? [];
            if (event.userId === userId) { // own echo: already drawn locally, but now known to be delivered
                if (event.stencilId) senderRef.current?.confirm(event.stencilId, batch[0]?.strokeId);
                return;
            }
            const known = new Set(strokesRef.current.map((s) => s.strokeId));
            for (const s of batch) {
                if (known.has(s.strokeId)) continue;
                strokesRef.current.push(s);
                arrivedWhileLoadingRef.current?.add(s.strokeId);
            }
            redrawCanvas();
            return;
        }
        if (!strokeId || !c || !t || !tl) return;

        if (eventType === 'START') {
            if (typeof x !== 'number' || typeof y !== 'number') return;
            if (event.userId === userId) return; // own echo: already drawn locally
            activeStrokesRef.current.set(strokeId, { strokeId, userId: event.userId, points: [{ x, y }], color: c, thickness: t, tool: tl });
            redrawCanvas();
            return;
        }

        if (eventType === 'MOVE' || eventType === 'END') {
            // Our own MOVE/END were applied optimistically; re-applying the echo would
            // append stale points after newer local ones.
            if (event.userId === userId) {
                if (eventType === 'END') activeStrokesRef.current.delete(strokeId);
                return;
            }
            let stroke = activeStrokesRef.current.get(strokeId);
            if (!stroke) {
                const seed = points && points.length > 0 ? points[0] : (typeof x === 'number' && typeof y === 'number' ? { x, y } : null);
                if (!seed) return;
                stroke = { strokeId, userId: event.userId, points: [seed], color: c, thickness: t, tool: tl };
                activeStrokesRef.current.set(strokeId, stroke);
            }
            const incoming = points && points.length > 0 ? points : (typeof x === 'number' && typeof y === 'number' ? [{ x, y }] : []);
            for (const p of incoming) {
                const last = stroke.points[stroke.points.length - 1];
                if (!last || last.x !== p.x || last.y !== p.y) stroke.points.push(p);
            }
            if (eventType === 'END') {
                strokesRef.current = strokesRef.current.filter((s) => s.strokeId !== strokeId);
                strokesRef.current.push(stroke);
                activeStrokesRef.current.delete(strokeId);
            }
            redrawCanvas();
        }
    }, [applyClear, applyUndo, redrawCanvas, userId]);

    // ---------- sending ----------

    const sendDrawEvent = useCallback((event: Omit<DrawEvent, 'roomCode' | 'userId'>) => {
        if (!stompClientRef.current?.connected || !roomCode) return;
        stompClientRef.current.publish({
            destination: '/app/draw',
            body: JSON.stringify({ ...event, roomCode, userId }),
        });
    }, [roomCode, userId]);

    const strokeMeta = useCallback((s: StrokeSnapshot) => ({
        color: s.color, thickness: s.thickness, tool: s.tool, strokeId: s.strokeId,
    }), []);

    const flushMoveBuffer = useCallback(() => {
        const buffer = moveBufferRef.current;
        moveBufferRef.current = [];
        const stroke = activeStrokesRef.current.get(currentStrokeId.current);
        if (buffer.length === 0 || !stroke) return;
        const deduped: Point[] = [];
        let prev = lastSentPointRef.current;
        for (const p of buffer) {
            if (!prev || prev.x !== p.x || prev.y !== p.y) { deduped.push(p); prev = p; }
        }
        if (deduped.length === 0) return;
        const last = deduped[deduped.length - 1];
        sendDrawEvent({ ...strokeMeta(stroke), points: deduped, x: last.x, y: last.y, eventType: 'MOVE' });
        lastSentPointRef.current = last;
    }, [sendDrawEvent, strokeMeta]);

    const scheduleMoveFlush = useCallback(() => {
        if (flushTimerRef.current) return;
        flushTimerRef.current = window.setTimeout(() => {
            flushTimerRef.current = null;
            flushMoveBuffer();
        }, 16); // ~60 fps
    }, [flushMoveBuffer]);

    /** Re-sends a whole stroke (used by redo), split to respect the server's points-per-event cap. */
    const sendWholeStroke = useCallback((s: StrokeSnapshot) => {
        const [first, ...rest] = s.points;
        if (!first) return;
        sendDrawEvent({ ...strokeMeta(s), x: first.x, y: first.y, eventType: 'START' });
        for (let i = 0; i < rest.length; i += MAX_POINTS_PER_EVENT) {
            const chunk = rest.slice(i, i + MAX_POINTS_PER_EVENT);
            const last = chunk[chunk.length - 1];
            sendDrawEvent({ ...strokeMeta(s), points: chunk, x: last.x, y: last.y, eventType: 'MOVE' });
        }
        const end = s.points[s.points.length - 1];
        sendDrawEvent({ ...strokeMeta(s), points: [end], x: end.x, y: end.y, eventType: 'END' });
    }, [sendDrawEvent, strokeMeta]);

    // ---------- stencils ----------

    useEffect(() => {
        const sender = new StencilSender({
            send: ({ stencilId, strokes, last }) => {
                if (!stompClientRef.current?.connected || !roomCode) return false;
                // The server fills in the author, so leave it out of every stroke.
                const compact = strokes.map((s) => ({ ...s, userId: undefined }));
                sendDrawEvent({ eventType: 'STROKES', stencilId, last, strokes: compact as unknown as StrokeSnapshot[] });
                return true;
            },
            onProgress: setSync,
            onFailed: (stencilId) => {
                applyUndo(undefined, userId, stencilId);
                sendDrawEvent({ eventType: 'UNDO', stencilId });
                toast.show('error', "The stencil couldn't be shared with the room, so it was removed. Please try again.");
            },
        });
        senderRef.current = sender;
        return () => { sender.pause(); sender.cancelAll(); };
    }, [applyUndo, roomCode, sendDrawEvent, toast, userId]);

    const closeOverlay = useCallback(() => {
        setPendingStencil(null);
        setPlacing(null);
    }, []);

    const chooseSaved = useCallback((sketch: SketchResult) => {
        setStencilsOpen(false);
        setPlacingView(viewRef.current);
        setPlacing({ roomCode, sketch, photoUrl: null });
    }, [roomCode]);

    const placeStencil = useCallback((rect: Rect) => {
        if (!placing) return;
        const stencilId = newStencilId();
        const strokes = toBoardStrokes(placing.sketch, rect, stencilId, userId);
        strokesRef.current.push(...strokes);
        redoStackRef.current = [];
        redrawCanvas();
        refreshUndoRedo();
        senderRef.current?.add(stencilId, strokes);
        closeOverlay();
    }, [closeOverlay, placing, redrawCanvas, refreshUndoRedo, userId]);

    // Leaving now would lose the part of the stencil that was not sent yet.
    const syncing = sync !== null;
    useEffect(() => {
        if (!syncing) return;
        const warn = (e: BeforeUnloadEvent) => e.preventDefault();
        window.addEventListener('beforeunload', warn);
        return () => window.removeEventListener('beforeunload', warn);
    }, [syncing]);

    // ---------- pointer input ----------

    const toWorld = useCallback((e: { clientX: number; clientY: number }): Point => {
        const canvas = canvasRef.current;
        const rect = canvas ? canvas.getBoundingClientRect() : { left: 0, top: 0 };
        const { x, y, zoom } = viewRef.current;
        return { x: round2((e.clientX - rect.left - x) / zoom), y: round2((e.clientY - rect.top - y) / zoom) };
    }, []);

    const beginStroke = useCallback((first: Point, t: DrawTool) => {
        currentStrokeId.current = `${userId}-${Date.now()}`;
        moveBufferRef.current = [];
        lastSentPointRef.current = first;
        const stroke: StrokeSnapshot = { strokeId: currentStrokeId.current, userId, points: [first], color, thickness, tool: t };
        activeStrokesRef.current.set(stroke.strokeId, stroke);
        redoStackRef.current = []; // a new stroke ends the redo history
        sendDrawEvent({ ...strokeMeta(stroke), x: first.x, y: first.y, eventType: 'START' });
        return stroke;
    }, [color, sendDrawEvent, strokeMeta, thickness, userId]);

    const handlePointerDown = (e: React.PointerEvent<HTMLCanvasElement>) => {
        setMenuOpen(false);
        setStencilsOpen(false);
        e.currentTarget.setPointerCapture(e.pointerId);
        const v = viewRef.current;
        if (e.button === 1 || tool === 'hand' || spaceHeldRef.current || placing) {
            interactionRef.current = { kind: 'pan', startX: e.clientX, startY: e.clientY, viewX: v.x, viewY: v.y };
            setPanning(true);
            return;
        }
        if (e.button !== 0 || !drawTool) return;
        const p = toWorld(e);
        if (isShapeTool(drawTool)) {
            // Nothing is sent until the pointer actually drags, so a stray click creates no shape.
            interactionRef.current = { kind: 'shape', anchor: p, started: false };
            return;
        }
        beginStroke(p, drawTool);
        interactionRef.current = { kind: 'draw' };
        redrawCanvas();
    };

    const handlePointerMove = (e: React.PointerEvent<HTMLCanvasElement>) => {
        const it = interactionRef.current;
        if (it.kind === 'pan') {
            setView({ ...viewRef.current, x: it.viewX + e.clientX - it.startX, y: it.viewY + e.clientY - it.startY });
            return;
        }
        if (it.kind === 'draw') {
            const stroke = activeStrokesRef.current.get(currentStrokeId.current);
            if (!stroke) return;
            const p = toWorld(e);
            stroke.points.push(p);
            moveBufferRef.current.push(p);
            scheduleMoveFlush();
            redrawCanvas();
            return;
        }
        if (it.kind === 'shape' && drawTool) {
            let p = toWorld(e);
            if (e.shiftKey) p = constrainShapePoint(drawTool, it.anchor, p);
            p = { x: round2(p.x), y: round2(p.y) };
            if (!it.started) {
                const zoom = viewRef.current.zoom;
                if (Math.hypot(p.x - it.anchor.x, p.y - it.anchor.y) * zoom < SHAPE_START_THRESHOLD) return;
                beginStroke(it.anchor, drawTool);
                it.started = true;
            }
            const stroke = activeStrokesRef.current.get(currentStrokeId.current);
            if (!stroke) return;
            stroke.points = [it.anchor, p];      // a shape is its first and last point
            moveBufferRef.current = [p];         // only the latest corner needs to be sent
            scheduleMoveFlush();
            redrawCanvas();
        }
    };

    const handlePointerUp = (e: React.PointerEvent<HTMLCanvasElement>) => {
        const it = interactionRef.current;
        interactionRef.current = { kind: 'none' };
        if (it.kind === 'pan') { setPanning(false); return; }
        if (it.kind === 'none' || (it.kind === 'shape' && !it.started)) return;

        if (flushTimerRef.current) {
            window.clearTimeout(flushTimerRef.current);
            flushTimerRef.current = null;
        }
        flushMoveBuffer();
        const stroke = activeStrokesRef.current.get(currentStrokeId.current);
        if (!stroke) return;

        let end = stroke.points[stroke.points.length - 1];
        if (it.kind === 'draw') {
            const p = toWorld(e);
            if (p.x !== end.x || p.y !== end.y) { stroke.points.push(p); end = p; }
        }
        sendDrawEvent({ ...strokeMeta(stroke), points: [end], x: end.x, y: end.y, eventType: 'END' });
        strokesRef.current.push(stroke);
        activeStrokesRef.current.delete(stroke.strokeId);
        lastSentPointRef.current = null;
        redrawCanvas();
        refreshUndoRedo();
    };

    // ---------- undo / redo / clear ----------

    const undo = useCallback(() => {
        const latest = strokesRef.current.slice().reverse().find((s) => s.userId === userId);
        if (!latest) return;
        const stencilId = stencilIdOf(latest.strokeId);
        if (stencilId) {
            const isPart = (s: StrokeSnapshot) => s.userId === userId && stencilIdOf(s.strokeId) === stencilId;
            redoStackRef.current.push(strokesRef.current.filter(isPart));
            strokesRef.current = strokesRef.current.filter((s) => !isPart(s));
            senderRef.current?.cancel(stencilId);
            sendDrawEvent({ eventType: 'UNDO', stencilId });
        } else {
            redoStackRef.current.push([latest]);
            strokesRef.current = strokesRef.current.filter((s) => s !== latest);
            sendDrawEvent({ eventType: 'UNDO', strokeId: latest.strokeId });
        }
        redrawCanvas();
        refreshUndoRedo();
    }, [redrawCanvas, refreshUndoRedo, sendDrawEvent, userId]);

    const redo = useCallback(() => {
        const group = redoStackRef.current.pop();
        if (!group) return;
        if (stencilIdOf(group[0].strokeId)) {
            // A new id, so late answers about the first copy cannot be mistaken for this one.
            const stencilId = newStencilId();
            const strokes = group.map((s, i) => ({ ...s, strokeId: `${stencilId}:${i}` }));
            strokesRef.current.push(...strokes);
            senderRef.current?.add(stencilId, strokes);
        } else {
            strokesRef.current.push(...group);
            group.forEach(sendWholeStroke);
        }
        redrawCanvas();
        refreshUndoRedo();
    }, [redrawCanvas, refreshUndoRedo, sendWholeStroke]);

    const clearCanvas = () => {
        senderRef.current?.cancelAll();
        applyClear();
        sendDrawEvent({ eventType: 'CLEAR' });
        setConfirmClear(false);
        setMenuOpen(false);
    };

    // ---------- wheel: scroll pans, Ctrl/Cmd + scroll (or pinch) zooms ----------

    const handleWheel = useCallback((e: WheelEvent) => {
        e.preventDefault();
        const canvas = canvasRef.current;
        if (!canvas) return;
        const rect = canvas.getBoundingClientRect();
        if (e.ctrlKey || e.metaKey) {
            const delta = Math.max(-50, Math.min(50, e.deltaY));
            zoomAt(viewRef.current.zoom * Math.exp(-delta * 0.01), e.clientX - rect.left, e.clientY - rect.top);
        } else {
            const dx = e.shiftKey && e.deltaX === 0 ? e.deltaY : e.deltaX;
            const dy = e.shiftKey && e.deltaX === 0 ? 0 : e.deltaY;
            const v = viewRef.current;
            setView({ ...v, x: v.x - dx, y: v.y - dy });
        }
    }, [setView, zoomAt]);

    useEffect(() => {
        const canvas = canvasRef.current;
        if (!canvas) return;
        canvas.addEventListener('wheel', handleWheel, { passive: false });
        return () => canvas.removeEventListener('wheel', handleWheel);
    }, [handleWheel]);

    // ---------- keyboard shortcuts ----------

    useEffect(() => {
        const keyToTool = new Map(TOOLS.flatMap((t, i) => [[t.key.toLowerCase(), t.tool], [String(i + 1), t.tool]] as [string, UiTool][]));
        const isTyping = (target: EventTarget | null) =>
            target instanceof HTMLElement && (target.isContentEditable || ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName));

        const onKeyDown = (e: KeyboardEvent) => {
            if (isTyping(e.target)) return;
            const mod = e.ctrlKey || e.metaKey;
            const key = e.key.toLowerCase();
            if (e.key === ' ') { spaceHeldRef.current = true; e.preventDefault(); return; }
            if (placing && !(mod && ['=', '+', '-', '0'].includes(key))) return; // the overlay handles Enter and Esc
            if (mod && key === 'z') { e.preventDefault(); if (e.shiftKey) redo(); else undo(); return; }
            if (mod && key === 'y') { e.preventDefault(); redo(); return; }
            if (mod && (key === '=' || key === '+')) { e.preventDefault(); zoomFromCenter(1.2); return; }
            if (mod && key === '-') { e.preventDefault(); zoomFromCenter(1 / 1.2); return; }
            if (mod && key === '0') { e.preventDefault(); resetView(); return; }
            if (!mod && !e.altKey && keyToTool.has(key)) { setTool(keyToTool.get(key)!); return; }
            if (!mod && !e.altKey && (key === 's' || key === '9')) { setStencilsOpen((o) => !o); return; }
            if (e.key === 'Escape') { setMenuOpen(false); setConfirmClear(false); setStencilsOpen(false); }
        };
        const onKeyUp = (e: KeyboardEvent) => { if (e.key === ' ') spaceHeldRef.current = false; };
        window.addEventListener('keydown', onKeyDown);
        window.addEventListener('keyup', onKeyUp);
        return () => {
            window.removeEventListener('keydown', onKeyDown);
            window.removeEventListener('keyup', onKeyUp);
        };
    }, [placing, redo, resetView, undo, zoomFromCenter]);

    // ---------- room, canvas size, realtime connection ----------

    useEffect(() => {
        if (!session) return;
        if (!requestedRoom) {
            navigate('/Home');
            return;
        }
        const controller = new AbortController();
        apiRequest<RoomSummary>(`/room/${requestedRoom}`, { token: session.access_token, signal: controller.signal })
            .then((room) => {
                if (room.status !== 'PAIRED') navigate('/Home');
                else setRoomCode(room.code);
            })
            .catch((e) => {
                if (e instanceof DOMException && e.name === 'AbortError') return;
                toast.showError(e);
                if (e instanceof ApiError && (e.status === 404 || e.status === 401)) navigate('/Home');
            });
        return () => controller.abort();
    }, [session, requestedRoom, navigate, toast]);

    useEffect(() => {
        const canvas = canvasRef.current;
        if (!canvas) return;
        ctxRef.current = canvas.getContext('2d');
        const resize = () => {
            const dpr = window.devicePixelRatio || 1;
            canvas.width = Math.round(canvas.clientWidth * dpr);
            canvas.height = Math.round(canvas.clientHeight * dpr);
            redrawCanvas();
        };
        resize();
        window.addEventListener('resize', resize);
        return () => window.removeEventListener('resize', resize);
    }, [redrawCanvas]);

    useEffect(() => {
        if (!roomCode || !session) return;
        const client = createStompClient(API_URL, session.access_token, 'Playground', roomCode);
        client.onConnect = async () => {
            setConnected(true);
            // Server-side problems with this user's actions (rate limit, rejected stroke) arrive here.
            subscribeToErrors(client, (err) => {
                if (err.code === 'RATE_LIMITED') senderRef.current?.slowDown();
                toast.show('error', err.message);
            });
            subscriptionRef.current = client.subscribe(`/topic/draw/${roomCode}`, (message) => {
                handleIncomingDrawEvent(JSON.parse(message.body) as DrawEvent);
            });
            roomSubscriptionRef.current = client.subscribe(`/topic/room/${roomCode}`, (message) => {
                const event = JSON.parse(message.body) as RoomStatusEvent;
                if (event.status === 'NO_ROOM') {
                    toast.show('info', 'This room was deleted.');
                    navigate('/Home');
                } else if (event.status === 'PARTNER_LEFT') {
                    toast.show('info', 'Your partner removed this room from their list. You can keep drawing.');
                }
            });
            await loadWhiteboardState(roomCode);
            if (client.connected) senderRef.current?.resume();
        };
        client.onStompError = (frame) => {
            setConnected(false);
            const err = parseStompError(frame);
            toast.show('error', err.message);
            if (err.code === 'UNAUTHORIZED' || err.code === 'FORBIDDEN') {
                client.deactivate(); // retrying cannot fix these
                navigate('/Home');
            }
        };
        client.onWebSocketClose = () => {
            setConnected(false);
            senderRef.current?.pause();
        };
        client.activate();
        stompClientRef.current = client;
        return () => {
            subscriptionRef.current?.unsubscribe();
            roomSubscriptionRef.current?.unsubscribe();
            if (flushTimerRef.current) window.clearTimeout(flushTimerRef.current);
            client.deactivate();
        };
    }, [handleIncomingDrawEvent, loadWhiteboardState, navigate, roomCode, session, toast]);

    // ---------- UI ----------

    const cursor = panning ? 'grabbing' : tool === 'hand' || placing ? 'grab' : 'crosshair';
    const showProperties = tool !== 'hand' && !placing;

    return (
        <div className="wb-root">
            <canvas
                ref={canvasRef}
                className="wb-canvas"
                style={{ cursor }}
                onPointerDown={handlePointerDown}
                onPointerMove={handlePointerMove}
                onPointerUp={handlePointerUp}
                onPointerCancel={handlePointerUp}
                onContextMenu={(e) => e.preventDefault()}
            />

            {placing && (
                <StencilOverlay stencil={placing} view={placingView} canPlace={connected} onPlace={placeStencil} onCancel={closeOverlay} onWheel={handleWheel} />
            )}
            {sync && (
                <div className="wb-island stencil-sync" role="status">Sharing stencil… {sync.sent}/{sync.total}</div>
            )}

            {/* top-left: menu */}
            <div className="wb-top-left">
                <button className="wb-island wb-icon-btn" title="Menu" aria-label="Menu" onClick={() => { setMenuOpen((o) => !o); setConfirmClear(false); }}>
                    <MenuIcon />
                </button>
                {menuOpen && (
                    <div className="wb-island wb-menu" role="menu">
                        <button className="wb-menu-item" disabled={syncing} onClick={() => navigate(roomCode ? `/options?room=${roomCode}` : '/Home')}><BackIcon /> Back</button>
                        <button className="wb-menu-item" disabled={syncing} onClick={() => navigate('/Home')}><BackIcon /> My rooms</button>
                        <button className="wb-menu-item" onClick={() => { resetView(); setMenuOpen(false); }}><FitIcon /> Reset view</button>
                        {confirmClear ? (
                            <div className="wb-menu-confirm">
                                <span>Clear the board for everyone?</span>
                                <div>
                                    <button className="wb-btn wb-btn-danger" onClick={clearCanvas}>Clear</button>
                                    <button className="wb-btn" onClick={() => setConfirmClear(false)}>Cancel</button>
                                </div>
                            </div>
                        ) : (
                            <button className="wb-menu-item wb-danger" onClick={() => setConfirmClear(true)}><TrashIcon /> Clear canvas</button>
                        )}
                    </div>
                )}
            </div>

            {/* top-center: tools */}
            {!placing && <div className="wb-island wb-toolbar" role="toolbar" aria-label="Tools">
                {TOOLS.map((t, i) => (
                    <button
                        key={t.tool}
                        className={`wb-tool ${tool === t.tool ? 'active' : ''}`}
                        title={`${t.label} — ${t.key} or ${i + 1}`}
                        aria-label={t.label}
                        aria-pressed={tool === t.tool}
                        onClick={() => { setTool(t.tool); setStencilsOpen(false); }}
                    >
                        {t.icon}
                        <span className="wb-tool-key">{i + 1}</span>
                    </button>
                ))}
                <span className="wb-tool-divider" />
                <button
                    className={`wb-tool ${stencilsOpen ? 'active' : ''}`}
                    title="My stencils — S or 9"
                    aria-label="My stencils"
                    aria-expanded={stencilsOpen}
                    onClick={() => setStencilsOpen((o) => !o)}
                >
                    <StencilIcon />
                    <span className="wb-tool-key">9</span>
                </button>
            </div>}
            {stencilsOpen && !placing && session && (
                <StencilPanel token={session.access_token} onChoose={chooseSaved} onCreate={() => navigate(`/stencil?room=${requestedRoom}`)} />
            )}

            {/* top-right: room status */}
            <div className="wb-island wb-status" title={connected ? 'Connected' : 'Reconnecting'}>
                <span className={`wb-dot ${connected ? 'on' : 'off'}`} />
                <span>{roomCode ? `Room ${roomCode}` : 'Joining…'}</span>
            </div>

            {/* left: properties of the current tool */}
            {showProperties && (
                <div className="wb-island wb-props">
                    {tool === 'eraser' ? (
                        <section>
                            <h4>Eraser size</h4>
                            <div className="wb-row">
                                {ERASER_SIZES.map((s) => (
                                    <button key={s.value} className={`wb-chip ${eraserSize === s.value ? 'active' : ''}`} onClick={() => setEraserSize(s.value)}>{s.label}</button>
                                ))}
                            </div>
                        </section>
                    ) : (
                        <>
                            <section>
                                <h4>Stroke</h4>
                                <div className="wb-row">
                                    {COLORS.map((c) => (
                                        <button key={c} className={`wb-swatch ${color === c ? 'active' : ''}`} style={{ background: c }} title={c} aria-label={`Color ${c}`} onClick={() => setColor(c)} />
                                    ))}
                                    <label className={`wb-swatch wb-swatch-custom ${COLORS.includes(color) ? '' : 'active'}`} title="Custom color" style={COLORS.includes(color) ? undefined : { background: color }}>
                                        <input type="color" value={color} onChange={(e) => setColor(e.target.value)} aria-label="Custom color" />
                                    </label>
                                </div>
                            </section>
                            <section>
                                <h4>Stroke width</h4>
                                <div className="wb-row">
                                    {STROKE_WIDTHS.map((w) => (
                                        <button key={w.value} className={`wb-chip ${strokeWidth === w.value ? 'active' : ''}`} title={w.label} aria-label={w.label} onClick={() => setStrokeWidth(w.value)}>
                                            <span className="wb-width-sample" style={{ height: w.value }} />
                                        </button>
                                    ))}
                                </div>
                            </section>
                        </>
                    )}
                </div>
            )}

            {/* bottom-left: zoom + undo/redo */}
            <div className="wb-bottom-left">
                <div className="wb-island wb-group">
                    <button className="wb-icon-btn" title="Zoom out — Ctrl −" aria-label="Zoom out" onClick={() => zoomFromCenter(1 / 1.2)}><MinusIcon /></button>
                    <button className="wb-zoom-label" title="Reset zoom — Ctrl 0" onClick={resetView}>{zoomPercent}%</button>
                    <button className="wb-icon-btn" title="Zoom in — Ctrl +" aria-label="Zoom in" onClick={() => zoomFromCenter(1.2)}><PlusIcon /></button>
                </div>
                <div className="wb-island wb-group">
                    <button className="wb-icon-btn" title="Undo — Ctrl Z" aria-label="Undo" disabled={!canUndoRedo.undo || placing !== null} onClick={undo}><UndoIcon /></button>
                    <button className="wb-icon-btn" title="Redo — Ctrl Shift Z" aria-label="Redo" disabled={!canUndoRedo.redo || placing !== null} onClick={redo}><RedoIcon /></button>
                </div>
            </div>
        </div>
    );
}
