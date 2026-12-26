package com.example.cleanrecovery.recovery;

import com.example.cleanrecovery.util.NewFileCommit;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Private, append-only export receipts. A plan is synced before writing bytes and an
 * exact digest before publishing. Only a matching final file can complete a receipt.
 * No data or staging file is removed or automatically republished during reconciliation.
 */
final class RecoveryExportJournal {
    private static final int FORMAT = 0x43524531;
    private static final int SEALED = 0x434F5059;
    private static final String PENDING = ".pending";
    private static final String DONE = ".done";
    private final File root;

    RecoveryExportJournal(File root) throws IOException {
        // Match begin()'s canonical shard when the app directory has a platform alias.
        File parent = root.getAbsoluteFile().getParentFile();
        if (parent == null) throw new IOException("Invalid export journal directory");
        this.root = new File(parent.getCanonicalFile(), root.getName());
        if (!this.root.equals(this.root.getCanonicalFile())) throw new IOException("Changed export journal directory");
    }

    static final class Record {
        private final File receipt;
        private final File staging;
        private final File target;
        private long size;
        private String hash;

        private Record(File receipt, File staging, File target) {
            this.receipt = receipt;
            this.staging = staging;
            this.target = target;
        }

        void ready(long size, String hash) throws IOException {
            if (this.hash != null || size < 0 || !hash.matches("[0-9a-f]{64}")) {
                throw new IOException("Invalid receipt");
            }
            try (FileOutputStream stream = new FileOutputStream(receipt, true);
                 DataOutputStream out = new DataOutputStream(stream)) {
                out.writeLong(size);
                out.writeUTF(hash);
                out.writeInt(SEALED);
                out.flush();
                stream.getFD().sync();
            }
            this.size = size;
            this.hash = hash;
        }

        /** Called only after the writer removed its own, unsealed staging file. */
        void discardAborted() {
            try {
                if (hash != null || staging.exists() || target.exists() || !receipt.getName().endsWith(PENDING)) return;
                Record current = readReady(receipt);
                if (current != null && current.hash == null && staging.equals(current.staging)
                        && target.equals(current.target)) {
                    receipt.delete();
                }
            } catch (IOException | SecurityException ignored) {
                // Leave uncertain receipts for reconciliation without masking the copy error.
            }
        }

        boolean committed() throws IOException {
            return hash != null && !staging.exists() && target.equals(target.getCanonicalFile())
                    && target.isFile() && target.length() == size && hash.equals(digest(target));
        }

        boolean resumeStaging() throws IOException {
            if (!receipt.getName().endsWith(PENDING) || hash == null || target.exists()
                    || !staging.isFile() || !staging.equals(staging.getCanonicalFile())
                    || !target.equals(target.getCanonicalFile()) || staging.length() != size
                    || !hash.equals(digest(staging))) return false;
            NewFileCommit.publish(staging, target, size);
            if (!register()) throw new IOException("Cannot verify resumed export");
            return true;
        }

        boolean register() throws IOException {
            if (!committed()) return false;
            if (receipt.getName().endsWith(PENDING)) {
                String name = receipt.getName();
                File completed = new File(receipt.getParentFile(), name.substring(0, name.length() - PENDING.length()) + DONE);
                NewFileCommit.publish(receipt, completed, receipt.length());
            }
            return true;
        }
    }

    Record begin(RecoveryItem source, File staging, File target) throws IOException {
        if (!staging.getCanonicalFile().equals(staging) || target.exists()
                || !target.getCanonicalFile().equals(target) || !staging.getParentFile().equals(target.getParentFile())) {
            throw new IOException("Invalid destination");
        }
        String key = key(source, target.getParentFile());
        File shard = NewFileCommit.requireWritableDirectory(new File(root, key.substring(0, 2)));
        File receipt = File.createTempFile(key + "-", PENDING, shard);
        try (FileOutputStream stream = new FileOutputStream(receipt);
             DataOutputStream out = new DataOutputStream(stream)) {
            out.writeInt(FORMAT);
            out.writeUTF(key);
            out.writeUTF(staging.getAbsolutePath());
            out.writeUTF(target.getAbsolutePath());
            out.flush();
            stream.getFD().sync();
        }
        return new Record(receipt, staging, target);
    }

