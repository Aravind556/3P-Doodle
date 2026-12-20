package com._P_Doodle.Backend.Controller;

import com._P_Doodle.Backend.Model.DrawEvent;
import com._P_Doodle.Backend.Model.DrawEventType;
import com._P_Doodle.Backend.Api.ApiException;
import com._P_Doodle.Backend.Service.ClientErrorNotifier;
import com._P_Doodle.Backend.Service.RoomPresenceTracker;
import com._P_Doodle.Backend.Service.WhiteboardRealtimeBroadcaster;
import com._P_Doodle.Backend.Service.WhiteboardStateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.messaging.handler.annotation.MessageExceptionHandler;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Controller;

import java.security.Principal;

@Controller
public class DrawController {

    private static final Logger log = LoggerFactory.getLogger(DrawController.class);

    private final WhiteboardStateService whiteboardStateService;
    private final WhiteboardRealtimeBroadcaster realtimeBroadcaster;
    private final ClientErrorNotifier notifier;
    private final RoomPresenceTracker presenceTracker;

    public DrawController(WhiteboardStateService whiteboardStateService, WhiteboardRealtimeBroadcaster realtimeBroadcaster,
                          ClientErrorNotifier notifier, RoomPresenceTracker presenceTracker) {
        this.whiteboardStateService = whiteboardStateService;
        this.realtimeBroadcaster = realtimeBroadcaster;
        this.notifier = notifier;
        this.presenceTracker = presenceTracker;
    }

    @MessageMapping("/draw")
    public void handleDrawEvent(@Payload DrawEvent drawEvent, Principal principal) {
        if (principal == null || principal.getName() == null || principal.getName().isBlank()) {
            throw new IllegalArgumentException("Unauthenticated websocket user");
        }

        drawEvent.setUserId(principal.getName());
        // Only a stencil batch carries a stroke list (its size is checked in applyEvent). The event is
        // broadcast to the whole room, so for every other type drop the list instead of letting one
        // client amplify a large payload to everyone.
        if (!DrawEventType.STROKES.name().equalsIgnoreCase(drawEvent.getEventType())) {
            drawEvent.setStrokes(null);
        }
        // Hot path (one call per batched pointer move): keep it at DEBUG.
        if (log.isDebugEnabled()) {
            log.debug("handleDrawEvent: received {} for room {} from user {}",
                    drawEvent.getEventType(), drawEvent.getRoomCode(), principal.getName());
        }
        DrawEvent authoritativeEvent = whiteboardStateService.applyEvent(drawEvent);
        realtimeBroadcaster.broadcast(authoritativeEvent);
        // Normally the subscription tracks the room; this covers a client that draws without subscribing.
        presenceTracker.ensureCloseScheduled(authoritativeEvent.getRoomCode());
    }

    /**
     * A draw event that fails is not broadcast; the sender is told why on /user/queue/errors
     * (throttled), so the UI can show it instead of the stroke silently disappearing.
     */
    @MessageExceptionHandler
    public void handleDrawError(Exception e, Principal principal) {
        String user = principal == null ? null : principal.getName();
        if (e instanceof IllegalArgumentException || e instanceof ApiException) {
            log.debug("Rejected draw event from {}: {}", user, e.getMessage());
            notifier.notify(user, "DRAW_REJECTED", "That drawing action couldn't be applied. Try refreshing the board.");
        } else if (e instanceof DataAccessException) {
            log.warn("Database unavailable while applying a draw event from {}: {}", user, e.toString());
            notifier.notify(user, "SERVICE_UNAVAILABLE", "The board couldn't be loaded right now. Please try again in a few seconds.");
        } else {
            log.error("Unexpected error applying a draw event from {}", user, e);
            notifier.notify(user, "INTERNAL_ERROR", "Something went wrong while drawing. Please try again.");
        }
    }
}
