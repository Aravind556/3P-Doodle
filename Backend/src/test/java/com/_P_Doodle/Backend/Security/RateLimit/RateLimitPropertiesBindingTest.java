package com._P_Doodle.Backend.Security.RateLimit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class RateLimitPropertiesBindingTest {

    @Test
    void overridingOneRuleKeepsTheDefaultsForTheOthers() {
        var source = new MapConfigurationPropertySource(Map.of(
                "app.ratelimit.enabled", "false",
                "app.ratelimit.rules.room-create.limit", "50",
                "app.ratelimit.rules.room-create.period-seconds", "10",
                "app.ratelimit.rules.draw.limit", "200",
                "app.ratelimit.rules.draw.period-seconds", "1",
                "app.ratelimit.rules.draw.burst", "400"));

        RateLimitProperties p = new Binder(source).bind("app.ratelimit", RateLimitProperties.class).get();

        assertFalse(p.isEnabled());
        assertEquals(50, p.getRules().get("room-create").getLimit());
        assertEquals(10, p.getRules().get("room-create").getPeriodSeconds());
        assertEquals(400, p.getRules().get("draw").capacity(), "burst sets the bucket capacity");
        assertEquals(60, p.getRules().get("room-status").getLimit(), "untouched rules keep their default");
        assertEquals(60, p.getRules().get("room-status").capacity(), "burst defaults to the limit");
        new RateLimitService(p); // still a complete, valid rule set
    }
}
