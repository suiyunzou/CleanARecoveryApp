package com.example.cleanrecovery.recycle;

import com.example.cleanrecovery.util.PathManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.example.cleanrecovery.recycle.CheckedFiles.LOCK;

/**
 * Each entry has exactly one payload, "data". A flushed pending.json records intent
 * before the move. Only its rename to meta.json commits the entry. Incomplete entries
 * remain available for non-destructive export and are never eligible for cleanup.
 */
public final class RecycleBin {
    public static final long DEFAULT_RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000L;
    public static final long DEFAULT_MAX_BYTES = 500L * 1024 * 1024;
    private static final String META = "meta.json";
    private static final String PENDING = "pending.json";
    private static final String DATA = "data";
    private static final int MAX_META_BYTES = 64 * 1024;

    public interface OpCallback {
        void onComplete(boolean success, String message);
    }

    public interface ListCallback {
        void onResult(List<RecycleEntry> entries);
    }

    public static final class CapacityException extends IOException {
        CapacityException() { super("Recycle bin capacity exceeded"); }
    }

    private final File trashRoot;
    private final File storageRoot;
    private final long retentionMillis;
    private final long maxBytes;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    public RecycleBin() {
        this(PathManager.trashRoot(), PathManager.appRoot().getParentFile(),
                DEFAULT_RETENTION_MILLIS, DEFAULT_MAX_BYTES);
    }

    public RecycleBin(File trashRoot, long retentionMillis, long maxBytes) {
        this(trashRoot, trashRoot.getAbsoluteFile().getParentFile(), retentionMillis, maxBytes);
    }

    private RecycleBin(File root, File storageRoot, long retentionMillis, long maxBytes) {
        this.trashRoot = root.getAbsoluteFile();
        this.storageRoot = storageRoot;
        this.retentionMillis = retentionMillis;
        this.maxBytes = maxBytes;
        if (!root.exists()) root.mkdirs();
    }

    private enum State { COMMITTED, LEGACY, QUARANTINED, UNVERIFIED_BYTES, INVALID_RESERVATION, READ_ONLY_FOLDER }

    /** The original seven metadata fields stay readable by earlier versions. */
    public static final class RecycleEntry {
        public final String id;
        public final String originalPath;
        public final String originalName;
        public final long size;
        public final long deletedAt;
        public final long expiresAt;
        public final boolean isDirectory;
        public final boolean quarantined;
        private final State state;
        private final String revision;
        private final CheckedFiles.Identity identity;

        private RecycleEntry(String id, File original, long deletedAt, long expiresAt,
                             CheckedFiles.Identity identity, String revision, State state) {
            this.id = id;
            this.originalPath = original == null ? "" : original.getAbsolutePath();
            this.originalName = original == null ? id : original.getName();
            this.size = identity.size;
            this.deletedAt = deletedAt;
            this.expiresAt = expiresAt;
            this.isDirectory = identity.directory;
            this.quarantined = original == null || state == State.READ_ONLY_FOLDER;
            this.identity = identity;
            this.revision = revision;
            this.state = state;
        }

        public boolean canExport() {
            return state != State.INVALID_RESERVATION && state != State.UNVERIFIED_BYTES && !canBrowseFolder();
        }

        public boolean canBrowseFolder() {
            return state == State.READ_ONLY_FOLDER;
        }

        public boolean canExportUnverified() {
            return state == State.UNVERIFIED_BYTES && !isDirectory && size > 0;
        }

        public boolean hasAutomaticExpiry() {
            return state == State.COMMITTED;
        }

        public boolean isExpired(long now) {
            return hasAutomaticExpiry() && now >= expiresAt;
        }

        public File dataFile(File root) { return new File(new File(root, id), DATA); }
        public File metaFile(File root) { return new File(new File(root, id), META); }

        private boolean matches(RecycleEntry current) {
            return current != null && id.equals(current.id) && revision.equals(current.revision)
                    && state == current.state && identity.same(current.identity);
        }
    }

    public void moveToTrash(File file, OpCallback callback) {
        run(callback, () -> moveToTrashSync(file) ? "OK" : null);
    }

    public boolean moveToTrashSync(File file) throws IOException {
        return trashSync(file) != null;
    }

