package com.example.cleanrecovery.recovery;

import com.example.cleanrecovery.util.NewFileCommit;
import com.example.cleanrecovery.util.PathManager;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.EOFException;
import java.util.Locale;

public final class RecoveryCopier {
    private RecoveryCopier() {
    }

    private static RecoveryExportJournal journal(Context context) throws IOException {
        return new RecoveryExportJournal(new File(context.getNoBackupFilesDir(), "recovery-exports-v1"));
    }

    public static final class PendingExport {
        public final String staging;
        public final String target;
        public final boolean sealed;
        public final String receipt;

        PendingExport(File file) {
            receipt = file.getName();
            staging = target = "";
            sealed = false;
        }

        PendingExport(File staging, File target, boolean sealed) {
            this.staging = staging.getAbsolutePath();
            this.target = target.getAbsolutePath();
            this.sealed = sealed;
            this.receipt = null;
        }
    }

    public static synchronized int reconcileExports(Context context, java.util.List<PendingExport> pending) {
        try {
            return journal(context).reconcile(pending);
        } catch (IOException | SecurityException unavailable) {
            // No entries can be confirmed until app storage becomes available.
            return 0;
        }
    }

    public static synchronized int reconcileExports(Context context) {
        return reconcileExports(context, null);
    }

    public static synchronized File copyToRecoveryDirectory(Context context, RecoveryItem item) throws IOException {
        File outputDirectory = NewFileCommit.requireWritableDirectory(PathManager.recoveredDirFor(item.type));
        RecoveryExportJournal history = journal(context);
        File destination = null;
        if (history.hasReceipts(item, outputDirectory)) {
            String content = sourceDigest(context, item);
            destination = history.previous(item, outputDirectory, content);
        }
        if (destination == null) {
            destination = uniqueDestination(outputDirectory, item);
            export(context, item, destination, history);
        }
        try {
            context.sendBroadcast(new Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(destination)));
        } catch (RuntimeException ignored) {
            // The verified file already exists. A media index refresh is not a second copy.
        }
        return destination;
    }

    /** A range is opened once and never reads through to the next embedded image. */
    public static InputStream openReadable(Context context, RecoveryItem item) throws IOException {
        if (item == null || !item.recoverable || item.path == null || item.path.isEmpty()) {
            throw new IOException("Missing source");
        }
        if (item.sourceKind == RecoverySourceKind.FAT32_DELETED) return FatImageSource.openRange(context, item);
        if (item.path.startsWith("content://")) {
            android.content.res.AssetFileDescriptor descriptor =
                    context.getContentResolver().openAssetFileDescriptor(Uri.parse(item.path), "r");
            if (descriptor == null) throw new IOException("Unavailable media");
            try {
                long length = descriptor.getLength();
                if (item.size > 0 && length >= 0 && item.size != length) throw new IOException("Media changed");
                return descriptor.createInputStream();
            } catch (IOException | RuntimeException error) {
                descriptor.close();
                throw error;
            }
        }
        boolean carved = item.sourceKind == RecoverySourceKind.CARVED_FROM_KNOWN_BLOB || legacyCacheSlice(item);
        CarvedSource range = carved ? parseCarvedPath(item.path) : null;
        if (carved && (range == null || item.size <= 0)) throw new IOException("Invalid slice");
        File origin = range == null ? item.asFile() : range.file;
        if (!origin.isFile()) throw new IOException("Missing file");
        FileInputStream input = new FileInputStream(origin);
        try {
            long size = input.getChannel().size();
            if (range == null) {
                if (item.size > 0 && item.size != size) throw new IOException("Size changed");
                return input;
            }
            if (range.offset > size || item.size > size - range.offset) throw new EOFException();
            return slice(input, range.offset, item.size);
        } catch (IOException | RuntimeException error) {
            input.close();
            throw error;
        }
    }

    static InputStream slice(FileInputStream input, long start, long size) throws IOException {
        input.getChannel().position(start);
        return new java.io.FilterInputStream(input) {
            long remaining = size;
            @Override public int read() throws IOException {
                if (remaining == 0) return -1;
                int value = in.read();
                if (value == -1) throw new EOFException();
                remaining--;
                return value;
            }
            @Override public int read(byte[] buffer, int offset, int length) throws IOException {
                if (length == 0) return 0;
                if (remaining == 0) return -1;
                int read = in.read(buffer, offset, (int) Math.min(length, remaining));
                if (read == -1) throw new EOFException();
                remaining -= read;
                return read;
            }
            @Override public long skip(long length) throws IOException {
                long skipped = in.skip(Math.min(remaining, Math.max(0L, length)));
                remaining -= skipped;
                return skipped;
            }
            @Override public int available() throws IOException {
                return (int) Math.min(in.available(), remaining);
            }
        };
    }

    /** Worker only. Readability is not proof that this is the deleted original. */
    public static RecoveryItem checked(Context context, RecoveryItem item) {
        if (item == null || !item.sourceEligible) return item;
        if (!item.recoverable) item = new RecoveryItem(item, true);
        try (InputStream input = openReadable(context, item)) {
            if (item.expectedSha256 != null) {
                if (item.expectedSha256.equalsIgnoreCase(RecoveryExportJournal.digest(input))) return item;
            } else if (input.read() >= 0 || (item.type == RecoveryType.DOCUMENT && item.size == 0)) {
                return item;
            }
        } catch (IOException | RuntimeException unavailable) {
            // Keep the evidence but do not include it in an export or restore request.
        }
        return new RecoveryItem(item, false);
    }

    private static String sourceDigest(Context context, RecoveryItem item) throws IOException {
        try (InputStream input = openReadable(context, item)) {
            String hash = RecoveryExportJournal.digest(input);
            if (item.expectedSha256 != null && !item.expectedSha256.equalsIgnoreCase(hash)) {
                throw new IOException("Embedded image changed");
            }
            return hash;
        }
    }

    static void copySource(Context context, RecoveryItem item, File destination) throws IOException {
        export(context, item, destination, context == null ? null : journal(context));
    }

    private static void export(Context context, RecoveryItem item, File destination,
                               RecoveryExportJournal history) throws IOException {
        if (!item.recoverable || item.path == null || item.path.isEmpty()) {
            throw new IOException("No readable recovery source");
        }
        // Android may expose the same cache directory as /data/user/0 and /data/data.
        // Resolve just the parent. Never follow a replaced destination entry.
        File parent = destination.getAbsoluteFile().getParentFile();
        String name = destination.getName();
        if (parent == null || name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            throw new IOException("Invalid destination");
        }
        File directory = parent.getCanonicalFile();
        destination = new File(directory, name);
        if (destination.exists() || !destination.equals(destination.getCanonicalFile())) {
            throw new IOException("Destination already exists or changed");
        }
        boolean imageRange = item.sourceKind == RecoverySourceKind.FAT32_DELETED;
        if (!imageRange && item.expectedSha256 != null) sourceDigest(context, item);
        File staging = File.createTempFile(".recovery-", ".part", directory);
        String ownership = identity(staging);
        boolean ready = false;
        RecoveryExportJournal.Record record = null;
        try {
            if (history != null) record = history.begin(item, staging, destination);
            long copied;
            java.security.MessageDigest digest = RecoveryExportJournal.sha256();
            try (FileOutputStream file = new FileOutputStream(staging);
                 java.security.DigestOutputStream output = new java.security.DigestOutputStream(file, digest)) {
                copied = copyBytes(context, item, output);
                if (copied == 0 && (item.type != RecoveryType.DOCUMENT || item.size != 0)) {
                    throw new IOException("Empty recovery output");
                }
                output.flush();
                file.getFD().sync();
            }
            String checksum = RecoveryExportJournal.hex(digest.digest());
            if (copied != staging.length() || !ownership.equals(identity(staging))
                    || !checksum.equals(RecoveryExportJournal.digest(staging))) {
                throw new IOException("Staging file changed");
            }
            if (item.expectedSha256 != null && (!checksum.equalsIgnoreCase(item.expectedSha256)
                    || (!imageRange && !checksum.equals(sourceDigest(context, item))))) {
                throw new IOException("Embedded image changed while exporting");
            }
            if (record != null) record.ready(copied, checksum);
            ready = true;
            NewFileCommit.publish(staging, destination, copied);
            if (record != null && !record.register()) throw new IOException("Output verification failed");
        } finally {
            // A sealed staging file is reserved for verification on an explicit retry.
            if (!ready && staging.exists() && ownership.equals(identity(staging))
                    && staging.delete() && record != null) {
                record.discardAborted();
            }
        }
    }

    private static String identity(File file) throws IOException {
        if (!file.isFile() || !file.getCanonicalFile().equals(file)) throw new IOException("Staging path changed");
        if (android.os.Build.VERSION.SDK_INT == 0) {
            java.nio.file.attribute.BasicFileAttributes stat = java.nio.file.Files.readAttributes(file.toPath(),
                    java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return stat.fileKey() + "/" + stat.creationTime();
        }
        try {
            android.system.StructStat stat = android.system.Os.lstat(file.getAbsolutePath());
            if (!android.system.OsConstants.S_ISREG(stat.st_mode)) throw new IOException("Unexpected staging type");
            return stat.st_dev + "/" + stat.st_ino;
        } catch (android.system.ErrnoException error) {
            throw new IOException("Cannot identify staging file", error);
        }
    }

    private static long copyBytes(Context context, RecoveryItem item, OutputStream output) throws IOException {
        if (item.sourceKind == RecoverySourceKind.FAT32_DELETED) {
            try (InputStream range = openReadable(context, item)) {
                return copyChecked(range, output, item.size, true);
            }
        }
        if (item.path.startsWith("content://")) {
            Uri uri = Uri.parse(item.path);
            try (android.content.res.AssetFileDescriptor descriptor =
                         context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
                if (descriptor == null) throw new IOException("Cannot open content URI");
                long expected = item.size > 0 ? item.size : descriptor.getLength();
                if (expected < 0) throw new IOException("Unknown recovery source length");
                try (InputStream input = descriptor.createInputStream()) {
                    return copyChecked(input, output, expected, false);
                }
            }
        }
        if (item.sourceKind == RecoverySourceKind.CARVED_FROM_KNOWN_BLOB || legacyCacheSlice(item)) {
            CarvedSource slice = parseCarvedPath(item.path);
            if (slice == null || item.size <= 0) throw new IOException("Invalid recovery range");
            try (FileInputStream input = new FileInputStream(slice.file)) {
                long size = input.getChannel().size();
                if (slice.offset > size || item.size > size - slice.offset) {
                    throw new EOFException("Recovery range exceeds source");
                }
                input.getChannel().position(slice.offset);
                return copyChecked(input, output, item.size, true);
            }
        }
        try (FileInputStream input = new FileInputStream(item.asFile())) {
            long size = input.getChannel().size();
            if (item.size > 0 && size != item.size) throw new IOException("Recovery source changed");
            return copyChecked(input, output, size, false);
        }
    }

    static long copyChecked(InputStream input, OutputStream output, long expected, boolean slice) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        long count = 0;
        while (expected < 0 || count < expected) {
            int limit = expected < 0 ? buffer.length : (int) Math.min(buffer.length, expected - count);
            int n = input.read(buffer, 0, limit);
            if (n < 0 && expected < 0) return count;
            if (n <= 0) throw new EOFException("Recovery source ended early");
            output.write(buffer, 0, n);
            count += n;
        }
        if (!slice && input.read() != -1) throw new IOException("Recovery source grew");
        return count;
    }

    // Old snapshots saved OEM source labels for photo_blob/imgcache slices. Never
    // reinterpret a real filename ending in #digits, or an unrelated missing path.
    private static boolean legacyCacheSlice(RecoveryItem item) {
        if ((item.sourceKind != RecoverySourceKind.OEM_GALLERY_CACHE
                && item.sourceKind != RecoverySourceKind.KNOWN_CACHE_BLOB) || item.asFile().exists()) return false;
        CarvedSource slice = parseCarvedPath(item.path);
        if (slice == null) return false;
        com.example.cleanrecovery.experiment.cache.CacheProfile profile =
                com.example.cleanrecovery.experiment.cache.CacheProfileRegistry.matchPath(slice.file.getAbsolutePath());
        return profile != null && "jpeg_blob_carver".equals(profile.parserId);
    }

    static CarvedSource parseCarvedPath(String path) {
        if (path == null) {
            return null;
        }
        int hashIndex = path.lastIndexOf('#');
        if (hashIndex <= 0 || hashIndex >= path.length() - 1) {
            return null;
        }
        String suffix = path.substring(hashIndex + 1);
        if (!suffix.matches("\\d+")) {
            return null;
        }
        try {
            return new CarvedSource(new File(path.substring(0, hashIndex)), Long.parseLong(suffix));
        } catch (NumberFormatException outsideLongRange) {
            return null;
        }
    }

    static final class CarvedSource {
        final File file;
        final long offset;

        CarvedSource(File file, long offset) {
            this.file = file;
            this.offset = offset;
        }
    }

    static File uniqueDestination(File directory, RecoveryItem item) {
        String safeName = buildRecoveryName(item);
        String baseName = stripExtension(safeName);
        String extension = extensionWithDot(safeName);
        File candidate = new File(directory, "Recovered_" + safeName);
        int counter = 1;
        while (candidate.exists()) {
            candidate = new File(directory, "Recovered_" + baseName + "_" + counter + extension);
            counter++;
        }
        return candidate;
    }

    static String buildRecoveryName(RecoveryItem item) {
        String name = item.name == null ? null : item.name.replace('/', '_').replace('\\', '_');
        if (name == null || name.trim().isEmpty()) {
            name = "recovered_file";
        }
        if (name.contains(".") && name.lastIndexOf('.') < name.length() - 1) {
            return name;
        }
        // Name has no extension — infer from item type
        String ext = extensionForType(item.type);
        if (ext.isEmpty()) return name;
        return name + "." + ext;
    }

    static String extensionForType(RecoveryType type) {
        if (type == RecoveryType.IMAGE) return "jpg";
        if (type == RecoveryType.VIDEO) return "mp4";
        if (type == RecoveryType.AUDIO) return "mp3";
        if (type == RecoveryType.DOCUMENT) return "pdf";
        return "";
    }

    private static String stripExtension(String name) {
        int index = name.lastIndexOf('.');
        if (index <= 0) {
            return name;
        }
        return name.substring(0, index);
    }

    private static String extensionWithDot(String name) {
        int index = name.lastIndexOf('.');
        if (index < 0 || index == name.length() - 1) {
            return "";
        }
        return name.substring(index).toLowerCase(Locale.US);
    }
}
