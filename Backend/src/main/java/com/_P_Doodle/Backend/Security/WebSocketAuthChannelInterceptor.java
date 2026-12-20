package com._P_Doodle.Backend.Security;

import com._P_Doodle.Backend.Security.RateLimit.RateLimitRules;
import com._P_Doodle.Backend.Security.RateLimit.RateLimitService;

import com._P_Doodle.Backend.Api.ErrorResponse;
import com._P_Doodle.Backend.Config.StompErrorHandler;
import com._P_Doodle.Backend.Service.ClientErrorNotifier;
import com._P_Doodle.Backend.Service.RoomPresenceTracker;
import com._P_Doodle.Backend.Service.WhiteboardStateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Lazy;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.util.MimeTypeUtils;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class WebSocketAuthChannelInterceptor implements ChannelInterceptor {

    private static final Logger log = LoggerFactory.getLogger(WebSocketAuthChannelInterceptor.class);

    // Matches /topic/draw/{roomCode} and /topic/room/{roomCode}
    private static final Pattern ROOM_TOPIC_PATTERN = Pattern.compile("^/topic/(?:draw|room)/([A-Za-z0-9]+)$");

    private static final String DRAW_DESTINATION = "/app/draw";
    private static final String USER_ERRORS_DESTINATION = "/user" + ClientErrorNotifier.DESTINATION;

    private final JwtDecoder jwtDecoder;
    private final WhiteboardStateService whiteboardStateService;
    private final RateLimitService rateLimits;
    private final ClientErrorNotifier notifier;
    private final RoomPresenceTracker presenceTracker;
    private final MessageChannel clientOutboundChannel;

    // clientOutboundChannel is @Lazy: it is created by the same broker configuration that installs
    // this interceptor, so resolving it eagerly would be a construction cycle.
    public WebSocketAuthChannelInterceptor(JwtDecoder jwtDecoder, WhiteboardStateService whiteboardStateService,
                                           RateLimitService rateLimits, ClientErrorNotifier notifier,
                                           RoomPresenceTracker presenceTracker,
                                           @Lazy @Qualifier("clientOutboundChannel") MessageChannel clientOutboundChannel) {
        this.jwtDecoder = jwtDecoder;
        this.whiteboardStateService = whiteboardStateService;
        this.rateLimits = rateLimits;
        this.notifier = notifier;
        this.presenceTracker = presenceTracker;
        this.clientOutboundChannel = clientOutboundChannel;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null) {
            return message;
        }

        StompCommand command = accessor.getCommand();
        if (StompCommand.CONNECT.equals(command) || StompCommand.SUBSCRIBE.equals(command)) {
            try {
                if (StompCommand.CONNECT.equals(command)) {
                    authenticateConnect(accessor);
                } else {
                    authorizeSubscription(accessor);
                }
            } catch (RuntimeException e) {
                // Inbound frames are processed in order on a separate thread (preserveReceiveOrder), and
                // there Spring only logs a thrown exception: the client would get no ERROR frame and the
                // socket would stay open. So reject explicitly: send the ERROR frame (Spring then closes
                // the session, as STOMP requires) and drop the frame.
                reject(accessor, e);
                return null;
            }
        } else if (StompCommand.SEND.equals(accessor.getCommand()) && DRAW_DESTINATION.equals(accessor.getDestination())) {
            // Per-user draw-event limit. Over the limit the event is dropped (returning null), not
            // answered with an ERROR frame, because an ERROR frame closes the socket and a burst
            // from a legitimate client should not disconnect it.
            Principal user = accessor.getUser();
            if (user != null && !rateLimits.tryAcquire(RateLimitRules.DRAW, user.getName()).allowed()) {
                notifier.notify(user.getName(), "RATE_LIMITED",
                        "You're drawing faster than the server allows, so some strokes were skipped. Slow down a little.");
                return null;
            }
        }

        return message;
    }

    private void reject(StompHeaderAccessor frame, RuntimeException cause) {
        ErrorResponse body = StompErrorHandler.toResponse(cause);
        if (cause instanceof WebSocketRejectedException || cause instanceof org.springframework.security.oauth2.jwt.JwtException) {
            log.debug("Rejected STOMP {} for session {}: {}", frame.getCommand(), frame.getSessionId(), body.error());
        } else {
            log.warn("STOMP {} failed for session {}: {}", frame.getCommand(), frame.getSessionId(), cause.toString());
        }
        String sessionId = frame.getSessionId();
        if (sessionId == null) {
            return;
        }
        StompHeaderAccessor error = StompHeaderAccessor.create(StompCommand.ERROR);
        error.setSessionId(sessionId);
        error.setMessage(body.message());
        error.setContentType(MimeTypeUtils.APPLICATION_JSON);
        error.setLeaveMutable(true);
        clientOutboundChannel.send(MessageBuilder.createMessage(
                body.toJson().getBytes(StandardCharsets.UTF_8), error.getMessageHeaders()));
    }

    private void authenticateConnect(StompHeaderAccessor accessor) {
        String token = resolveBearerToken(accessor);
        if (token == null || token.isBlank()) {
            throw new WebSocketRejectedException("UNAUTHORIZED", "Please sign in again to connect.");
        }

        Jwt jwt = jwtDecoder.decode(token);
        if (!rateLimits.tryAcquire(RateLimitRules.STOMP_CONNECT, jwt.getSubject()).allowed()) {
            throw new WebSocketRejectedException("RATE_LIMITED", "Too many connection attempts. Please try again in a minute.");
        }
        Principal principal = new StompPrincipal(jwt.getSubject());
        accessor.setUser(principal);

        Map<String, Object> sessionAttributes = accessor.getSessionAttributes();
        if (sessionAttributes != null) {
            sessionAttributes.put("jwt", jwt);
        }
        log.debug("authenticateConnect: successfully authenticated user {} for session {}", principal.getName(), accessor.getSessionId());
    }

    private void authorizeSubscription(StompHeaderAccessor accessor) {
        String destination = accessor.getDestination();
        if (destination == null) {
            return;
        }

        Principal subscriber = accessor.getUser();
        if (subscriber != null && !rateLimits.tryAcquire(RateLimitRules.STOMP_SUBSCRIBE, subscriber.getName()).allowed()) {
            throw new WebSocketRejectedException("RATE_LIMITED", "Too many requests. Please try again in a minute.");
        }

        if (USER_ERRORS_DESTINATION.equals(destination)) {
            return; // the user's own error queue (resolved per session by Spring)
        }
        Matcher matcher = ROOM_TOPIC_PATTERN.matcher(destination);
        if (!matcher.matches()) {
            // Only room topics and the user's own error queue exist. Refusing everything else also
            // stops a client from subscribing to another session's raw /queue/... destination.
            throw new WebSocketRejectedException("FORBIDDEN", "That subscription is not allowed.");
        }

        String roomCode = matcher.group(1);
        Principal user = accessor.getUser();
        if (user == null || user.getName() == null || user.getName().isBlank()) {
            log.warn("authorizeSubscription: unauthenticated subscription attempt to {}", destination);
            throw new WebSocketRejectedException("UNAUTHORIZED", "Please sign in again to connect.");
        }

        boolean authorized;
        try {
            authorized = whiteboardStateService.userBelongsToRoom(roomCode, user.getName());
        } catch (IllegalArgumentException e) {
            // Malformed user id or room lookup failure - treat as unauthorized.
            log.warn("authorizeSubscription: exception verifying user {} in room {}: {}", user.getName(), roomCode, e.getMessage());
            authorized = false;
        }

        if (!authorized) {
            log.warn("authorizeSubscription: user {} is NOT authorized for room topic {}", user.getName(), destination);
            throw new WebSocketRejectedException("FORBIDDEN", "You are not a member of this room.");
        }
        log.debug("authorizeSubscription: user {} authorized for subscription to {}", user.getName(), destination);
        // Count the viewer here, after authorization. Spring's SessionSubscribeEvent is not reliable for
        // this: with ordered inbound processing it is published even for subscriptions rejected here.
        if (destination.startsWith("/topic/draw/")) {
            presenceTracker.onAuthorizedSubscribe(accessor.getSessionId(), accessor.getSubscriptionId(), roomCode);
        }
    }

    private String resolveBearerToken(StompHeaderAccessor accessor) {
        List<String> values = accessor.getNativeHeader("Authorization");
        if (values == null || values.isEmpty()) {
            return null;
        }

        String header = values.get(0);
        if (header == null) {
            return null;
        }

        if (header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return header.substring(7);
        }

        return null;
    }
}
