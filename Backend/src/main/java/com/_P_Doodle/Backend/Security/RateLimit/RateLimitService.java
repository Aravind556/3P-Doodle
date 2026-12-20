package com._P_Doodle.Backend.Security.RateLimit;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Keyed token-bucket rate limiting (Bucket4j): one bucket per (rule, key), where the key is a
 * user id or a client IP. A bucket holds up to "burst" tokens, refills steadily at
 * "limit per period", and every request spends one token.
 *
 * - Non-blocking: tryConsume never waits; a denied call returns immediately with the exact time
 *   until the next token (used for Retry-After).
 * - Bounded memory: a bucket idle long enough to refill completely is identical to a new one, so
 *   it is dropped. If the key table still hits maxKeys (e.g. a spoofed-IP flood), new keys share
 *   one overflow bucket per rule instead of growing without bound.
 * - Fails open: an unexpected error here allows the request (logged), so a bug in rate limiting
 *   cannot take the API down.
 * - Per instance: buckets live in this JVM's memory. With N instances behind a load balancer the
 *   effective limit per key can be up to N times higher.
 */
@Component
public class RateLimitService {

    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);
    private static final long SWEEP_EVERY_N_CREATIONS = 5_000;
    private static final long WARN_INTERVAL_NANOS = Duration.ofSeconds(10).toNanos();
    private static final String OVERFLOW_KEY = "*overflow*";

    public record Decision(boolean allowed, long retryAfterSeconds) {
        public static final Decision ALLOWED = new Decision(true, 0);
    }

    private record RuleSpec(Bandwidth bandwidth, long fullRefillNanos) {}

    private static final class Slot {
        final Bucket bucket;
        final long idleEvictNanos;
        volatile long lastUsedNanos = System.nanoTime();

        Slot(Bucket bucket, long idleEvictNanos) {
            this.bucket = bucket;
            this.idleEvictNanos = idleEvictNanos;
        }
    }

    private final RateLimitProperties props;
    private final Map<String, Slot> slots = new ConcurrentHashMap<>();
    private final Map<String, RuleSpec> specs = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> denied = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> lastWarnNanos = new ConcurrentHashMap<>();
    private final AtomicLong creations = new AtomicLong();

    public RateLimitService(RateLimitProperties props) {
        this.props = props;
        for (String name : RateLimitRules.ALL) {
            RateLimitProperties.Rule rule = props.getRules().get(name);
            if (rule == null || rule.getLimit() <= 0 || rule.getPeriodSeconds() <= 0 || rule.getBurst() < 0) {
                throw new IllegalStateException("app.ratelimit.rules." + name
                        + " needs a positive limit and periodSeconds (and burst >= 0)");
            }
            Duration period = Duration.ofSeconds(rule.getPeriodSeconds());
            Bandwidth bandwidth = Bandwidth.builder()
                    .capacity(rule.capacity())
                    .refillGreedy(rule.getLimit(), period)   // steady refill, not all at once
                    .build();
            // Time for an empty bucket to refill completely; after that much idle time it is full again.
            long fullRefillNanos = Math.max(period.toNanos(),
                    (long) Math.ceil((double) rule.capacity() / rule.getLimit() * period.toNanos()));
            specs.put(name, new RuleSpec(bandwidth, fullRefillNanos));
        }
    }

    public boolean isEnabled() {
        return props.isEnabled();
    }

    public Decision tryAcquire(String rule, String key) {
        if (!props.isEnabled() || key == null) {
            return Decision.ALLOWED;
        }
        try {
            Slot slot = slotFor(rule, key);
            slot.lastUsedNanos = System.nanoTime();
            ConsumptionProbe probe = slot.bucket.tryConsumeAndReturnRemaining(1);
            if (probe.isConsumed()) {
                return Decision.ALLOWED;
            }
            long retryAfter = Math.max(1, (probe.getNanosToWaitForRefill() + 999_999_999L) / 1_000_000_000L);
            recordDenied(rule, key);
            return new Decision(false, retryAfter);
        } catch (RuntimeException e) {
            log.error("Rate limiter failed for rule {} (allowing the request)", rule, e);
            return Decision.ALLOWED;
        }
    }

    public long deniedCount(String rule) {
        AtomicLong c = denied.get(rule);
        return c == null ? 0 : c.get();
    }

    int trackedKeys() {
        return slots.size();
    }

    private Slot slotFor(String rule, String key) {
        String slotKey = rule + "|" + key;
        Slot existing = slots.get(slotKey);
        if (existing != null) {
            return existing;
        }
        if (creations.incrementAndGet() % SWEEP_EVERY_N_CREATIONS == 0) {
            sweep();
        }
        if (slots.size() >= props.getMaxKeys()) {
            sweep();
            if (slots.size() >= props.getMaxKeys()) {
                slotKey = rule + "|" + OVERFLOW_KEY;
            }
        }
        return slots.computeIfAbsent(slotKey, k -> newSlot(rule));
    }

    private Slot newSlot(String rule) {
        RuleSpec spec = specs.get(rule);
        if (spec == null) {
            throw new IllegalArgumentException("Unknown rate-limit rule: " + rule);
        }
        return new Slot(Bucket.builder().addLimit(spec.bandwidth()).build(), spec.fullRefillNanos());
    }

    private void sweep() {
        long now = System.nanoTime();
        slots.entrySet().removeIf(e ->
                !e.getKey().endsWith("|" + OVERFLOW_KEY) && now - e.getValue().lastUsedNanos > e.getValue().idleEvictNanos);
    }

    private void recordDenied(String rule, String key) {
        denied.computeIfAbsent(rule, r -> new AtomicLong()).incrementAndGet();
        // One warning per rule every 10 s, so an attack cannot flood the log.
        AtomicLong last = lastWarnNanos.computeIfAbsent(rule, r -> new AtomicLong(System.nanoTime() - WARN_INTERVAL_NANOS - 1));
        long now = System.nanoTime();
        long prev = last.get();
        if (now - prev > WARN_INTERVAL_NANOS && last.compareAndSet(prev, now)) {
            log.warn("Rate limit '{}' exceeded (e.g. key={}); {} denials so far", rule, key, deniedCount(rule));
        }
    }
}