    /** Returns the exact entry for undo, even when two files have the same name. */
    public RecycleEntry trashSync(File source) throws IOException {
        synchronized (LOCK) {
            if (source == null || !source.exists()) throw new IOException("Source unavailable");
            if (!trashRoot.isDirectory()) throw new IOException("Trash directory unavailable");
            if (!validRoot()) throw new IOException("Trash root has a noncanonical path");
            if (!allowed(source)) throw new IOException("Source outside storage or aliased");
            if (retentionMillis <= 0) throw new IOException("Invalid retention");
            if (!CheckedFiles.sameVolume(source, trashRoot)) throw new IOException("Storage volume changed");
            long used = sizeOf(trashRoot);
            if (used >= maxBytes || (!source.isDirectory() && source.length() >= maxBytes - used)) {
                throw new CapacityException();
            }
            CheckedFiles.Identity before = CheckedFiles.identify(source);
            long now = System.currentTimeMillis();
            long expires = Math.addExact(now, retentionMillis);
            String id = UUID.randomUUID().toString().replace("-", "");
            byte[] meta = metadata(id, source, now, expires, before);
            if (meta.length > MAX_META_BYTES || meta.length > maxBytes - used - before.size
                    || trashRoot.getUsableSpace() < meta.length + 4096L) {
                throw new CapacityException();
            }

            File dir = new File(trashRoot, id);
            if (!dir.mkdir()) throw new IOException("Cannot create trash entry");
            File pending = new File(dir, PENDING);
            File data = new File(dir, DATA);
            String writtenIntent = null;
            try {
                if (!pending.createNewFile()) throw new IOException("Entry already exists");
                try (FileOutputStream out = new FileOutputStream(pending)) {
                    out.write(meta);
                    out.getFD().sync();
                }
                writtenIntent = CheckedFiles.stat(pending);
                if (!java.util.Arrays.equals(meta, readBytes(pending))
                        || !before.key.equals(CheckedFiles.stat(source))) {
                    throw new IOException("Entry or source changed");
                }
                CheckedFiles.renameNew(source, data);
                CheckedFiles.Identity after = CheckedFiles.identify(data);
                if (!after.digest.equals(before.digest) || after.size != before.size
                        || !pending.renameTo(new File(dir, META))) {
                    throw new IOException("Entry awaiting recovery");
                }
                return new RecycleEntry(id, source, now, expires, after, revision(new File(dir, META), meta), State.COMMITTED);
            } finally {
                // Never clean a pre-existing or replaced intent. A crash before rename leaves
                // the original untouched. A crash after rename leaves data available for inspection.
                if (writtenIntent != null && !data.exists() && source.exists() && !new File(dir, META).exists()) {
                    try {
                        if (java.util.Arrays.equals(meta, readBytes(pending))
                                && writtenIntent.equals(CheckedFiles.stat(pending)) && pending.delete()) {
                            dir.delete();
                        }
                    } catch (IOException | SecurityException uncertain) {
                        // Keep an unreadable record in place for later reconciliation.
                    }
                }
            }
        }
    }

    public void restore(RecycleEntry expected, OpCallback callback) {
        run(callback, () -> restoreExpectedSync(expected).getAbsolutePath());
    }

    public File restoreSync(String id) throws IOException {
        synchronized (LOCK) {
            RecycleEntry entry = inspect(id, false);
            return entry == null ? null : restoreLocked(entry);
        }
    }

    public File restoreExpectedSync(RecycleEntry expected) throws IOException {
        synchronized (LOCK) {
            if (expected == null || !expected.matches(inspect(expected.id, false))) {
                throw new IOException("Entry changed");
            }
            return restoreLocked(expected);
        }
    }

    private File restoreLocked(RecycleEntry entry) throws IOException {
        if (entry.quarantined) throw new IOException("Use export to preserve this entry");
        File target = new File(entry.originalPath);
        File parent = target.getParentFile();
        if (!allowed(target) || target.exists() || parent == null
                || (!parent.isDirectory() && !parent.mkdirs())) {
            throw new IOException("Restore destination unavailable");
        }
        CheckedFiles.renameNew(entry.dataFile(trashRoot), target);
        removeIndex(entry);
        return target;
    }

