package com.example.cleanrecovery.download;

import android.content.Context;
import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import kotlin.Unit;

/** Runs actual yt-dlp and FFmpeg; all calls must run off the UI thread. */
public final class YtDlpEngine {
    static final String BUNDLED_VERSION = "2026.12.12";
    private static File pluginRoot;
    private static Boolean isolatedRuntime;
    public interface Progress { void update(float percent, long eta, String line); }

    public static synchronized void init(Context context) throws Exception {
        // The native libraries cache their first runtime for the lifetime of this process.
        // Do not let a fixture reuse a normal session or the reverse, even after a failed init.
        boolean isolated = context instanceof YtDlpStorage.Isolated;
        if (isolatedRuntime != null && isolatedRuntime != isolated)
            throw new IOException("Download runtime needs a separate process");
        isolatedRuntime = isolated;
        YoutubeDL.getInstance().init(context.getApplicationContext());
        if (pluginRoot == null) YtDlpRuntime.prepare(context.getApplicationContext());
        String bundle = BUNDLED_VERSION;
        android.content.SharedPreferences prefs = context.getSharedPreferences("download_engine", Context.MODE_PRIVATE);
        if (!bundle.equals(prefs.getString("bundle", ""))) {
            String installed = YoutubeDL.getInstance().version(context);
            if (installed == null || installed.compareTo(bundle) < 0) {
                File target = new File(context.getNoBackupFilesDir(), "youtubedl-android/yt-dlp/yt-dlp");
                // The library initializes this directory before we upgrade its packaged script.
                if (!target.getParentFile().isDirectory()) throw new IOException("下载引擎目录不存在");
                android.util.AtomicFile file = new android.util.AtomicFile(target);
                FileOutputStream output = null;
                try (java.io.InputStream input = context.getResources().openRawResource(com.example.cleanrecovery.R.raw.ytdlp)) {
                    output = file.startWrite(); byte[] buffer = new byte[65536]; int n;
                    while ((n = input.read(buffer)) != -1) output.write(buffer, 0, n);
                    file.finishWrite(output);
                } catch (Exception error) { if (output != null) file.failWrite(output); throw error; }
            }
            prefs.edit().putString("bundle", bundle).apply();
        }
        if (pluginRoot == null) {
            File root = new File(context.getNoBackupFilesDir(), "download-plugins");
            for (String name : new String[]{"douyin.py", "bilibili.py"}) {
                File target = new File(root, "douyin/yt_dlp_plugins/extractor/" + name);
                if (!target.getParentFile().isDirectory() && !target.getParentFile().mkdirs())
                    throw new IOException("无法准备下载插件目录");
                android.util.AtomicFile file = new android.util.AtomicFile(target);
                FileOutputStream output = null;
                try (java.io.InputStream input = context.getAssets().open("ytdlp/" + name)) {
                    output = file.startWrite(); byte[] buffer = new byte[16384]; int n;
                    while ((n = input.read(buffer)) != -1) output.write(buffer, 0, n);
                    file.finishWrite(output);
                } catch (Exception error) { if (output != null) file.failWrite(output); throw error; }
            }
            pluginRoot = root;
        }
    }

    public static YtDlpMedia resolve(Context context, String url, File work, String processId) throws Exception {
        init(context);
        YoutubeDLRequest request = request(url, work);
        request.addOption("--dump-single-json");
        request.addOption("--skip-download");
        checkInterrupted();
        return YtDlpMedia.parse(YoutubeDL.getInstance().execute(request, processId, null).getOut());
    }

