package com.example.cleanrecovery.recycle;

import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Filesystem primitives shared by trash, manual export and file-browser undo. */
final class CheckedFiles {
    // All entry points are in one process. Keep the lock independent of Activity/bin lifetime.
    static final Object LOCK = new Object();

    private CheckedFiles() {}

    static final class Identity {
        final String key;
        final long size;
        final boolean directory;
        final String digest;

        private Identity(File file, String key, String digest) {
            this.key = key;
            this.directory = file.isDirectory();
            this.size = directory ? 0 : file.length();
            this.digest = digest;
        }

        boolean same(Identity other) {
            return other != null && directory == other.directory && size == other.size
                    && key.equals(other.key) && digest.equals(other.digest);
        }

        boolean matches(File file) throws IOException {
            return key.equals(stat(file)) && same(identify(file));
        }
    }

    // Never follow a replaced link or treat an inaccessible directory as empty.
    static String stat(File file) throws IOException {
        if (Build.VERSION.SDK_INT == 0) {
            // Host JVM tests have no android.system implementation.
            BasicFileAttributes attrs = Files.readAttributes(file.toPath(),
                    BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory() && !attrs.isRegularFile()) throw new IOException("Unsupported file");
            return attrs.fileKey() + "/" + attrs.creationTime() + "/" + attrs.lastModifiedTime()
                    + "/" + attrs.size();
        }
        try {
            StructStat attrs = Os.lstat(file.getAbsolutePath());
            if (!OsConstants.S_ISREG(attrs.st_mode) && !OsConstants.S_ISDIR(attrs.st_mode)) {
                throw new IOException("Unsupported file");
            }
            return attrs.st_dev + "/" + attrs.st_ino + "/" + attrs.st_ctime + "/"
                    + file.lastModified() + "/" + attrs.st_size;
        } catch (ErrnoException e) {
            throw new IOException("Cannot identify file", e);
        }
    }

    static boolean sameVolume(File source, File directory) throws IOException {
        if (Build.VERSION.SDK_INT == 0) {
            return Files.getFileStore(source.toPath()).equals(Files.getFileStore(directory.toPath()));
        }
        try {
            return Os.lstat(source.getAbsolutePath()).st_dev == Os.stat(directory.getAbsolutePath()).st_dev;
        } catch (ErrnoException e) {
            throw new IOException("Cannot identify storage volume", e);
        }
    }

    // Used solely to browse existing directory payloads, never for moves or deletion.
    static Identity readOnlyDirectory(File file) throws IOException {
        String key = stat(file);
        if (!file.isDirectory() || !file.getAbsoluteFile().equals(file.getCanonicalFile())) {
            throw new IOException("Invalid directory");
        }
        return new Identity(file, key, "read-only-directory");
    }

    static Identity identify(File file) throws IOException {
        String before = stat(file);
        String hash;
        if (file.isDirectory()) {
            File[] files = file.listFiles();
            if (files == null || files.length != 0) throw new IOException("Folder is not empty");
            hash = "empty-directory";
        } else {
            try (InputStream in = new FileInputStream(file)) {
                hash = transferExactly(in, null, file.length());
            }
        }
        if (!before.equals(stat(file))) throw new IOException("File changed while reading");
        return new Identity(file, before, hash);
    }

    static String checksum(byte[] bytes) {
        return hex(sha256().digest(bytes));
    }

    static String transferExactly(InputStream in, OutputStream out, long length) throws IOException {
        MessageDigest hash = sha256();
        byte[] buffer = new byte[64 * 1024];
        while (length > 0) {
            int read = in.read(buffer, 0, (int) Math.min(length, buffer.length));
            if (read <= 0) throw new IOException("Incomplete input");
            if (out != null) out.write(buffer, 0, read);
            hash.update(buffer, 0, read);
            length -= read;
        }
        if (in.read() != -1) throw new IOException("Input grew");
        return hex(hash.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            result.append(Character.forDigit((b >>> 4) & 15, 16));
            result.append(Character.forDigit(b & 15, 16));
        }
        return result.toString();
    }

    // A failed rename does not authorize a copy followed by removal of the source.
    static void renameNew(File source, File target) throws IOException {
        File parent = target.getParentFile();
        if (parent == null || !sameVolume(source, parent) || target.exists()
                || !target.getCanonicalFile().equals(target.getAbsoluteFile())) {
            throw new IOException("Destination unavailable");
        }
        if (Build.VERSION.SDK_INT == 0) {
            Files.move(source.toPath(), target.toPath());
            return;
        }
        // Android rename can replace its target. Reserve the name exclusively first.
        boolean directory = source.isDirectory();
        if (!(directory ? target.mkdir() : target.createNewFile())) {
            throw new IOException("Destination occupied");
        }
        String reservation = stat(target);
        if (!ownsReservation(target, reservation, directory)) throw new IOException("Reservation changed");
        if (!source.renameTo(target)) {
            if (ownsReservation(target, reservation, directory)) target.delete();
            throw new IOException("Move failed");
        }
    }

    private static boolean ownsReservation(File target, String key, boolean directory) throws IOException {
        if (directory) {
            File[] contents = target.listFiles();
            if (contents == null || contents.length != 0) return false;
        } else if (!target.isFile() || target.length() != 0) {
            return false;
        }
        return key.equals(stat(target));
    }

    static Identity copyNew(File source, File target, Identity expected) throws IOException {
        if (expected.directory || target.exists() || !expected.key.equals(stat(source))) {
            throw new IOException("Copy source or destination unavailable");
        }
        File temporary = File.createTempFile(".export-", ".part", target.getParentFile());
        try {
            String digest;
            try (InputStream in = new FileInputStream(source);
                 FileOutputStream out = new FileOutputStream(temporary)) {
                digest = transferExactly(in, out, expected.size);
                out.getFD().sync();
            }
            if (!expected.key.equals(stat(source)) || !expected.digest.equals(digest)
                    || !digest.equals(identify(temporary).digest)) {
                throw new IOException("Incomplete copy");
            }
            renameNew(temporary, target);
            return new Identity(target, stat(target), digest);
        } finally {
            if (temporary.exists()) temporary.delete();
        }
    }
}
