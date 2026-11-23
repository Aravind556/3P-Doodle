package com._P_Doodle.Backend.Security;

/** A STOMP frame refused on purpose. Its code/message are safe to send to the client in the ERROR frame. */
public class WebSocketRejectedException extends RuntimeException {

    private final String code;

    public WebSocketRejectedException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String getCode() { return code; }
}
