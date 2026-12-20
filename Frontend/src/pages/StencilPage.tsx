import { useEffect, useMemo, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { Navigate, useNavigate, useSearchParams } from 'react-router-dom';
import { useToast } from '../components/Toast';
import { useAuth } from '../context/AuthContext';
import { canvasToBlob, paintMask, subjectRegion, WHOLE_PHOTO } from '../lib/mask';
import type { MaskGrid } from '../lib/mask';
import { Sam2 } from '../lib/sam2';
import type { ClickPoint } from '../lib/sam2';
import { saveStencil } from '../lib/savedStencils';
import { requestSketch } from '../lib/sketch';
import { setPendingStencil, toBoardStrokes, withDetail } from '../lib/stencil';
import type { SketchResult } from '../lib/stencil';
import { drawStroke } from '../lib/strokeRenderer';
import './StencilPage.css';

const MAX_PHOTO_SIDE = 2048;   // kept in memory
const MODEL_PHOTO_SIDE = 1024; // what SAM2 gets
const MAX_SENT_SIDE = 1024;    // what the sketch endpoint gets (it works at this size anyway)
const DEFAULT_DETAIL = 0.5;
const MAX_DETAIL = 0.8;
const SKETCH_CUTOFF = 0.2;     // low = all the lines; the Detail slider then hides the weak ones here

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
    const [points, setPoints] = useState<ClickPoint[]>([]);
    const [mask, setMask] = useState<MaskGrid | null>(null);
    const [removing, setRemoving] = useState(false);
    const [detail, setDetail] = useState(DEFAULT_DETAIL);
    const [sketching, setSketching] = useState(false);
    const [result, setResult] = useState<Result | null>(null);

    const samRef = useRef<Sam2 | null>(null);
    const photoCanvasRef = useRef<HTMLCanvasElement>(null);
    const resultCanvasRef = useRef<HTMLCanvasElement>(null);
    const latestPhoto = useRef(0);
    const latestClick = useRef(0);
    const requestRef = useRef<AbortController | null>(null);

    useEffect(() => {
        const sam = new Sam2(setDownloaded);
        samRef.current = sam;
        let active = true;
        sam.ready.then(() => { if (active) setModel('ready'); }, () => { if (active) setModel('failed'); });
        return () => { active = false; sam.dispose(); };
    }, [loadAttempt]);

    useEffect(() => () => requestRef.current?.abort(), []);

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
        latestClick.current++;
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
        setPoints([]);
        setMask(null);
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

    const select = async (next: ClickPoint[]) => {
        const turn = ++latestClick.current;
        setPoints(next);
        // Without a point on the subject there is nothing to select.
        if (!next.some((p) => p.keep)) { setMask(null); return; }
        try {
            const found = await samRef.current!.segment(next);
            if (turn === latestClick.current) setMask(found);
        } catch {
            if (turn === latestClick.current) toast.show('error', "The selection didn't work. Please try again.");
        }
    };

    const handlePhotoClick = (e: React.PointerEvent<HTMLDivElement>) => {
        if (!prepared || sketching || (e.button !== 0 && e.button !== 2)) return;
        const box = e.currentTarget.getBoundingClientRect();
        const keep = !(removing || e.button === 2 || e.shiftKey);
        void select([...points, { x: (e.clientX - box.left) / box.width, y: (e.clientY - box.top) / box.height, keep }]);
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
        status = mask ? 'Click to add more, or remove parts you don’t want.' : 'Click on what you want to draw.';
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
                    <div className={`stencil-photo-box ${prepared ? 'is-ready' : ''}`} onPointerDown={handlePhotoClick} onContextMenu={(e) => e.preventDefault()}>
                        <canvas ref={photoCanvasRef} />
                        {points.map((p, i) => (
                            <span key={i} className={`stencil-point ${p.keep ? 'keep' : 'remove'}`} style={{ left: `${p.x * 100}%`, top: `${p.y * 100}%` }} />
                        ))}
                    </div>
                )}
                {result?.kind === 'strokes' && <canvas ref={resultCanvasRef} className="stencil-result" />}
                {result?.kind === 'image' && <img src={result.url} className="stencil-result" alt="Line drawing of your photo" />}
            </main>

            {photo && !result && (
                <footer className="stencil-actions">
                    <div className="stencil-modes" role="group" aria-label="What a click does">
                        <button className="stencil-button" aria-pressed={!removing} onClick={() => setRemoving(false)}>Add</button>
                        <button className="stencil-button" aria-pressed={removing} disabled={!mask} onClick={() => setRemoving(true)}>Remove</button>
                    </div>
                    <button className="stencil-button" disabled={points.length === 0 || sketching} onClick={() => void select(points.slice(0, -1))}>Undo</button>
                    <button className="stencil-button" disabled={points.length === 0 || sketching} onClick={() => { setRemoving(false); void select([]); }}>Reset</button>
                    <button className="stencil-button primary" disabled={!mask || sketching} onClick={() => void makeSketch()}>{sketching ? 'Creating…' : 'Create stencil'}</button>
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
