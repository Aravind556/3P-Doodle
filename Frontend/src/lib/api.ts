/**
 * Every REST call goes through apiRequest: it attaches the token, parses the backend's error
 * body ({ error, message, retryAfter }) and throws an ApiError with a message that is safe to
 * show. Network failures and bodies that aren't JSON get a sensible fallback message.
 */
export class ApiError extends Error {
    readonly status: number;
    readonly code: string;
    readonly retryAfter?: number;

    constructor(status: number, code: string, message: string, retryAfter?: number) {
        super(message);
        this.name = 'ApiError';
        this.status = status;
        this.code = code;
        this.retryAfter = retryAfter;
    }
}

export const API_URL = (import.meta.env.VITE_API_URL as string | undefined) || 'http://localhost:8080';

interface RequestOptions {
    method?: 'GET' | 'POST' | 'DELETE';
    token?: string;
    body?: unknown;
    signal?: AbortSignal;
}

interface ErrorBody {
    error?: string;
    message?: string;
    retryAfter?: number;
}

export async function apiRequest<T>(path: string, options: RequestOptions = {}): Promise<T> {
    const headers: Record<string, string> = {};
    if (options.token) headers.Authorization = `Bearer ${options.token}`;
    if (options.body !== undefined) headers['Content-Type'] = 'application/json';

    let res: Response;
    try {
        res = await fetch(`${API_URL}${path}`, {
            method: options.method ?? 'GET',
            headers,
            body: options.body !== undefined ? JSON.stringify(options.body) : undefined,
            signal: options.signal,
        });
    } catch (e) {
        if (e instanceof DOMException && e.name === 'AbortError') throw e;
        throw new ApiError(0, 'NETWORK', "Can't reach the server. Check your connection and try again.");
    }

    if (res.status === 204) return undefined as T;
    const text = await res.text();
    let data: unknown = null;
    try {
        data = text ? JSON.parse(text) : null;
    } catch {
        data = null;
    }
    if (res.ok) return data as T;

    const body = (data && typeof data === 'object' ? data : {}) as ErrorBody;
    const headerRetry = Number(res.headers.get('Retry-After'));
    const retryAfter = typeof body.retryAfter === 'number'
        ? body.retryAfter
        : Number.isFinite(headerRetry) && headerRetry > 0 ? headerRetry : undefined;
    throw new ApiError(res.status, body.error ?? `HTTP_${res.status}`, body.message ?? fallbackMessage(res.status, retryAfter), retryAfter);
}

function fallbackMessage(status: number, retryAfter?: number): string {
    if (status === 429) return `Too many requests. Please try again in ${retryAfter ?? 'a few'} seconds.`;
    if (status === 401) return 'Your session has expired. Please sign in again.';
    if (status === 503) return 'The service is temporarily unavailable. Please try again in a few seconds.';
    if (status >= 500) return 'Something went wrong on our side. Please try again.';
    return 'The request could not be completed.';
}
