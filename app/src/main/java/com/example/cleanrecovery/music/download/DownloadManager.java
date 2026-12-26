package com.example.cleanrecovery.music.download;

import android.content.Context;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import com.example.cleanrecovery.R;
import com.example.cleanrecovery.storage.StorageAccessController;
import com.example.cleanrecovery.util.NewFileCommit;
import com.example.cleanrecovery.music.api.AudioFormatDetector;
import com.example.cleanrecovery.music.api.IMusicDataSource;
import com.example.cleanrecovery.music.data.DownloadedSong;
import com.example.cleanrecovery.music.data.DownloadStore;
import com.example.cleanrecovery.music.data.SongInfo;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages song downloads: resolves a URL at the requested quality, streams the
 * body to local storage, reports progress, and records the result in
 * {@link DownloadStore}.
 *
 * <p>One download at a time per song hash; concurrent downloads of different
 * songs are allowed. Cancellation is best-effort: the worker checks a flag
 * between buffer reads and deletes the partial file.
 */
public class DownloadManager {

    private static final int BUFFER_SIZE = 8 * 1024;
    /** Safety margin kept free on disk after a download completes. */
    private static final long MIN_FREE_BYTES = 50L * 1024 * 1024; // 50 MB

    public static final String QUALITY_STANDARD = "128";
    public static final String QUALITY_HIGH = "320";
    public static final String QUALITY_LOSSLESS = "flac";

    public enum State { QUEUED, RUNNING, COMPLETED, FAILED, CANCELLED }

    public interface ProgressListener {
        /**
         * Called on the main thread as the download progresses.
         *
         * @param song         the song being downloaded
         * @param state        current state (RUNNING while downloading, COMPLETED/FAILED/CANCELLED at the end)
         * @param downloadedBytes bytes written so far
         * @param totalBytes   total expected bytes (-1 if unknown)
         * @param message      human-readable message (error detail or status)
         */
        void onProgress(SongInfo song, State state, long downloadedBytes, long totalBytes, String message);
    }

    private final IMusicDataSource dataSource;
    private final DownloadStore store;
    private final Context context;
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** Per-hash cancellation flags. Presence implies an active download. */
    private final Map<String, AtomicLong> active = new HashMap<>();
    private final java.util.Set<String> deleting = new java.util.HashSet<>();

    public DownloadManager(Context ctx, IMusicDataSource dataSource, DownloadStore store) {
        this.context = ctx.getApplicationContext();
        this.dataSource = dataSource;
        this.store = store;
    }

    /** True when a download for the given hash is currently running. */
    public boolean isDownloading(String hash) {
        synchronized (active) {
            return hash != null && (active.containsKey(hash) || deleting.contains(hash));
        }
    }

    /** Every request, including a duplicate, gets exactly one terminal callback. */
    public void enqueue(SongInfo song, String quality, ProgressListener listener) {
        if (song == null || song.hash == null || song.hash.trim().isEmpty()) {
            notify(listener, song, State.FAILED, 0, -1, context.getString(R.string.music_download_no_song));
            return;
        }
        synchronized (active) {
            if (active.containsKey(song.hash) || deleting.contains(song.hash)) {
                notify(listener, song, State.FAILED, 0, -1, context.getString(R.string.music_download_in_progress));
                return;
            }
            active.put(song.hash, new AtomicLong(-1));
        }
        final String q = quality == null ? QUALITY_STANDARD : quality;
        executor.execute(() -> runDownload(song, q, listener));
    }

    /** Request cancellation of the download for the given hash. */
    public void cancel(String hash) {
        if (hash == null) return;
        synchronized (active) {
            AtomicLong flag = active.get(hash);
            if (flag != null) flag.set(-2); // sentinel: cancel requested
        }
    }

    // ---- Storage helpers --------------------------------------------------

    /** Resolve the displayed destination without creating it or silently changing volumes. */
    public File downloadsDir() {
        return new File(com.example.cleanrecovery.util.PathManager.appRoot(), "Music/Downloads");
    }

