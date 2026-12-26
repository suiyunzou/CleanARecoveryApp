package com.example.cleanrecovery.util;

import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.FileDescriptor;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** Publishes only closed, checked, same-directory staging files. Never replaces an old download. */
public final class NewFileCommit {
    private NewFileCommit() {}

    /** Only the chosen absolute directory is eligible. Never substitute another location. */
    public static File requireWritableDirectory(File directory) throws IOException {
        if (directory == null || !directory.isAbsolute()) throw new IOException("Choose a save directory");
        try {
            File dest = directory.getCanonicalFile();
            if (!dest.isDirectory() && !dest.mkdirs() && !dest.isDirectory()) {
                throw new IOException("Save directory unavailable");
            }
            if (!dest.canWrite()) throw new IOException("Save directory is read-only");
            return dest;
        } catch (SecurityException denied) {
            throw new IOException("No permission to save in the selected directory", denied);
        }
    }

    public static synchronized void publish(File staging, File target, long bytes) throws IOException {
        if (staging == null || target == null || bytes < 0 || !staging.isFile() || !staging.canRead()
                || staging.length() != bytes || staging.getCanonicalFile().getParentFile() == null
                || !staging.getName().equals(staging.getCanonicalFile().getName())
                || !target.getName().equals(target.getCanonicalFile().getName())
                || !staging.getCanonicalFile().getParentFile().equals(target.getCanonicalFile().getParentFile())) {
            throw new IOException("Invalid staging file");
        }
        if (target.exists()) throw new IOException("Destination already exists");
        if (Build.VERSION.SDK_INT >= 26 || Build.VERSION.SDK_INT == 0) {
            // Default move fails on collision. ATOMIC_MOVE can replace an existing target.
            Files.move(staging.toPath(), target.toPath());
        } else {
            publishLegacy(staging, target);
        }
        if (!target.isFile() || !target.canRead() || target.length() != bytes) {
            throw new IOException("Published file cannot be verified");
        }
    }

    // Android 7 has no Files.move. Hold the exclusive reservation open until the
    // rename finishes and only undo our own still-empty reservation on failure.
    private static void publishLegacy(File staging, File target) throws IOException {
        String path = target.getAbsolutePath();
        FileDescriptor fd = null;
        boolean published = false;
        try {
            fd = Os.open(path, OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL, 0600);
            if (!ownsEmptyReservation(fd, path)) throw new IOException("Destination changed");
            Os.rename(staging.getAbsolutePath(), path);
            published = true;
        } catch (ErrnoException e) {
            throw new IOException("Cannot publish staged file", e);
        } finally {
            if (fd != null) {
                try {
                    if (!published && ownsEmptyReservation(fd, path)) Os.remove(path);
                } catch (ErrnoException ignored) {
                    // The path no longer identifies an entry we can safely clean up.
                } finally {
                    try { Os.close(fd); } catch (ErrnoException ignored) {}
                }
            }
        }
    }

    private static boolean ownsEmptyReservation(FileDescriptor fd, String path) throws ErrnoException {
        StructStat held = Os.fstat(fd);
        StructStat current = Os.lstat(path);
        return held.st_dev == current.st_dev && held.st_ino == current.st_ino && current.st_size == 0;
    }
}
