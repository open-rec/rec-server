package com.openrec.util;

import java.util.concurrent.TimeUnit;

public class TimeUtil {

    private static final long REPLAY_EPOCH = parseReplayEpoch(System.getenv("OPENREC_REPLAY_EPOCH_SECONDS"));

    static long parseReplayEpoch(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        long seconds = Long.parseLong(value.trim());
        if (seconds <= 0 || seconds >= 10_000_000_000L) {
            throw new IllegalArgumentException("OPENREC_REPLAY_EPOCH_SECONDS must be positive Unix seconds");
        }
        return seconds;
    }

    public static long replayEpochSeconds() {
        return REPLAY_EPOCH;
    }

    /** Wall time for scheduling and latency. Only event-time decisions use nowSecs(). */
    public static long now() {
        return System.currentTimeMillis();
    }

    public static long nowSecs() {
        return REPLAY_EPOCH > 0 ? REPLAY_EPOCH : TimeUnit.MILLISECONDS.toSeconds(now());
    }
}