    /** Compatibility helper. UI undo always supplies a complete entry snapshot. */
    @Deprecated
    public File restoreByNameSync(String originalName) throws IOException {
        synchronized (LOCK) {
            for (RecycleEntry entry : listSync()) {
                if (!entry.quarantined && entry.originalName.equals(originalName)) {
                    return restoreLocked(entry);
                }
            }
            return null;
        }
    }

    public void export(RecycleEntry expected, OpCallback callback) {
        run(callback, () -> exportSync(expected, PathManager.recoveredRoot()).getAbsolutePath());
    }

    public File exportSync(RecycleEntry expected, File destination) throws IOException {
        return exportCopy(expected, destination, false);
    }

    /** Only called after the user accepts the warning that these bytes may be incomplete. */
    public void exportUnverified(RecycleEntry expected, OpCallback callback) {
        run(callback, () -> exportUnverifiedSync(expected, PathManager.recoveredRoot()).getAbsolutePath());
    }

    File exportUnverifiedSync(RecycleEntry expected, File destination) throws IOException {
        return exportCopy(expected, destination, true);
    }

    private File exportCopy(RecycleEntry expected, File destination, boolean unverified) throws IOException {
        synchronized (LOCK) {
            if (expected == null || !(unverified ? expected.canExportUnverified() : expected.canExport())
                    || !expected.matches(inspect(expected.id, false))) {
                throw new IOException("Entry changed");
            }
            String name = unverified ? "unverified-" + expected.id + ".bin"
                    : expected.quarantined ? "recovered-" + expected.id : expected.originalName;
            File target = new File(destination, name);
            for (int i = 1; target.exists(); i++) target = new File(destination, i + "-" + name);
            if (!allowed(target)) throw new IOException("Destination unavailable");
            if (expected.isDirectory) {
                if (!target.mkdir()) throw new IOException("Cannot export folder");
            } else {
                CheckedFiles.copyNew(expected.dataFile(trashRoot), target, expected.identity);
            }
            return target;
        }
    }

    /** Opaque nodes from the directory currently being browsed. No caller-supplied paths. */
    public static final class FolderFile {
        public final String name;
        public final boolean directory;
        public final long size;
        private final File file;
        private final String key;
        private final CheckedFiles.Identity reviewed;

        private FolderFile(File file, String key, CheckedFiles.Identity reviewed) {
            this.file = file;
            this.name = file.getName();
            this.directory = file.isDirectory();
            this.size = file.length();
            this.key = key;
            this.reviewed = reviewed;
        }
    }

    public interface FolderCallback {
        void onResult(List<FolderFile> files);
    }

    public void browseFolder(RecycleEntry entry, FolderFile parent, FolderCallback callback) {
        executor.execute(() -> {
            List<FolderFile> files;
            try {
                files = folderFilesSync(entry, parent);
            } catch (IOException | SecurityException changed) {
                files = Collections.emptyList();
            }
            callback.onResult(files);
        });
    }

    public void reviewFolderFile(RecycleEntry entry, FolderFile item, FolderCallback callback) {
        executor.execute(() -> {
            List<FolderFile> files;
            try {
                files = Collections.singletonList(reviewFolderFileSync(entry, item));
            } catch (IOException | SecurityException changed) {
                files = Collections.emptyList();
            }
            callback.onResult(files);
        });
    }

    private File checkedFolderPath(RecycleEntry entry, FolderFile node) throws IOException {
        if (entry == null || !entry.canBrowseFolder() || !entry.matches(inspect(entry.id, false))) {
            throw new IOException("Folder no longer available");
        }
        File data = entry.dataFile(trashRoot);
        if (node == null) return data;
        verifyChild(data, node.file);
        if (!node.key.equals(CheckedFiles.stat(node.file))) throw new IOException("Selection changed");
        return node.file;
    }

    private static void verifyChild(File data, File file) throws IOException {
        if (!file.getPath().startsWith(data.getPath() + File.separator)
                || !file.equals(file.getCanonicalFile())) throw new IOException("Invalid child");
        File parent = file.getParentFile();
        while (parent != null && !parent.equals(data)) {
            CheckedFiles.readOnlyDirectory(parent);
            parent = parent.getParentFile();
        }
        if (parent == null) throw new IOException("Invalid directory");
        CheckedFiles.stat(file);
    }

