package com._P_Doodle.Backend.Service;

import com._P_Doodle.Backend.Api.ErrorResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Sends an error to one user's websocket sessions on /user/queue/errors, so the UI can show it
 * (e.g. "you're drawing too fast"). At most one message per (user, code) every few seconds, so
 * a client that keeps failing cannot turn this into a flood.
 */
@Component
public class ClientErrorNotifier {

    public static final String DESTINATION = "/queue/errors";
    private static final long MIN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(3);
    private static final int MAX_TRACKED = 50_000;

    // ObjectProvider: the messaging template is built from the broker config, which itself needs the
    // channel interceptor that uses this notifier; resolving lazily avoids a construction cycle.
    private final ObjectProvider<SimpMessagingTemplate> template;
    private final Map<String, Long> lastSent = new ConcurrentHashMap<>();

    public ClientErrorNotifier(ObjectProvider<SimpMessagingTemplate> template) {
        this.template = template;
    }

    public void notify(String userId, String code, String message) {
        if (userId == null) return;
        long now = System.nanoTime();
        String key = userId + "|" + code;
        Long prev = lastSent.get(key);
        if (prev != null && now - prev < MIN_INTERVAL_NANOS) return;
        if (lastSent.size() > MAX_TRACKED) {
            lastSent.entrySet().removeIf(e -> now - e.getValue() > MIN_INTERVAL_NANOS);
        }
        lastSent.put(key, now);
        SimpMessagingTemplate t = template.getIfAvailable();
        if (t != null) {
            t.convertAndSendToUser(userId, DESTINATION, ErrorResponse.of(code, message));
        }
    }
}
