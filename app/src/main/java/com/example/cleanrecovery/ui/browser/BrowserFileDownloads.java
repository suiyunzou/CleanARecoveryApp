package com.example.cleanrecovery.ui.browser;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.text.TextUtils;
import android.webkit.URLUtil;
import android.webkit.WebSettings;

import com.example.cleanrecovery.background.BackgroundDownloadService;
import com.example.cleanrecovery.background.DownloadQueueManager;
import com.example.cleanrecovery.background.DownloadTaskDbHelper;
import com.example.cleanrecovery.ui.activity.UniversalDownloadActivity;
import com.example.cleanrecovery.ui.widget.GlassToast;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** The browser queues an original file or hands a URL to the video editor for explicit review. */
public final class BrowserFileDownloads {
    private BrowserFileDownloads() {}

    public static void video(Activity screen, String url) {
        if (!valid(url)) {
            message(screen, "仅支持 HTTP 或 HTTPS 资源");
            return;
        }
        screen.startActivity(new Intent(screen, UniversalDownloadActivity.class)
                .setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url));
    }

    public static void confirm(Activity screen, String url, String userAgent, String referer,
                               String disposition, String mime, long size, String title) {
        if (!valid(url)) {
            message(screen, "仅支持 HTTP 或 HTTPS 文件地址");
            return;
        }
        BrowserDownloadDialog.show(screen, url, disposition, mime, size,
                (name, type) -> enqueue(screen, url, name, type, userAgent, referer, title, false));
    }

    public static boolean enqueue(Activity screen, String url, String name, String mime, String userAgent,
                                  String referer, String title, boolean picture) {
        try {
            if (!valid(url)) return message(screen, "请输入完整的 HTTP 或 HTTPS 文件地址");
            if (TextUtils.isEmpty(name)) name = URLUtil.guessFileName(url, null, mime);
            if (name.trim().isEmpty() || name.equals(".") || name.equals("..")
                    || name.contains("/") || name.contains("\\") || name.indexOf('\0') >= 0)
                return message(screen, "文件名无效，请修改后重试");
            BrowserPrefs prefs = new BrowserPrefs(screen);
            boolean system = picture || prefs.downloadManager() == 1;
            File folder = picture ? Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                    : new File(prefs.downloadDir().trim());
            if (!folder.isAbsolute()) return message(screen, "请在下载设置中选择有效目录");
            folder = folder.getCanonicalFile();
            if (system && !picture) {
                File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        .getCanonicalFile();
                if (!folder.equals(downloads) && !folder.getPath().startsWith(downloads.getPath() + File.separator))
                    return message(screen, "系统下载仅支持公共 Download 目录及子目录，请更改目录或使用内置下载");
            }
            if (!system) {
                folder = prefs.downloadDirFile();
                if (folder == null) return message(screen, "下载目录不可写，请更改目录后重试");
            }
            DownloadTaskDbHelper db = DownloadTaskDbHelper.getInstance(screen);
            if (db.hasActiveUrl(url)) return message(screen, "相同链接已有进行中的任务");
            Map<String, String> headers = new LinkedHashMap<>();
            if (TextUtils.isEmpty(userAgent)) userAgent = prefs.getEffectiveUserAgent(false, "",
                    WebSettings.getDefaultUserAgent(screen));
            if (!TextUtils.isEmpty(userAgent)) headers.put("User-Agent", userAgent);
            if (valid(referer)) headers.put("Referer", referer);
            if (system) {
                File target = new File(folder, name);
                if (target.exists()) return message(screen, "目标文件已存在，请更改文件名后重试");
                DownloadManager manager = (DownloadManager) screen.getSystemService(Context.DOWNLOAD_SERVICE);
                if (manager == null) return message(screen, "系统下载服务不可用");
                DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
                request.setTitle(name);
                request.setDestinationUri(Uri.fromFile(target));
                request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                if (!TextUtils.isEmpty(mime)) request.setMimeType(mime);
                for (Map.Entry<String, String> header : headers.entrySet())
                    request.addRequestHeader(header.getKey(), header.getValue());
                long systemId = manager.enqueue(request);
                if (systemId <= 0) return message(screen, "系统未接受任务，请重试");
                try {
                    if (db.recordSystem(systemId, url, mime, name, target) <= 0)
                        return message(screen, "系统已接受任务，但本机记录失败，请在系统下载中查看");
                } catch (RuntimeException error) {
                    return message(screen, "系统已接受任务，但本机记录失败，请在系统下载中查看");
                }
            } else {
                DownloadQueueManager queue = DownloadQueueManager.getInstance();
                queue.init(screen);
                int id = queue.enqueue(url, mime, referer, title, name, headers, folder);
                if (id <= 0) return message(screen, id == -1 ? "相同链接已有进行中的任务" : "任务未保存，请重试");
                if (!start(screen, queue, id)) return false;
            }
            message(screen, picture ? "图片已加入系统下载队列" : "文件已加入下载队列");
            return true;
        } catch (IOException | RuntimeException error) {
            return message(screen, picture ? "图片保存失败，请检查存储权限后重试" : "无法创建任务，请检查链接和目录后重试");
        }
    }

    public static boolean resume(Activity screen, int id) {
        DownloadQueueManager queue = DownloadQueueManager.getInstance();
        queue.init(screen);
        if (!queue.resume(id)) return message(screen, "暂时无法恢复，请检查目录或重新创建任务");
        return start(screen, queue, id);
    }

    private static boolean start(Activity screen, DownloadQueueManager queue, int id) {
        try {
            Intent service = new Intent(screen, BackgroundDownloadService.class);
            if ((Build.VERSION.SDK_INT >= 26 ? screen.startForegroundService(service) : screen.startService(service)) != null)
                return true;
        } catch (RuntimeException ignored) {
            // Keep any partial file available for an explicit resume.
        }
        boolean paused = queue.pause(id);
        return message(screen, paused ? "服务启动失败，任务已暂停，可在下载列表继续"
                : "服务启动失败，请在下载列表检查任务状态");
    }

    private static boolean valid(String url) {
        if (TextUtils.isEmpty(url)) return false;
        Uri address = Uri.parse(url);
        return ("https".equalsIgnoreCase(address.getScheme()) || "http".equalsIgnoreCase(address.getScheme()))
                && !TextUtils.isEmpty(address.getHost());
    }

    private static boolean message(Activity screen, String text) {
        GlassToast.makeText(screen, text, GlassToast.LENGTH_LONG).show();
        return false;
    }
}
