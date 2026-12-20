package com._P_Doodle.Backend.Security;

import com._P_Doodle.Backend.Security.RateLimit.RateLimitProperties;
import com._P_Doodle.Backend.Security.RateLimit.RateLimitService;

import com._P_Doodle.Backend.Service.ClientErrorNotifier;
import com._P_Doodle.Backend.Service.RoomPresenceTracker;
import com._P_Doodle.Backend.Service.WhiteboardStateService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WebSocketAuthChannelInterceptorTest {

    private static final String USER = "11111111-1111-1111-1111-111111111111";

    private final JwtDecoder decoder = mock(JwtDecoder.class);
    private final WhiteboardStateService whiteboard = mock(WhiteboardStateService.class);
    private final RoomPresenceTracker presence = mock(RoomPresenceTracker.class);
    private final MessageChannel outbound = mock(MessageChannel.class);
    private final WebSocketAuthChannelInterceptor interceptor = new WebSocketAuthChannelInterceptor(
            decoder, whiteboard, new RateLimitService(new RateLimitProperties()), mock(ClientErrorNotifier.class),
            presence, outbound);

    private static Message<byte[]> frame(StompCommand command, String token, String destination, boolean authenticated) {
        StompHeaderAccessor a = StompHeaderAccessor.create(command);
        a.setSessionId("sess-1");
        a.setSubscriptionId("sub-1");
        if (destination != null) a.setDestination(destination);
        if (token != null) a.setNativeHeader("Authorization", "Bearer " + token);
        if (authenticated) a.setUser(new StompPrincipal(USER));
        a.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], a.getMessageHeaders());
    }

    /** The ERROR frame sent to the client, as (code in JSON body, session id). */
    private String[] sentError() {
        ArgumentCaptor<Message<?>> captor = ArgumentCaptor.forClass(Message.class);
        verify(outbound).send(captor.capture());
        StompHeaderAccessor a = StompHeaderAccessor.wrap(captor.getValue());
        assertEquals(StompCommand.ERROR, a.getCommand());
        String body = new String((byte[]) captor.getValue().getPayload(), StandardCharsets.UTF_8);
        return new String[]{body, a.getSessionId()};
    }

    @Test
    void connectWithoutATokenIsAnsweredWithAnErrorFrameAndDropped() {
        assertNull(interceptor.preSend(frame(StompCommand.CONNECT, null, null, false), outbound));
        String[] err = sentError();
        assertTrue(err[0].contains("\"error\":\"UNAUTHORIZED\""), err[0]);
        assertEquals("sess-1", err[1]);
    }

    @Test
    void connectWithAnInvalidOrWrongAudienceTokenIsUnauthorized() {
        when(decoder.decode("bad")).thenThrow(new BadJwtException("The aud claim is not valid"));
        assertNull(interceptor.preSend(frame(StompCommand.CONNECT, "bad", null, false), outbound));
        String[] err = sentError();
        assertTrue(err[0].contains("UNAUTHORIZED"), err[0]);
        assertTrue(!err[0].contains("aud claim"), "no token-validation details leak: " + err[0]);
    }

    @Test
    void validConnectPasses() {
        Jwt jwt = Jwt.withTokenValue("good").header("alg", "none").subject(USER)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        when(decoder.decode("good")).thenReturn(jwt);
        assertNotNull(interceptor.preSend(frame(StompCommand.CONNECT, "good", null, false), outbound));
        verify(outbound, never()).send(any());
    }

    @Test
    void nonMemberSubscriptionIsRejectedAndNotCountedAsAViewer() {
        when(whiteboard.userBelongsToRoom("ABCDEF", USER)).thenReturn(false);
        assertNull(interceptor.preSend(frame(StompCommand.SUBSCRIBE, null, "/topic/draw/ABCDEF", true), outbound));
        assertTrue(sentError()[0].contains("FORBIDDEN"));
        verify(presence, never()).onAuthorizedSubscribe(anyString(), anyString(), anyString());
    }

    @Test
    void memberSubscriptionPassesAndIsCountedAsAViewer() {
        when(whiteboard.userBelongsToRoom("ABCDEF", USER)).thenReturn(true);
        assertNotNull(interceptor.preSend(frame(StompCommand.SUBSCRIBE, null, "/topic/draw/ABCDEF", true), outbound));
        verify(presence).onAuthorizedSubscribe("sess-1", "sub-1", "ABCDEF");
        verify(outbound, never()).send(any());
    }

    @Test
    void roomStatusTopicIsAuthorizedButIsNotAViewer() {
        when(whiteboard.userBelongsToRoom("ABCDEF", USER)).thenReturn(true);
        assertNotNull(interceptor.preSend(frame(StompCommand.SUBSCRIBE, null, "/topic/room/ABCDEF", true), outbound));
        verify(presence, never()).onAuthorizedSubscribe(anyString(), anyString(), anyString());
    }

    @Test
    void unknownDestinationsAndRawQueuesAreRejected() {
        assertNull(interceptor.preSend(frame(StompCommand.SUBSCRIBE, null, "/queue/errors-usersomeone", true), outbound));
        assertTrue(sentError()[0].contains("FORBIDDEN"));
    }

    @Test
    void subscribingWithoutAuthenticatingIsUnauthorized() {
        assertNull(interceptor.preSend(frame(StompCommand.SUBSCRIBE, null, "/topic/draw/ABCDEF", false), outbound));
        assertTrue(sentError()[0].contains("UNAUTHORIZED"));
    }

    @Test
    void ownErrorQueueIsAllowed() {
        assertNotNull(interceptor.preSend(frame(StompCommand.SUBSCRIBE, null, "/user/queue/errors", true), outbound));
    }
}
