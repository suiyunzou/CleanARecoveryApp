package com.example.cleanrecovery.download;

import com.example.cleanrecovery.download.YtDlpDownloadService.Phase;
import org.junit.Test;
import static com.example.cleanrecovery.download.DownloadCommandPolicy.Stop.*;
import static com.example.cleanrecovery.download.DownloadCommandPolicy.*;
import static org.junit.Assert.*;

public class DownloadCommandPolicyTest {
    @Test public void pauseNeverTurnsIntoCancel() {
        for (Phase phase : Phase.values()) {
            assertEquals(phase.name(), phase == Phase.DOWNLOADING ? PAUSE : IGNORE,
                    stop(phase, true, "a", "a"));
        }
    }

    @Test public void staleAndUnboundCommandsCannotInterruptOrCleanWork() {
        for (Phase phase : Phase.values()) {
            for (String old : new String[]{null, "", "old"}) {
                assertEquals(IGNORE, stop(phase, true, old, "new"));
                assertEquals(IGNORE, stop(phase, false, old, "new"));
            }
        }
        assertEquals(CANCEL_PAUSED, stop(Phase.PAUSED, false, "a", "a"));
        assertEquals(CANCEL_RUNNING, stop(Phase.DOWNLOADING, false, "a", "a"));
        assertEquals(IGNORE, stop(Phase.STOPPING, false, "a", "a"));
        assertEquals(IGNORE, stop(Phase.COMPLETE, false, "a", "a"));
    }

    @Test public void latePauseAfterPublicationCannotStrandTheBatch() {
        YtDlpDownloadService.State state = new YtDlpDownloadService.State();
        YtDlpDownloadService.Job first = new YtDlpDownloadService.Job("a", new java.io.File("first"));
        first.attempted = true;
        state.jobs.add(first);
        state.jobs.add(new YtDlpDownloadService.Job("unresolved", new java.io.File("other")));
        assertEquals(Phase.PAUSED, afterPause(state.hasUncommittedWork()));
        first.path = "done.mp4";
        assertEquals(Phase.COMPLETE, afterPause(state.hasUncommittedWork()));
    }

    @Test public void failedResumeProtectsWorkEvenWhenTheBatchIsComplete() {
        YtDlpDownloadService.State state = new YtDlpDownloadService.State();
        YtDlpDownloadService.Job job = new YtDlpDownloadService.Job("a", new java.io.File("first"));
        state.jobs.add(job);
        state.phase = Phase.COMPLETE;
        assertFalse(state.deferResolve());
        job.attempted = true;
        assertTrue(state.protectedIdle());
        assertTrue(state.deferResolve());
        state.phase = Phase.ERROR;
        assertTrue(state.deferResolve());
        job.work = null;
        assertFalse(state.protectedIdle());
    }

    @Test public void browserCandidateProtectsOriginalEvenBeforeASecondAttempt() {
        YtDlpDownloadService.State state = new YtDlpDownloadService.State();
        YtDlpDownloadService.Job original = new YtDlpDownloadService.Job("a", new java.io.File("original"));
        original.attempted = true;
        YtDlpDownloadService.Job candidate = new YtDlpDownloadService.Job("b", new java.io.File("candidate"));
        candidate.id = original.id;
        candidate.previous = original;
        state.jobs.add(candidate);
        state.phase = Phase.READY;
        assertTrue(state.deferResolve());
        assertFalse(candidate.hasTwoCheckpoints());
        candidate.attempted = true;
        assertTrue(candidate.hasTwoCheckpoints());
        candidate.path = "saved.mp4";
        assertFalse(state.hasUncommittedWork());
    }

    @Test public void everyCommandRequiresTheRenderedOperation() {
        assertFalse(current(null, "b"));
        assertFalse(current("", ""));
        assertFalse(current("a", "b"));
        assertTrue(current("b", "b"));
    }

    @Test public void unresolvedBatchMayNotReplacePausedOrStoppingWork() {
        assertTrue(deferResolve(Phase.PAUSED));
        assertTrue(deferResolve(Phase.STOPPING));
        assertTrue(deferResolve(Phase.DOWNLOADING));
        assertTrue(deferResolve(Phase.RESOLVING));
        assertTrue(deferResolve(Phase.UPDATING));
        assertFalse(deferResolve(Phase.IDLE));
        assertFalse(deferResolve(Phase.COMPLETE));
    }
}
