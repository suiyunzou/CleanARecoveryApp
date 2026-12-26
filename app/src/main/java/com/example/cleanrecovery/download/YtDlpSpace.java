package com.example.cleanrecovery.download;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.system.ErrnoException;
import android.system.Os;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

/** Per-item checks. A batch runs sequentially, so re-sample the actual free space for each job. */
final class YtDlpSpace {
    static final long RESERVE = 16L * 1024 * 1024;
    private final File work, destination;
    private final boolean shared, processing;
    private long video, audio;

    static long add(long a, long b) {
        return Long.MAX_VALUE - a < b ? Long.MAX_VALUE : a + b;
    }

    static final class Budget {
        final long work, target;
        Budget(long remaining, long total, boolean processing, boolean shared) {
            // Allow for remux/container overhead and for inputs still present during publication.
            long output = processing ? add(total, total / 20) : total;
            long temporary = processing ? add(remaining, output) : remaining;
            work = add(RESERVE, shared ? add(temporary, output) : temporary);
            target = add(RESERVE, output);
        }
    }

    YtDlpSpace(Context context, File work, File destination, YtDlpMedia media, YtDlpMedia.Choice choice) throws IOException {
        this.work = work;
        this.destination = destination;
        if (!work.isDirectory() && !work.mkdirs()) throw new IOException("暂存目录不可用");
        shared = sameVolume(context, work, destination);
        processing = choice.audioOnly || choice.selector.endsWith("+bestaudio");
        long input = choice.sourceBytes;
        long reusable = reusableBytes(work, media, choice);
        check(new Budget(Math.max(0, input - reusable), input, processing, shared));
    }

    /** Only account for paths the selected pair's output template can actually reuse. */
    static long reusableBytes(File work, YtDlpMedia media, YtDlpMedia.Choice choice) throws IOException {
        if (media == null || media.mediaId.isEmpty()
                || media.title.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 100
                || !media.title.matches("[^\\\\/:*?\"<>|\\p{Cntrl}]+")) return 0;
        String prefix = media.title + " [" + media.mediaId + "] [";
        if (!choice.selector.endsWith("+bestaudio")) {
            return trackBytes(work, prefix + choice.selector + "].", choice, false);
        }
        YtDlpMedia.Choice audio = choice.companion();
        if (audio == null) return 0;
        String videoId = choice.selector.substring(0, choice.selector.indexOf('+'));
        String stem = prefix + videoId + "+" + audio.selector + "]";
        if (stem.length() > 160) return 0;
        return add(trackBytes(work, stem + ".f" + videoId + ".", choice, true),
                trackBytes(work, stem + ".f" + audio.selector + ".", audio, true));
    }

    private static long trackBytes(File work, String stem, YtDlpMedia.Choice track, boolean split) throws IOException {
        String[] attr = track.format.split(":", -1);
        if (track.exactBytes <= 0 || attr.length < 4 || !attr[3].matches("[A-Za-z0-9]+")) return 0;
        File complete = new File(work, stem + attr[3]);
        if (complete.exists()) {
            if (!split) return 0;
            if (!complete.equals(complete.getCanonicalFile()) || !complete.isFile() || !complete.canRead()
                    || complete.length() != track.exactBytes) throw new IOException(YtDlpDownloadService.UNBOUND_TRACK);
            return track.exactBytes;
        }
        File part = new File(work, complete.getName() + ".part");
        if (!part.equals(part.getCanonicalFile()) || !part.isFile() || !part.canRead()) return 0;
        long bytes = part.length();
        if (bytes > track.exactBytes) throw new IOException(YtDlpDownloadService.UNBOUND_TRACK);
        return bytes < track.exactBytes ? bytes : 0;
    }

    private static boolean sameVolume(Context context, File work, File destination) throws IOException {
        try {
            if (Os.stat(work.getPath()).st_dev == Os.stat(destination.getPath()).st_dev) return true;
        } catch (ErrnoException inaccessible) {
            throw new IOException("无法检查暂存和保存目录的存储空间", inaccessible);
        }
        // Emulated shared storage may have a different FUSE device ID from app-private storage.
        if (Build.VERSION.SDK_INT >= 26) {
            try {
                StorageManager volumes = context.getSystemService(StorageManager.class);
                if (volumes != null) return volumes.getUuidForPath(work).equals(volumes.getUuidForPath(destination));
            } catch (IOException | RuntimeException ignored) {
                // Some storage providers do not expose a filesystem UUID.
            }
        }
        try { return Environment.isExternalStorageEmulated(destination); }
        catch (RuntimeException unknown) { return true; }
    }

    /** Called on the engine output thread. Use actual progress when the extractor had no size. */
    void progress(YtDlpTransferProgress track) throws IOException {
        long remaining = 0;
        if (track != null) {
            long bytes = Math.max(track.downloaded, track.total);
            if (track.audio) audio = bytes;
            else video = bytes;
            remaining = bytes - track.downloaded;
        }
        check(new Budget(remaining, add(video, audio), processing, shared));
    }

    private void check(Budget budget) throws IOException {
        require(work, budget.work, shared ? "暂存及保存目录" : "暂存目录");
        require(destination, budget.target, "保存目录");
    }

    static void requireTarget(File directory, long remaining) throws IOException {
        require(directory, add(remaining, RESERVE), "保存目录");
    }

    private static void require(File directory, long required, String location) throws IOException {
        long free;
        try { free = directory.getUsableSpace(); }
        catch (SecurityException denied) { throw new IOException(location + "存储空间不可访问，请核对权限", denied); }
        if (free < required) throw new IOException(String.format(Locale.ROOT,
                "%s存储空间不足，预计需 %.1f MB，可用 %.1f MB。请释放空间或更换保存目录后重试",
                location, required / 1048576d, free / 1048576d));
    }
}
