package com._P_Doodle.Backend.Service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RoomPresenceTrackerTest {

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final WhiteboardStateService whiteboard = mock(WhiteboardStateService.class);
    private final RoomPresenceTracker tracker = new RoomPresenceTracker(whiteboard, scheduler, 100, 100);

    @AfterEach
    void stop() {
        scheduler.shutdownNow();
    }

    private void connect(String session, String room) {
        tracker.onAuthorizedSubscribe(session, "sub-" + session, room);
    }

    private void disconnect(String session) {
        StompHeaderAccessor a = StompHeaderAccessor.create(StompCommand.DISCONNECT);
        a.setSessionId(session);
        tracker.onDisconnect(new SessionDisconnectEvent(this, MessageBuilder.createMessage(new byte[0], a.getMessageHeaders()), session, CloseStatus.NORMAL));
    }

    @Test
    void closesTheRoomAfterTheLastViewerLeavesAndTheGracePeriod() {
        when(whiteboard.closeRoom("ROOM01")).thenReturn(true);
        connect("s1", "ROOM01");
        connect("s2", "ROOM01");
        assertEquals(2, tracker.viewerCount("ROOM01"));

        disconnect("s1");
        verify(whiteboard, after(250).never()).closeRoom("ROOM01"); // one viewer left

        disconnect("s2");
        verify(whiteboard, timeout(1_000)).closeRoom("ROOM01");
    }

    @Test
    void comingBackWithinTheGracePeriodKeepsTheRoomOpen() {
        connect("s1", "ROOM02");
        disconnect("s1");
        connect("s3", "ROOM02"); // e.g. a page reload
        verify(whiteboard, after(300).never()).closeRoom("ROOM02");
    }

    @Test
    void aFailedSaveIsRetried() {
        when(whiteboard.closeRoom("ROOM03")).thenReturn(false).thenReturn(true);
        connect("s1", "ROOM03");
        disconnect("s1");
        verify(whiteboard, timeout(1_500).times(2)).closeRoom("ROOM03");
    }

    @Test
    void aBoardLoadedWithoutSubscribingIsStillClosed() {
        when(whiteboard.closeRoom("ROOM04")).thenReturn(true);
        tracker.ensureCloseScheduled("ROOM04");
        verify(whiteboard, timeout(1_000)).closeRoom("ROOM04");
    }

    @Test
    void reusingASubscriptionIdDoesNotDoubleCount() {
        tracker.onAuthorizedSubscribe("s1", "same", "ROOM05");
        tracker.onAuthorizedSubscribe("s1", "same", "ROOM05");
        assertEquals(1, tracker.viewerCount("ROOM05"));
    }
}
