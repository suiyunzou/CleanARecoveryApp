package com.example.cleanrecovery.download;

import android.util.AtomicFile;

import com.example.cleanrecovery.download.YtDlpDownloadService.Job;
import com.example.cleanrecovery.download.YtDlpDownloadService.Phase;
import com.example.cleanrecovery.download.YtDlpDownloadService.State;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Runs only on the journal executor. V1 selectors and job directories are preserved. */
final class YtDlpJournal {
    private YtDlpJournal() {}

    static State read(YtDlpStorage storage) {
        State result = new State();
        try {
            result.directory = storage.output().getAbsolutePath();
            try { result.draft = storage.draft(); }
            catch (IOException failure) { result.draftWriteFailed = true; }
            byte[] bytes;
            try { bytes = storage.journal().readFully(); }
            catch (FileNotFoundException missing) {
                if (storage.journal().getBaseFile().exists()) throw missing;
                return result;
            }
            JSONObject root = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            if (root.optInt("version", 1) > 2) throw new IOException("未知任务版本");
            result.directory = root.optString("directory", result.directory);
            if (!storage.allowed(new File(result.directory))) result.warning = "保存目录不可用，请重新选择";
            result.batch = root.optString("batch", UUID.randomUUID().toString());
            String previous = root.optString("phase");
            boolean interrupted = "DOWNLOADING".equals(previous) || "STOPPING".equals(previous) || "PAUSED".equals(previous);
            JSONArray jobs = root.getJSONArray("jobs");
            if (jobs.length() > 20) throw new IOException("任务数量异常");
            Set<String> work = new HashSet<>(), ids = new HashSet<>();
            int invalid = 0;
            for (int i = 0; i < jobs.length(); i++) {
                try {
                    Job job = decode(storage, jobs.getJSONObject(i), result.directory, interrupted || "COMPLETE".equals(previous));
                    if (!ids.add(job.id) || job.work != null && !work.add(job.work.getName()))
                        throw new IOException("工作目录重复");
                    JSONObject previousJob = jobs.getJSONObject(i).optJSONObject("previous");
                    if (previousJob != null && job.path == null) {
                        Job old = decode(storage, previousJob, result.directory, true);
                        if (old.id.equals(job.id) && old.hasCheckpoint() && work.add(old.work.getName())) job.previous = old;
                    }
                    result.jobs.add(job);
                } catch (Exception malformed) { invalid++; }
            }
            if (invalid != 0) {
                File quarantine = new File(storage.context.getFilesDir(), "media-download-quarantine-" + UUID.randomUUID() + ".json");
                try (FileOutputStream file = new FileOutputStream(quarantine)) {
                    file.write(bytes);
                    file.getFD().sync();
                }
                result.warning = invalid + " 条记录异常，已隔离并保留原始记录";
            }
            for (Job job : result.jobs) {
                if (!result.url.isEmpty()) result.url += "\n";
                result.url += job.url;
                if (job.work != null && job.path == null) reconcile(job);
                job.checkFile();
            }
            if (interrupted) result.phase = DownloadCommandPolicy.afterPause(result.hasUncommittedWork());
            else if ("COMPLETE".equals(previous)) result.phase = Phase.COMPLETE;
            else if (!"IDLE".equals(previous) && !result.jobs.isEmpty()) result.phase = Phase.READY;
            if (result.phase == Phase.COMPLETE) result.message = result.summary(false);
            else if (result.phase == Phase.PAUSED) result.message = "上次任务未完成，可继续或放弃本批";
            else if (result.phase == Phase.READY) result.message = "已恢复列表 · " + result.summary(true);
            else result.message = YtDlpDownloadService.publicLinkMessage(root.optString("message"));
        } catch (Exception error) {
            result.blocked = true;
            result.warning = "无法安全读取上次任务，已保留记录和断点。请检查存储后重启应用";
        }
        return result;
    }