    private static Record readReady(File receipt) throws IOException {
        if (!receipt.isFile() || !receipt.equals(receipt.getCanonicalFile())
                || receipt.length() > 65536) return null;
        try (DataInputStream in = new DataInputStream(new FileInputStream(receipt))) {
            if (in.readInt() != FORMAT) return null;
            String key = in.readUTF();
            if (key.length() != 64 || !receipt.getName().startsWith(key + "-")) return null;
            File staging = new File(in.readUTF());
            File target = new File(in.readUTF());
            if (!staging.isAbsolute() || !target.isAbsolute() || staging.getParentFile() == null
                    || !staging.getParentFile().equals(target.getParentFile())
                    || !staging.getName().startsWith(".recovery-") || !staging.getName().endsWith(".part")) return null;
            Record result = new Record(receipt, staging, target);
            try {
                long size = in.readLong();
                String hash = in.readUTF();
                if (size >= 0 && hash.matches("[0-9a-f]{64}") && in.readInt() == SEALED && in.read() == -1) {
                    result.size = size;
                    result.hash = hash;
                }
            } catch (java.io.EOFException | java.io.UTFDataFormatException unfinished) {
                // The plan is readable. Preserve its paths, but never publish an unsealed file.
            }
            return result;
        } catch (java.io.EOFException incomplete) {
            return null;
        }
    }

    int reconcile() {
        return reconcile(null);
    }

    int reconcile(java.util.List<RecoveryCopier.PendingExport> pending) {
        int confirmed = 0;
        File[] shards = root.listFiles();
        if (shards == null) return 0;
        for (File shard : shards) {
            if (!shard.getName().matches("[a-f0-9]{2}")) continue;
            File[] entries = shard.listFiles((dir, name) -> name.endsWith(PENDING));
            if (entries == null) continue;
            for (File receipt : entries) {
                try {
                    Record record = readReady(receipt);
                    if (record != null && record.register()) {
                        confirmed++;
                    } else if (pending != null) {
                        pending.add(record == null ? new RecoveryCopier.PendingExport(receipt)
                                : new RecoveryCopier.PendingExport(record.staging, record.target, record.hash != null));
                    }
                } catch (IOException | SecurityException inaccessible) {
                    if (pending != null) pending.add(new RecoveryCopier.PendingExport(receipt));
                }
            }
        }
        return confirmed;
    }

    boolean hasReceipts(RecoveryItem item, File directory) {
        String key = key(item, directory);
        File shard = new File(root, key.substring(0, 2));
        String[] names = shard.list((dir, name) -> name.startsWith(key + "-"));
        return names != null && names.length != 0;
    }

    File previous(RecoveryItem item, File directory, String sourceDigest) throws IOException {
        String key = key(item, directory);
        File shard = new File(root, key.substring(0, 2));
        File[] entries = shard.listFiles((dir, name) -> name.startsWith(key + "-")
                && (name.endsWith(PENDING) || name.endsWith(DONE)));
        if (entries == null) return null;
        // Prefer an already registered file over any older pending attempt.
        java.util.List<Record> candidates = new java.util.ArrayList<>();
        for (File receipt : entries) {
            Record record = readReady(receipt);
            if (record == null || !record.target.getParentFile().equals(directory)
                    || !sourceDigest.equals(record.hash)) continue;
            if (record.register()) return record.target;
            if (receipt.getName().endsWith(PENDING)) candidates.add(record);
        }
        for (Record candidate : candidates) {
            if (candidate.resumeStaging()) return candidate.target;
        }
        return null;
    }

    private static String key(RecoveryItem item, File directory) {
        String id = item.sourceKind.name() + "\n" + item.type.name() + "\n" + item.size
                + "\n" + item.modifiedAt + "\n" + item.path.length() + ":" + item.path + directory.getAbsolutePath();
        return hex(sha256().digest(id.getBytes(StandardCharsets.UTF_8)));
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static String digest(File file) throws IOException {
        try (InputStream input = new FileInputStream(file)) {
            return digest(input);
        }
    }

    static String digest(InputStream input) throws IOException {
        MessageDigest hash = sha256();
        byte[] buffer = new byte[65536];
        for (int n; (n = input.read(buffer)) != -1;) {
            if (n == 0) throw new IOException("No progress reading source");
            hash.update(buffer, 0, n);
        }
        return hex(hash.digest());
    }

    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(64);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >>> 4) & 15, 16));
            out.append(Character.forDigit(b & 15, 16));
        }
        return out.toString();
    }
}
