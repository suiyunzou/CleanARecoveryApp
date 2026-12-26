package com.example.cleanrecovery.recovery;

import android.app.PendingIntent;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** One user-confirmed selection. Survives rotation without retaining the Activity. */
public final class RecoveryBatch {
    public interface Listener {
        void requestSystemRestore(PendingIntent intent);
        void onBatchFinished(RecoveryBatch batch);
        void onBatchProgress(int processed, int total);
    }

    public final List<RecoveryItem> system = new ArrayList<>();
    public final List<RecoveryItem> copies = new ArrayList<>();
    public final List<RecoveryItem> exported = new ArrayList<>();
    public final List<File> outputs = new ArrayList<>();
    public final List<RecoveryItem> failed = new ArrayList<>();
    public int skipped;
    public final List<RecoveryItem> restored = new ArrayList<>();
    private boolean shouldVerify;
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;
    private PendingIntent request;
    private boolean waiting;
    private boolean copying;
    private boolean finished;
    private volatile boolean stopped;
    private volatile boolean cancelRequested;
    private final int total;

    public RecoveryBatch(Context context, List<RecoveryItem> selected) {
        this.context = context.getApplicationContext();
        this.total = selected.size();
        for (RecoveryItem item : selected) {
            if (!item.recoverable) skipped++;
            else if (MediaStoreTrashRestorer.isMediaStoreRestorable(item)) system.add(item);
            else copies.add(item);
        }
    }

    public void attach(Listener listener) {
        this.listener = listener;
        deliver();
    }

    public void detach() {
        listener = null;
    }

    public void cancelPending() {
        cancelRequested = true;
    }

    public void stopAfterCurrent() {
        stopped = true;
        detach();
    }

    public void start() {
        if (system.isEmpty()) {
            copyRemaining();
            return;
        }
        new Thread(() -> {
            for (java.util.Iterator<RecoveryItem> entries = system.iterator(); entries.hasNext();) {
                if (stopped || cancelRequested) break;
                RecoveryItem current = entries.next();
                if (!RecoveryCopier.checked(context, current).recoverable) {
                    entries.remove();
                    failed.add(current);
                }
            }
            PendingIntent result = stopped || cancelRequested || system.isEmpty() ? null
                    : MediaStoreTrashRestorer.createRestoreRequest(context, system);
            main.post(() -> {
                if (stopped) return;
                if (cancelRequested) {
                    skipped += system.size();
                    copyRemaining();
                } else if (result == null) {
                    failed.addAll(system);
                    copyRemaining();
                } else {
                    request = result;
                    deliver();
                }
            });
        }, "recovery-request").start();
    }

    private void deliver() {
        if (listener == null || stopped) return;
        if (finished) {
            listener.onBatchFinished(this);
        } else if (request != null && !waiting) {
            waiting = true;
            listener.requestSystemRestore(request);
        }
    }

    public void systemResult(boolean success, boolean cancelled) {
        if (!waiting || stopped) return;
        waiting = false;
        request = null;
        shouldVerify = success;
        if (!success) {
            if (cancelled) skipped += system.size();
            else failed.addAll(system);
        }
        copyRemaining();
    }

    private void copyRemaining() {
        if (copying || stopped) return;
        copying = true;
        new Thread(() -> {
            if (shouldVerify) {
                for (RecoveryItem item : system) {
                    if (stopped) return;
                    if (MediaStoreTrashRestorer.verifiedRestored(context, item)) restored.add(item);
                    else failed.add(item);
                }
            }
            long lastUpdate = 0;
            int done = total - copies.size();
            for (RecoveryItem item : copies) {
                if (stopped) return;
                if (cancelRequested) {
                    skipped += total - done;
                    break;
                }
                try {
                    File output = RecoveryCopier.copyToRecoveryDirectory(context, item);
                    outputs.add(output);
                    exported.add(item);
                } catch (Exception error) {
                    failed.add(item);
                }
                int count = ++done;
                long now = android.os.SystemClock.uptimeMillis();
                if (now - lastUpdate >= 200) {
                    lastUpdate = now;
                    main.post(() -> {
                        if (listener != null && !stopped) listener.onBatchProgress(count, total);
                    });
                }
            }
            main.post(() -> {
                finished = true;
                deliver();
            });
        }, "recovery-export").start();
    }
}