    /** Free bytes on the volume hosting {@link #downloadsDir()}. */
    public long availableBytes() {
        try {
            File root = downloadsDir();
            while (root != null && !root.exists()) root = root.getParentFile();
            if (root == null) return 0;
            StatFs stat = new StatFs(root.getAbsolutePath());
            return stat.getAvailableBytes();
        } catch (Exception e) {
            return 0;
        }
    }

    /** Total bytes used by all completed downloads (per the store). */
    public long usedBytes() {
        return store.totalSizeBytes();
    }

    // ---- Store pass-throughs (convenience for UI) -------------------------

    public boolean exists(String hash) { return store.exists(hash); }
    public DownloadedSong get(String hash) { return store.get(hash); }
    public java.util.List<DownloadedSong> all() { return store.all(); }
    /** Delete only the records shown at confirmation time. Report how many were retained. */
    public void deleteConfirmed(java.util.List<DownloadedSong> snapshot, java.util.function.IntConsumer completed) {
        java.util.List<DownloadedSong> items = new java.util.ArrayList<>(snapshot);
        executor.execute(() -> {
            int kept = 0;
            for (DownloadedSong item : items) {
                if (!deleteConfirmedItem(item)) kept++;
            }
            int failures = kept;
            ui.post(() -> completed.accept(failures));
        });
    }

    boolean deleteConfirmedItem(DownloadedSong item) {
        if (item == null || item.localPath == null || item.hash == null) return false;
        synchronized (active) {
            if (active.containsKey(item.hash) || !deleting.add(item.hash)) return false;
        }
        try {
            DownloadedSong current = store.get(item.hash);
            if (current == null || !item.localPath.equals(current.localPath)
                    || item.sizeBytes != current.sizeBytes || item.downloadedAt != current.downloadedAt
                    || !java.util.Objects.equals(item.contentSha256, current.contentSha256)
                    || store.pending(item.hash) != null || store.sharedPath(item)) return false;
            File file = new File(item.localPath);
            File parent = file.getCanonicalFile().getParentFile();
            if (parent == null || !parent.equals(file.getParentFile().getCanonicalFile())
                    || !file.getName().equals(file.getCanonicalFile().getName()) || !ownsDirectory(parent)
                    || !parent.isDirectory() || !parent.canRead()) return false;
            if (file.exists()) {
                if (item.contentSha256 == null || !verified(file, item) || !file.delete()) return false;
            }
            return !file.exists() && store.deleteMatching(item);
        } catch (IOException | RuntimeException failure) {
            return false;
        } finally {
            synchronized (active) { deleting.remove(item.hash); }
        }
    }

