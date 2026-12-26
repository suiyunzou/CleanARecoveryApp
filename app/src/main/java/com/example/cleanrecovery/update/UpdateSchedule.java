package com.example.cleanrecovery.update;

/** Persistent times use the wall clock. A clock reset must not block future attempts. */
final class UpdateSchedule {
    static final long DAY = 24 * 60 * 60_000L;
    static final long BACKOFF = 15 * 60_000L;

    private UpdateSchedule() {}

    static boolean due(long now, long success, long failure, long legacyAttempt) {
        if (recent(now, success, DAY)) return false;
        // Older versions wrote last_check before starting the request, including offline attempts.
        long attempt = success == 0 && failure == 0 ? legacyAttempt : failure;
        return !recent(now, attempt, BACKOFF);
    }

    private static boolean recent(long now, long when, long interval) {
        return when > 0 && now >= when && now - when < interval;
    }
}
