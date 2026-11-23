import { useCallback, useEffect, useState } from 'react';
import { motion, AnimatePresence } from 'framer-motion';
import { useNavigate } from 'react-router-dom';

import { useAuth } from '../context/AuthContext';
import { PopUp } from '../components/pop_up';
import { Loading } from '../components/Loading';
import { HomeBackground } from '../components/StaticLayers';
import { useToast } from '../components/Toast';
import { apiRequest, API_URL } from '../lib/api';
import { createStompClient, parseStompError } from '../lib/realtime';
import type { RoomList, RoomStatusEvent, RoomSummary } from '../lib/room';

import './HomePage.css';

const HOME_IMAGES = [
    '/assets/Home/backgroung.png',
    '/assets/Home/middle-slate.png',
    '/assets/Home/bear.png',
    '/assets/Home/Left.png',
    '/assets/Home/right-top.png',
    '/assets/Home/right-bottom.png',
];

function minutesLeft(expiresAt?: number | null): string {
    if (!expiresAt) return '';
    const ms = expiresAt - Date.now();
    if (ms <= 0) return 'expired';
    const m = Math.ceil(ms / 60_000);
    return `code works for ${m} more min`;
}

export function AuthSuccess() {
    const { session, logout } = useAuth();
    const navigate = useNavigate();
    const toast = useToast();

    const [rooms, setRooms] = useState<RoomSummary[] | null>(null);
    const [maxRooms, setMaxRooms] = useState(5);
    const [friendCode, setFriendCode] = useState('');
    const [busy, setBusy] = useState(false);
    const [waitingCode, setWaitingCode] = useState<string | null>(null);
    const [confirmDelete, setConfirmDelete] = useState<string | null>(null);
    const [pairedPartner, setPairedPartner] = useState<{ code: string; partner?: string } | null>(null);
    const [imagesLoaded, setImagesLoaded] = useState(false);

    const token = session?.access_token;
    const atLimit = rooms !== null && rooms.length >= maxRooms;
    const waitingRoom = rooms?.find((r) => r.code === waitingCode && r.status === 'WAITING') ?? null;

    // Preload critical images to prevent stutter
    useEffect(() => {
        let loaded = 0;
        const done = () => {
            loaded++;
            if (loaded >= HOME_IMAGES.length) setImagesLoaded(true);
        };
        HOME_IMAGES.forEach((url) => {
            const img = new Image();
            img.src = url;
            img.onload = done;
            img.onerror = done;
        });
    }, []);

    const loadRooms = useCallback(async () => {
        if (!token) return;
        try {
            const data = await apiRequest<RoomList>('/room/list', { token });
            setRooms(data.rooms);
            setMaxRooms(data.max);
        } catch (e) {
            toast.showError(e);
            setRooms((prev) => prev ?? []); // still render the page; the user can retry
        }
    }, [token, toast]);

    useEffect(() => {
        loadRooms();
    }, [loadRooms]);

    // While a room waits for a partner, listen for the PAIRED push.
    useEffect(() => {
        if (!token || !waitingCode) return;
        const code = waitingCode;
        const client = createStompClient(API_URL, token, 'AuthSuccess', code);
        client.onConnect = () => {
            client.subscribe(`/topic/room/${code}`, (message) => {
                const event: RoomStatusEvent = JSON.parse(message.body);
                if (event.status === 'PAIRED') {
                    setPairedPartner({ code, partner: event.partner });
                    setWaitingCode(null);
                    loadRooms();
                } else if (event.status === 'NO_ROOM') {
                    setWaitingCode(null);
                    loadRooms();
                }
            });
        };
        client.onStompError = (frame) => {
            const err = parseStompError(frame);
            toast.show('error', err.message);
            if (err.code === 'UNAUTHORIZED') client.deactivate();
        };
        client.activate();
        return () => {
            client.deactivate();
        };
    }, [token, waitingCode, loadRooms, toast]);

    const createRoom = async () => {
        if (!token) return;
        setBusy(true);
        try {
            const room = await apiRequest<RoomSummary>('/room/create', { method: 'POST', token });
            setRooms((prev) => [room, ...(prev ?? []).filter((r) => r.code !== room.code)]);
            setWaitingCode(room.code);
        } catch (e) {
            toast.showError(e);
            loadRooms();
        } finally {
            setBusy(false);
        }
    };

    const joinRoom = async () => {
        const code = friendCode.trim().toUpperCase();
        if (code.length !== 6) {
            toast.show('error', 'Room codes are 6 letters and numbers.');
            return;
        }
        if (!token) return;
        setBusy(true);
        try {
            const room = await apiRequest<RoomSummary>('/room/join', { method: 'POST', token, body: { code } });
            setFriendCode('');
            await loadRooms();
            if (room.status === 'PAIRED') {
                setPairedPartner({ code: room.code, partner: room.partner ?? undefined });
            } else {
                setWaitingCode(room.code); // rejoined my own waiting room
            }
        } catch (e) {
            toast.showError(e);
        } finally {
            setBusy(false);
        }
    };

    const deleteRoom = async (code: string) => {
        if (!token) return;
        setBusy(true);
        try {
            await apiRequest<void>(`/room/${code}`, { method: 'DELETE', token });
            setConfirmDelete(null);
            if (waitingCode === code) setWaitingCode(null);
            setRooms((prev) => (prev ?? []).filter((r) => r.code !== code));
            toast.show('success', `Room ${code} removed from your list.`);
        } catch (e) {
            toast.showError(e);
            loadRooms();
        } finally {
            setBusy(false);
        }
    };

    const openRoom = (room: RoomSummary) => {
        if (room.status === 'WAITING') setWaitingCode(room.code);
        else navigate(`/options?room=${room.code}`);
    };

    const ready = rooms !== null && imagesLoaded;

    return (
        <div className="home-page-container">
            <HomeBackground />

            <AnimatePresence mode="wait">
                {!ready && (
                    <motion.div key="loading-screen" initial={{ opacity: 1 }} exit={{ opacity: 0 }} transition={{ duration: 0.5 }} className="fixed inset-0 z-[100]">
                        <Loading />
                    </motion.div>
                )}
            </AnimatePresence>

            {ready && (
                <>
                    <motion.div
                        className="central-panel"
                        initial={{ opacity: 0, y: 30 }}
                        animate={{ opacity: 1, y: 0 }}
                        transition={{ duration: 0.8, ease: 'easeOut', delay: 0.2 }}
                    >
                        {waitingRoom ? (
                            <div className="waiting-room">
                                <h2>Your Room Code</h2>
                                <div className="room-code-display">{waitingRoom.code}</div>
                                <p className="waiting-text">Waiting for your friend to join… ({minutesLeft(waitingRoom.joinExpiresAt)})</p>
                                <div className="loading-dots"><span></span><span></span><span></span></div>
                                <div className="waiting-actions">
                                    <button className="secondary-room-btn" onClick={() => setWaitingCode(null)}>My rooms</button>
                                    <button className="cancel-room-btn" disabled={busy} onClick={() => deleteRoom(waitingRoom.code)}>Cancel room</button>
                                </div>
                            </div>
                        ) : (
                            <div className="room-setup rooms-panel">
                                <h2>Your rooms <span className="room-count">({rooms!.length}/{maxRooms})</span></h2>

                                {rooms!.length === 0 ? (
                                    <p className="rooms-empty">No saved rooms yet. Create one, or join a friend's with their code.</p>
                                ) : (
                                    <ul className="room-list">
                                        {rooms!.map((room) => (
                                            <li key={room.code} className="room-row">
                                                <div className="room-row-info">
                                                    <span className="room-row-code">{room.code}</span>
                                                    <span className="room-row-detail">
                                                        {room.status === 'PAIRED'
                                                            ? `with ${room.partner || 'Partner'}${room.partnerLeft ? ' (left)' : ''}`
                                                            : `waiting · ${minutesLeft(room.joinExpiresAt)}`}
                                                    </span>
                                                </div>
                                                {confirmDelete === room.code ? (
                                                    <div className="room-row-actions">
                                                        <span className="room-row-confirm">Remove from your list?</span>
                                                        <button className="room-row-btn danger" disabled={busy} onClick={() => deleteRoom(room.code)}>Remove</button>
                                                        <button className="room-row-btn" onClick={() => setConfirmDelete(null)}>Keep</button>
                                                    </div>
                                                ) : (
                                                    <div className="room-row-actions">
                                                        <button className="room-row-btn primary" onClick={() => openRoom(room)}>Open</button>
                                                        <button className="room-row-btn" aria-label={`Delete room ${room.code}`} onClick={() => setConfirmDelete(room.code)}>Delete</button>
                                                    </div>
                                                )}
                                            </li>
                                        ))}
                                    </ul>
                                )}

                                {atLimit && (
                                    <p className="room-limit-note">You have {maxRooms} saved rooms. Delete one to create or join another.</p>
                                )}

                                <div className="room-actions room-actions-row">
                                    <button onClick={createRoom} disabled={busy || atLimit} className="create-room-btn">
                                        {busy ? 'Working…' : 'New room'}
                                    </button>
                                    <div className="join-room-inline">
                                        <input
                                            type="text"
                                            placeholder="Friend's code"
                                            value={friendCode}
                                            onChange={(e) => setFriendCode(e.target.value.toUpperCase())}
                                            onKeyDown={(e) => { if (e.key === 'Enter' && friendCode.trim() && !busy) joinRoom(); }}
                                            className="room-code-input"
                                            maxLength={6}
                                            aria-label="Friend's room code"
                                        />
                                        <button onClick={joinRoom} disabled={busy || !friendCode.trim()} className="join-room-btn">Join</button>
                                    </div>
                                </div>
                            </div>
                        )}
                    </motion.div>

                    <AnimatePresence>
                        {pairedPartner && (
                            <PopUp
                                setShowPairedPopup={(show) => {
                                    if (!show) {
                                        const code = pairedPartner.code;
                                        setPairedPartner(null);
                                        navigate(`/options?room=${code}`);
                                    }
                                }}
                                roomStatus={{ partner: pairedPartner.partner }}
                            />
                        )}
                    </AnimatePresence>

                    <motion.img
                        src="/assets/Home/bear.png"
                        alt="Bear"
                        className="bear-character"
                        initial={{ x: -100, opacity: 0 }}
                        animate={{ x: 100, opacity: 1 }}
                        transition={{ delay: 0.6, duration: 0.8, ease: 'backOut' }}
                    />

                    <button onClick={logout} className="sign-out-button">Sign Out</button>
                </>
            )}
        </div>
    );
}
