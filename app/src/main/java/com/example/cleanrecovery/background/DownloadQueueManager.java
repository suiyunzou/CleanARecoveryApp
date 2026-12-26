package com.example.cleanrecovery.background;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import java.io.File;
import java.util.Collections;
import java.util.HashMap;
import java.io.IOException;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 下载队列管理器（后台下载模块）。
 *
 * <p>管理后台下载任务的优先级队列，支持：</p>
 * <ul>
 *   <li>优先级排序（HLS/DASH > 直接视频 > 音频 > 未知）</li>
 *   <li>失败自动重试（最多 3 次，指数退避：1s, 2s, 4s）</li>
 *   <li>去重（相同 URL 不重复入队）</li>
 *   <li>任务状态跟踪（PENDING/RUNNING/COMPLETED/FAILED/CANCELLED）</li>
 *   <li>顺序执行（单线程，避免并发问题）</li>
 * </ul>
 */
public final class DownloadQueueManager {
    private static final String TAG = "DownloadQueue";
    private static final int MAX_RETRY = 3;
    private static final long[] RETRY_DELAYS_MS = {1000, 2000, 4000};

    private static volatile DownloadQueueManager instance;

    private final PriorityQueue<DownloadTask> queue = new PriorityQueue<>();
    private final Map<String, DownloadTask> taskMap = new HashMap<>();
    private final java.util.ArrayDeque<DownloadTask> cleanup = new java.util.ArrayDeque<>();
    private final Object lock = new Object();
    private volatile DownloadTask currentTask;
    private volatile boolean running = false;
    private final AtomicInteger taskIdGenerator = new AtomicInteger(0);
    private TaskExecutor executor;

    // P0 A2：SQLite 持久化（应用被杀后重启可恢复未完成任务）
    private DownloadTaskDbHelper dbHelper;
    private volatile boolean initialized = false;

    /** 下载任务。 */
    public static final class DownloadTask implements Comparable<DownloadTask> {
        public final int id;
        public final String url;
        public final String mimeType;
        public final String pageUrl;
        public final String pageTitle;
        public final int priority;
        /** 发起下载时的请求头快照，导航或站点配置变化后仍使用同一请求身份。 */
        public final Map<String, String> requestHeaders;
        /** 浏览器下载原始资源文件；不将 m3u8/mpd 自动解析为合并下载。 */
        public final boolean rawResource;
        /** 用户在「新建下载」里指定的文件名（可空；空则按页面标题/URL 推导）。 */
        public volatile String fileName;
        public int retryCount = 0;
        public String directory;
        String checkpoint;
        volatile boolean cancelled, paused, noRetry;
        volatile Runnable abort;

        void checkActive() throws IOException {
            if (cancelled || paused || Thread.currentThread().isInterrupted()) throw new IOException("传输已停止");
        }
        public volatile TaskStatus status = TaskStatus.PENDING;
        public volatile String errorMessage;
        public volatile String resultPath;
        public volatile String fileHash;
        public volatile long fileSize;

        public enum TaskStatus {
            PENDING, RUNNING, COMPLETED, FAILED, CANCELLED, PAUSED
        }

        DownloadTask(int id, String url, String mimeType, String pageUrl,
                     String pageTitle, int priority) {
            this(id, url, mimeType, pageUrl, pageTitle, priority, null);
        }

        DownloadTask(int id, String url, String mimeType, String pageUrl,
                     String pageTitle, int priority, Map<String, String> requestHeaders) {
            this(id, url, mimeType, pageUrl, pageTitle, priority, requestHeaders, false);
        }

        DownloadTask(int id, String url, String mimeType, String pageUrl,
                     String pageTitle, int priority, Map<String, String> requestHeaders,
                     boolean rawResource) {
            this.id = id;
            this.url = url;
            this.mimeType = mimeType;
            this.pageUrl = pageUrl;
            this.pageTitle = pageTitle;
            this.priority = priority;
            this.requestHeaders = requestHeaders == null ? Collections.emptyMap()
                    : Collections.unmodifiableMap(new HashMap<>(requestHeaders));
            this.rawResource = rawResource;
        }

        @Override
        public int compareTo(@NonNull DownloadTask other) {
            // 优先级高的先执行（数值大的优先）
            return Integer.compare(other.priority, this.priority);
        }