    List<FolderFile> folderFilesSync(RecycleEntry entry, FolderFile parent) throws IOException {
        synchronized (LOCK) {
            File dir = checkedFolderPath(entry, parent);
            CheckedFiles.readOnlyDirectory(dir);
            File[] children = dir.listFiles();
            if (children == null) throw new IOException("Folder unreadable");
            List<FolderFile> rows = new ArrayList<>();
            for (File child : children) {
                try {
                    verifyChild(entry.dataFile(trashRoot), child);
                    rows.add(new FolderFile(child, CheckedFiles.stat(child), null));
                } catch (IOException | SecurityException ignored) {
                    // Do not follow links or offer inaccessible objects for export.
                }
            }
            return rows;
        }
    }

    FolderFile reviewFolderFileSync(RecycleEntry entry, FolderFile item) throws IOException {
        File file;
        synchronized (LOCK) {
            file = checkedFolderPath(entry, item);
            if (!file.isFile()) throw new IOException("Choose one file");
        }
        // Read only the selected payload. Long reads do not hold the shared mutation lock.
        CheckedFiles.Identity identity = CheckedFiles.identify(file);
        synchronized (LOCK) {
            checkedFolderPath(entry, item);
            if (!item.key.equals(identity.key)) throw new IOException("Selection changed");
            return new FolderFile(file, item.key, identity);
        }
    }

    public void exportFolderFile(RecycleEntry entry, FolderFile item, OpCallback callback) {
        run(callback, () -> exportFolderFileSync(entry, item, PathManager.recoveredRoot()).getAbsolutePath());
    }

    File exportFolderFileSync(RecycleEntry entry, FolderFile item, File destination) throws IOException {
        synchronized (LOCK) {
            if (item == null || item.reviewed == null || item.directory || !destination.isDirectory()) {
                throw new IOException("Review required");
            }
            File source = checkedFolderPath(entry, item);
            File target = new File(destination, item.name);
            for (int i = 1; target.exists(); i++) target = new File(destination, i + "-" + item.name);
            if (!allowed(target)) throw new IOException("Invalid destination");
            CheckedFiles.copyNew(source, target, item.reviewed);
            return target;
        }
    }

    public void permanentDelete(RecycleEntry expected, OpCallback callback) {
        emptyConfirmed(Collections.singletonList(expected), callback);
    }

    public boolean permanentDeleteSync(String id) {
        synchronized (LOCK) {
            RecycleEntry current = inspect(id, false);
            return current != null && !current.quarantined && removePayload(current);
        }
    }

    public void emptyConfirmed(List<RecycleEntry> confirmed, OpCallback callback) {
        List<RecycleEntry> snapshot = new ArrayList<>(confirmed);
        run(callback, () -> emptyConfirmedSync(snapshot) == snapshot.size() ? "OK" : null);
    }

    /** Never enumerate the root at execution time to decide what the user confirmed. */
    public int emptyConfirmedSync(List<RecycleEntry> confirmed) {
        synchronized (LOCK) {
            int deleted = 0;
            for (RecycleEntry entry : confirmed) {
                if (entry != null && !entry.quarantined && entry.matches(inspect(entry.id, false))
                        && removePayload(entry)) {
                    deleted++;
                }
            }
            return deleted;
        }
    }

    private boolean removePayload(RecycleEntry entry) {
        // No recursive removal. Even an unexpected child in an empty folder blocks deletion.
        if (entry.quarantined || !entry.dataFile(trashRoot).delete()) return false;
        removeIndex(entry);
        return true;
    }

    private void removeIndex(RecycleEntry entry) {
        File meta = entry.metaFile(trashRoot);
        if (meta.delete()) meta.getParentFile().delete();
    }

    public void list(ListCallback callback) {
        executor.execute(() -> callback.onResult(listSync()));
    }

