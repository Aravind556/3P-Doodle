package com._P_Doodle.Backend.Config;

import com._P_Doodle.Backend.Api.ErrorResponse;
import com._P_Doodle.Backend.Security.WebSocketRejectedException;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.oauth2.jwt.BadJwtException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StompErrorHandlerTest {

    @Test
    void ourRejectionsKeepTheirCodeEvenWhenWrapped() {
        ErrorResponse r = StompErrorHandler.toResponse(
                new MessageDeliveryException(MessageBuilder.withPayload(new byte[0]).build(), new WebSocketRejectedException("RATE_LIMITED", "Too many connection attempts.")));
        assertEquals("RATE_LIMITED", r.error());
        assertEquals("Too many connection attempts.", r.message());
    }

    @Test
    void badTokensBecomeUnauthorized() {
        assertEquals("UNAUTHORIZED", StompErrorHandler.toResponse(
                new MessageDeliveryException(MessageBuilder.withPayload(new byte[0]).build(), new BadJwtException("The aud claim is not valid"))).error());
    }

    @Test
    void anythingElseIsGeneric() {
        ErrorResponse r = StompErrorHandler.toResponse(new RuntimeException("internal detail"));
        assertEquals("CONNECTION_REJECTED", r.error());
        assertEquals(false, r.message().contains("internal"));
    }
}