        @Override
        public String toString() {
            return "Task#" + id + "[" + status + "]";
        }
    }

    /** 任务执行器接口（由 BackgroundDownloadService 实现）。 */
    public interface TaskExecutor {
        /**
         * 执行下载任务。
         *
         * @param task 任务
         * @return 下载的文件，null 表示失败
         */
        File executeTask(DownloadTask task) throws Exception;
        default void idle() {}
    }

    private DownloadQueueManager() {
    }

    /** 获取单例实例。 */
    public static DownloadQueueManager getInstance() {
        if (instance == null) {
            synchronized (DownloadQueueManager.class) {
                if (instance == null) {
                    instance = new DownloadQueueManager();
                }
            }
        }
        return instance;
    }

    /** Database startup never schedules a request without an explicit user action. */
    public void init(Context context) {
        if (initialized) return;
        synchronized (lock) {
            if (initialized) return;
            dbHelper = DownloadTaskDbHelper.getInstance(context);

            // 恢复 taskIdGenerator 为数据库中最大 ID
            int maxId = dbHelper.getMaxTaskId();
            if (maxId > taskIdGenerator.get()) {
                taskIdGenerator.set(maxId);
            }

            // Previous transfers stay paused. Only resume(id) can put them back on the wire.
            initialized = true;
        }
    }

    private Thread worker;

    boolean detachIfIdle(TaskExecutor expected) {
        synchronized (lock) {
            if (executor != expected || running || !queue.isEmpty()) return false;
            executor = null;
            return true;
        }
    }

    void startDenied(TaskExecutor owner) {
        synchronized (lock) {
            if (executor != null && executor != owner) return;
            executor = owner;
            suspend(owner);
        }
    }

    void suspend(TaskExecutor expected) {
        synchronized (lock) {
            if (executor != expected) return;
            executor = null;
            for (DownloadTask task : queue) {
                task.paused = true;
                finishStopped(task);
                taskMap.remove(task.url);
            }
            queue.clear();
            if (currentTask != null) requestStop(currentTask, true);
        }
    }

    /** 设置任务执行器。 */
    public void setExecutor(TaskExecutor executor) {
        synchronized (lock) {
            this.executor = executor;
            startProcessing();
        }
    }

    /**
     * 入队下载任务。
     *
     * @param url       媒体 URL
     * @param mimeType  MIME 类型（可为 null）
     * @param pageUrl   来源页面 URL
     * @param pageTitle 来源页面标题
     * @return 任务 ID，-1 表示重复未入队
     */
    public int enqueue(String url, String mimeType, String pageUrl, String pageTitle) {
        return enqueue(url, mimeType, pageUrl, pageTitle, null);
    }

    /**
     * 入队下载任务（可指定文件名，「新建下载」入口使用）。
     *
     * @param fileName 用户期望的文件名，null/空表示自动推导
     */
    public int enqueue(String url, String mimeType, String pageUrl, String pageTitle,
                       String fileName) {
        return enqueue(url, mimeType, pageUrl, pageTitle, fileName, null, false, null);
    }

    /** 浏览器显式下载：保存请求头，并按原资源字节下载（包含清单文件）。 */
    public int enqueue(String url, String mimeType, String pageUrl, String pageTitle,
                       String fileName, Map<String, String> requestHeaders) {
        return enqueue(url, mimeType, pageUrl, pageTitle, fileName, requestHeaders, true, null);
    }

    public int enqueue(String url, String mimeType, String pageUrl, String pageTitle, String fileName,
                       Map<String, String> headers, File directory) {
        return enqueue(url, mimeType, pageUrl, pageTitle, fileName, headers, true, directory);
    }

