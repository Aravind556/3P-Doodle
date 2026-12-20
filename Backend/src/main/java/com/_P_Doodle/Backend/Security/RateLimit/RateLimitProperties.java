package com._P_Doodle.Backend.Security.RateLimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Rate-limit settings (app.ratelimit.*). Every rule is a token bucket per key (user id or IP):
 * it refills steadily at "limit tokens per periodSeconds" and holds at most "burst" tokens
 * (burst defaults to limit). Each request spends one token. Set limit and periodSeconds together
 * when overriding a rule. Defaults below apply to rules you do not override.
 *
 * Limits are enforced per backend instance (in memory), so with N instances behind a load
 * balancer the effective limit for a key can be up to N times higher.
 */
@ConfigurationProperties(prefix = "app.ratelimit")
public class RateLimitProperties {

    private boolean enabled = true;

    /**
     * Skip the per-IP rules for loopback / private-network clients (dev machines, health checks,
     * a reverse proxy whose forwarded client IP was not applied). Without this, a proxy that
     * hides real client IPs would put every user behind one shared IP and throttle them together.
     */
    private boolean exemptPrivateAddresses = true;

    /** Upper bound on tracked keys per instance; beyond it new keys share one overflow limiter per rule. */
    private int maxKeys = 200_000;

    private Map<String, Rule> rules = defaultRules();

    public static class Rule {
        private int limit;
        private int periodSeconds;
        /** Bucket capacity: how many requests can arrive at once. 0 means "same as limit". */
        private int burst;

        public Rule() {}

        public Rule(int limit, int periodSeconds) {
            this(limit, periodSeconds, 0);
        }

        public Rule(int limit, int periodSeconds, int burst) {
            this.limit = limit;
            this.periodSeconds = periodSeconds;
            this.burst = burst;
        }

        public int getLimit() { return limit; }
        public void setLimit(int limit) { this.limit = limit; }
        public int getPeriodSeconds() { return periodSeconds; }
        public void setPeriodSeconds(int periodSeconds) { this.periodSeconds = periodSeconds; }
        public int getBurst() { return burst; }
        public void setBurst(int burst) { this.burst = burst; }

        /** The bucket capacity actually used. */
        public int capacity() { return burst > 0 ? burst : limit; }
    }

    private static Map<String, Rule> defaultRules() {
        Map<String, Rule> m = new LinkedHashMap<>();
        m.put(RateLimitRules.HTTP_IP, new Rule(600, 60));
        m.put(RateLimitRules.WS_CONNECT_IP, new Rule(900, 60));
        m.put(RateLimitRules.ROOM_JOIN_IP, new Rule(30, 60));
        m.put(RateLimitRules.ROOM_CREATE, new Rule(5, 60));
        m.put(RateLimitRules.ROOM_JOIN, new Rule(10, 60));
        m.put(RateLimitRules.ROOM_STATUS, new Rule(60, 60));
        m.put(RateLimitRules.ROOM_DELETE, new Rule(10, 60));
        m.put(RateLimitRules.WHITEBOARD_STATE, new Rule(30, 60));
        m.put(RateLimitRules.STENCIL_READ, new Rule(60, 60));
        m.put(RateLimitRules.STENCIL_SAVE, new Rule(10, 60));
        m.put(RateLimitRules.STENCIL_DELETE, new Rule(30, 60));
        m.put(RateLimitRules.STOMP_CONNECT, new Rule(30, 60));
        m.put(RateLimitRules.STOMP_SUBSCRIBE, new Rule(120, 60));
        m.put(RateLimitRules.DRAW, new Rule(200, 1));
        return m;
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public boolean isExemptPrivateAddresses() { return exemptPrivateAddresses; }
    public void setExemptPrivateAddresses(boolean exemptPrivateAddresses) { this.exemptPrivateAddresses = exemptPrivateAddresses; }
    public int getMaxKeys() { return maxKeys; }
    public void setMaxKeys(int maxKeys) { this.maxKeys = maxKeys; }
    public Map<String, Rule> getRules() { return rules; }
    public void setRules(Map<String, Rule> rules) { this.rules = rules; }
}
