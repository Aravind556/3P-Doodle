import { motion } from 'framer-motion';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { useEffect, useMemo, useState } from 'react';
import type { StompSubscription } from '@stomp/stompjs';
import { useAuth } from '../context/AuthContext';
import { useToast } from '../components/Toast';
import { ApiError, apiRequest, API_URL } from '../lib/api';
import { createStompClient, parseStompError } from '../lib/realtime';
import type { RoomStatusEvent, RoomSummary } from '../lib/room';
import './OptionScreen.css';
import './HomePage.css';
import { Loading } from '../components/Loading';

export function OptionScreen() {
    const navigate = useNavigate();
    const { logout, user, session } = useAuth();
    const toast = useToast();
    const [searchParams] = useSearchParams();
    const requestedRoom = (searchParams.get('room') || '').toUpperCase();

    const [partnerName, setPartnerName] = useState<string>('');
    const [partnerLeft, setPartnerLeft] = useState(false);
    const [roomCode, setRoomCode] = useState<string>('');
    const [menuOpen, setMenuOpen] = useState<boolean>(false);
    const [confirmDelete, setConfirmDelete] = useState(false);
    const [showUserName, setShowUserName] = useState<boolean>(false);
    const [showPartnerName, setShowPartnerName] = useState<boolean>(false);
    const [imagesLoaded, setImagesLoaded] = useState(false);

    const myName = useMemo(() => {
        const meta = (user?.user_metadata ?? {}) as Record<string, unknown>;
        const fullName = typeof meta.full_name === 'string' ? meta.full_name : undefined;
        const displayName = typeof meta.name === 'string' ? meta.name : undefined;
        return fullName || displayName || (user?.email ? user.email.split('@')[0] : '') || 'You';
    }, [user]);

    useEffect(() => {
        const imageUrls = [
            '/assets/optional_page/bluebg.png',
            '/assets/optional_page/yellowbut.png',
            '/assets/optional_page/greenbut.png',
            '/assets/optional_page/redbut.png',
            '/assets/optional_page/whitecat.png',
            '/assets/optional_page/blackcat.png'
        ];

        let loadedCount = 0;
        const total = imageUrls.length;
        const handleImageLoad = () => {
            loadedCount++;
            if (loadedCount >= total) {
                setImagesLoaded(true);
            }
        };

        imageUrls.forEach(url => {
            const img = new Image();
            img.src = url;
            img.onload = handleImageLoad;
            img.onerror = handleImageLoad;
        });
    }, []);

    useEffect(() => {
        if (!session) return;
        if (!requestedRoom) {
            navigate('/Home');
            return;
        }
        const controller = new AbortController();
        apiRequest<RoomSummary>(`/room/${requestedRoom}`, { token: session.access_token, signal: controller.signal })
            .then((room) => {
                if (room.status !== 'PAIRED') {
                    navigate('/Home'); // still waiting for a partner: that view lives on the home page
                    return;
                }
                setRoomCode(room.code);
                setPartnerName(room.partner || 'Partner');
                setPartnerLeft(room.partnerLeft);
            })
            .catch((e) => {
                if (e instanceof DOMException && e.name === 'AbortError') return;
                toast.showError(e);
                if (e instanceof ApiError && e.status === 401) {
                    logout();
                } else if (e instanceof ApiError && e.status === 404) {
                    navigate('/Home');
                }
            });
        return () => controller.abort();
    }, [session, requestedRoom, logout, navigate, toast]);

    useEffect(() => {
        if (!session || !roomCode) return;

        const client = createStompClient(API_URL, session.access_token, 'RoomStatus', roomCode);
        let subscription: StompSubscription | null = null;

        client.onConnect = () => {
            subscription = client.subscribe(`/topic/room/${roomCode}`, (message) => {
                const event: RoomStatusEvent = JSON.parse(message.body);
                if (event.status === 'NO_ROOM') {
                    toast.show('info', 'This room was deleted.');
                    navigate('/Home');
                    return;
                }
                if (event.status === 'PARTNER_LEFT') {
                    setPartnerLeft(true);
                    toast.show('info', `${partnerName || 'Your partner'} removed this room from their list. You can still use it.`);
                }
                if (event.status === 'PAIRED' && event.partner) {
                    setPartnerName(event.partner);
                    setPartnerLeft(false);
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
            if (subscription) subscription.unsubscribe();
            client.deactivate();
        };
    }, [session, roomCode, navigate, toast, partnerName]);

    const deleteRoom = async () => {
        if (!session || !roomCode) return;
        try {
            await apiRequest<void>(`/room/${roomCode}`, { method: 'DELETE', token: session.access_token });
            toast.show('success', `Room ${roomCode} removed from your list.`);
            navigate('/Home');
        } catch (e) {
            toast.showError(e);
        } finally {
            setConfirmDelete(false);
            setMenuOpen(false);
        }
    };

    const handleMenuItemClick = (action: 'logout' | 'rooms' | 'delete') => {
        if (action === 'delete') {
            setConfirmDelete(true);
            return;
        }
        setMenuOpen(false);
        if (action === 'logout') logout();
        else navigate('/Home');
    };

    if (!imagesLoaded) {
        return <Loading />;
    }

    return (
        <div className="option-screen-container">
            <div className="top-right-buttons">
                <motion.img
                    src="/assets/optional_page/yellowbut.png"
                    alt="user button"
                    className="top-button yellow-btn"
                    onClick={() => setShowUserName(!showUserName)}
                />
                {showUserName && (
                    <motion.div
                        className="name-tooltip user-tooltip"
                        initial={{ opacity: 0, y: -10 }}
                        animate={{ opacity: 1, y: 0 }}
                        transition={{ duration: 0.2 }}
                    >
                        {myName}
                    </motion.div>
                )}
                <motion.img
                    src="/assets/optional_page/greenbut.png"
                    alt="partner button"
                    className="top-button green-btn"
                    onClick={() => setShowPartnerName(!showPartnerName)}
                />
                {showPartnerName && (
                    <motion.div
                        className="name-tooltip partner-tooltip"
                        initial={{ opacity: 0, y: -10 }}
                        animate={{ opacity: 1, y: 0 }}
                        transition={{ duration: 0.2 }}
                    >
                        {partnerName || 'Partner'}{partnerLeft ? ' (left)' : ''}
                    </motion.div>
                )}
            </div>
            <motion.div
                className="top-left-section"
                initial={{ opacity: 0, x: -50 }}
                animate={{ opacity: 1, x: 0 }}
                transition={{ duration: 0.8, ease: 'easeOut' }}
            >
                <motion.h2
                    className="mode-title"
                    initial={{ opacity: 0, y: 20 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ duration: 0.8, delay: 0.1 }}
                >
                    Playground Space
                </motion.h2>
                <motion.p
                    className="mode-description"
                    initial={{ opacity: 0, y: 20 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ duration: 0.8, delay: 0.2 }}
                >
                    Free drawing <br /> with your Doodlemates
                </motion.p>
                <motion.button
                    className="lets-doodle-btn"
                    onClick={() => roomCode && navigate(`/playground?room=${roomCode}`)}
                    disabled={!roomCode}
                    initial={{ opacity: 0, y: 20 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ duration: 0.8, delay: 0.3 }}
                    whileHover={{ scale: 1.05 }}
                    whileTap={{ scale: 0.95 }}
                >
                    Let's Doodle
                </motion.button>
            </motion.div>
            <motion.div
                className="top-right-section"
                initial={{ opacity: 0, x: 50 }}
                animate={{ opacity: 1, x: 0 }}
                transition={{ duration: 0.8, ease: 'easeOut' }}
            >
                <motion.h2
                    className="mode-title"
                    initial={{ opacity: 0, y: 20 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ duration: 0.8, delay: 0.1 }}
                >
                    Make your <br /> own Stencil
                </motion.h2>
                <motion.p
                    className="mode-description"
                    initial={{ opacity: 0, y: 20 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ duration: 0.8, delay: 0.2 }}
                >
                    create custom <br /> templates together
                </motion.p>
                <motion.button
                    className="lets-doodle-btn"
                    onClick={() => roomCode && navigate(`/stencil?room=${roomCode}`)}
                    disabled={!roomCode}
                    initial={{ opacity: 0, y: 20 }}
                    animate={{ opacity: 1, y: 0 }}
                    transition={{ duration: 0.8, delay: 0.3 }}
                    whileHover={{ scale: 1.05 }}
                    whileTap={{ scale: 0.95 }}
                >
                    Let's Doodle
                </motion.button>
            </motion.div>
            <motion.img
                src="/assets/optional_page/redbut.png"
                alt="menu button"
                className="corner-decoration"
                onClick={() => setMenuOpen(!menuOpen)}
            />
            {menuOpen && (
                <motion.div
                    className="corner-menu"
                    initial={{ opacity: 0, scale: 0.8, y: 10 }}
                    animate={{ opacity: 1, scale: 1, y: 0 }}
                    exit={{ opacity: 0, scale: 0.8, y: 10 }}
                    transition={{ duration: 0.2 }}
                >
                    <button className="menu-item" onClick={() => handleMenuItemClick('rooms')}>
                        My Rooms
                    </button>
                    {confirmDelete ? (
                        <>
                            <span className="menu-item menu-confirm">Remove this room from your list?</span>
                            <button className="menu-item menu-danger" onClick={deleteRoom}>Yes, remove</button>
                            <button className="menu-item" onClick={() => setConfirmDelete(false)}>Keep it</button>
                        </>
                    ) : (
                        <button className="menu-item menu-danger" onClick={() => handleMenuItemClick('delete')}>
                            Delete Room
                        </button>
                    )}
                    <button className="menu-item" onClick={() => handleMenuItemClick('logout')}>
                        Sign Out
                    </button>
                </motion.div>
            )}
            <motion.div
                className="cat-left white-cat"
                initial={{ opacity: 0, y: 100 }}
                animate={{ opacity: 1, y: 0 }}
                transition={{ duration: 1.2, ease: 'easeOut' }}
            >
                <img src="/assets/optional_page/whitecat.png" alt="white cat" />
            </motion.div>
            <motion.div
                className="cat-right black-cat"
                initial={{ opacity: 0, y: -100 }}
                animate={{ opacity: 1, y: 0 }}
                transition={{ duration: 1.2, ease: 'easeOut' }}
                style={{ transform: 'scale(0.5) scaleX(-1)' }}
            >
                <img src="/assets/optional_page/blackcat.png" alt="black cat" />
            </motion.div>
        </div>
    );
}
