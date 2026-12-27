package com.openrec.util;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class TimeUtilTest {
    @Test
    public void replayTakesSecondsAndRejectsMilliseconds() {
        assertEquals(0, TimeUtil.parseReplayEpoch(null));
        assertEquals(0, TimeUtil.parseReplayEpoch(" "));
        assertEquals(1651680000L, TimeUtil.parseReplayEpoch("1651680000"));
        assertThrows(IllegalArgumentException.class, () -> TimeUtil.parseReplayEpoch("1651680000000"));
        assertThrows(IllegalArgumentException.class, () -> TimeUtil.parseReplayEpoch("0"));
    }
}
