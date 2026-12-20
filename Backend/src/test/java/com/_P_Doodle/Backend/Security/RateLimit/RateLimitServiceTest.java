package com._P_Doodle.Backend.Security.RateLimit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RateLimitServiceTest {

    private RateLimitProperties props(String rule, int limit, int periodSeconds) {
        RateLimitProperties p = new RateLimitProperties();
        p.getRules().put(rule, new RateLimitProperties.Rule(limit, periodSeconds));
        return p;
    }

    @Test
    void allowsUpToTheLimitThenDeniesWithRetryAfter() {
        RateLimitService svc = new RateLimitService(props(RateLimitRules.ROOM_CREATE, 3, 60));

        for (int i = 0; i < 3; i++) {
            assertTrue(svc.tryAcquire(RateLimitRules.ROOM_CREATE, "user-a").allowed(), "request " + i);
        }
        RateLimitService.Decision denied = svc.tryAcquire(RateLimitRules.ROOM_CREATE, "user-a");
        assertFalse(denied.allowed());
        assertTrue(denied.retryAfterSeconds() >= 1 && denied.retryAfterSeconds() <= 60, "retry-after " + denied.retryAfterSeconds());
        assertEquals(1, svc.deniedCount(RateLimitRules.ROOM_CREATE));
    }

    @Test
    void keysAreIndependentAndRulesAreIndependent() {
        RateLimitService svc = new RateLimitService(props(RateLimitRules.ROOM_CREATE, 1, 60));

        assertTrue(svc.tryAcquire(RateLimitRules.ROOM_CREATE, "user-a").allowed());
        assertFalse(svc.tryAcquire(RateLimitRules.ROOM_CREATE, "user-a").allowed());
        assertTrue(svc.tryAcquire(RateLimitRules.ROOM_CREATE, "user-b").allowed(), "another user is unaffected");
        assertTrue(svc.tryAcquire(RateLimitRules.ROOM_STATUS, "user-a").allowed(), "another rule is unaffected");
    }

    @Test
    void permitsRefreshAfterThePeriod() throws Exception {
        RateLimitService svc = new RateLimitService(props(RateLimitRules.DRAW, 2, 1));

        assertTrue(svc.tryAcquire(RateLimitRules.DRAW, "u").allowed());
        assertTrue(svc.tryAcquire(RateLimitRules.DRAW, "u").allowed());
        assertFalse(svc.tryAcquire(RateLimitRules.DRAW, "u").allowed());

        Thread.sleep(1_200);
        assertTrue(svc.tryAcquire(RateLimitRules.DRAW, "u").allowed());
    }

    @Test
    void burstCanExceedTheSteadyRateButRefillIsGradual() throws Exception {
        RateLimitProperties p = new RateLimitProperties();
        p.getRules().put(RateLimitRules.DRAW, new RateLimitProperties.Rule(1, 1, 3)); // 1/s sustained, burst 3
        RateLimitService svc = new RateLimitService(p);

        for (int i = 0; i < 3; i++) {
            assertTrue(svc.tryAcquire(RateLimitRules.DRAW, "u").allowed(), "burst " + i);
        }
        assertFalse(svc.tryAcquire(RateLimitRules.DRAW, "u").allowed(), "bucket empty");

        Thread.sleep(1_150); // ~1 token back, not the whole burst
        assertTrue(svc.tryAcquire(RateLimitRules.DRAW, "u").allowed());
        assertFalse(svc.tryAcquire(RateLimitRules.DRAW, "u").allowed(), "refill is steady, not all at once");
    }

    @Test
    void doesNotBlockWhenDenied() {
        RateLimitService svc = new RateLimitService(props(RateLimitRules.ROOM_JOIN, 1, 60));
        svc.tryAcquire(RateLimitRules.ROOM_JOIN, "u");

        long start = System.nanoTime();
        assertFalse(svc.tryAcquire(RateLimitRules.ROOM_JOIN, "u").allowed());
        assertTrue((System.nanoTime() - start) < 50_000_000L, "a denied call must return immediately");
    }

    @Test
    void disabledAllowsEverything() {
        RateLimitProperties p = props(RateLimitRules.ROOM_CREATE, 1, 60);
        p.setEnabled(false);
        RateLimitService svc = new RateLimitService(p);

        for (int i = 0; i < 100; i++) {
            assertTrue(svc.tryAcquire(RateLimitRules.ROOM_CREATE, "u").allowed());
        }
    }

    @Test
    void keyTableIsBoundedAndOverflowKeysShareOneLimiter() {
        RateLimitProperties p = props(RateLimitRules.HTTP_IP, 1, 60);
        p.setMaxKeys(5);
        RateLimitService svc = new RateLimitService(p);

        // 5 distinct keys fill the table; every further new key shares the overflow limiter.
        for (int i = 0; i < 5; i++) {
            assertTrue(svc.tryAcquire(RateLimitRules.HTTP_IP, "ip-" + i).allowed());
        }
        assertTrue(svc.tryAcquire(RateLimitRules.HTTP_IP, "new-1").allowed(), "first overflow key uses the shared permit");
        assertFalse(svc.tryAcquire(RateLimitRules.HTTP_IP, "new-2").allowed(), "the shared overflow limiter is now exhausted");
        assertTrue(svc.trackedKeys() <= 6, "tracked keys: " + svc.trackedKeys());
    }

    @Test
    void failsToStartIfARuleIsMissingOrInvalid() {
        RateLimitProperties bad = props(RateLimitRules.DRAW, 0, 1);
        assertThrows(IllegalStateException.class, () -> new RateLimitService(bad));

        RateLimitProperties missing = new RateLimitProperties();
        missing.getRules().remove(RateLimitRules.ROOM_DELETE);
        assertThrows(IllegalStateException.class, () -> new RateLimitService(missing));
    }

    @Test
    void defaultsCoverEveryRule() {
        new RateLimitService(new RateLimitProperties()); // must not throw
    }
}
