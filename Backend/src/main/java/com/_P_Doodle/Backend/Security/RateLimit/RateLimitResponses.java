package com._P_Doodle.Backend.Security.RateLimit;

import com._P_Doodle.Backend.Api.ErrorResponse;
import com._P_Doodle.Backend.Security.SecurityErrorHandlers;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

final class RateLimitResponses {

    private RateLimitResponses() {}

    static void tooManyRequests(HttpServletResponse response, long retryAfterSeconds) throws IOException {
        response.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        SecurityErrorHandlers.write(response, 429, new ErrorResponse("RATE_LIMITED",
                "Too many requests. Please try again in " + retryAfterSeconds + " second" + (retryAfterSeconds == 1 ? "" : "s") + ".",
                retryAfterSeconds, null));
    }
}
