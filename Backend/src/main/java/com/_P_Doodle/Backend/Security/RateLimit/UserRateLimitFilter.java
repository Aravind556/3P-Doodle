package com._P_Doodle.Backend.Security.RateLimit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Per-user limits on the REST routes, applied AFTER the bearer token is verified so the key is the
 * authenticated user id (JWT subject), not something the caller can choose. Unauthenticated
 * requests pass through untouched and are rejected with 401 by the authorization step.
 *
 * Not registered as a Spring bean on purpose; see IpRateLimitFilter.
 */
public class UserRateLimitFilter extends OncePerRequestFilter {

    private final RateLimitService limits;

    public UserRateLimitFilter(RateLimitService limits) {
        this.limits = limits;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (limits.isEnabled() && auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)) {
            String rule = ruleFor(request.getMethod(), IpRateLimitFilter.path(request));
            if (rule != null) {
                RateLimitService.Decision decision = limits.tryAcquire(rule, auth.getName());
                if (!decision.allowed()) {
                    RateLimitResponses.tooManyRequests(response, decision.retryAfterSeconds());
                    return;
                }
            }
        }
        chain.doFilter(request, response);
    }

    static String ruleFor(String method, String path) {
        switch (method + " " + path) {
            case "POST /room/create": return RateLimitRules.ROOM_CREATE;
            case "POST /room/join": return RateLimitRules.ROOM_JOIN;
            case "GET /room/list": return RateLimitRules.ROOM_STATUS;
            case "GET /whiteboard/state": return RateLimitRules.WHITEBOARD_STATE;
            case "GET /stencils": return RateLimitRules.STENCIL_READ;
            case "POST /stencils": return RateLimitRules.STENCIL_SAVE;
            default: break;
        }
        // /room/{code}
        if (path.startsWith("/room/") && path.indexOf('/', "/room/".length()) < 0) {
            if ("GET".equals(method)) return RateLimitRules.ROOM_STATUS;
            if ("DELETE".equals(method)) return RateLimitRules.ROOM_DELETE;
        }
        // /stencils/{id}
        if (path.startsWith("/stencils/")) {
            if ("GET".equals(method)) return RateLimitRules.STENCIL_READ;
            if ("DELETE".equals(method)) return RateLimitRules.STENCIL_DELETE;
        }
        return null;
    }
}