    public List<RecycleEntry> listSync() {
        synchronized (LOCK) {
            List<RecycleEntry> result = new ArrayList<>();
            for (File child : children()) {
                RecycleEntry entry = inspect(child.getName(), false);
                if (entry != null) result.add(entry);
            }
            result.sort((a, b) -> Long.compare(b.deletedAt, a.deletedAt));
            return result;
        }
    }

    public int cleanupExpiredSync() {
        synchronized (LOCK) {
            int count = 0;
            for (File child : children()) {
                RecycleEntry expired = inspect(child.getName(), true);
                if (expired != null && expired.isExpired(System.currentTimeMillis())
                        && removePayload(expired)) count++;
            }
            return count;
        }
    }

    public void cleanupExpired(OpCallback callback) {
        run(callback, () -> String.valueOf(cleanupExpiredSync()));
    }

    private interface Operation {
        String execute() throws IOException;
    }

    private void run(OpCallback callback, Operation operation) {
        executor.execute(() -> {
            String result;
            try {
                result = operation.execute();
            } catch (IOException | SecurityException e) {
                result = null;
            }
            callback.onComplete(result != null, result == null ? "FAIL" : result);
        });
    }

    public void shutdown() {
        executor.shutdown();
    }

    public long usageBytes() {
        synchronized (LOCK) {
            try {
                return sizeOf(trashRoot);
            } catch (IOException | SecurityException e) {
                return Long.MAX_VALUE;
            }
        }
    }

    private File[] children() {
        try {
            File[] entries = validRoot() ? trashRoot.listFiles() : null;
            return entries == null ? new File[0] : entries;
        } catch (IOException | SecurityException ignored) {
            return new File[0];
        }
    }

    private boolean validRoot() throws IOException {
        return trashRoot.isDirectory() && trashRoot.equals(trashRoot.getCanonicalFile());
    }

    boolean allowed(File file) throws IOException {
        File canonical = file.getCanonicalFile();
        if (!canonical.equals(file.getAbsoluteFile()) || storageRoot == null) return false;
        String path = canonical.getPath();
        String bin = trashRoot.getCanonicalPath();
        return path.startsWith(storageRoot.getCanonicalPath() + File.separator)
                && !path.equals(bin) && !path.startsWith(bin + File.separator)
                && !bin.startsWith(path + File.separator);
    }

    private static long sizeOf(File file) throws IOException {
        return sizeOf(file, 0);
    }

    private static long sizeOf(File file, int depth) throws IOException {
        if (depth > 64) throw new IOException("Cannot safely measure deeply nested folders");
        CheckedFiles.stat(file);
        if (!file.isDirectory()) return file.length();
        File[] children = file.listFiles();
        if (children == null) throw new IOException("Cannot measure trash contents");
        long total = 0;
        for (File child : children) {
            long size = sizeOf(child, depth + 1);
            if (size > Long.MAX_VALUE - total) throw new IOException("Trash too large");
            total += size;
        }
        return total;
    }

    private static String signature(String id, File original, long deleted, long expires,
                                    boolean dir, long size, String digest) {
        String value = id + "/" + deleted + "/" + expires + "/" + dir + "/" + size + "/"
                + digest + "/" + original.getAbsolutePath();
        return CheckedFiles.checksum(value.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] metadata(String id, File source, long now, long expires,
                                   CheckedFiles.Identity identity) throws IOException {
        try {
            JSONObject json = new JSONObject();
            json.put("id", id);
            json.put("originalPath", source.getAbsolutePath());
            json.put("originalName", source.getName());
            json.put("size", identity.size);
            json.put("deletedAt", now);
            json.put("expiresAt", expires);
            json.put("isDirectory", identity.directory);
            json.put("sha256", identity.digest);
            json.put("entryChecksum", signature(id, source, now, expires, identity.directory,
                    identity.size, identity.digest));
            return json.toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException e) {
            throw new IOException("Cannot record trash operation", e);
        }
    }

    private static byte[] readBytes(File file) throws IOException {
        CheckedFiles.stat(file);
        long length = file.length();
        if (!file.isFile() || length <= 0 || length > MAX_META_BYTES) throw new IOException("Invalid index size");
        byte[] bytes = new byte[(int) length];
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            in.readFully(bytes);
            if (in.read() != -1) throw new IOException("Index changed");
        }
        return bytes;
    }