    private int enqueue(String url, String mimeType, String pageUrl, String pageTitle,
                        String fileName, Map<String, String> requestHeaders, boolean rawResource, File directory) {
        if (url == null || url.trim().isEmpty() || directory != null && !directory.isAbsolute()) return -2;
        synchronized (lock) {
            if (taskMap.containsKey(url)) return -1;
            try {
                if (dbHelper != null && dbHelper.hasActiveUrl(url)) return -1;
                DownloadTask task = new DownloadTask(dbHelper == null ? taskIdGenerator.incrementAndGet() : 0,
                        url, mimeType, pageUrl, pageTitle, calculatePriority(url, mimeType), requestHeaders, rawResource);
                task.fileName = fileName == null || fileName.trim().isEmpty() ? null : fileName.trim();
                task.directory = directory == null ? null : directory.getAbsolutePath();
                if (dbHelper != null) {
                    long id = dbHelper.insertTask(task);
                    if (id <= 0 || id > Integer.MAX_VALUE) return -2;
                    task = new DownloadTask((int) id, url, mimeType, pageUrl, pageTitle, task.priority, requestHeaders, rawResource);
                    task.fileName = fileName == null || fileName.trim().isEmpty() ? null : fileName.trim();
                    task.directory = directory == null ? null : directory.getAbsolutePath();
                }
                add(task);
                return task.id;
            } catch (RuntimeException failure) { return -2; }
        }
    }

    public boolean resume(int id) {
        synchronized (lock) {
            if (dbHelper == null) return false;
            try {
                DownloadTask task = dbHelper.forResume(id);
                if (task == null || taskMap.containsKey(task.url) || dbHelper.hasActiveUrl(task.url)) return false;
                task.status = DownloadTask.TaskStatus.PENDING;
                if (!dbHelper.claim(task)) return false;
                add(task);
                return true;
            } catch (RuntimeException unavailable) { return false; }
        }
    }

    private void add(DownloadTask task) {
        taskMap.put(task.url, task);
        queue.add(task);
        startProcessing();
    }

    /** 计算任务优先级（数值越大优先级越高）。 */
    private int calculatePriority(String url, String mimeType) {
        String lower = url.toLowerCase();
        // HLS/DASH 分段流优先级最高
        if (lower.contains(".m3u8") || lower.contains(".mpd")) return 100;
        // YouTube googlevideo 视频流
        if (lower.contains("googlevideo.com") && lower.contains("itag=")) {
            // 含 itag 的视频流优先级高
            if (lower.contains("mime=video")) return 90;
            if (lower.contains("mime=audio")) return 70;
            return 80;
        }
        // 直接视频文件
        if (lower.endsWith(".mp4") || lower.endsWith(".webm")) return 60;
        // 直接音频文件
        if (lower.endsWith(".m4a") || lower.endsWith(".mp3") || lower.endsWith(".aac")) return 50;
        // 未知类型
        return 30;
    }

