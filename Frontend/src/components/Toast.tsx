import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { ApiError } from '../lib/api';
import './Toast.css';

type ToastKind = 'error' | 'info' | 'success';

interface ToastItem {
    id: number;
    kind: ToastKind;
    message: string;
    /** Seconds until the action can be retried; shown as a live countdown. */
    retryAt?: number;
}

interface ToastApi {
    show: (kind: ToastKind, message: string, options?: { retryAfterSeconds?: number }) => void;
    /** Shows the right popup for any error: rate limits get a countdown, others their safe message. */
    showError: (error: unknown) => void;
}

const ToastContext = createContext<ToastApi | null>(null);
const MAX_VISIBLE = 3;
const DEDUPE_MS = 8000;

export function ToastProvider({ children }: { children: ReactNode }) {
    const [toasts, setToasts] = useState<ToastItem[]>([]);
    // Clock for the countdowns, advanced by an interval (render itself must stay pure).
    const [now, setNow] = useState(() => Date.now());
    const nextId = useRef(1);
    const lastShown = useRef(new Map<string, number>());

    const dismiss = useCallback((id: number) => setToasts((t) => t.filter((x) => x.id !== id)), []);

    const show = useCallback<ToastApi['show']>((kind, message, options) => {
        const now = Date.now();
        // The same message again within a few seconds (e.g. a reconnect loop) is shown once.
        const last = lastShown.current.get(message);
        if (last && now - last < DEDUPE_MS) return;
        lastShown.current.set(message, now);

        const id = nextId.current++;
        const retryAt = options?.retryAfterSeconds ? now + options.retryAfterSeconds * 1000 : undefined;
        setNow(now);
        setToasts((t) => [...t, { id, kind, message, retryAt }].slice(-MAX_VISIBLE));
        const lifetime = Math.min(20_000, Math.max(6_000, (options?.retryAfterSeconds ?? 0) * 1000 + 1_000));
        window.setTimeout(() => dismiss(id), lifetime);
    }, [dismiss]);

    const showError = useCallback<ToastApi['showError']>((error) => {
        if (error instanceof DOMException && error.name === 'AbortError') return;
        if (error instanceof ApiError) {
            if (error.code === 'RATE_LIMITED' || error.status === 429) {
                show('error', "You're going a bit fast.", { retryAfterSeconds: error.retryAfter ?? 10 });
                return;
            }
            show('error', error.message);
            return;
        }
        show('error', 'Something went wrong. Please try again.');
    }, [show]);

    // Tick once a second while a countdown is visible.
    const hasCountdown = toasts.some((t) => t.retryAt && t.retryAt > now);
    useEffect(() => {
        if (!hasCountdown) return;
        const timer = window.setInterval(() => setNow(Date.now()), 1000);
        return () => window.clearInterval(timer);
    }, [hasCountdown]);

    const api = useMemo(() => ({ show, showError }), [show, showError]);

    return (
        <ToastContext.Provider value={api}>
            {children}
            <div className="toast-region" aria-live="polite">
                {toasts.map((t) => {
                    const secondsLeft = t.retryAt ? Math.ceil((t.retryAt - now) / 1000) : 0;
                    return (
                        <div key={t.id} className={`toast toast-${t.kind}`} role={t.kind === 'error' ? 'alert' : 'status'}>
                            <span className="toast-message">
                                {t.message}
                                {t.retryAt && (
                                    <span className="toast-retry">
                                        {secondsLeft > 0 ? ` Try again in ${secondsLeft}s.` : ' You can try again now.'}
                                    </span>
                                )}
                            </span>
                            <button className="toast-close" aria-label="Dismiss" onClick={() => dismiss(t.id)}>×</button>
                        </div>
                    );
                })}
            </div>
        </ToastContext.Provider>
    );
}

// eslint-disable-next-line react-refresh/only-export-components
export function useToast(): ToastApi {
    const ctx = useContext(ToastContext);
    if (!ctx) throw new Error('useToast must be used inside <ToastProvider>');
    return ctx;
}
