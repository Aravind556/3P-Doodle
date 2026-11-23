package com._P_Doodle.Backend.Service;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;
import org.springframework.web.socket.messaging.SessionUnsubscribeEvent;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Frees a room's board from memory once nobody is looking at it.
 *
 * Counts the websocket sessions subscribed to each room's draw topic on this instance. When the
 * count drops to zero, it waits a grace period (so a page reload or a brief network drop does not
 * close the room) and then asks WhiteboardStateService to save the board and free it. If the save
 * fails, the board stays in memory and the close is retried later.
 *
 * A board can also be loaded without a subscription (a REST read of the board, or a draw event
 * sent without subscribing); {@link #ensureCloseScheduled} covers those so nothing stays forever.
 */
@Component
public class RoomPresenceTracker {

    private static final Logger log = LoggerFactory.getLogger(RoomPresenceTracker.class);

    private final WhiteboardStateService whiteboard;
    private final ScheduledExecutorService scheduler;
    private final long graceMillis;
    private final long retryMillis;

    /** sessionId -> (subscriptionId -> roomCode) */
    private final Map<String, Map<String, String>> subscriptions = new ConcurrentHashMap<>();
    /** roomCode -> number of subscribed sessions on this instance */
    private final Map<String, Integer> viewers = new ConcurrentHashMap<>();
    private final Map<String, ScheduledFuture<?>> pendingClose = new ConcurrentHashMap<>();

    @Autowired
    public RoomPresenceTracker(WhiteboardStateService whiteboard,
                               @Value("${app.rooms.close-grace-seconds:30}") long graceSeconds) {
        this(whiteboard, Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "room-closer");
            t.setDaemon(true);
            return t;
        }), TimeUnit.SECONDS.toMillis(graceSeconds), TimeUnit.SECONDS.toMillis(60));
    }

    // Visible for tests.
    RoomPresenceTracker(WhiteboardStateService whiteboard, ScheduledExecutorService scheduler,
                        long graceMillis, long retryMillis) {
        this.whiteboard = whiteboard;
        this.scheduler = scheduler;
        this.graceMillis = graceMillis;
        this.retryMillis = retryMillis;
    }

    /**
     * Called by the channel interceptor once a draw-topic subscription has passed authorization.
     * (Not SessionSubscribeEvent: with ordered inbound processing Spring publishes that event even
     * for subscriptions the interceptor rejects, which would let a non-member keep a board pinned.)
     */
    public void onAuthorizedSubscribe(String sessionId, String subscriptionId, String room) {
        if (room == null || sessionId == null || subscriptionId == null) {
            return;
        }
        String previous = subscriptions.computeIfAbsent(sessionId, s -> new ConcurrentHashMap<>()).put(subscriptionId, room);
        if (previous != null) {
            release(previous); // same subscription id re-used: don't double count
        }
        viewers.merge(room, 1, Integer::sum);
        ScheduledFuture<?> pending = pendingClose.remove(room);
        if (pending != null) {
            pending.cancel(false);
        }
    }

    @EventListener
    public void onUnsubscribe(SessionUnsubscribeEvent event) {
        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(event.getMessage());
        Map<String, String> subs = accessor.getSessionId() == null ? null : subscriptions.get(accessor.getSessionId());
        if (subs != null && accessor.getSubscriptionId() != null) {
            String room = subs.remove(accessor.getSubscriptionId());
            if (room != null) {
                release(room);
            }
        }
    }

    @EventListener
    public void onDisconnect(SessionDisconnectEvent event) {
        Map<String, String> subs = subscriptions.remove(event.getSessionId());
        if (subs != null) {
            List.copyOf(subs.values()).forEach(this::release);
        }
    }

    /** For a board loaded without a subscription: make sure it is closed eventually. */
    public void ensureCloseScheduled(String roomCode) {
        if (!viewers.containsKey(roomCode) && !pendingClose.containsKey(roomCode)) {
            scheduleClose(roomCode, graceMillis);
        }
    }

    /** The room was deleted: stop tracking it (its board was already discarded). */
    public void forget(String roomCode) {
        ScheduledFuture<?> pending = pendingClose.remove(roomCode);
        if (pending != null) {
            pending.cancel(false);
        }
    }

    public int viewerCount(String roomCode) {
        return viewers.getOrDefault(roomCode, 0);
    }

    private void release(String room) {
        Integer left = viewers.computeIfPresent(room, (k, v) -> v <= 1 ? null : v - 1);
        if (left == null) {
            scheduleClose(room, graceMillis);
        }
    }

    private void scheduleClose(String room, long delayMillis) {
        pendingClose.compute(room, (k, existing) -> {
            if (existing != null) {
                existing.cancel(false);
            }
            return scheduler.schedule(() -> tryClose(room), delayMillis, TimeUnit.MILLISECONDS);
        });
    }

    private void tryClose(String room) {
        try {
            if (viewers.containsKey(room)) {
                pendingClose.remove(room);
                return; // someone came back
            }
            if (whiteboard.closeRoom(room)) {
                pendingClose.remove(room);
            } else {
                scheduleClose(room, retryMillis); // save failed: keep it in memory and try again
            }
        } catch (RuntimeException e) {
            log.error("Closing room {} failed; will retry", room, e);
            scheduleClose(room, retryMillis);
        }
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
    }
}