    private static String revision(File index, byte[] bytes) throws IOException {
        return CheckedFiles.stat(index) + "/" + CheckedFiles.checksum(bytes);
    }

    /** Expiry checks avoid reading payloads of live entries during startup. */
    private RecycleEntry inspect(String id, boolean onlyExpired) {
        if (id == null || id.isEmpty() || ".".equals(id) || "..".equals(id)
                || !new File(id).getName().equals(id)) return null;
        File dir = new File(trashRoot, id);
        File data = new File(dir, DATA);
        try {
            if (!validRoot() || !dir.equals(dir.getCanonicalFile()) || !data.exists()) return null;
            CheckedFiles.stat(dir);
            boolean pending = new File(dir, PENDING).exists();
            if (pending && onlyExpired) return null;
            if (data.isDirectory()) {
                CheckedFiles.Identity root = CheckedFiles.readOnlyDirectory(data);
                String[] names = data.list();
                if (names == null || names.length > 0) {
                    if (onlyExpired) return null;
                    File display = null;
                    try {
                        File index = new File(dir, pending ? PENDING : META);
                        JSONObject json = new JSONObject(new String(readBytes(index), StandardCharsets.UTF_8));
                        File path = new File(json.getString("originalPath"));
                        if (json.getBoolean("isDirectory") && id.equals(json.getString("id"))
                                && path.getName().equals(json.getString("originalName")) && allowed(path)) {
                            display = path;
                        }
                    } catch (IOException | JSONException | SecurityException ignored) {
                        // Index is optional. It grants no access to external paths.
                    }
                    return new RecycleEntry(id, display, 0, 0, root, "folder", State.READ_ONLY_FOLDER);
                }
            }
            try {
                File index = new File(dir, pending ? PENDING : META);
                byte[] bytes = readBytes(index);
                JSONObject json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                File source = new File(json.getString("originalPath"));
                long deleted = json.getLong("deletedAt");
                long expires = json.getLong("expiresAt");
                long size = json.getLong("size");
                boolean directory = json.getBoolean("isDirectory");
                boolean legacy = !json.has("entryChecksum") && !json.has("sha256");
                if (onlyExpired && (legacy || expires > System.currentTimeMillis())) return null;
                if (!id.equals(json.getString("id")) || !source.isAbsolute() || !allowed(source)
                        || !source.getName().equals(json.getString("originalName"))
                        || deleted <= 0 || expires <= deleted) throw new IOException("Invalid index");
                String version = revision(index, bytes);
                CheckedFiles.Identity actual = CheckedFiles.identify(data);
                if (directory != actual.directory || size != actual.size || (!legacy &&
                        (!actual.digest.equals(json.getString("sha256"))
                        || !signature(id, source, deleted, expires, directory, size, actual.digest)
                        .equals(json.getString("entryChecksum"))))) throw new IOException("Entry changed");
                if (pending) {
                    // Android reserves an empty name before rename. A reservation is not a copy.
                    // Any zero-length pending object could still be that reservation.
                    if (actual.size == 0 || legacy) {
                        State state = actual.size == 0 ? State.INVALID_RESERVATION : State.UNVERIFIED_BYTES;
                        return new RecycleEntry(id, null, 0, 0, actual, version, state);
                    }
                    return new RecycleEntry(id, null, 0, 0, actual, version, State.QUARANTINED);
                }
                return new RecycleEntry(id, source, deleted, expires, actual, version,
                        legacy ? State.LEGACY : State.COMMITTED);
            } catch (IOException | JSONException | SecurityException broken) {
                if (onlyExpired) return null;
                CheckedFiles.Identity actual = CheckedFiles.identify(data);
                // Preserve the only readable payload even if its intent record was torn.
                // A nonempty, unverified object requires a distinct export confirmation.
                State state = actual.size == 0 ? State.INVALID_RESERVATION
                        : pending ? State.UNVERIFIED_BYTES : State.QUARANTINED;
                return new RecycleEntry(id, null, 0, 0, actual, "quarantine", state);
            }
        } catch (IOException | SecurityException inaccessible) {
            // A non-readable or unsupported object stays on disk untouched.
            return null;
        }
    }
}
