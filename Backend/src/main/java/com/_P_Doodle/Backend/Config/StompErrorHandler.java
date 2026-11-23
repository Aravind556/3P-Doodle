package com._P_Doodle.Backend.Config;

import com._P_Doodle.Backend.Api.ErrorResponse;
import com._P_Doodle.Backend.Security.WebSocketRejectedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.Message;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.web.socket.messaging.StompSubProtocolErrorHandler;

import java.nio.charset.StandardCharsets;

/**
 * Builds the STOMP ERROR frame sent when a CONNECT/SUBSCRIBE/SEND is rejected. Spring's default
 * puts the raw (wrapped) exception message in the frame; this sends a stable code and a safe
 * message instead, as the same JSON shape the REST API uses.
 */
public class StompErrorHandler extends StompSubProtocolErrorHandler {

    private static final Logger log = LoggerFactory.getLogger(StompErrorHandler.class);

    @Override
    public Message<byte[]> handleClientMessageProcessingError(Message<byte[]> clientMessage, Throwable ex) {
        ErrorResponse body = toResponse(ex);
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.ERROR);
        accessor.setMessage(body.message());
        accessor.setContentType(org.springframework.util.MimeTypeUtils.APPLICATION_JSON);
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(body.toJson().getBytes(StandardCharsets.UTF_8), accessor.getMessageHeaders());
    }

    public static ErrorResponse toResponse(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof WebSocketRejectedException r) {
                return ErrorResponse.of(r.getCode(), r.getMessage());
            }
            if (t instanceof JwtException) {
                return ErrorResponse.of("UNAUTHORIZED", "Your session has expired or is invalid. Please sign in again.");
            }
        }
        log.warn("Rejected STOMP frame: {}", ex.toString());
        return ErrorResponse.of("CONNECTION_REJECTED", "The connection was rejected. Please try again.");
    }
}