    private boolean ownsDirectory(File parent) throws IOException {
        if (parent.equals(downloadsDir().getCanonicalFile())) return true;
        File old = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC);
        if (old != null && parent.equals(new File(old, "downloads").getCanonicalFile())) return true;
        return parent.equals(new File(context.getFilesDir(), "music/downloads").getCanonicalFile());
    }

    /** Do not change files during launch. Only register completed items whose bytes still match. */
    public void reconcilePublished() {
        executor.execute(() -> {
            java.util.List<String> keys;
            try { keys = store.pendingIds(); } catch (RuntimeException unavailable) { return; }
            for (String hash : keys) {
                synchronized (active) {
                    if (active.containsKey(hash) || !deleting.add(hash)) continue;
                }
                try { reconcile(hash, false); }
                catch (IOException | RuntimeException unavailable) {
                    // Retain the original intent for explicit retry after storage access returns.
                } finally { synchronized (active) { deleting.remove(hash); } }
            }
        });
    }

    private static boolean verified(File file, DownloadedSong item) throws IOException {
        if (!file.isFile() || !file.canRead() || file.length() != item.sizeBytes
                || item.contentSha256 == null || !file.getName().equals(file.getCanonicalFile().getName())) return false;
        long time = file.lastModified();
        return item.contentSha256.equals(com.example.cleanrecovery.background.IntegrityVerifier.computeSha256(file))
                && time == file.lastModified() && file.length() == item.sizeBytes;
    }

    /** A failed access check and a dangling link must never be interpreted as absence. */
    private static boolean present(File file) throws IOException {
        try {
            StructStat info = Os.lstat(file.getAbsolutePath());
            if (!OsConstants.S_ISREG(info.st_mode)) throw new IOException("Unexpected audio file type");
            return true;
        } catch (ErrnoException failure) {
            if (failure.errno == OsConstants.ENOENT) return false;
            throw new IOException("Cannot inspect audio file", failure);
        }
    }

    private StructStat directoryStamp(File folder) throws IOException {
        if (folder == null || !folder.isAbsolute() || !folder.equals(folder.getCanonicalFile())
                || !folder.canRead() || !folder.canWrite() || !folder.canExecute()) {
            throw new IOException("Cannot confirm the audio directory");
        }
        File root = context.getDataDir().getCanonicalFile();
        if (!folder.getPath().startsWith(root.getPath() + File.separator)) {
            root = Environment.getExternalStorageDirectory().getCanonicalFile();
            if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(folder))
                    || (folder.equals(downloadsDir()) && !StorageAccessController.hasStorageAccess(context))) {
                throw new IOException("Cannot verify audio storage access");
            }
        }
        try {
            StructStat stat = Os.lstat(folder.getPath());
            if (!OsConstants.S_ISDIR(stat.st_mode) || stat.st_dev != Os.stat(root.getPath()).st_dev) {
                throw new IOException("Audio volume changed");
            }
            return stat;
        } catch (ErrnoException failure) {
            throw new IOException("Cannot verify the audio volume", failure);
        }
    }

    /** An older registration may only be superseded when its original file is definitely absent. */
    private boolean confirmedMissing(File file, File... others) throws IOException {
        File folder = file.getParentFile();
        StructStat before = directoryStamp(folder);
        if (!ownsDirectory(folder)) return false;
        for (int pass = 0; pass < 2; pass++) {
            if (present(file)) return false;
            for (File other : others) {
                if (!folder.equals(other.getParentFile()) || present(other)) return false;
            }
        }
        StructStat after = directoryStamp(folder);
        return before.st_dev == after.st_dev && before.st_ino == after.st_ino;
    }

    DownloadedSong reconcile(String hash, boolean resume) throws IOException {
        DownloadStore.Pending pending = store.pending(hash);
        if (pending == null) return null;
        DownloadedSong song = pending.song;
        File target = new File(song.localPath);
        File staged = new File(pending.staging);
        File folder = target.getParentFile();
        if (folder == null || !folder.equals(folder.getCanonicalFile()) || !ownsDirectory(folder)
                || !folder.equals(staged.getParentFile()) || staged.equals(target)
                || !staged.getName().startsWith(".music-") || !staged.getName().endsWith(".part")
                || !target.equals(target.getCanonicalFile()) || !staged.equals(staged.getCanonicalFile())
                || store.sharedPath(song)) throw new IOException("Cannot confirm the song destination");
        DownloadedSong previous = store.get(hash);
        if (!store.matchesSnapshot(pending, previous)) {
            throw new IOException("Audio registration changed since publication began");
        }
        boolean hasStage = present(staged);
        if (hasStage && !resume) return null;
        if (!hasStage && !present(target)) {
            if (!resume) return null;
            if (!confirmedMissing(target, staged) || !store.releasePending(pending)) {
                throw new IOException("Cannot confirm the missing publication");
            }
            return null;
        }
        // Same-path retries can leave a verified replacement beside an old database row
        // after a crash between the atomic move and registration.
        if (previous != null && (hasStage || !target.getPath().equals(previous.localPath))
                && !confirmedMissing(new File(previous.localPath))) {
            throw new IOException("An existing audio registration must be preserved");
        }
        if (hasStage) {
            if (present(target) || !verified(staged, song)) throw new IOException("Saved audio changed");
            checkDownload(staged, song.sizeBytes);
            NewFileCommit.publish(staged, target, song.sizeBytes);
        }
        if (!verified(target, song)) throw new IOException("Cannot confirm the saved audio file");
        checkDownload(target, song.sizeBytes);
        store.finishPublish(pending, previous);
        return song;
    }

    private String qualityLabel(String quality) {
        if (QUALITY_STANDARD.equals(quality)) return context.getString(R.string.music_quality_hint_standard);
        if (QUALITY_HIGH.equals(quality)) return context.getString(R.string.music_quality_hint_high);
        if (QUALITY_LOSSLESS.equals(quality)) return context.getString(R.string.music_quality_hint_lossless);
        return context.getString(R.string.core_publication_unknown_quality);
    }

    // ---- Internal ---------------------------------------------------------

    private void runDownload(SongInfo song, String quality, ProgressListener listener) {
        final AtomicLong flag;
        synchronized (active) {
            flag = active.get(song.hash);
            if (flag == null) return; // shouldn't happen
        }
        if (isCancelled(flag)) { finish(song, State.CANCELLED, listener, null); return; }
        notify(listener, song, State.RUNNING, 0, -1, null);

        // Do not resolve or replace an existing recording, even at a different quality.
        String url;
        File outFile;
        DownloadedSong previous;
        try {
            DownloadedSong recovered = reconcile(song.hash, true);
            if (recovered != null) {
                if (!quality.equals(recovered.quality)) {
                    finish(song, State.FAILED, listener, context.getString(R.string.core_publication_previous_quality,
                            qualityLabel(recovered.quality), qualityLabel(quality)));
                    return;
                }
                synchronized (active) { active.remove(song.hash); }
                notify(listener, song, State.COMPLETED, recovered.sizeBytes, recovered.sizeBytes, null);
                return;
            }
            outFile = targetFile(song, quality);
            previous = store.get(song.hash);
            try {
                if (present(outFile) || (previous != null && (present(new File(previous.localPath))
                        || !confirmedMissing(new File(previous.localPath))))) {
                    finish(song, State.FAILED, listener, context.getString(R.string.music_existing_file_kept));
                    return;
                }
                if (!outFile.getParentFile().equals(NewFileCommit.requireWritableDirectory(outFile.getParentFile()))) {
                    throw new IOException("Audio directory redirected");
                }
            } catch (IOException denied) {
                finish(song, State.FAILED, listener, context.getString(R.string.core_music_save_directory));
                return;
            }
            url = dataSource.resolveDownloadUrl(song, quality);
        } catch (Exception e) {
            finish(song, State.FAILED, listener, context.getString(R.string.music_download_failed));
            return;
        }
        if (isCancelled(flag)) { finish(song, State.CANCELLED, listener, null); return; }
        if (url == null || url.isEmpty()) {
            finish(song, State.FAILED, listener,
                    QUALITY_LOSSLESS.equals(quality) || QUALITY_HIGH.equals(quality)
                            ? "Selected quality requires VIP. Try a lower quality."
                            : "No downloadable URL for this song.");
            return;
        }

        // 2. Open the connection and stream to a temp file.
        File tmp = null;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) KugouConcept/1.0");
            conn.connect();
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                finish(song, State.FAILED, listener, "Server returned HTTP " + code);
                return;
            }
            long total = conn.getContentLengthLong(); // -1 if unknown
            // Storage pre-check: ensure we have at least MIN_FREE_BYTES free after writing.
            long needed = (total > 0 ? total : 5L * 1024 * 1024) + MIN_FREE_BYTES;
            if (availableBytes() < needed) {
                finish(song, State.FAILED, listener, "Not enough storage space.");
                return;
            }

            tmp = File.createTempFile(".music-", ".part", outFile.getParentFile());
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[BUFFER_SIZE];
                long done = 0;
                int n;
                long lastReport = 0;
                while ((n = in.read(buf)) != -1) {
                    if (isCancelled(flag)) {
                        finish(song, State.CANCELLED, listener, null);
                        return;
                    }
                    out.write(buf, 0, n);
                    done += n;
                    long now = System.currentTimeMillis();
                    if (now - lastReport > 200) {
                        lastReport = now;
                        notify(listener, song, State.RUNNING, done, total, null);
                    }
                }
                out.getFD().sync();
            }

            checkDownload(tmp, total);
            if (isCancelled(flag)) {
                finish(song, State.CANCELLED, listener, null);
                return;
            }
            DownloadedSong record = new DownloadedSong();
            record.hash = song.hash;
            record.title = song.title;
            record.artist = song.artist;
            record.album = song.album;
            record.duration = song.duration;
            record.quality = quality;
            record.localPath = outFile.getAbsolutePath();
            record.sizeBytes = tmp.length();
            record.downloadedAt = System.currentTimeMillis();
            record.imgUrl = song.imgUrl;
            record.contentSha256 = com.example.cleanrecovery.background.IntegrityVerifier.computeSha256(tmp);
            if (record.contentSha256 == null) throw new IOException("Cannot verify downloaded audio");
            if (isCancelled(flag)) {
                finish(song, State.CANCELLED, listener, null);
                return;
            }
            if (previous != null && !confirmedMissing(new File(previous.localPath))) {
                throw new IOException("Existing audio changed");
            }
            DownloadStore.Pending pending = store.beginPublish(record, tmp, previous);
            File staging = tmp;
            tmp = null; // Pending entry now owns it. A failure keeps the only verified copy.
            NewFileCommit.publish(staging, outFile, record.sizeBytes);
            if (!verified(outFile, record)) throw new IOException("Published audio does not match");
            store.finishPublish(pending, previous);

            synchronized (active) { if (active.get(song.hash) == flag) active.remove(song.hash); }
            notify(listener, song, State.COMPLETED, record.sizeBytes, record.sizeBytes, null);
        } catch (IOException e) {
            finish(song, State.FAILED, listener, "Download failed: " + e.getMessage());
        } catch (Exception e) {
            finish(song, State.FAILED, listener, "Download error: " + e.getMessage());
        } finally {
            if (tmp != null && tmp.exists()) tmp.delete();
            if (conn != null) conn.disconnect();
            synchronized (active) {
                if (active.get(song.hash) == flag) active.remove(song.hash);
            }
        }
    }

    static void checkDownload(File file, long expectedBytes) throws IOException {
        long length = file.length();
        if (!file.isFile() || length <= 0 || (expectedBytes >= 0 && length != expectedBytes)) {
            throw new IOException("Incomplete audio download");
        }
        if (!AudioFormatDetector.detect(file).playable) {
            throw new IOException("Unsupported audio format");
        }
    }

    private File targetFile(SongInfo song, String quality) {
        String ext = QUALITY_LOSSLESS.equals(quality) ? "flac" : "mp3";
        String safeTitle = sanitize(song.title == null ? song.hash : song.title);
        String name = safeTitle + "_" + sanitize(song.hash) + "." + ext;
        return new File(downloadsDir(), name);
    }

    private static String sanitize(String s) {
        return s.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    }

    private static boolean isCancelled(AtomicLong flag) {
        return flag.get() == -2;
    }

    private void finish(SongInfo song, State state, ProgressListener listener, String message) {
        synchronized (active) { active.remove(song.hash); }
        notify(listener, song, state, 0, -1, message);
    }

    private void notify(final ProgressListener l, final SongInfo s, final State st,
                        final long done, final long total, final String msg) {
        if (l == null) return;
        ui.post(() -> l.onProgress(s, st, done, total, msg));
    }
}
