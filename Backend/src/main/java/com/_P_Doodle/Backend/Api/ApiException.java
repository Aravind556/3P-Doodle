package com._P_Doodle.Backend.Api;

import org.springframework.http.HttpStatus;

/**
 * An expected failure with a safe, user-facing message. The global handler turns it into
 * {"error": code, "message": message} with the given status. Use it for business rules
 * (room full, limit reached...). Anything else that escapes a controller is treated as an
 * unexpected error and the client sees a generic message instead of internals.
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus getStatus() { return status; }
    public String getCode() { return code; }

    public static ApiException badRequest(String code, String message) { return new ApiException(HttpStatus.BAD_REQUEST, code, message); }
    public static ApiException notFound(String code, String message) { return new ApiException(HttpStatus.NOT_FOUND, code, message); }
    public static ApiException conflict(String code, String message) { return new ApiException(HttpStatus.CONFLICT, code, message); }
    public static ApiException gone(String code, String message) { return new ApiException(HttpStatus.GONE, code, message); }
}
