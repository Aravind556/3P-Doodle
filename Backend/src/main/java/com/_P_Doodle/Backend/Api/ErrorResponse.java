package com._P_Doodle.Backend.Api;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Error body for every failed REST call and websocket error message:
 * {"error": "ROOM_LIMIT", "message": "...", "retryAfter": 30, "errorId": "a1b2c3d4"}.
 * error is a stable code the frontend can branch on; message is safe to show to the user.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorResponse(String error, String message, Long retryAfter, String errorId) {

    public static ErrorResponse of(String error, String message) {
        return new ErrorResponse(error, message, null, null);
    }

    /** Hand-built JSON for places without a message converter (servlet filters, security handlers). */
    public String toJson() {
        StringBuilder sb = new StringBuilder("{\"error\":").append(quote(error))
                .append(",\"message\":").append(quote(message));
        if (retryAfter != null) sb.append(",\"retryAfter\":").append(retryAfter);
        if (errorId != null) sb.append(",\"errorId\":").append(quote(errorId));
        return sb.append('}').toString();
    }

    private static String quote(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }
}
