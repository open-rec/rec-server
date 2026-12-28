package com.openrec.service.rec;

import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Limits fan-out from a new burst on the bounded blocking API workers. A wave includes callers waiting for a permit. No
 * timers or unbounded work queues.
 */
final class RecommendationAdmission {
    private final int initial;
    private final int maximum;
    private final int successesPerSlot;
    private int callers;
    private int progress;
    private int limit;
    private Semaphore slots;

    RecommendationAdmission(int initial, int maximum, int successesPerSlot) {
        this.initial = initial;
        this.maximum = maximum;
        this.successesPerSlot = successesPerSlot;
        this.limit = initial;
    }

    synchronized int limit() {
        return limit;
    }

    private synchronized Semaphore join() {
        if (callers++ == 0)
            slots = new Semaphore(initial, true);
        return slots;
    }

    private synchronized void leave(boolean acquired, boolean success) {
        if (--callers == 0) {
            slots = null;
            limit = initial;
            progress = 0;
            return;
        }
        if (!acquired)
            return;
        int released = 1;
        if (success && limit < maximum && ++progress == successesPerSlot) {
            progress = 0;
            limit++;
            released++;
        }
        slots.release(released);
    }

    <T> T serve(Supplier<T> action) {
        Semaphore current = join();
        boolean acquired = false;
        boolean success = false;
        try {
            current.acquire();
            acquired = true;
            T response = action.get();
            success = true;
            return response;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "recommendation interrupted");
        } finally {
            leave(acquired, success);
        }
    }
}
