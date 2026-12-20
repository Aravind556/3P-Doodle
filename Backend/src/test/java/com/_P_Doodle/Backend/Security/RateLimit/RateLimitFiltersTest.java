package com._P_Doodle.Backend.Security.RateLimit;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimitFiltersTest {

    private static final String PUBLIC_IP = "203.0.113.7";

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private RateLimitProperties props(String rule, int limit) {
        RateLimitProperties p = new RateLimitProperties();
        p.getRules().put(rule, new RateLimitProperties.Rule(limit, 60));
        return p;
    }

    /** Runs the request through a filter; returns the response, and counts whether the chain was reached. */
    private int[] reached = new int[1];

    private MockHttpServletResponse run(jakarta.servlet.Filter filter, MockHttpServletRequest req) throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = (r, s) -> reached[0]++;
        filter.doFilter(req, res, chain);
        return res;
    }

    private MockHttpServletRequest request(String method, String uri, String ip) {
        MockHttpServletRequest r = new MockHttpServletRequest(method, uri);
        r.setRemoteAddr(ip);
        return r;
    }

    @Test
    void ipFilterReturns429WithRetryAfterOverTheLimit() throws Exception {
        RateLimitProperties p = props(RateLimitRules.HTTP_IP, 3);
        IpRateLimitFilter f = new IpRateLimitFilter(new RateLimitService(p), p);

        for (int i = 0; i < 3; i++) {
            assertEquals(200, run(f, request("GET", "/room/status", PUBLIC_IP)).getStatus());
        }
        MockHttpServletResponse denied = run(f, request("GET", "/room/status", PUBLIC_IP));
        assertEquals(429, denied.getStatus());
        assertNotNull(denied.getHeader("Retry-After"));
        assertTrue(denied.getContentAsString().contains("Too many requests"));
        assertEquals(3, reached[0], "the rejected request must not reach the rest of the chain");

        assertEquals(200, run(f, request("GET", "/room/status", "198.51.100.9")).getStatus(), "another IP is unaffected");
    }

    @Test
    void ipFilterExemptsPrivateAddressesHealthAndPreflight() throws Exception {
        RateLimitProperties p = props(RateLimitRules.HTTP_IP, 1);
        IpRateLimitFilter f = new IpRateLimitFilter(new RateLimitService(p), p);

        for (String ip : new String[]{"127.0.0.1", "10.1.2.3", "172.18.0.1", "192.168.1.5", "0:0:0:0:0:0:0:1"}) {
            for (int i = 0; i < 5; i++) {
                assertEquals(200, run(f, request("GET", "/room/status", ip)).getStatus(), ip);
            }
        }
        for (int i = 0; i < 5; i++) {
            assertEquals(200, run(f, request("GET", "/health", PUBLIC_IP)).getStatus(), "/health");
            assertEquals(200, run(f, request("OPTIONS", "/room/join", PUBLIC_IP)).getStatus(), "preflight");
        }
    }

    @Test
    void ipFilterCanLimitPrivateAddressesWhenExemptionIsOff() throws Exception {
        RateLimitProperties p = props(RateLimitRules.HTTP_IP, 1);
        p.setExemptPrivateAddresses(false);
        IpRateLimitFilter f = new IpRateLimitFilter(new RateLimitService(p), p);

        assertEquals(200, run(f, request("GET", "/room/status", "127.0.0.1")).getStatus());
        assertEquals(429, run(f, request("GET", "/room/status", "127.0.0.1")).getStatus());
    }

    @Test
    void roomJoinHasItsOwnStricterPerIpLimit() throws Exception {
        RateLimitProperties p = props(RateLimitRules.ROOM_JOIN_IP, 2);
        IpRateLimitFilter f = new IpRateLimitFilter(new RateLimitService(p), p);

        assertEquals(200, run(f, request("POST", "/room/join", PUBLIC_IP)).getStatus());
        assertEquals(200, run(f, request("POST", "/room/join", PUBLIC_IP)).getStatus());
        assertEquals(429, run(f, request("POST", "/room/join", PUBLIC_IP)).getStatus(), "guessing codes is capped");
        assertEquals(200, run(f, request("GET", "/room/status", PUBLIC_IP)).getStatus(), "other routes are not affected by the join limit");
    }

    @Test
    void websocketLimitCountsOnlySessionOpeningRequests() throws Exception {
        RateLimitProperties p = props(RateLimitRules.WS_CONNECT_IP, 2);
        IpRateLimitFilter f = new IpRateLimitFilter(new RateLimitService(p), p);

        assertEquals(200, run(f, request("GET", "/ws/info", PUBLIC_IP)).getStatus());
        assertEquals(200, run(f, request("GET", "/ws/abc/def/websocket", PUBLIC_IP)).getStatus());
        assertEquals(429, run(f, request("GET", "/ws/info", PUBLIC_IP)).getStatus());
        // xhr transport frames (one STOMP message each) are not counted per request
        for (int i = 0; i < 20; i++) {
            assertEquals(200, run(f, request("POST", "/ws/abc/def/xhr_send", PUBLIC_IP)).getStatus());
        }
    }

    @Test
    void userFilterLimitsPerAuthenticatedUserAndRoute() throws Exception {
        RateLimitProperties p = props(RateLimitRules.ROOM_CREATE, 2);
        UserRateLimitFilter f = new UserRateLimitFilter(new RateLimitService(p));

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken("user-a", "x", "ROLE_USER"));
        assertEquals(200, run(f, request("POST", "/room/create", PUBLIC_IP)).getStatus());
        assertEquals(200, run(f, request("POST", "/room/create", PUBLIC_IP)).getStatus());
        MockHttpServletResponse denied = run(f, request("POST", "/room/create", PUBLIC_IP));
        assertEquals(429, denied.getStatus());
        assertNotNull(denied.getHeader("Retry-After"));
        assertEquals(200, run(f, request("GET", "/room/status", PUBLIC_IP)).getStatus(), "a different route has its own limit");

        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken("user-b", "x", "ROLE_USER"));
        assertEquals(200, run(f, request("POST", "/room/create", PUBLIC_IP)).getStatus(), "another user is unaffected");
    }

    @Test
    void userFilterIgnoresUnauthenticatedRequests() throws Exception {
        RateLimitProperties p = props(RateLimitRules.ROOM_CREATE, 1);
        UserRateLimitFilter f = new UserRateLimitFilter(new RateLimitService(p));

        for (int i = 0; i < 5; i++) {
            // No authentication: the filter must not limit; the authorization step returns 401 later.
            assertEquals(200, run(f, request("POST", "/room/create", PUBLIC_IP)).getStatus());
        }
    }

    @Test
    void everyStencilRouteHasAUserRule() {
        assertEquals(RateLimitRules.STENCIL_READ, UserRateLimitFilter.ruleFor("GET", "/stencils"));
        assertEquals(RateLimitRules.STENCIL_READ, UserRateLimitFilter.ruleFor("GET", "/stencils/some-id"));
        assertEquals(RateLimitRules.STENCIL_SAVE, UserRateLimitFilter.ruleFor("POST", "/stencils"));
        assertEquals(RateLimitRules.STENCIL_DELETE, UserRateLimitFilter.ruleFor("DELETE", "/stencils/some-id"));
    }
}
