package com.example.cleanrecovery.music.player;

/** Converts between the existing 0–1000 control and playback milliseconds. */
public final class PlaybackProgress {
    private PlaybackProgress() {}

    public static int progress(int positionMs, int durationMs) {
        if (durationMs <= 0) return 0;
        return (int) (Math.min(durationMs, Math.max(0, positionMs)) * 1000L / durationMs);
    }

    public static int position(int progress, int durationMs) {
        if (durationMs <= 0) return 0;
        return (int) ((long) Math.min(1000, Math.max(0, progress)) * durationMs / 1000L);
    }
}
