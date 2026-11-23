import { Client } from '@stomp/stompjs';
import type { IFrame } from '@stomp/stompjs';
import SockJS from 'sockjs-client';

// `roomCode` is sent as ?room=CODE so the load balancer can pin every socket for a
// room to the same backend instance (nginx: `hash $arg_room consistent`). The room's
// whiteboard state lives in that instance's memory, so splitting a room across
// instances would let them overwrite each other's snapshots.
export function createStompClient(apiUrl: string, accessToken: string, debugLabel?: string, roomCode?: string) {
    const query = roomCode ? `?room=${encodeURIComponent(roomCode)}` : '';
    return new Client({
        webSocketFactory: () => new SockJS(`${apiUrl}/ws${query}`),
        connectHeaders: {
            Authorization: `Bearer ${accessToken}`,
        },
        debug: (message) => {
            if (import.meta.env.DEV) {
                console.log(debugLabel ? `[${debugLabel}] ${message}` : message);
            }
        },
        reconnectDelay: 5000,
        heartbeatIncoming: 4000,
        heartbeatOutgoing: 4000,
    });
}

export interface RealtimeError {
    code: string;
    message: string;
}

/** The backend sends per-user errors (rate limits, rejected draw events) to this destination. */
export const USER_ERRORS_DESTINATION = '/user/queue/errors';

/** Call from onConnect: forwards errors the server sends to this user. */
export function subscribeToErrors(client: Client, onError: (error: RealtimeError) => void) {
    return client.subscribe(USER_ERRORS_DESTINATION, (message) => {
        try {
            const body = JSON.parse(message.body) as { error?: string; message?: string };
            onError({ code: body.error ?? 'ERROR', message: body.message ?? 'Something went wrong.' });
        } catch {
            onError({ code: 'ERROR', message: 'Something went wrong.' });
        }
    });
}

/** Turns a STOMP ERROR frame (a rejected connect/subscribe) into a code + safe message. */
export function parseStompError(frame: IFrame): RealtimeError {
    try {
        const body = JSON.parse(frame.body) as { error?: string; message?: string };
        if (body.error) return { code: body.error, message: body.message ?? 'The connection was rejected.' };
    } catch {
        // not JSON: fall back to the header
    }
    return { code: 'CONNECTION_REJECTED', message: frame.headers['message'] || 'The connection was rejected. Please try again.' };
}
