package com.openrec.service.rec;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/** A failed or saturated target rejects whole requests before executing any business nodes. */
@Component
public class RecommendationGuard {
    private final Gate items;
    private final Gate users;

    public RecommendationGuard(MeterRegistry metrics, @Value("${OPENREC_ITEM_CONCURRENCY:0}") int itemLimit,
        @Value("${OPENREC_USER_CONCURRENCY:0}") int userLimit, @Value("${OPENREC_FAILURE_THRESHOLD:0}") int threshold,
        @Value("${OPENREC_COOLDOWN_MS:5000}") long cooldown) {
        items = new Gate(metrics, "item", itemLimit, threshold, cooldown, System::nanoTime);
        users = new Gate(metrics, "user", userLimit, threshold, cooldown, System::nanoTime);
    }

    public <T> T execute(String target, Supplier<T> action) {
        return ("user".equals(target) ? users : items).execute(action);
    }

    static final class Gate {
        private final int limit, threshold;
        private final long cooldown;
        private final LongSupplier clock;
        private final Counter busy, unavailable;
        private volatile int active;
        private volatile boolean open;
        private boolean trial;
        private long opened, epoch;
        private int failures;

        Gate(MeterRegistry metrics, String target, int limit, int threshold, long cooldown, LongSupplier clock) {
            if (limit < 0 || threshold < 0 || cooldown < 1)
                throw new IllegalArgumentException("invalid recommendation protection settings");
            this.limit = limit;
            this.threshold = threshold;
            this.cooldown = TimeUnit.MILLISECONDS.toNanos(cooldown);
            this.clock = clock;
            var tags = io.micrometer.core.instrument.Tags.of("target", target);
            metrics.gauge("openrec_recommend_active", tags, this, g -> g.active);
            metrics.gauge("openrec_recommend_circuit_open", tags, this, g -> g.open ? 1 : 0);
            busy = metrics.counter("openrec_recommend_rejections", tags.and("reason", "capacity"));
            unavailable = metrics.counter("openrec_recommend_rejections", tags.and("reason", "circuit"));
        }

        private synchronized long enter() {
            if (open && (trial || clock.getAsLong() - opened < cooldown)) {
                unavailable.increment();
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "recommendation circuit open");
            }
            if (limit > 0 && active >= limit) {
                busy.increment();
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "recommendation capacity exhausted");
            }
            active++;
            trial = open;
            return epoch;
        }

        private synchronized void leave(long ticket, boolean success, boolean invalid) {
            active--;
            if (ticket != epoch)
                return; // late completion from before the circuit opened
            trial = false;
            if (invalid)
                return;
            if (success) {
                failures = 0;
                open = false;
            } else if (threshold > 0 && (open || ++failures >= threshold)) {
                open = true;
                opened = clock.getAsLong();
                epoch++;
            }
        }

        <T> T execute(Supplier<T> action) {
            long ticket = enter();
            boolean success = false;
            boolean invalid = false;
            try {
                T result = action.get();
                success = true;
                return result;
            } catch (IllegalArgumentException e) {
                invalid = true;
                throw e;
            } finally {
                leave(ticket, success, invalid);
            }
        }
    }
}
