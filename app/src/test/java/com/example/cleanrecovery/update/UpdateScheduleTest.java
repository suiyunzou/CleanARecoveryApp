package com.example.cleanrecovery.update;

import org.junit.Test;
import static org.junit.Assert.*;

public final class UpdateScheduleTest {
    private static final long START = 1_760_000_000_000L;

    @Test public void offlineAndLegacyAttemptsDoNotDelayChecksForADay() {
        assertTrue(UpdateSchedule.due(START, 0, 0, 0));
        assertFalse(UpdateSchedule.due(START + 1, 0, 0, START));
        assertTrue(UpdateSchedule.due(START + UpdateSchedule.BACKOFF, 0, 0, START));
        long earlierSuccess = START - UpdateSchedule.DAY;
        assertFalse(UpdateSchedule.due(START + UpdateSchedule.BACKOFF - 1, earlierSuccess, START, 0));
        assertTrue(UpdateSchedule.due(START + UpdateSchedule.BACKOFF, earlierSuccess, START, 0));
    }

    @Test public void confirmedSuccessUsesFullDayAndClockRollbackNeverLocksUpdates() {
        assertFalse(UpdateSchedule.due(START + UpdateSchedule.DAY - 1, START, 0, START));
        assertTrue(UpdateSchedule.due(START + UpdateSchedule.DAY, START, 0, START));
        assertTrue(UpdateSchedule.due(START - 1, START, 0, START));
        assertTrue(UpdateSchedule.due(START - 1, 0, START, 0));
    }
}