    public static File download(Context context, String url, YtDlpMedia.Choice choice,
                                File work, String processId, Progress progress) throws Exception {
        init(context);
        YoutubeDLRequest request = request(url, work);
        request.addOption("-f", choice.guardedSelector());
        if (choice.audioOnly) {
            // HLS audio may be raw AAC despite yt-dlp reporting ext=mp4. Package the
            // original audio codec into its proper container (AAC -> M4A, etc.) so
            // Android reads the complete duration and seeking works correctly.
            request.addOption("--extract-audio");
            request.addOption("--audio-format", "best");
        }
        request.addOption("--continue");
        request.addOption("--no-overwrites");
        request.addOption("--no-simulate");
        request.addOption("--newline");
        request.addOption("--progress-template", "download:" + YtDlpTransferProgress.PREFIX
                + "{\"downloaded\":%(progress.downloaded_bytes|0)s,\"total\":%(progress.total_bytes|0)s,"
                + "\"estimate\":%(progress.total_bytes_estimate|0)s,\"vcodec\":\"%(info.vcodec)s\"}");
        request.addOption("--progress");
        request.addOption("--no-mtime");
        request.addOption("--windows-filenames");
        request.addOption("--trim-filenames", "160");
        // Include the resolved format ID so a retry with another quality never resumes
        // bytes belonging to the old representation.
        request.addOption("-o", new File(work, "%(title).100B [%(id)s] [%(format_id)s].%(ext)s").getAbsolutePath());
        request.addOption("--print", "after_move:filepath");
        checkInterrupted();
        String out = YoutubeDL.getInstance().execute(request, processId, (percent, eta, line) -> {
            progress.update(percent, eta, line);
            return Unit.INSTANCE;
        }).getOut();
        checkInterrupted();
        // Only yt-dlp's after_move output counts as success, never a .part or failed merge.
        for (String line : out.split("\\r?\\n")) {
            File file = new File(line.trim());
            if (!"cookies.txt".equals(file.getName()) && file.isFile() && file.length() > 0 && file.getCanonicalFile().getParentFile().equals(work.getCanonicalFile())
                    && !file.getName().endsWith(".part")) return file;
        }
        throw new IOException("下载未生成完整文件");
    }

    public static void update(Context context) throws Exception {
        updateIfNeeded(context);
    }

    static boolean updateIfNeeded(Context context) throws Exception {
        if (context instanceof YtDlpStorage.Isolated) throw new IOException("隔离测试不支持在线更新");
        init(context);
        YoutubeDL.UpdateStatus result = YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel._STABLE);
        if (result == YoutubeDL.UpdateStatus.DONE) return true;
        if (result == YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE) return false;
        throw new IOException("未收到有效的引擎更新结果，请稍后重试");
    }

    private static YoutubeDLRequest request(String url, File work) throws Exception {
        YoutubeDLRequest request = publicRequest(url, work);
        // Load the app-owned plugins separately from the bundled engine.
        request.addOption("--plugin-dirs", pluginRoot.getAbsolutePath());
        return request;
    }

    // The site's webpage extractor also matches its CDN files and looks for HTML inside MP4 data.
    // Use the same direct-file extractor for both the quality preview and the confirmed transfer.
    static boolean isCctvMp4(String normalizedUrl) {
        java.net.URI uri = java.net.URI.create(normalizedUrl);
        String host = uri.getHost();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || uri.getRawUserInfo() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)) return false;
        host = host.toLowerCase(java.util.Locale.ROOT);
        return (host.endsWith(".cctv.cn") || host.endsWith(".cctv.com"))
                && uri.getPath().toLowerCase(java.util.Locale.ROOT).endsWith(".mp4");
    }

    static YoutubeDLRequest publicRequest(String url, File work) throws Exception {
        if (!YtDlpMedia.normalizeUrl(url).equals(url)) throw new IOException("请使用普通网页链接");
        if (!work.isDirectory() && !work.mkdirs()) throw new IOException("无法创建下载临时目录");
        YoutubeDLRequest request = new YoutubeDLRequest(url);
        request.addOption("--ignore-config");
        request.addOption("--no-cookies");
        request.addOption("--no-cookies-from-browser");
        request.addOption("--no-plugin-dirs");
        request.addOption("--no-playlist");
        if (isCctvMp4(url)) request.addOption("--use-extractors", "generic");
        // Keep network access in yt-dlp. The packaged FFmpeg tools only process local media.
        request.addOption("--downloader", "dash,m3u8:native");
        request.addOption("--socket-timeout", "25");
        request.addOption("--retries", "3");
        request.addOption("--fragment-retries", "3");
        request.addOption("--abort-on-unavailable-fragments");
        return request;
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }
}
