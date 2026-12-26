package com.example.cleanrecovery.recycle;

import java.io.File;
import java.io.IOException;
import java.util.UUID;

/**
 * A one-shot receipt belongs to one completed browser operation. The Snackbar retains
 * this receipt, never a filename or a mutable selection from the page.
 */
public final class FileOperation {
    public enum Kind { TRASH, MOVE, COPY }

    public final String id;
    private final Kind kind;
    private final File source;
    private final File target;
    private final CheckedFiles.Identity before;
    private final CheckedFiles.Identity after;
    private final RecycleBin.RecycleEntry entry;
    private boolean undone;

    private FileOperation(Kind kind, File source, File target, CheckedFiles.Identity before,
                          CheckedFiles.Identity after, RecycleBin.RecycleEntry entry) {
        this.id = entry == null ? UUID.randomUUID().toString() : entry.id;
        this.kind = kind;
        this.source = source;
        this.target = target;
        this.before = before;
        this.after = after;
        this.entry = entry;
    }

    /** A rename stays in the same directory and shares the lock with trash and undo. */
    public static void rename(RecycleBin bin, File source, File target) throws IOException {
        synchronized (CheckedFiles.LOCK) {
            if (!bin.allowed(source) || !bin.allowed(target)
                    || !source.getAbsoluteFile().getParentFile().equals(target.getAbsoluteFile().getParentFile())) {
                throw new IOException("Invalid rename destination");
            }
            CheckedFiles.stat(source);
            CheckedFiles.renameNew(source, target);
        }
    }

    public static FileOperation perform(RecycleBin bin, Kind kind, File source, File target)
            throws IOException {
        synchronized (CheckedFiles.LOCK) {
            if (kind == Kind.TRASH) {
                return new FileOperation(kind, source, null, null, null, bin.trashSync(source));
            }
            if (!bin.allowed(source) || target == null || !bin.allowed(target)) {
                throw new IOException("Unsupported source or destination");
            }
            CheckedFiles.Identity before = CheckedFiles.identify(source);
            CheckedFiles.Identity after;
            if (kind == Kind.COPY) {
                after = CheckedFiles.copyNew(source, target, before);
            } else {
                CheckedFiles.renameNew(source, target);
                after = CheckedFiles.identify(target);
                if (!before.digest.equals(after.digest)) throw new IOException("File changed");
            }
            return new FileOperation(kind, source, target, before, after, null);
        }
    }

    public void undo(RecycleBin bin) throws IOException {
        synchronized (CheckedFiles.LOCK) {
            if (undone) throw new IOException("Already undone");
            if (kind == Kind.TRASH) {
                bin.restoreExpectedSync(entry);
            } else {
                if (!bin.allowed(source) || !bin.allowed(target) || !after.matches(target)) {
                    throw new IOException("Destination changed");
                }
                if (kind == Kind.MOVE) {
                    CheckedFiles.renameNew(target, source);
                } else {
                    if (!before.matches(source)) throw new IOException("Original changed");
                    // Keep a recoverable copy if the original disappears concurrently.
                    bin.trashSync(target);
                }
            }
            undone = true;
        }
    }
}