    private static Job decode(YtDlpStorage storage, JSONObject item, String directory, boolean previouslyActive) throws Exception {
        String url = item.getString("url");
        if (!YtDlpMedia.normalizeUrl(url).equals(url)) throw new IOException("链接错误");
        File work = storage.work(item.optString("work"));
        if (item.has("work") && !storage.owns(work))
            throw new IOException("无法识别工作目录");
        Job job = new Job(url, work);
        job.id = item.optString("id", job.id);
        UUID.fromString(job.id);
        job.directory = item.optString("directory", directory);
        job.checked = item.optBoolean("checked", true);
        job.attempts = item.optInt("attempts");
        job.error = YtDlpDownloadService.publicLinkMessage(item.optString("error"));
        job.path = item.optString("path", null);
        if (job.path != null && (!new File(job.path).isAbsolute() || new File(job.path).getParentFile() == null))
            throw new IOException("成品路径异常");
        if (job.path == null) job.directory = directory;
        job.bytes = item.optLong("bytes");
        job.digest = item.optString("digest", "");
        job.registered = job.path != null;
        if (item.has("media")) job.media = YtDlpMedia.restore(item.getJSONObject("media"));
        if (job.media != null || item.has("choice")) {
            if (!item.has("choice")) {
                job.error = "请确认保存格式";
                job.attempted = work != null && (previouslyActive || work.isDirectory());
                return job;
            }
            String selector = item.getString("choice");
            if (!selector.matches("[A-Za-z0-9_.-]+(\\+bestaudio)?")) throw new IOException("格式错误");
            if (job.media != null) {
                for (YtDlpMedia.Choice choice : job.media.videos)
                    if (choice.selector.equals(selector)) job.requested = choice;
                for (YtDlpMedia.Choice choice : job.media.audios)
                    if (choice.selector.equals(selector)) job.requested = choice;
            }
            if (item.has("audio")) job.requested = new YtDlpMedia.Choice(selector, "",
                    item.getInt("height"), item.getBoolean("audio"), item.optString("format"),
                    0, true, item.optLong("exactBytes"), item.optString("rateField"));
            if (job.requested == null) job.requested = new YtDlpMedia.Choice(selector, "", -1, false);
            if (job.media != null) job.resolved(job.media);
            if (job.choice != null) job.error = YtDlpDownloadService.publicLinkMessage(item.optString("error"));
        }
        if (job.path == null && work != null) {
            String[] files = work.list();
            boolean legacy = job.choice != null && previouslyActive || (files == null ? work.exists() : files.length > 0);
            job.attempted = item.optBoolean("attempted", legacy);
        }
        return job;
    }

    private static void reconcile(Job job) {
        try {
            YtDlpDelivery delivery = YtDlpDelivery.open(job.work);
            if (delivery == null) return;
            job.local = job.attempted = true;
            File saved = delivery.reconcile();
            delivery.discardOwnedStage();
            if (saved != null) {
                job.digest = delivery.digest();
                job.path = saved.getAbsolutePath();
                job.bytes = saved.length();
                job.local = false;
                job.error = "";
            } else job.error = "文件已处理，可继续保存或更换目录";
        } catch (Exception uncertain) {
            job.local = job.attempted = true;
            job.error = "无法确认上次保存结果，请检查原目录或权限后重试";
        }
    }

    private static JSONObject encode(Job job) throws Exception {
        JSONObject item = new JSONObject().put("url", job.url).put("error", job.error).put("path", job.path)
                .put("id", job.id).put("directory", job.directory).put("attempted", job.attempted)
                .put("attempts", job.attempts).put("bytes", job.bytes).put("checked", job.checked);
        if (job.path != null && job.verifiedReceipt()) item.put("digest", job.digest);
        if (job.work != null) item.put("work", job.work.getName());
        if (job.media != null) item.put("media", job.media.toJson());
        YtDlpMedia.Choice choice = job.requested == null ? job.choice : job.requested;
        if (choice != null) item.put("choice", choice.selector).put("audio", choice.audioOnly)
                .put("height", choice.height).put("format", choice.format)
                .put("exactBytes", choice.exactBytes).put("rateField", choice.rateField);
        return item;
    }

    static void write(YtDlpStorage storage, State state) throws Exception {
        JSONObject root = new JSONObject().put("version", 2).put("batch", state.batch)
                .put("url", state.url).put("phase", state.phase.name()).put("message", state.message)
                .put("directory", state.directory);
        JSONArray jobs = new JSONArray();
        for (Job job : state.jobs) {
            JSONObject item = encode(job);
            if (job.previous != null && job.path == null) item.put("previous", encode(job.previous));
            jobs.put(item);
        }
        byte[] bytes = root.put("jobs", jobs).toString().getBytes(StandardCharsets.UTF_8);
        AtomicFile journal = storage.journal();
        FileOutputStream output = journal.startWrite();
        try {
            output.write(bytes);
            journal.finishWrite(output);
        } catch (Exception failure) {
            journal.failWrite(output);
            throw failure;
        }
        if (!Arrays.equals(bytes, journal.readFully())) throw new IOException("无法校验任务记录");
    }
}
