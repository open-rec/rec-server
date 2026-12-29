package com.openrec.service.rec;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.*;
import org.springframework.web.server.ResponseStatusException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

public class RecommendationGuardTest {
    @Test
    public void capacityIsIsolatedByTarget() {
        var guard = new RecommendationGuard(new SimpleMeterRegistry(), 1, 1, 2, 100);
        guard.execute("item", () -> {
            var busy = assertThrows(ResponseStatusException.class, () -> guard.execute("item", () -> "bad"));
            assertEquals(429, busy.getStatusCode().value());
            return guard.execute("user", () -> "ok");
        });
        assertEquals("ok", guard.execute("item", () -> "ok"));
    }

    @Test
    public void circuitAdmitsOnlyOneTrialAndIgnoresLateSuccess() {
        var now = new AtomicLong();
        var gate = new RecommendationGuard.Gate(new SimpleMeterRegistry(), "item", 0, 1, 1, now::get);
        gate.execute(() -> {
            assertThrows(IllegalStateException.class, () -> gate.execute(() -> {
                throw new IllegalStateException();
            }));
            return "late";
        });
        var error = assertThrows(ResponseStatusException.class, () -> gate.execute(() -> "blocked"));
        assertEquals(503, error.getStatusCode().value());
        now.set(1000000L);
        gate.execute(() -> {
            assertThrows(ResponseStatusException.class, () -> gate.execute(() -> "blocked"));
            return "healthy";
        });
        assertThrows(IllegalArgumentException.class, () -> gate.execute(() -> {
            throw new IllegalArgumentException();
        }));
        assertEquals("ok", gate.execute(() -> "ok"));
    }
}
