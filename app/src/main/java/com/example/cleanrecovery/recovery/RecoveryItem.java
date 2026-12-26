package com.example.cleanrecovery.recovery;

import com.example.cleanrecovery.R;

import android.content.Context;

import java.io.File;
import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;

public final class RecoveryItem {
    public final RecoveryType type;
    public final String name;
    public final String path;
    public final long size;
    public final long modifiedAt;
    public final int width;
    public final int height;
    public final boolean suspectedDeleted;
    public final RecoverySourceKind sourceKind;
    /** Backing file path when known (e.g. MediaStore {@code _data}); used for cross-source dedup. */
    public final String sourceFilePath;
    /** Optional digest of the exact embedded range, absent on older snapshots. */
    public final String expectedSha256;
    /** True when real backing data was verified for this item; false = index/evidence only. */
    public final boolean recoverable;
    /** Immutable source capability. A temporary read error changes only recoverable. */
    final boolean sourceEligible;
    /** Epoch millis when system trash auto-purges this item (0 = not applicable). */
    public final long expiresAt;
    public boolean selected;

    public RecoveryItem(
            RecoveryType type,
            String name,
            String path,
            long size,
            long modifiedAt,
            int width,
            int height,
            boolean suspectedDeleted
    ) {
        this(type, name, path, size, modifiedAt, width, height, suspectedDeleted, RecoverySourceKind.VISIBLE_SHARED_FILE);
    }

    public RecoveryItem(
            RecoveryType type,
            String name,
            String path,
            long size,
            long modifiedAt,
            int width,
            int height,
            boolean suspectedDeleted,
            RecoverySourceKind sourceKind
    ) {
        this(type, name, path, size, modifiedAt, width, height, suspectedDeleted, sourceKind, true, 0L);
    }

    public RecoveryItem(
            RecoveryType type,
            String name,
            String path,
            long size,
            long modifiedAt,
            int width,
            int height,
            boolean suspectedDeleted,
            RecoverySourceKind sourceKind,
            boolean recoverable,
            long expiresAt
    ) {
        this(type, name, path, size, modifiedAt, width, height, suspectedDeleted,
                sourceKind, recoverable, expiresAt, null);
    }

    public RecoveryItem(
            RecoveryType type,
            String name,
            String path,
            long size,
            long modifiedAt,
            int width,
            int height,
            boolean suspectedDeleted,
            RecoverySourceKind sourceKind,
            boolean recoverable,
            long expiresAt,
            String sourceFilePath
    ) {
        this(type, name, path, size, modifiedAt, width, height, suspectedDeleted, sourceKind,
                recoverable, expiresAt, sourceFilePath, null);
    }

    public RecoveryItem(RecoveryType type, String name, String path, long size, long modifiedAt,
                        int width, int height, boolean suspectedDeleted, RecoverySourceKind sourceKind,
                        boolean recoverable, long expiresAt, String sourceFilePath, String expectedSha256) {
        this(type, name, path, size, modifiedAt, width, height, suspectedDeleted, sourceKind,
                recoverable, expiresAt, sourceFilePath, expectedSha256, recoverable);
    }

    RecoveryItem(RecoveryItem source, boolean readable) {
        this(source.type, source.name, source.path, source.size, source.modifiedAt,
                source.width, source.height, source.suspectedDeleted, source.sourceKind,
                source.sourceEligible && readable, source.expiresAt, source.sourceFilePath,
                source.expectedSha256, source.sourceEligible);
    }

    private RecoveryItem(RecoveryType type, String name, String path, long size, long modifiedAt,
                         int width, int height, boolean suspectedDeleted, RecoverySourceKind sourceKind,
                         boolean recoverable, long expiresAt, String sourceFilePath, String expectedSha256,
                         boolean sourceEligible) {
        this.sourceEligible = sourceEligible;
        this.expectedSha256 = expectedSha256 == null || expectedSha256.isEmpty() ? null : expectedSha256;
        this.type = type;
        this.name = name;
        this.path = path;
        this.size = size;
        this.modifiedAt = modifiedAt;
        this.width = width;
        this.height = height;
        this.suspectedDeleted = suspectedDeleted;
        this.sourceKind = sourceKind == null ? RecoverySourceKind.VISIBLE_SHARED_FILE : sourceKind;
        this.recoverable = recoverable;
        this.expiresAt = expiresAt;
        this.sourceFilePath = sourceFilePath == null || sourceFilePath.isEmpty() ? null : sourceFilePath;
    }

    public File asFile() {
        return new File(path);
    }

    public String subtitle(Context context) {
        StringBuilder builder = new StringBuilder();
        builder.append(context.getString(recoverable
                ? R.string.status_recoverable
                : R.string.status_index_only));
        builder.append(" | ");
        builder.append(formatSize(size));
        if (width > 0 && height > 0) {
            builder.append(" | ").append(width).append("x").append(height);
        }
        if (modifiedAt > 0) {
            builder.append(" | ").append(DateFormat.getDateTimeInstance().format(new Date(modifiedAt)));
        }
        if (!recoverable) {
            builder.append("\n").append(context.getString(R.string.status_index_only_hint));
        } else if (suspectedDeleted && expiresAt > System.currentTimeMillis()) {
            builder.append("\n").append(context.getString(
                    R.string.subtitle_trash_expires,
                    DateFormat.getDateTimeInstance().format(new Date(expiresAt))));
        }
        builder.append("\n").append(path);
        return builder.toString();
    }

    public static String formatSize(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double value = bytes;
        String[] units = {"KB", "MB", "GB", "TB"};
        int index = -1;
        do {
            value = value / 1024.0d;
            index++;
        } while (value >= 1024.0d && index < units.length - 1);
        return String.format(Locale.US, "%.1f %s", value, units[index]);
    }
}
