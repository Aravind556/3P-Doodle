import { useEffect, useMemo, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { Navigate, useNavigate, useSearchParams } from 'react-router-dom';
import { useToast } from '../components/Toast';
import { useAuth } from '../context/AuthContext';
import { canvasToBlob, paintMask, subjectRegion, WHOLE_PHOTO } from '../lib/mask';
import { Sam2 } from '../lib/sam2';
import type { Box } from '../lib/sam2';
import { saveStencil } from '../lib/savedStencils';
import { addBox, addClick, extendClick, joined, removeBox, removeClick } from '../lib/selection';
import type { Ask, SelectedObject, Selection } from '../lib/selection';
import { requestSketch } from '../lib/sketch';
import { setPendingStencil, toBoardStrokes, withDetail } from '../lib/stencil';
import type { SketchResult } from '../lib/stencil';
import { drawStroke } from '../lib/strokeRenderer';
import './StencilPage.css';

const MAX_PHOTO_SIDE = 2048;   // kept in memory
const MODEL_PHOTO_SIDE = 1024; // what SAM2 gets
const MAX_SENT_SIDE = 1024;    // what the sketch endpoint gets (it works at this size anyway)
const MIN_BOX_SIZE = 8;        // screen px; a shorter drag is a click
const DEFAULT_DETAIL = 0.5;
const MAX_DETAIL = 0.8;
const SKETCH_CUTOFF = 0.2;     // low = all the lines; the Detail slider then hides the weak ones here

type Mode = 'new' | 'extend' | 'remove';
const MODES: { mode: Mode; label: string; title: string }[] = [
    { mode: 'new', label: 'New object', title: 'Click or box another person or thing' },
    { mode: 'extend', label: 'Add part', title: 'Click a part that is missing from the nearest selection' },
    { mode: 'remove', label: 'Remove part', title: 'Click or box a part that should not be selected' },
];

interface Drag { startX: number; startY: number; box: Box | null; mode: Mode }

type Result =
    | { kind: 'strokes'; sketch: SketchResult; photoUrl: string; mask: string }
    | { kind: 'image'; url: string };

export function StencilPage() {
    const navigate = useNavigate();
    const toast = useToast();
    const { session } = useAuth();
    const [searchParams] = useSearchParams();
    const roomCode = (searchParams.get('room') || '').toUpperCase();

    const [loadAttempt, setLoadAttempt] = useState(0);
    const [model, setModel] = useState<'loading' | 'ready' | 'failed'>('loading');
    const [downloaded, setDownloaded] = useState(0);
    const [photo, setPhoto] = useState<HTMLCanvasElement | null>(null);
    const [prepared, setPrepared] = useState(false); // SAM2 has seen this photo
    const [history, setHistory] = useState<Selection[]>([]); // one entry per change, for Undo
    const [thinking, setThinking] = useState(false);
    const [drag, setDrag] = useState<Drag | null>(null);
    const [mode, setMode] = useState<Mode>('new');
    const [detail, setDetail] = useState(DEFAULT_DETAIL);
    const [sketching, setSketching] = useState(false);
    const [result, setResult] = useState<Result | null>(null);

    const samRef = useRef<Sam2 | null>(null);
    const photoCanvasRef = useRef<HTMLCanvasElement>(null);
    const resultCanvasRef = useRef<HTMLCanvasElement>(null);
    const latestPhoto = useRef(0);
    const historyRef = useRef<Selection[]>([]);
    const changesRef = useRef<Promise<void>>(Promise.resolve());
    const waitingRef = useRef(0);
    const requestRef = useRef<AbortController | null>(null);

    useEffect(() => {
        const sam = new Sam2(setDownloaded);
        samRef.current = sam;
        let active = true;
        sam.ready.then(() => { if (active) setModel('ready'); }, () => { if (active) setModel('failed'); });
        return () => { active = false; sam.dispose(); };
    }, [loadAttempt]);

    useEffect(() => () => requestRef.current?.abort(), []);

    const selection = history.at(-1);
    const mask = useMemo(() => joined(selection ?? []), [selection]);

    // The photo, with everything outside the selection dimmed.
    useEffect(() => {
        const canvas = photoCanvasRef.current;
        const ctx = canvas?.getContext('2d');
        if (!canvas || !ctx || !photo) return;
        const scale = Math.min(1, 1200 / Math.max(photo.width, photo.height));
        canvas.width = Math.round(photo.width * scale);
        canvas.height = Math.round(photo.height * scale);
        ctx.drawImage(photo, 0, 0, canvas.width, canvas.height);
        if (mask) ctx.drawImage(paintMask(mask, WHOLE_PHOTO, canvas.width, canvas.height, [91, 87, 209, 70], [20, 10, 12, 170]), 0, 0);
    }, [photo, mask, result]);

    // Moving the slider only filters the lines we already have; the server is not asked again.
    const sketch = useMemo(() => (result?.kind === 'strokes' ? withDetail(result.sketch, detail) : null), [result, detail]);

    useEffect(() => {
        const canvas = resultCanvasRef.current;
        const ctx = canvas?.getContext('2d');
        if (!canvas || !ctx || !sketch) return;
        const { width, height } = sketch;
        canvas.width = width * 2; // sharper on high-density screens
        canvas.height = height * 2;
        ctx.scale(2, 2);
        toBoardStrokes(sketch, { x: 0, y: 0, width, height }, 'st-0', '').forEach((s) => drawStroke(ctx, s));
    }, [sketch]);

    if (!roomCode) return <Navigate to="/Home" />;

    const choosePhoto = async (file: File | undefined) => {
        if (!file) return;
        const turn = ++latestPhoto.current;
        requestRef.current?.abort();
        let canvas: HTMLCanvasElement;
        try {
            const bitmap = await createImageBitmap(file, { imageOrientation: 'from-image' });
            canvas = scaled(bitmap, 0, 0, bitmap.width, bitmap.height, MAX_PHOTO_SIDE);
            bitmap.close();
        } catch {
            toast.show('error', "This file can't be opened as a photo. Try a JPG or PNG.");
            return;
        }
        if (turn !== latestPhoto.current) return;
        setPhoto(canvas);
        setPrepared(false);
        updateHistory([]);
        setMode('new');
        setDrag(null);
        setResult(null);

        const sam = samRef.current;
        if (!sam) return;
        try {
            await sam.ready;
            const small = scaled(canvas, 0, 0, canvas.width, canvas.height, MODEL_PHOTO_SIDE);
            await sam.encode(small.getContext('2d')!.getImageData(0, 0, small.width, small.height));
            if (turn === latestPhoto.current) setPrepared(true);
        } catch {
            if (turn === latestPhoto.current && samRef.current === sam) toast.show('error', "The photo couldn't be prepared. Please try again.");
        }
    };

    const updateHistory = (next: Selection[]) => {
        historyRef.current = next;
        setHistory(next);
    };

    /** Runs one change after the other, because each builds on the selection the previous one left. */
    const change = (edit: (selection: Selection, ask: Ask) => Promise<Selection>) => {
        const turn = latestPhoto.current;
        waitingRef.current++;
        setThinking(true);
        changesRef.current = changesRef.current.then(async () => {
            try {
                if (turn !== latestPhoto.current) return;
                const before = historyRef.current.at(-1) ?? [];
                const after = await edit(before, (prompt) => samRef.current!.segment(prompt));
                if (turn === latestPhoto.current && after !== before) updateHistory([...historyRef.current, after]);
            } catch {
                if (turn === latestPhoto.current) toast.show('error', "The selection didn't work. Please try again.");
            } finally {
                if (--waitingRef.current === 0) setThinking(false);
            }
        });
    };

    const dropObject = (object: SelectedObject) => change(async (s) => s.filter((o) => o !== object));

    const startDrag = (e: React.PointerEvent<HTMLDivElement>) => {
        if (!prepared || sketching || (e.button !== 0 && e.button !== 2)) return;
        e.currentTarget.setPointerCapture(e.pointerId);
        setDrag({ startX: e.clientX, startY: e.clientY, box: null, mode: !mask ? 'new' : e.button === 2 || e.shiftKey ? 'remove' : mode });
    };

    const moveDrag = (e: React.PointerEvent<HTMLDivElement>) => {
        if (!drag || (!drag.box && Math.hypot(e.clientX - drag.startX, e.clientY - drag.startY) < MIN_BOX_SIZE)) return;
        const photoBox = e.currentTarget.getBoundingClientRect();
        const x = (v: number) => Math.min(1, Math.max(0, (v - photoBox.left) / photoBox.width));
        const y = (v: number) => Math.min(1, Math.max(0, (v - photoBox.top) / photoBox.height));
        setDrag({ ...drag, box: {
            left: x(Math.min(drag.startX, e.clientX)), right: x(Math.max(drag.startX, e.clientX)),
            top: y(Math.min(drag.startY, e.clientY)), bottom: y(Math.max(drag.startY, e.clientY)),
        } });
    };

    const endDrag = (e: React.PointerEvent<HTMLDivElement>) => {
        if (!drag) return;
        setDrag(null);
        const { box, mode: used } = drag;
        if (box) {
            change((s, ask) => (used === 'remove' ? removeBox : addBox)(s, box, ask));
            return;
        }
        const photoBox = e.currentTarget.getBoundingClientRect();
        const at = { x: (drag.startX - photoBox.left) / photoBox.width, y: (drag.startY - photoBox.top) / photoBox.height, keep: used !== 'remove' };
        change((s, ask) => ({ new: addClick, extend: extendClick, remove: removeClick })[used](s, at, ask));
    };

    const makeSketch = async () => {
        const region = mask && subjectRegion(mask);
        if (!photo || !mask || !region) return;
        requestRef.current?.abort();
        const controller = new AbortController();
        requestRef.current = controller;
        setSketching(true);
        try {
            const crop = scaled(photo, region.x * photo.width, region.y * photo.height,
                region.width * photo.width, region.height * photo.height, MAX_SENT_SIDE);
            const maskImage = paintMask(mask, region, crop.width, crop.height, [255, 255, 255, 255], [0, 0, 0, 255]);
            const response = await requestSketch(
                await canvasToBlob(crop, 'image/jpeg', 0.92), await canvasToBlob(maskImage, 'image/png'),
                SKETCH_CUTOFF, controller.signal);
            if (response.kind === 'image') {
                setResult({ kind: 'image', url: URL.createObjectURL(response.image) });
            } else {
                const cutout = crop.getContext('2d')!;
                cutout.globalCompositeOperation = 'destination-in';
                cutout.drawImage(paintMask(mask, region, crop.width, crop.height, [0, 0, 0, 255], [0, 0, 0, 0]), 0, 0);
                const photoUrl = URL.createObjectURL(await canvasToBlob(crop, 'image/png'));
                if (!controller.signal.aborted) setResult({ kind: 'strokes', sketch: response.sketch, photoUrl, mask: maskImage.toDataURL('image/png') });
            }
        } catch (e) {
            toast.showError(e);
        } finally {
            if (requestRef.current === controller) setSketching(false);
        }
    };

    const continueToBoard = () => {
        if (result?.kind !== 'strokes' || !sketch) return;
        // Not awaited: placing works even if saving fails.
        if (session) saveStencil(session.access_token, sketch, result.mask).catch(toast.showError);
        setPendingStencil({ roomCode, sketch, photoUrl: result.photoUrl });
        navigate(`/playground?room=${roomCode}`);
    };

    const noLines = sketch?.strokes.length === 0;

    let status: ReactNode;
    if (model === 'failed') {
        status = <>The selection tool couldn't be loaded. <button className="stencil-link" onClick={() => { setModel('loading'); setDownloaded(0); setLoadAttempt((n) => n + 1); setPhoto(null); }}>Try again</button></>;
    } else if (result) {
        status = noLines ? 'No lines were found. Try more detail or a different selection.' : 'This is your stencil. It is saved when you continue, and you choose its size on the board.';
    } else if (sketching) {
        status = 'Drawing the lines…';
    } else if (model === 'loading') {
        status = downloaded > 0 && downloaded < 1 ? `Getting the selection tool ready… ${Math.round(downloaded * 100)}% (only the first time)` : 'Getting the selection tool ready…';
    } else if (photo && !prepared) {
        status = 'Looking at your photo…';
    } else if (photo) {
        status = !mask ? 'Click each person or thing you want to draw, or drag a box around it.'
            : mode === 'remove' ? 'Click a part that should go, or × to drop everything that belongs to it.'
            : mode === 'extend' ? 'Click the part that is missing. Two or three clicks may be needed.'
            : 'Click or box another one to add it. To correct a selection, use Add part or Remove part.';
    } else {
        status = 'Choose a photo to start.';
    }

    const filePicker = (label: string, className: string) => (
        <label className={className}>
            {label}
            <input type="file" accept="image/*" onChange={(e) => { void choosePhoto(e.target.files?.[0]); e.target.value = ''; }} />
        </label>
    );

    return (
        <div className="stencil-page">
            <header className="stencil-header">
                <button className="stencil-button" onClick={() => navigate(`/options?room=${roomCode}`)}>Back</button>
                <h1>Make your own stencil</h1>
                {photo && filePicker('Other photo', 'stencil-button')}
            </header>

            <p className="stencil-status" role="status">{status}</p>

            <main className="stencil-stage">
                {!photo && filePicker('Choose a photo', 'stencil-drop')}
                {photo && !result && (
                    <div className={`stencil-photo-box ${prepared && !thinking ? 'is-ready' : ''}`} onPointerDown={startDrag} onPointerMove={moveDrag} onPointerUp={endDrag} onPointerCancel={() => setDrag(null)} onContextMenu={(e) => e.preventDefault()}>
                        <canvas ref={photoCanvasRef} />
                        {selection?.map((object, i) => <ObjectMarks key={i} object={object} onDrop={mode === 'remove' ? () => dropObject(object) : undefined} />)}
                        {drag?.box && <span className={`stencil-drag-box ${drag.mode === 'remove' ? 'remove' : ''}`} style={placed(drag.box)} />}
                    </div>
                )}
                {result?.kind === 'strokes' && <canvas ref={resultCanvasRef} className="stencil-result" />}
                {result?.kind === 'image' && <img src={result.url} className="stencil-result" alt="Line drawing of your photo" />}
            </main>

            {photo && !result && (
                <footer className="stencil-actions">
                    <div className="stencil-modes" role="group" aria-label="What a click does">
                        {MODES.map((m) => (
                            <button key={m.mode} className="stencil-button" title={m.title} aria-pressed={mode === m.mode} disabled={m.mode !== 'new' && !mask} onClick={() => setMode(m.mode)}>{m.label}</button>
                        ))}
                    </div>
                    <button className="stencil-button" disabled={history.length === 0 || sketching || thinking} onClick={() => updateHistory(history.slice(0, -1))}>Undo</button>
                    <button className="stencil-button" disabled={history.length === 0 || sketching || thinking} onClick={() => { setMode('new'); updateHistory([]); }}>Reset</button>
                    <button className="stencil-button primary" disabled={!mask || sketching || thinking} onClick={() => void makeSketch()}>{sketching ? 'Creating…' : 'Create stencil'}</button>
                </footer>
            )}
            {result && (
                <footer className="stencil-actions">
                    <button className="stencil-button" disabled={sketching} onClick={() => setResult(null)}>Change selection</button>
                    {result.kind === 'strokes' ? (
                        <>
                            <label className="stencil-detail">
                                Detail
                                <input type="range" min={0.2} max={MAX_DETAIL} step={0.1} value={detail}
                                    onChange={(e) => setDetail(Number(e.target.value))} />
                            </label>
                            <button className="stencil-button primary" disabled={sketching || noLines} onClick={continueToBoard}>Continue to board</button>
                        </>
                    ) : (
                        <a className="stencil-button primary" href={result.url} download="stencil.png">Download image</a>
                    )}
                </footer>
            )}
        </div>
    );
}

/** The clicks that made one object. While removing, its first mark is a button that drops the object. */
function ObjectMarks({ object, onDrop }: { object: SelectedObject; onDrop?: () => void }) {
    const { points, box } = object.prompt;
    const first = points.find((p) => p.keep) ?? { x: (box!.left + box!.right) / 2, y: (box!.top + box!.bottom) / 2 };
    return (
        <>
            {points.filter((p) => p !== first || !onDrop).map((p, i) => (
                <span key={i} className={`stencil-point ${p.keep ? 'keep' : 'remove'}`} style={{ left: `${p.x * 100}%`, top: `${p.y * 100}%` }} />
            ))}
            {onDrop && (
                <button className="stencil-drop-object" title="Remove all of this" aria-label="Remove all of this" style={{ left: `${first.x * 100}%`, top: `${first.y * 100}%` }}
                    onPointerDown={(e) => e.stopPropagation()} onClick={onDrop}>×</button>
            )}
        </>
    );
}

const placed = (box: Box) => ({
    left: `${box.left * 100}%`, top: `${box.top * 100}%`, width: `${(box.right - box.left) * 100}%`, height: `${(box.bottom - box.top) * 100}%`,
});

/** Copies part of an image to a new canvas whose long side is at most `maxSide`. */
function scaled(source: CanvasImageSource, x: number, y: number, width: number, height: number, maxSide: number): HTMLCanvasElement {
    const scale = Math.min(1, maxSide / Math.max(width, height));
    const canvas = document.createElement('canvas');
    canvas.width = Math.max(1, Math.round(width * scale));
    canvas.height = Math.max(1, Math.round(height * scale));
    const ctx = canvas.getContext('2d')!;
    ctx.fillStyle = '#fff'; // transparent PNGs would turn black as JPEG
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    ctx.imageSmoothingQuality = 'high';
    ctx.drawImage(source, x, y, width, height, 0, 0, canvas.width, canvas.height);
    return canvas;
}
