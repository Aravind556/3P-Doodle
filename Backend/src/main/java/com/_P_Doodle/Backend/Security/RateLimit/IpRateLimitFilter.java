package com._P_Doodle.Backend.Security.RateLimit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;

/**
 * Per-client-IP limits, applied BEFORE authentication so floods are rejected before any
 * JWT verification or database work.
 *
 * The client IP is request.getRemoteAddr(). Behind a reverse proxy this is the real client only
 * if server.forward-headers-strategy=native is set and the proxy sends X-Forwarded-For; Tomcat then
 * honours that header only when the direct peer is a trusted (private-range) proxy, so a client
 * cannot spoof its own IP.
 *
 * Not registered as a Spring bean on purpose: a Filter bean would also be added to the servlet
 * container's chain and run twice. SecurityConfig adds it to the security chain only.
 */
public class IpRateLimitFilter extends OncePerRequestFilter {

    private final RateLimitService limits;
    private final RateLimitProperties props;

    public IpRateLimitFilter(RateLimitService limits, RateLimitProperties props) {
        this.limits = limits;
        this.props = props;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = path(request);
        // CORS preflights and the unauthenticated health probe are never limited.
        return "OPTIONS".equals(request.getMethod()) || path.equals("/health");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String ip = request.getRemoteAddr();
        if (!limits.isEnabled() || ip == null || (props.isExemptPrivateAddresses() && isPrivate(ip))) {
            chain.doFilter(request, response);
            return;
        }

        String path = path(request);
        RateLimitService.Decision decision = RateLimitService.Decision.ALLOWED;

        if (path.startsWith("/ws")) {
            // Count only requests that open a session. The xhr transports used by the SockJS
            // fallback carry one STOMP message each, so they are covered by the per-user draw limit.
            if (path.equals("/ws/info") || path.endsWith("/websocket")) {
                decision = limits.tryAcquire(RateLimitRules.WS_CONNECT_IP, ip);
            }
        } else {
            decision = limits.tryAcquire(RateLimitRules.HTTP_IP, ip);
            if (decision.allowed() && "POST".equals(request.getMethod()) && path.equals("/room/join")) {
                decision = limits.tryAcquire(RateLimitRules.ROOM_JOIN_IP, ip);
            }
        }

        if (!decision.allowed()) {
            RateLimitResponses.tooManyRequests(response, decision.retryAfterSeconds());
            return;
        }
        chain.doFilter(request, response);
    }

    static String path(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String ctx = request.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            uri = uri.substring(ctx.length());
        }
        return uri.length() > 1 && uri.endsWith("/") ? uri.substring(0, uri.length() - 1) : uri;
    }

    // Parses an IP literal only (getRemoteAddr never returns a hostname), so no DNS lookup happens.
    static boolean isPrivate(String ip) {
        try {
            InetAddress a = InetAddress.getByName(ip);
            return a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress() || a.isAnyLocalAddress();
        } catch (Exception e) {
            return false;
        }
    }
}
