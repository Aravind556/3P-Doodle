export type RoomState = 'WAITING' | 'PAIRED';

export interface RoomSummary {
    code: string;
    status: RoomState;
    partner?: string | null;
    partnerEmail?: string | null;
    /** The partner removed this room from their list. */
    partnerLeft: boolean;
    /** True for the member who created the room. */
    owner: boolean;
    createdAt: number;
    /** WAITING rooms only: when the join code stops working. */
    joinExpiresAt?: number | null;
}

export interface RoomList {
    rooms: RoomSummary[];
    max: number;
}

export interface RoomStatusEvent {
    roomCode: string;
    status: 'NO_ROOM' | 'WAITING' | 'PAIRED' | 'PARTNER_LEFT';
    partner?: string;
    partnerEmail?: string;
    message?: string;
}
