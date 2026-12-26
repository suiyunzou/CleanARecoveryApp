package com.example.cleanrecovery.recovery;

import android.content.Context;
import android.content.ContextWrapper;

import androidx.test.platform.app.InstrumentationRegistry;

import com.example.cleanrecovery.algorithm.AlgorithmEvent;
import com.example.cleanrecovery.algorithm.AlgorithmRunner;
import com.example.cleanrecovery.scan.ScanProgressTracker;

import org.junit.Test;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Reach the real coordinator's finalizer without enumerating external storage or MediaStore. */
public final class ScanVaultDeviceTest {
    @Test public void cancelledAfterPrepareNeverTouchesVault() throws Exception {
        scan(true);
    }

    @Test public void normalCompletionNeverTouchesVault() throws Exception {
        scan(false);
    }

    private static void scan(boolean cancel) throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        android.app.Instrumentation runner = InstrumentationRegistry.getInstrumentation();
        Context app = runner.getTargetContext();
        File files = new File(app.getNoBackupFilesDir(), "s0-scan-" + UUID.randomUUID());
        assertTrue(files.mkdir());
        AtomicInteger filesAccesses = new AtomicInteger();
        Context fixture = new ContextWrapper(app) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() {
                filesAccesses.incrementAndGet();
                return files;
            }
            @Override public android.content.ContentResolver getContentResolver() {
                throw new IllegalStateException("The isolated scan must not query system media");
            }
        };
        Observer observer = new Observer(cancel);
        // The single synthetic entry makes cancel happen after preparation, at the
        // precise boundary that used to run the automatic copy on both paths.
        RecoveryCoordinator coordinator = new RecoveryCoordinator(fixture, observer,
                new AlgorithmRunner(Collections.emptyList()), callback -> 1);
        observer.owner = coordinator;
        try {
            runner.runOnMainSync(() -> coordinator.startScan(RecoveryType.IMAGE));
            assertTrue(observer.completed.await(8, TimeUnit.SECONDS));
            assertEquals(1, observer.prepared);
            assertEquals(cancel, observer.cancelled);
            assertEquals(0, observer.found);
            assertEquals(0, filesAccesses.get());
            assertFalse(new File(files, "trash_vault").exists());
            assertArrayEquals(new String[0], files.list());
        } finally {
            coordinator.shutdown();
            assertTrue(files.delete());
        }
    }

    private static final class Observer implements RecoveryCoordinator.ScanCallback {
        final CountDownLatch completed = new CountDownLatch(1);
        final boolean shouldCancel;
        RecoveryCoordinator owner;
        boolean cancelled;
        int prepared, found = -1;

        Observer(boolean shouldCancel) { this.shouldCancel = shouldCancel; }

        @Override public void onPrepareComplete(int count) {
            prepared = count;
            if (shouldCancel) {
                owner.cancelCurrentWork();
                cancelled = true;
            }
        }
        @Override public void onScanInterrupted(boolean stopped) {
            found = stopped && shouldCancel ? 0 : -1;
            completed.countDown();
        }
        @Override public void onScanComplete(int scanned, int foundCount) {
            if (shouldCancel) {
                completed.countDown();
                return;
            }
            found = foundCount;
            completed.countDown();
        }
        @Override public void onWorkingChanged(boolean working) {}
        @Override public void onPrepareProgress(int n, String path) {}
        @Override public void onScanTypeChanged(RecoveryType type, int index, int count) {}
        @Override public void onScanPhaseChanged(ScanProgressTracker.Phase phase) {}
        @Override public void onPhaseProgress(ScanProgressTracker.Phase phase, int count) {}
        @Override public void onProgress(int scanned, int found, String path) {}
        @Override public void onAlgorithmEvent(AlgorithmEvent event) {}
        @Override public void onAlgorithmProgress(String id, int processed, int found) {}
        @Override public void onItemsBatch(List<RecoveryItem> batch) {}
        @Override public void onRecoverProgress(int success, int failed) {}
        @Override public void onRecoverComplete(int success, int failed, File output) {}
    }
}
