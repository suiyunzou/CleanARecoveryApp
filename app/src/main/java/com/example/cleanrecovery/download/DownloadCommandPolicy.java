package com.example.cleanrecovery.download;

import com.example.cleanrecovery.download.YtDlpDownloadService.Phase;

/** Commands issued by an old UI or notification must never touch the next operation. */
final class DownloadCommandPolicy {
    private DownloadCommandPolicy() {}

    enum Stop { IGNORE, PAUSE, CANCEL_RUNNING, CANCEL_PAUSED }

    static boolean running(Phase phase) {
        return phase == Phase.DOWNLOADING || phase == Phase.RESOLVING || phase == Phase.UPDATING;
    }

    static boolean deferResolve(Phase phase) {
        return running(phase) || phase == Phase.STOPPING || phase == Phase.PAUSED;
    }

    static boolean current(String issuedFor, String current) {
        return issuedFor != null && !issuedFor.isEmpty() && issuedFor.equals(current);
    }

    static Phase afterPause(boolean hasUncommittedWork) {
        return hasUncommittedWork ? Phase.PAUSED : Phase.COMPLETE;
    }

    static Stop stop(Phase phase, boolean pause, String issuedFor, String current) {
        if (!current(issuedFor, current)) return Stop.IGNORE;
        if (pause) return phase == Phase.DOWNLOADING ? Stop.PAUSE : Stop.IGNORE;
        if (phase == Phase.PAUSED) return Stop.CANCEL_PAUSED;
        return running(phase) ? Stop.CANCEL_RUNNING : Stop.IGNORE;
    }
}
