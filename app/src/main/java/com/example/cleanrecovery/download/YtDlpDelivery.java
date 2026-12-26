package com.example.cleanrecovery.download;

import android.system.Os;
import android.system.StructStat;
import android.util.AtomicFile;

import com.example.cleanrecovery.util.NewFileCommit;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** The private source remains authoritative until the journal acknowledges publication. */
final class YtDlpDelivery {
    private static final String RECEIPT = ".delivery.json";
    private final File work;
    private final JSONObject record;

    private YtDlpDelivery(File work, JSONObject record) {
        this.work = work;
        this.record = record;
    }

    static File directory(File destination) throws IOException {
        File dir = destination.getCanonicalFile();
        if ((!dir.isDirectory() && !dir.mkdirs()) || !dir.isDirectory() || !dir.canWrite())
            throw new IOException("目录不可写，请重新选择保存目录");
        return dir;
    }

    static YtDlpDelivery open(File work) throws Exception {
        File marker = new File(work, RECEIPT);
        if (!marker.exists() && !new File(work, RECEIPT + ".bak").exists()) return null;
        JSONObject record = new JSONObject(new String(new AtomicFile(marker).readFully(), StandardCharsets.UTF_8));
        if (!work.getName().equals(record.getString("owner"))) throw new IOException("无法核对暂存文件归属");
        return new YtDlpDelivery(work, record);
    }

    static YtDlpDelivery prepare(File work, File source) throws Exception {
        YtDlpDelivery delivery = new YtDlpDelivery(work, new JSONObject()
                .put("owner", work.getName()).put("name", source.getName()).put("bytes", source.length()));
        if (!delivery.source().equals(source.getCanonicalFile())) throw new IOException("无法验证处理结果");
        delivery.persist();
        return delivery;
    }

    private File source() throws Exception {
        String name = record.getString("name");
        File file = new File(work.getCanonicalFile(), name);
        if (name.startsWith(".delivery") || "cookies.txt".equals(name) || name.endsWith(".part")
                || !name.equals(file.getName()) || !file.getCanonicalFile().equals(file)
                || !file.isFile() || !file.canRead() || file.length() <= 0 || file.length() != record.getLong("bytes"))
            throw new IOException("已处理的文件不完整，请检查暂存空间");
        return file;
    }

    private void persist() throws Exception {
        AtomicFile file = new AtomicFile(new File(work, RECEIPT));
        FileOutputStream output = file.startWrite();
        try {
            output.write(record.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(output);
        } catch (Exception failure) {
            file.failWrite(output);
            throw failure;
        }
        // Some Android versions log a failed AtomicFile rename without throwing.
        if (!record.toString().equals(new String(file.readFully(), StandardCharsets.UTF_8)))
            throw new IOException("无法保存提交记录，请检查应用存储空间");
    }

    private static String identity(File file) throws Exception {
        StructStat stat = Os.lstat(file.getAbsolutePath());
        return stat.st_dev + ":" + stat.st_ino;
    }

    String digest() throws Exception { return record.getString("digest"); }

    static boolean matchesDigest(File file, String expected) throws IOException {
        if (expected == null || expected.isEmpty()) return false;
        try {
            String before = identity(file);
            long modified = file.lastModified();
            return expected.equals(copyAndHash(file, null, null))
                    && before.equals(identity(file)) && modified == file.lastModified()
                    && file.equals(file.getCanonicalFile());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("已取消文件核验", stopped);
        } catch (Exception unavailable) {
            throw new IOException("无法核验文件内容", unavailable);
        }
    }

    private File stage() {
        return new File(record.optString("dir"), ".shu-" + work.getName() + ".part");
    }

    void discardOwnedStage() {
        if (!record.has("stageId")) return;
        try {
            File stage = stage();
            if (stage.isFile() && stage.equals(stage.getCanonicalFile())
                    && identity(stage).equals(record.getString("stageId"))) stage.delete();
        } catch (Exception ignored) {
            // Never unlink a path whose original ownership cannot be confirmed.
        }
    }

    /** A crash after the final move must not cause a second publication. Worker thread only. */
    File reconcile() throws Exception {
        if (!record.has("digest")) return null;
        if (stage().isFile() && identity(stage()).equals(record.getString("stageId"))) {
            // The move never happened, including the case where another app won the name.
            record.remove("digest");
            persist();
            return null;
        }
        File target = new File(record.getString("dir"), record.getString("target"));
        if (!target.exists()) {
            if (!target.getParentFile().canRead()) throw new IOException("请先恢复原目录访问权限以核对成品");
            return null;
        }
        if (!target.getCanonicalFile().equals(target) || !target.isFile() || !target.canRead()
                || target.length() != record.getLong("bytes")) throw new IOException("目标文件已变更，请核对原目录");
        if (!matchesDigest(target, digest())) throw new IOException("同名文件内容已变更，未覆盖原文件");
        return target;
    }

    File publish(File destination) throws Exception {
        File previous = reconcile();
        if (previous != null) return previous;
        discardOwnedStage();
        File dir = directory(destination);
        File source = source();
        YtDlpSpace.requireTarget(dir, source.length());
        record.remove("digest");
        record.remove("stageId");
        record.put("dir", dir.getPath());
        File staging = stage();
        if (!staging.createNewFile()) throw new IOException("暂存文件被占用，请更换目录");
        String owner = null;
        try {
            owner = identity(staging);
            record.put("stageId", owner);
            persist();
            String hash;
            try (FileOutputStream output = new FileOutputStream(staging)) {
                hash = copyAndHash(source, output, dir);
                output.getFD().sync();
            }
            if (staging.length() != record.getLong("bytes") || !owner.equals(identity(staging)))
                throw new IOException("暂存文件未写完整，请重试保存");
            String name = source.getName();
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name;
            String ext = dot > 0 ? name.substring(dot) : "";
            File target = new File(dir, name);
            for (int i = 1; target.exists(); i++) target = new File(dir, stem + " (" + i + ")" + ext);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            record.put("target", target.getName()).put("digest", hash);
            persist();
            try {
                NewFileCommit.publish(staging, target, record.getLong("bytes"));
            } catch (IOException failure) {
                if (staging.isFile() && owner.equals(identity(staging))) {
                    record.remove("digest");
                    persist();
                }
                throw failure;
            }
            return target;
        } finally {
            if (owner != null) discardOwnedStage();
        }
    }

    private static String copyAndHash(File file, FileOutputStream output, File directory) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[256 * 1024];
            int n;
            long copied = 0, nextCheck = 4L * 1024 * 1024, size = file.length();
            while ((n = input.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (output != null) {
                    if (copied >= nextCheck) {
                        YtDlpSpace.requireTarget(directory, Math.max(0, size - copied));
                        nextCheck = copied + 4L * 1024 * 1024;
                    }
                    output.write(buffer, 0, n);
                    copied += n;
                }
                digest.update(buffer, 0, n);
            }
        }
        return android.util.Base64.encodeToString(digest.digest(), android.util.Base64.NO_WRAP);
    }
}
