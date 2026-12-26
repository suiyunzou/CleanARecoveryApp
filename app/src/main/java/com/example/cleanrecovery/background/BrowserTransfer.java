package com.example.cleanrecovery.background;

import android.os.SystemClock;
import android.system.Os;
import android.system.StructStat;

import com.example.cleanrecovery.background.DownloadQueueManager.DownloadTask;
import com.example.cleanrecovery.download.DownloadProgressCallback;
import com.example.cleanrecovery.util.NewFileCommit;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One private checkpoint per task. A name or a byte count by itself never authorizes an append. */
final class BrowserTransfer {
    private static final Pattern RANGE = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)");
    private final DownloadTask task;
    private final DownloadTaskDbHelper db;
    private final File target, directory;
    private JSONObject record;
    private File staging;
    private String receivedHash;
    private static final long SYNC_INTERVAL = 4L * 1024 * 1024;

    BrowserTransfer(DownloadTask task, File target, DownloadTaskDbHelper db) throws Exception {
        this.task = task;
        this.db = db;
        this.directory = NewFileCommit.requireWritableDirectory(target.getParentFile());
        this.target = new File(directory, target.getName());
        task.directory = directory.getAbsolutePath();
        if (task.checkpoint == null) return;
        record = new JSONObject(task.checkpoint);
        if (record.getInt("id") != task.id || !directory.getPath().equals(record.getString("directory")))
            throw new IOException("无法核对原下载目录，请检查后继续");
        String name = record.getString("staging");
        if (!name.startsWith(prefix()) || !name.endsWith(".part") || !new File(name).getName().equals(name))
            throw new IOException("无法核对原暂存文件");
        File candidate = new File(directory, name);
        if (candidate.isFile() && candidate.equals(candidate.getCanonicalFile())
                && identity(candidate).equals(record.getString("owner"))) staging = candidate;
    }

    /** Called before opening the transport. A completed move is registered, never re-downloaded. */
    File reconcile() throws Exception {
        if (record == null || !record.has("target")) return null;
        String name = record.getString("target");
        if (!new File(name).getName().equals(name)) throw new IOException("无法核对成品路径");
        File saved = new File(directory, name);
        if (staging != null) {
            if (!matches(staging)) throw new IOException("暂存内容已更改，已保留文件");
            return publish();
        }
        if (saved.isFile() && saved.equals(saved.getCanonicalFile()) && matches(saved)) {
            task.fileHash = record.getString("hash");
            return saved;
        }
        throw new IOException("上次保存的文件已移动或发生变化，请核对后另建下载");
    }

    static void discardQueued(DownloadTask task) {
        try {
            JSONObject record = new JSONObject(task.checkpoint);
            if (record.getInt("id") != task.id || !record.getString("directory").equals(task.directory)) return;
            String name = record.getString("staging");
            if (!name.startsWith(".shu-" + task.id + "-") || !name.endsWith(".part")
                    || !new File(name).getName().equals(name)) return;
            File file = new File(task.directory, name);
            if (!file.isFile() || !file.equals(file.getCanonicalFile()) || !identity(file).equals(record.getString("owner"))) return;
            // A restored job does not have a live writer. Require its durable length and digest too.
            boolean complete = record.has("hash");
            long bytes = record.getLong(complete ? "size" : "synced");
            String digest = record.getString(complete ? "hash" : "prefixHash");
            if (bytes == file.length() && digest.equals(IntegrityVerifier.computeSha256(file)))
                discardCancelled(task);
        } catch (Exception unknown) { /* No verified checkpoint, no deletion. */ }
    }

    static void discardCancelled(DownloadTask task) {
        try {
            JSONObject record = new JSONObject(task.checkpoint);
            if (record.getInt("id") != task.id || !record.getString("directory").equals(task.directory)) return;
            String name = record.getString("staging");
            if (!name.startsWith(".shu-" + task.id + "-") || !name.endsWith(".part") || !new File(name).getName().equals(name)) return;
            File file = new File(task.directory, name);
            if (file.isFile() && file.equals(file.getCanonicalFile()) && identity(file).equals(record.getString("owner")))
                file.delete();
        } catch (Exception ignored) {
            // Ambiguous ownership is never a reason to delete an existing path.
        }
    }

    private String prefix() { return ".shu-" + task.id + "-"; }

    private static String identity(File file) throws Exception {
        StructStat stat = Os.lstat(file.getAbsolutePath());
        return stat.st_dev + ":" + stat.st_ino;
    }

    private boolean matches(File file) throws Exception {
        return file.length() == record.getLong("size") && record.getString("hash").equals(IntegrityVerifier.computeSha256(file));
    }

    private void save() throws IOException {
        if (db != null) db.checkpoint(task, record);
        else task.checkpoint = record.toString();
    }

    File fresh() throws Exception {
        task.checkActive();
        staging = File.createTempFile(prefix(), ".part", directory);
        record = new JSONObject().put("id", task.id).put("directory", directory.getPath())
                .put("staging", staging.getName()).put("owner", identity(staging));
        save();
        return staging;
    }

    static boolean strong(String tag) {
        return tag != null && tag.length() > 2 && tag.matches("\"[^\\x00-\\x20\\x7f\"]+\"");
    }

    static boolean canAppend(long offset, long expected, String tag, int status, String responseTag,
                             String range, long bodyLength) {
        if (offset <= 0 || expected <= offset || !strong(tag) || !tag.equals(responseTag)
                || status != 206 || range == null) return false;
        Matcher match = RANGE.matcher(range);
        if (!match.matches()) return false;
        try {
            return Long.parseLong(match.group(1)) == offset && Long.parseLong(match.group(2)) == expected - 1
                    && Long.parseLong(match.group(3)) == expected && (bodyLength < 0 || bodyLength == expected - offset);
        } catch (NumberFormatException invalid) { return false; }
    }

    static String resource(java.net.URL url) throws Exception {
        byte[] uri = url.toExternalForm().getBytes(StandardCharsets.UTF_8);
        return android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(uri), android.util.Base64.NO_WRAP);
    }

    private static String hex(MessageDigest digest) {
        StringBuilder value = new StringBuilder(64);
        for (byte b : digest.digest()) value.append(String.format(java.util.Locale.ROOT, "%02x", b));
        return value.toString();
    }

    private boolean verifyPrefix(MessageDigest digest, long offset) throws Exception {
        if (offset <= 0 || record.optLong("synced", -1) != offset || !record.has("prefixHash")) return false;
        try (java.io.FileInputStream file = new java.io.FileInputStream(staging)) {
            byte[] buffer = new byte[64 * 1024];
            long read = 0;
            int n;
            while ((n = file.read(buffer)) != -1) {
                task.checkActive();
                digest.update(buffer, 0, n);
                read += n;
            }
            return read == offset && record.getString("prefixHash").equals(hex((MessageDigest) digest.clone()));
        } catch (CloneNotSupportedException unavailable) {
            return record.getString("prefixHash").equals(IntegrityVerifier.computeSha256(staging));
        }
    }

    private void checkpoint(FileOutputStream output, MessageDigest digest, long count, boolean interrupted) throws Exception {
        if (count == 0 || !strong(record.optString("etag", null))) return;
        String hash;
        try { hash = hex((MessageDigest) digest.clone()); }
        catch (CloneNotSupportedException unavailable) {
            if (!interrupted) return;
            hash = hex(digest);
        }
        output.getFD().sync();
        if (count != staging.length() || !identity(staging).equals(record.getString("owner")))
            throw new IOException("暂存文件发生变化");
        record.put("synced", count).put("prefixHash", hash);
        save();
    }

    void fetch(BrowserFileDownloader client, Map<String, String> headers, DownloadProgressCallback callback) throws Exception {
        String tag = record == null ? null : record.optString("etag", null);
        long expected = record == null ? -1 : record.optLong("expected", -1);
        long offset = staging == null ? 0 : staging.length();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        if (record == null || !strong(tag) || offset >= expected || !record.has("resource")
                || !verifyPrefix(digest, offset)) offset = 0;
        HttpURLConnection conn = null;
        task.abort = client::cancel;
        try {
            task.checkActive();
            conn = client.connect(task.url, headers, offset, tag);
            if (offset > 0 && (!canAppend(offset, expected, tag, conn.getResponseCode(),
                    conn.getHeaderField("ETag"), conn.getHeaderField("Content-Range"), conn.getContentLengthLong())
                    || !resource(conn.getURL()).equals(record.getString("resource")))) {
                offset = 0;
                if (conn.getResponseCode() != 200) {
                    conn.disconnect();
                    task.checkActive();
                    conn = client.connect(task.url, headers, 0, null);
                }
            }
            if (offset == 0) {
                digest.reset();
                int code = conn.getResponseCode();
                if (code != 200) {
                    task.noRetry = code >= 400 && code < 500 && code != 408 && code != 429;
                    throw new IOException("服务器返回 HTTP " + code);
                }
                // Missing or changed identity leaves the old checkpoint untouched.
                fresh();
                expected = conn.getContentLengthLong();
                String receivedTag = conn.getHeaderField("ETag");
                record.put("expected", expected).put("resource", resource(conn.getURL()));
                if (strong(receivedTag)) record.put("etag", receivedTag);
                save();
            }
            String encoding = conn.getContentEncoding();
            if (encoding != null && !"identity".equalsIgnoreCase(encoding))
                throw new IOException("服务器返回了不支持的内容编码");
            if (staging.length() != offset || !identity(staging).equals(record.getString("owner")))
                throw new IOException("暂存文件发生变化");
            long received = offset, last = 0, synced = offset;
            try (InputStream stream = conn.getInputStream(); FileOutputStream output = new FileOutputStream(staging, true)) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                try {
                    while ((n = stream.read(buffer)) != -1) {
                        task.checkActive();
                        if (client.isCancelled()) throw new IOException("下载已取消");
                        if (expected >= 0 && n > expected - received) throw new IOException("响应超过声明的长度");
                        output.write(buffer, 0, n);
                        digest.update(buffer, 0, n);
                        received += n;
                        if (received - synced >= SYNC_INTERVAL && received < expected) {
                            checkpoint(output, digest, received, false);
                            synced = received;
                        }
                        long now = SystemClock.elapsedRealtime();
                        if (now - last >= 500) {
                            if (db != null) db.updateProgress(task.id, received, expected);
                            if (callback != null) callback.onProgress(received, expected, 0,
                                    expected > 0 ? (int) Math.min(99, received * 100d / expected) : -1);
                            last = now;
                        }
                    }
                } finally {
                    if (!task.cancelled && received > synced && received < expected)
                        checkpoint(output, digest, received, true);
                }
                output.getFD().sync();
                receivedHash = hex(digest);
            }
            if (received == 0 || expected >= 0 && received != expected || staging.length() != received)
                throw new IOException("网络传输不完整，可重新连接后继续");
        } finally {
            if (conn != null) conn.disconnect();
            task.abort = null;
        }
    }

    File verifyAndPublish() throws Exception {
        task.checkActive();
        if (staging == null || !staging.isFile() || staging.length() == 0 || !identity(staging).equals(record.getString("owner")))
            throw new IOException("暂存文件校验失败");
        if (task.rawResource) task.fileHash = IntegrityVerifier.computeSha256(staging);
        else {
            IntegrityVerifier.VerifyResult checked = IntegrityVerifier.verify(staging);
            if (!checked.valid) throw new IOException("媒体校验失败：" + checked.errorMessage);
            task.fileHash = checked.hash;
        }
        if (task.fileHash == null) throw new IOException("无法校验下载内容");
        if (receivedHash != null && !receivedHash.equals(task.fileHash))
            throw new IOException("暂存文件与已传输内容不一致，未发布");
        record.put("hash", task.fileHash).put("size", staging.length());
        return publish();
    }

    private File publish() throws Exception {
        task.fileHash = record.getString("hash");
        String name = target.getName();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        File saved = target;
        for (int i = 1; saved.exists(); i++) saved = new File(directory, stem + " (" + i + ")" + extension);
        task.checkActive();
        record.put("target", saved.getName());
        save();
        task.checkActive();
        NewFileCommit.publish(staging, saved, record.getLong("size"));
        return saved;
    }
}
