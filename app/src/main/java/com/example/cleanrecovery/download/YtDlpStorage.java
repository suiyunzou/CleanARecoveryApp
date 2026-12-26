package com.example.cleanrecovery.download;

import android.content.Context;
import android.util.AtomicFile;
import com.example.cleanrecovery.ui.browser.BrowserPrefs;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** All the files for a batch are rooted in the same app-private context. No paths from intents. */
final class YtDlpStorage {
    /** A self-contained context supplies its own preferences, runtime and output directory. */
    interface Isolated {}

    private static final String JOURNAL = "media-download-state.json";
    private static final String DRAFT = "media-download-draft.txt";
    private static final String WORK = "media-downloads";
    final Context context;
    private final File files;

    YtDlpStorage(Context context) {
        this.context = context.getApplicationContext();
        this.files = this.context.getFilesDir();
    }

    boolean isolated() { return context instanceof Isolated; }

    File output() {
        if (isolated()) return new File(files, "output");
        String path = new BrowserPrefs(context).downloadDir();
        return path != null && !path.trim().isEmpty() ? new File(path)
                : new File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), "CleanRecovery");
    }

    AtomicFile journal() { return new AtomicFile(new File(files, JOURNAL)); }
    File newWork() { return work(UUID.randomUUID().toString()); }
    File work(String name) {
        return name.matches("[0-9a-f-]{36}") ? new File(new File(files, WORK), name) : null;
    }

    boolean allowed(File destination) {
        if (destination == null || !destination.isAbsolute()) return false;
        try {
            String path = destination.getCanonicalPath() + File.separator;
            if (isolated()) return path.startsWith(output().getCanonicalPath() + File.separator);
            return !path.startsWith(context.getDataDir().getCanonicalPath() + File.separator);
        } catch (IOException | SecurityException denied) { return false; }
    }

    boolean owns(File job) throws IOException {
        if (job == null || !job.equals(work(job.getName()))) return false;
        File expected = new File(new File(files.getCanonicalFile(), WORK), job.getName());
        return job.getCanonicalFile().equals(expected);
    }

    void clean(File job) {
        if (job == null || !job.equals(work(job.getName()))) return;
        try {
            if (!owns(job)) return;
            YtDlpDelivery delivery = YtDlpDelivery.open(job);
            if (delivery != null) delivery.discardOwnedStage();
            deleteOwned(job.getCanonicalFile());
        } catch (Exception ignored) {
            // Preserve unrecognized data for manual recovery.
        }
    }

    private void deleteOwned(File file) throws IOException {
        // Do not inspect or remove session data left by older versions.
        if ("cookies.txt".equals(file.getName()) || !file.getCanonicalFile().equals(file.getAbsoluteFile())) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteOwned(child);
        file.delete();
    }

    // Probe without AtomicFile.openRead(): even that can move a backup or delete a pending write.
    boolean hasSavedData() { return hasSavedData(files); }

    static boolean hasSavedData(File files) {
        for (String name : new String[]{JOURNAL, DRAFT}) {
            for (String suffix : new String[]{"", ".bak", ".new"}) {
                if (new File(files, name + suffix).exists()) return true;
            }
        }
        File directory = new File(files, WORK);
        if (!directory.exists()) return false;
        String[] children = directory.list();
        return children == null || children.length != 0;
    }

    // Kept outside the journal so accepting a share cannot rewrite the paused batch.
    String draft() throws IOException {
        try {
            return new String(new AtomicFile(new File(files, DRAFT)).readFully(), StandardCharsets.UTF_8);
        } catch (FileNotFoundException absent) {
            return "";
        }
    }

    void writeDraft(String value) throws IOException {
        AtomicFile draft = new AtomicFile(new File(files, DRAFT));
        if (value.isEmpty()) {
            draft.delete();
            if (!draft().isEmpty()) throw new IOException("草稿未能清空");
            return;
        }
        FileOutputStream output = draft.startWrite();
        try {
            output.write(value.getBytes(StandardCharsets.UTF_8));
            draft.finishWrite(output);
            output = null;
            if (!value.equals(draft())) throw new IOException("草稿未写入");
        } catch (IOException | RuntimeException failure) {
            if (output != null) draft.failWrite(output);
            throw failure;
        }
    }
}
