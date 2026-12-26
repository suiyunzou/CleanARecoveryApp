package com.example.cleanrecovery.music.player;

import static org.junit.Assert.assertEquals;
import org.junit.Test;

public final class PlaybackProgressTest {
    @Test public void hourLongTrackSeeksToMinute48AtEightyPercent() {
        int duration = 60 * 60 * 1000;
        assertEquals(2_880_000, PlaybackProgress.position(800, duration));
        assertEquals(800, PlaybackProgress.progress(2_880_000, duration));
    }

    @Test public void outOfRangeAndUnknownDurationAreSafe() {
        assertEquals(0, PlaybackProgress.position(800, -1));
        assertEquals(0, PlaybackProgress.progress(1, 0));
        assertEquals(0, PlaybackProgress.progress(-20, 100));
        assertEquals(0, PlaybackProgress.position(-1, 100));
        assertEquals(1000, PlaybackProgress.progress(Integer.MAX_VALUE, 100));
        assertEquals(Integer.MAX_VALUE, PlaybackProgress.position(1001, Integer.MAX_VALUE));
        assertEquals(1000, PlaybackProgress.progress(Integer.MAX_VALUE, Integer.MAX_VALUE));
    }
}