    /** 启动队列处理。 */
    private void startProcessing() {
        synchronized (lock) {
            if (running || cleanup.isEmpty() && (executor == null || queue.isEmpty())) return;
            running = true;
            Thread thread = new Thread(this::processQueue, "BgDownloadQueue");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private void processQueue() {
        TaskExecutor drained;
        while (true) {
            DownloadTask task;
            TaskExecutor owner;
            synchronized (lock) {
                if (!cleanup.isEmpty()) {
                    task = cleanup.removeFirst();
                    owner = null;
                } else if (executor == null || queue.isEmpty()) {
                    running = false;
                    worker = null;
                    drained = executor;
                    break;
                } else {
                    task = queue.poll();
                    owner = executor;
                    currentTask = task;
                    worker = Thread.currentThread();
                }
            }
            if (owner == null) {
                BrowserTransfer.discardQueued(task);
                continue;
            }
            try {
                processTask(task, owner);
            } catch (RuntimeException | LinkageError unexpected) {
                task.status = DownloadTask.TaskStatus.FAILED;
                task.errorMessage = "执行任务失败，请检查可用空间和下载服务";
                persistStatus(task);
            } finally {
                synchronized (lock) {
                    taskMap.remove(task.url);
                    currentTask = null;
                    Thread.interrupted();
                }
            }
        }
        if (drained != null) drained.idle();
    }

    private void processTask(DownloadTask task, TaskExecutor owner) {
        for (;;) {
            if (task.cancelled || task.paused) { finishStopped(task); return; }
            task.status = DownloadTask.TaskStatus.RUNNING;
            if (!persistStatus(task)) {
                task.status = DownloadTask.TaskStatus.FAILED;
                task.errorMessage = "无法记录任务，请检查可用空间";
                persistStatus(task);
                return;
            }
            try {
                task.checkActive();
                File result = owner.executeTask(task);
                if (result != null && result.isFile() && result.canRead() && result.length() > 0) {
                    // A stop can race the final move. A verified publication always wins.
                    task.resultPath = result.getAbsolutePath();
                    task.fileSize = result.length();
                    task.status = DownloadTask.TaskStatus.COMPLETED;
                    if (dbHelper != null && !dbHelper.complete(task)) {
                        task.status = DownloadTask.TaskStatus.PAUSED;
                        task.errorMessage = "文件已写入，请继续以核对结果";
                        persistStatus(task);
                    }
                    return;
                }
                if (task.errorMessage == null) task.errorMessage = "未生成可读文件，请检查保存目录";
            } catch (Exception failure) {
                String message = failure.getMessage();
                task.errorMessage = message == null ? "下载中断，请重试"
                        : message.replaceAll("(?i)https?://\\S+", "[链接]");
            }
            if (task.cancelled || task.paused) { finishStopped(task); return; }
            if (task.noRetry || task.retryCount >= MAX_RETRY) {
                task.status = DownloadTask.TaskStatus.FAILED;
                persistStatus(task);
                return;
            }
            task.retryCount++;
            task.status = DownloadTask.TaskStatus.PENDING;
            if (!persistStatus(task)) {
                task.status = DownloadTask.TaskStatus.FAILED;
                task.errorMessage = "重试次数写入失败，已停止自动重试";
                persistStatus(task);
                return;
            }
            try {
                Thread.sleep(RETRY_DELAYS_MS[task.retryCount - 1]);
            } catch (InterruptedException stop) {
                finishStopped(task);
                return;
            }
        }
    }

    private void finishStopped(DownloadTask task) {
        task.status = task.cancelled ? DownloadTask.TaskStatus.CANCELLED : DownloadTask.TaskStatus.PAUSED;
        task.errorMessage = task.cancelled ? "已取消" : "任务已暂停，可继续";
        if (!persistStatus(task) || !task.cancelled || task.checkpoint == null) return;
        if (Thread.currentThread() == worker) BrowserTransfer.discardCancelled(task);
        else synchronized (lock) {
            cleanup.addLast(task);
            startProcessing();
        }
    }

    private boolean persistStatus(DownloadTask task) {
        if (dbHelper == null) return true;
        try { return dbHelper.progressState(task); }
        catch (RuntimeException unavailable) { return false; }
    }

    /** Acceptance is not completion. The worker owns the final transition out of RUNNING. */
    public boolean cancel(int id) { return stop(id, false); }
    public boolean pause(int id) { return stop(id, true); }

    private boolean stop(int id, boolean pause) {
        synchronized (lock) {
            if (currentTask != null && currentTask.id == id) {
                requestStop(currentTask, pause);
                return true;
            }
            for (DownloadTask task : queue) {
                if (task.id != id) continue;
                if (pause) task.paused = true;
                else task.cancelled = true;
                queue.remove(task);
                taskMap.remove(task.url);
                finishStopped(task);
                return true;
            }
            return !pause && dbHelper != null && dbHelper.cancelPaused(id);
        }
    }

    private void requestStop(DownloadTask task, boolean pause) {
        if (pause) task.paused = true;
        else task.cancelled = true;
        if (worker != null) worker.interrupt();
        Runnable abort = task.abort;
        if (abort != null) new Thread(abort, "BgDownloadStop").start();
    }

    public void cancelAll() {
        synchronized (lock) {
            if (currentTask != null) requestStop(currentTask, false);
            for (DownloadTask task : queue) {
                task.cancelled = true;
                finishStopped(task);
                taskMap.remove(task.url);
            }
            queue.clear();
        }
    }

    /** 获取队列状态。 */
    public String getStatus() {
        synchronized (lock) {
            int pending = 0, completed = 0, failed = 0;
            for (DownloadTask task : taskMap.values()) {
                switch (task.status) {
                    case PENDING: case RUNNING: pending++; break;
                    case COMPLETED: completed++; break;
                    case FAILED: case CANCELLED: failed++; break;
                }
            }
            return String.format("队列: 待处理=%d 已完成=%d 失败=%d 当前=%s",
                    pending, completed, failed,
                    currentTask != null ? "#" + currentTask.id : "无");
        }
    }
}
