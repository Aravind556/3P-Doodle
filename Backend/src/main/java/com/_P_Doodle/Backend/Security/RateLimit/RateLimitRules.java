package com._P_Doodle.Backend.Security.RateLimit;

import java.util.List;

/** Names of the rate-limit rules. Limits are configured under app.ratelimit.rules.* */
public final class RateLimitRules {

    private RateLimitRules() {}

    // Per client IP (applied before authentication)
    public static final String HTTP_IP = "http-ip";               // every REST request
    public static final String WS_CONNECT_IP = "ws-connect-ip";   // new websocket / SockJS sessions
    public static final String ROOM_JOIN_IP = "room-join-ip";     // room-code guessing

    // Per authenticated user
    public static final String ROOM_CREATE = "room-create";
    public static final String ROOM_JOIN = "room-join";
    public static final String ROOM_STATUS = "room-status";
    public static final String ROOM_DELETE = "room-delete";
    public static final String WHITEBOARD_STATE = "whiteboard-state";
    public static final String STENCIL_READ = "stencil-read";
    public static final String STENCIL_SAVE = "stencil-save";
    public static final String STENCIL_DELETE = "stencil-delete";
    public static final String STOMP_CONNECT = "stomp-connect";
    public static final String STOMP_SUBSCRIBE = "stomp-subscribe";
    public static final String DRAW = "draw";                     // draw events per second

    public static final List<String> ALL = List.of(HTTP_IP, WS_CONNECT_IP, ROOM_JOIN_IP, ROOM_CREATE,
            ROOM_JOIN, ROOM_STATUS, ROOM_DELETE, WHITEBOARD_STATE, STENCIL_READ, STENCIL_SAVE, STENCIL_DELETE,
            STOMP_CONNECT, STOMP_SUBSCRIBE, DRAW);
}
