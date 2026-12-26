package com.example.cleanrecovery.recovery;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;

/** Read-only, user-selected FAT32 partition image. No persistent URI grant and no raw volume access. */
public final class FatImageSource {
    private FatImageSource() {}

    public static int scan(Context context, Uri document, Fat32DeletedFiles.Callback callback) throws IOException {
        try (FileInputStream input = open(context, document)) {
            return Fat32DeletedFiles.scan(input.getChannel(), callback);
        }
    }

    private static FileInputStream open(Context context, Uri document) throws IOException {
        if (document == null || !"content".equals(document.getScheme()) || document.getAuthority() == null) {
            throw new IOException("Select a document");
        }
        ParcelFileDescriptor handle = context.getContentResolver().openFileDescriptor(document, "r");
        if (handle == null) throw new IOException("No image descriptor");
        if (handle.getStatSize() <= 0) {
            handle.close();
            throw new IOException("Requires a seekable image");
        }
        return new ParcelFileDescriptor.AutoCloseInputStream(handle);
    }

    /** Re-check the directory and allocation map after the user has chosen a row. */
    static RecoveryItem prepare(Context context, Uri document, Fat32DeletedFiles.Entry selected) throws IOException {
        final long imageSize;
        final String expected;
        try (FileInputStream input = open(context, document)) {
            FileChannel channel = input.getChannel();
            imageSize = channel.size();
            boolean[] matched = {false};
            Fat32DeletedFiles.scan(channel, new Fat32DeletedFiles.Callback() {
                @Override public boolean cancelled() { return Thread.currentThread().isInterrupted(); }
                @Override public void progress(int directories, int entries) {}
                @Override public void found(Fat32DeletedFiles.Entry entry) {
                    if (entry.offset == selected.offset && entry.length == selected.length
                            && entry.type == selected.type && entry.name.equals(selected.name)) matched[0] = true;
                }
            });
            if (!matched[0] || imageSize != channel.size()) throw new IOException("Source no longer available");
            channel.position(selected.offset);
            MessageDigest digest = RecoveryExportJournal.sha256();
            byte[] block = new byte[64 * 1024];
            long remaining = selected.length;
            while (remaining > 0) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                int count = input.read(block, 0, (int) Math.min(block.length, remaining));
                if (count <= 0) throw new IOException("Incomplete image range");
                digest.update(block, 0, count);
                remaining -= count;
            }
            expected = RecoveryExportJournal.hex(digest.digest());
        }
        String path = "fat32:" + selected.offset + ":" + imageSize + ":" + document;
        return new RecoveryItem(selected.type, selected.name, path, selected.length, 0, 0, 0,
                true, RecoverySourceKind.FAT32_DELETED, true, 0, null, expected);
    }

    public static File export(Context context, Uri document, Fat32DeletedFiles.Entry entry) throws IOException {
        return RecoveryCopier.copyToRecoveryDirectory(context, prepare(context, document, entry));
    }

    static InputStream openRange(Context context, RecoveryItem item) throws IOException {
        String[] address = item.path.split(":", 4);
        if (address.length != 4 || !"fat32".equals(address[0]) || item.size <= 0 || item.expectedSha256 == null) {
            throw new IOException("Invalid image range");
        }
        try {
            long offset = Long.parseLong(address[1]);
            long imageSize = Long.parseLong(address[2]);
            if (offset <= 0 || offset >= imageSize || item.size > imageSize - offset) {
                throw new IOException("Range outside image");
            }
            FileInputStream input = open(context, Uri.parse(address[3]));
            try {
                if (input.getChannel().size() != imageSize) throw new IOException("Image size changed");
                return RecoveryCopier.slice(input, offset, item.size);
            } catch (IOException | RuntimeException failure) {
                input.close();
                throw failure;
            }
        } catch (NumberFormatException invalid) {
            throw new IOException("Invalid image address", invalid);
        }
    }
}
