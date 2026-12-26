package com.example.cleanrecovery.background;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import com.example.cleanrecovery.ui.browser.BrowserPrefs;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.example.cleanrecovery.ui.activity.BrowserDownloadsActivity;
import com.example.cleanrecovery.util.NewFileCommit;
import java.io.IOException;

import java.io.File;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Keeps the foreground slot only while the current queue owns pending or active work. */
public final class BackgroundDownloadService extends Service
        implements DownloadQueueManager.TaskExecutor {
    private static final String TAG = "BgDownloadSvc";

    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile int lastStartId;

    /** 通知渠道 ID。 */
    private static final String CHANNEL_ID = "bg_download_channel";
    /** 前台服务通知 ID（固定值，避免与其它通知冲突）。 */
    // Music playback owns 1001 and video batches own 3107. Never replace their active cards.
    private static final int FOREGROUND_NOTIFICATION_ID = 3108;

    private DownloadQueueManager queueManager;
    private final AtomicLong totalDownloadedBytes = new AtomicLong(0);
    private final AtomicLong totalTasksCompleted = new AtomicLong(0);
    private NotificationManager notificationManager;
    private volatile boolean foregroundStarted = false;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "后台下载服务启动");
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        createNotificationChannel();
        queueManager = DownloadQueueManager.getInstance();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        startForegroundIfNeeded();
        queueManager.init(this);
        if (!foregroundStarted) {
            queueManager.startDenied(this);
            stopSelfResult(startId);
        } else {
            queueManager.setExecutor(this);
            idle();
        }
        return START_NOT_STICKY;
    }

    @Override public void idle() {
        int start = lastStartId;
        main.post(() -> {
            if (start != lastStartId || !queueManager.detachIfIdle(this)) return;
            if (stopSelfResult(start)) stopForegroundSelf();
        });
    }

    @Override public void onTimeout(int startId, int fgsType) {
        if (startId < lastStartId) return;
        queueManager.suspend(this);
        stopForegroundSelf();
        stopSelfResult(startId);
    }

    /** 创建通知渠道（Android 8.0+ 必需）。 */
    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notificationManager != null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "后台下载服务",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("下载服务运行状态通知，下载期间会常驻");
            channel.setShowBadge(false);
            channel.enableVibration(false);
            channel.enableLights(false);
            channel.setSound(null, null);
            notificationManager.createNotificationChannel(channel);
        }
    }

    /** 提升为前台服务（如尚未提升）。 */
    private void startForegroundIfNeeded() {
        if (foregroundStarted) return;
        try {
            Notification notification = buildForegroundNotification("下载服务运行中", null);
            // Android 14+（API 34）要求指定 foregroundServiceType
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(FOREGROUND_NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(FOREGROUND_NOTIFICATION_ID, notification);
            }
            foregroundStarted = true;
            Log.i(TAG, "已提升为前台服务 (dataSync)");
        } catch (SecurityException | IllegalStateException e) {
            // 缺少权限或后台限制时降级为后台服务，不让浏览器入口崩溃
            Log.w(TAG, "前台服务启动失败，降级为后台服务: " + e.getMessage());
        }
    }

    /**
     * 构建前台服务通知。
     *
     * @param contentText 通知正文（如"下载服务运行中"或"正在下载: xxx.mp4"）
     * @param mainIntent  点击通知跳转的 Intent（可为 null）
     */
    private Notification buildForegroundNotification(String contentText, Intent mainIntent) {
        if (mainIntent == null) mainIntent = new Intent(this, BrowserDownloadsActivity.class);
        PendingIntent pi = null;
        if (mainIntent != null) {
            int flag = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flag |= PendingIntent.FLAG_IMMUTABLE;
            }
            pi = PendingIntent.getActivity(this, 0, mainIntent, flag);
        }
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("文件下载")
                .setContentText(contentText)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS);
        if (pi != null) {
            b.setContentIntent(pi);
        }
        return b.build();
    }

    /**
     * 更新前台服务通知文本（用于反映当前下载进度/状态）。
     * M1 简化：仅在任务切换时更新，不在每帧进度时更新（避免通知频繁刷新）。
     */
    public void updateNotification(String contentText) {
        if (!foregroundStarted || notificationManager == null) return;
        try {
            Notification notification = buildForegroundNotification(contentText, null);
            notificationManager.notify(FOREGROUND_NOTIFICATION_ID, notification);
        } catch (Exception e) {
            Log.w(TAG, "更新通知失败: " + e.getMessage());
        }
    }

    /**
     * 队列空闲时可选降级为普通后台服务（释放通知栏位）。
     * <p>调用 {@link #stopForeground} 移除通知，但服务进程仍在。</p>
     */
    public void stopForegroundSelf() {
        if (!foregroundStarted) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        foregroundStarted = false;
        Log.i(TAG, "已从前台降级");
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "后台下载服务停止");
        if (queueManager != null) queueManager.suspend(this);
        stopForegroundSelf();
        super.onDestroy();
    }

    @Override public File executeTask(DownloadQueueManager.DownloadTask task) throws Exception {
        updateNotification("正在下载 · " + (task.fileName == null ? "任务 " + task.id : task.fileName));
        VideoLinkClassifier.ClassifyResult media = VideoLinkClassifier.classify(task.url, task.mimeType, null);
        BrowserTransfer transfer;
        try {
            File destination = generateOutputFile(task, media.ext);
            transfer = new BrowserTransfer(task, destination, DownloadTaskDbHelper.getInstance(this));
            File saved = transfer.reconcile();
            if (saved != null) return saved;
        } catch (Exception invalid) {
            task.noRetry = true;
            throw new IOException("保存目录或断点不可用，请核对原目录：" + invalid.getMessage(), invalid);
        }
        task.checkActive();
        Map<String, String> headers = task.rawResource ? task.requestHeaders : buildHeaders(media);
        try {
            if (task.rawResource) transfer.fetch(new BrowserFileDownloader(), headers, null);
            else switch (media.type) {
                case HLS:
                    SegmentMerger.downloadAndMergeHls(task.url, transfer.fresh(), headers,
                            (current, total, speed) -> updateNotification("正在合并分片 " + current + "/" + total));
                    break;
                case DASH:
                case ENCRYPTED:
                    task.noRetry = true;
                    throw new IOException("请在视频下载页重新解析此媒体链接");
                default:
                    transfer.fetch(new BrowserFileDownloader(), headers, null);
            }
        } catch (IOException error) {
            throw new IOException("传输失败：" + error.getMessage(), error);
        }
        try {
            File result = transfer.verifyAndPublish();
            totalDownloadedBytes.addAndGet(result.length());
            totalTasksCompleted.incrementAndGet();
            return result;
        } catch (Exception error) {
            task.noRetry = true;
            throw new IOException("校验或保存失败：" + error.getMessage(), error);
        }
    }

    private File generateOutputFile(DownloadQueueManager.DownloadTask task, String ext) throws IOException {
        String path = task.directory != null ? task.directory : new BrowserPrefs(this).downloadDir();
        if (path == null || path.trim().isEmpty()) throw new IOException("请设置下载目录");
        File dir = NewFileCommit.requireWritableDirectory(new File(path));
        if ((dir.getCanonicalPath() + File.separator).startsWith(getDataDir().getCanonicalPath() + File.separator))
            throw new IOException("不可下载到应用内部数据目录");

        // 从页面标题生成文件名
        String baseName = "video_" + task.id;
        String extSuffix = "." + ext;
        if (task.rawResource) {
            String requested = sanitizeFileName(task.fileName == null || task.fileName.isEmpty()
                    ? android.webkit.URLUtil.guessFileName(task.url, null, task.mimeType) : task.fileName);
            int dot = requested.lastIndexOf('.');
            baseName = dot > 0 ? requested.substring(0, dot) : requested;
            extSuffix = dot > 0 ? requested.substring(dot) : "";
        } else if (task.fileName != null && !task.fileName.isEmpty()) {
            // 「新建下载」用户指定的文件名：自带扩展名则原样用，否则追加探测到的扩展名
            String requested = sanitizeFileName(task.fileName);
            int dot = requested.lastIndexOf('.');
            if (dot > 0) {
                baseName = requested.substring(0, dot);
                extSuffix = requested.substring(dot);
            } else {
                baseName = requested;
            }
        } else if (task.pageTitle != null && !task.pageTitle.isEmpty()) {
            baseName = sanitizeFileName(task.pageTitle);
        }
        // 截断过长的文件名
        if (baseName.length() > 80) {
            baseName = baseName.substring(0, 80);
        }

        String fileName = baseName + extSuffix;
        if (fileName.isEmpty() || ".".equals(fileName) || "..".equals(fileName)) throw new IOException("文件名无效");
        return new File(dir, fileName);
    }

    /** 构建请求头。 */
    private Map<String, String> buildHeaders(VideoLinkClassifier.ClassifyResult result) {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                        + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
        if (result.needsSpecialHeaders) {
            headers.put("Referer", "https://www.youtube.com/");
            headers.put("Origin", "https://www.youtube.com");
            headers.put("Accept", "*/*");
        }
        return headers;
    }

    /** 文件名清理。 */
    private static String sanitizeFileName(String name) {
        if (name == null) return "video";
        return name.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    }

    /** 获取统计信息。 */
    public String getStats() {
        return String.format(Locale.US, "已完成=%d 下载量=%d字节 队列=%s",
                totalTasksCompleted.get(), totalDownloadedBytes.get(),
                queueManager.getStatus());
    }
}
