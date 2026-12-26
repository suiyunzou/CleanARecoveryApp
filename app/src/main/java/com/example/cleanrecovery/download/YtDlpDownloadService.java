package com.example.cleanrecovery.download;

import android.app.*;
import android.content.*;
import android.os.*;
import android.media.MediaScannerConnection;
import androidx.core.app.NotificationCompat;
import com.example.cleanrecovery.R;
import com.example.cleanrecovery.ui.activity.UniversalDownloadActivity;
import com.yausername.youtubedl_android.YoutubeDL;
import java.io.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Sequential foreground batches. Each item owns its formats, partial files and result. */
public final class YtDlpDownloadService extends Service {
    public static final String APPEND = "append", RESOLVE = "resolve", RETRY_RESOLVE = "retry_resolve", DOWNLOAD = "download", PAUSE = "pause", CANCEL = "cancel", UPDATE = "update";
    private static final String DISCARD_LOCAL = "discard_local_ids";
    private static final String DISCARD_CURRENT = "discard_current_checkpoint";
    private static final String FROM_PAGE = "resolve_from_browser", PAGE_JOB = "page_job", PAGE_URL = "page_url";
    public enum Phase { IDLE, RESOLVING, READY, DOWNLOADING, STOPPING, PAUSED, COMPLETE, ERROR, UPDATING }
    public interface Listener {
        void changed();
        default void progress(String operation, String message, int percent, YtDlpTransferProgress track) { changed(); }
    }
    private static final String CHANGED_OUTPUT = "成品校验不符，文件内容已变更，请核对原目录";
    static final String UNBOUND_TRACK = "无法核对原音视频轨道，已保留断点。请重新选择格式后从头下载";
    public static final class ChangedOutput extends IOException {
        ChangedOutput() { super(CHANGED_OUTPUT); }
    }

    public static final class Job {
        public String id, url, error = "", path, directory;
        public YtDlpMedia media;
        public YtDlpMedia.Choice choice;
        public boolean checked = true, local, moved, inaccessible, registered;
        long bytes;
        String digest = "";
        public boolean verifiedReceipt() { return !digest.isEmpty(); }
        public boolean needsFreshSelection() { return UNBOUND_TRACK.equals(error); }
        boolean contentChanged() { return CHANGED_OUTPUT.equals(error); }
        public boolean selectedForDiscard() { return checked && path == null && protectedWork(); }
        int attempts;
        File work;
        Job previous;
        public boolean canReturn() { return previous != null && path == null && !local; }
        boolean attempted;
        public boolean hasCheckpoint() { return attempted && path == null && work != null; }
        public boolean hasOriginalCheckpoint() {
            return path == null && previous != null && id.equals(previous.id) && previous.hasCheckpoint()
                    && !previous.work.equals(work);
        }
        public boolean hasTwoCheckpoints() { return hasCheckpoint() && hasOriginalCheckpoint(); }
        boolean protectedWork() { return hasCheckpoint() || hasOriginalCheckpoint(); }
        YtDlpMedia.Choice requested;
        Job(String url, File work) {
            this.url = url; this.work = work;
            id = work == null ? UUID.randomUUID().toString() : work.getName();
        }
        Job(Job from) {
            previous = from.previous == null ? null : new Job(from.previous);
            id = from.id; url = from.url; error = from.error; path = from.path; directory = from.directory;
            media = from.media; choice = from.choice; work = from.work; requested = from.requested;
            registered = from.registered;
            checked = from.checked; attempted = from.attempted; local = from.local;
            moved = from.moved; inaccessible = from.inaccessible; bytes = from.bytes; attempts = from.attempts;
            digest = from.digest;
        }
        public boolean pending() { return checked && path == null && (local || choice != null && !needsFreshSelection()); }
        public boolean webRetry() {
            if (path != null || local || error.isEmpty()
                    || !(url.startsWith("https://") || url.startsWith("http://"))) return false;
            String reason = error.toLowerCase(Locale.ROOT);
            for (String excluded : new String[]{"保存目录", "暂存", "存储空间", "下载引擎",
                    "格式已不可用", "重新选择", "不支持正在直播", "drm", "访问过于频繁", "no space left", "permission denied"})
                if (reason.contains(excluded)) return false;
            return true;
        }
        public boolean retryable() {
            // Space failures resume with the existing selection and checkpoint, without re-extraction.
            return path == null && !local && (media == null || !error.isEmpty() && !error.contains("存储空间"));
        }
        void resolved(YtDlpMedia result) {
            YtDlpMedia.Choice wanted = requested != null ? requested : choice;
            media = result;
            choice = null;
            if (wanted == null) choice = !media.videos.isEmpty() ? media.videos.get(0) : media.audios.get(0);
            else for (YtDlpMedia.Choice candidate : wanted.audioOnly ? media.audios : media.videos)
                if (wanted.sameFormat(candidate)) { choice = candidate; break; }
            requested = choice == null ? wanted : choice;
            error = choice == null ? "原格式已不可用，请重新选择音频或视频" : "";
        }
        /** Recheck the exact completed item off the UI thread before granting read access. */
        public File readableOutput() throws IOException {
            if (path == null) throw new IOException("没有文件可打开");
            File file = new File(path);
            if (!file.equals(file.getCanonicalFile()) || !file.isFile() || !file.canRead()
                    || bytes > 0 && file.length() != bytes) throw new IOException("文件不可用，请核对原目录");
            if (!verifiedReceipt()) throw new IOException("成品内容无法核验，请核对原目录");
            if (!YtDlpDelivery.matchesDigest(file, digest)) throw new ChangedOutput();
            return file;
        }
        void checkFile() {
            if (path == null) return;
            File file = new File(path);
            try {
                inaccessible = file.exists() ? !file.canRead() : file.getParentFile() == null || !file.getParentFile().canRead();
                moved = !inaccessible && (contentChanged() || !file.isFile() || bytes > 0 && file.length() != bytes);
            } catch (SecurityException denied) { inaccessible = true; moved = false; }
        }
    }
    /** UI and state mutations run on the main thread; worker results are posted in order. */
    public static final class State {
        public Phase phase = Phase.IDLE;
        public String url = "", message = "", draft = "";
        public String directory = "", warning = "", batch = "";
        public boolean loading, blocked, writeFailed;
        public int revision;
        private String operation;
        State() { operation = UUID.randomUUID().toString(); }
        State(State from) {
            operation = from.operation; revision = from.revision; batch = from.batch;
            phase = from.phase; url = from.url; draft = from.draft; message = from.message;
            directory = from.directory; warning = from.warning; writeFailed = from.writeFailed;
            draftWriteFailed = from.draftWriteFailed; loading = from.loading; blocked = from.blocked;
            progress = from.progress; transfer = from.transfer;
            for (Job job : from.jobs) jobs.add(new Job(job));
        }
        public String summary(boolean resolving) {
            int success = 0, failure = 0;
            for (Job job : jobs) {
                if (!job.error.isEmpty() || job.moved || job.inaccessible) failure++;
                else if (job.path != null || resolving && job.choice != null) success++;
            }
            return (resolving ? "解析完成" : "本批下载结束") + "：成功 " + success + "，失败 " + failure
                    + "，待处理 " + (jobs.size() - success - failure);
        }
        public boolean draftWriteFailed;
        public int progress = -1;
        public YtDlpTransferProgress transfer;
        public final List<Job> jobs = new ArrayList<>();
        public boolean busy() { return DownloadCommandPolicy.running(phase) || phase == Phase.STOPPING; }
        public String operation() { return operation; }
        boolean hasUncommittedWork() {
            for (Job job : jobs) if (job.protectedWork()) return true;
            return false;
        }
        public Job pageTarget(String issuedFor, String id) {
            if (blocked || loading || busy() || awaitingRegistration()
                    || !DownloadCommandPolicy.current(issuedFor, operation)) return null;
            for (Job job : jobs) if (job.id.equals(id) && job.webRetry()) return job;
            return null;
        }
        public boolean awaitingRegistration() {
            for (Job job : jobs) if (job.path != null && !job.registered) return true;
            return false;
        }
        public boolean protectedIdle() { return !busy() && (phase == Phase.PAUSED || hasUncommittedWork()); }
        public boolean deferResolve() { return loading || blocked || awaitingRegistration() || DownloadCommandPolicy.deferResolve(phase) || protectedIdle(); }
    }
    private static final String OPERATION = "operation";
    private static State state = new State();
    private static YtDlpStorage storage;
    private static final Set<Listener> listeners = new LinkedHashSet<>();
    private static final ExecutorService journal = Executors.newSingleThreadExecutor();
    private static int outstanding;
    private static boolean restored;
    private static int liveServices;
    static State state() { return state; }
    public static State snapshot() { return new State(state); }
    public static void listen(Listener value) { listeners.add(value); }
    public static void unlisten(Listener value) { listeners.remove(value); }
    private static void changed() {
        for (Listener listener : new ArrayList<>(listeners)) listener.changed();
    }
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile Thread runningThread;
    private volatile String stopReason;
    private volatile String processId;
    private volatile boolean processing;
    private Phase activeOperation;
    private Job candidate;
    private List<Job> activeDownloads = Collections.emptyList();
    private Set<String> discardLocal = Collections.emptySet();
    private PowerManager.WakeLock wakeLock;
    private static final String CHANNEL = "ytdlp_download";
    private static final int NOTIFICATION = 3107;
    private long lastNotification;

    static boolean unused() {
        return storage == null && !restored && liveServices == 0 && listeners.isEmpty() && outstanding == 0 && !state.busy() && state.jobs.isEmpty();
    }

    // Bind once, before any activity or service has restored a batch. No externally supplied root.
    static void bindIsolatedStorage(YtDlpStorage next) {
        if (Looper.myLooper() != Looper.getMainLooper() || next == null || !next.isolated() || !unused())
            throw new IllegalStateException("Download session already in use");
        state = new State();
        storage = next;
    }

    static void requireOwner(YtDlpStorage owner) {
        if (Looper.myLooper() != Looper.getMainLooper() || owner == null || storage != owner || !owner.isolated())
            throw new IllegalStateException("Not the bound download session");
    }

    // Activity.finish() and stopSelf() both return before their last lifecycle callbacks.
    // Check and release together on the main thread. Never detach an in-use storage root.
    static boolean releaseWhenIdle(YtDlpStorage owner) {
        requireOwner(owner);
        if (liveServices != 0 || !listeners.isEmpty() || outstanding != 0 || state.busy()) return false;
        state = new State();
        storage = null;
        retired.clear();
        restored = false;
        return true;
    }

    public static File outputDirectory(Context context) {
        restore(context);
        return state.directory.isEmpty() ? storage.output() : new File(state.directory);
    }

    public static Intent command(Context context, String action) {
        return command(context, action, state.operation);
    }

    public static Intent command(Context context, String action, String operation) {
        return new Intent(context, YtDlpDownloadService.class).setAction(action)
                .putExtra(OPERATION, operation);
    }

    public static Intent confirmedCancel(Context context, String operation, ArrayList<String> localIds) {
        return command(context, CANCEL, operation).putStringArrayListExtra(DISCARD_LOCAL, localIds);
    }

    public static Intent resolvePage(Context context, String operation, String id, String url) {
        return resolvePage(context, operation, id, url, false);
    }

    public static Intent resolvePage(Context context, String operation, String id, String url, boolean discardCurrent) {
        return command(context, FROM_PAGE, operation).putExtra(PAGE_JOB, id).putExtra(PAGE_URL, url)
                .putExtra(DISCARD_CURRENT, discardCurrent);
    }

    public static void rememberDraft(String input) {
        state.draft = input;
        try {
            storage.writeDraft(input);
            state.draftWriteFailed = false;
        } catch (IOException | RuntimeException error) {
            state.draftWriteFailed = true;
        }
    }

    public static void restore(Context context) {
        if (restored) return;
        if (storage == null) storage = new YtDlpStorage(context);
        restored = true;
        state.loading = true;
        outstanding++;
        Handler handler = new Handler(Looper.getMainLooper());
        journal.execute(() -> {
            State loaded = YtDlpJournal.read(storage);
            handler.post(() -> {
                outstanding--;
                state = loaded;
                if (!state.blocked) {
                    for (Job job : state.jobs) if (job.path != null && job.work != null && !job.moved && !job.inaccessible) retireCompleted(job);
                    if (!retired.isEmpty()) persist();
                }
                changed();
            });
        });
    }

    /** Apply the background verification only to the exact registration that was inspected. */
    public static void reportChangedOutput(String operation, Job inspected) {
        if (inspected == null || inspected.path == null || !inspected.verifiedReceipt()
                || !DownloadCommandPolicy.current(operation, state.operation)) return;
        for (Job job : state.jobs) {
            if (!job.id.equals(inspected.id) || !inspected.path.equals(job.path)
                    || !inspected.digest.equals(job.digest) || inspected.bytes != job.bytes) continue;
            job.error = CHANGED_OUTPUT;
            job.moved = true;
            if (!state.busy()) state.message = state.summary(state.phase == Phase.READY);
            persist();
            changed();
            return;
        }
    }

    public static void refreshFiles() {
        if (state.loading || state.busy() || state.jobs.isEmpty()) return;
        State scan = snapshot();
        Handler handler = new Handler(Looper.getMainLooper());
        outstanding++;
        journal.execute(() -> {
            for (Job job : scan.jobs) job.checkFile();
            handler.post(() -> {
                outstanding--;
                if (!state.operation.equals(scan.operation)) return;
                boolean updated = false;
                for (int i = 0; i < scan.jobs.size(); i++) {
                    Job before = state.jobs.get(i), after = scan.jobs.get(i);
                    if (before.contentChanged() && !after.contentChanged()) continue;
                    if (before.moved == after.moved && before.inaccessible == after.inaccessible) continue;
                    before.moved = after.moved;
                    before.inaccessible = after.inaccessible;
                    updated = true;
                }
                if (updated) {
                    state.message = state.summary(state.phase == Phase.READY);
                    state.revision++;
                    changed();
                }
            });
        });
    }

    public static void select(String operation, String id, boolean checked, YtDlpMedia.Choice choice) {
        if (!editable(operation)) return;
        for (Job job : state.jobs) {
            if (!job.id.equals(id) || job.path != null || !job.local && job.media == null) continue;
            if (job.local && choice != null) return;
            if (choice != null) {
                if (!(choice.audioOnly ? job.media.audios : job.media.videos).contains(choice)) return;
                // Never resume bytes for an old format. Its temporary data is retired only after the edit commits.
                if (job.attempted && (job.choice == null || !job.choice.sameFormat(choice) || job.needsFreshSelection())) {
                    retire(job);
                    job.work = storage.newWork();
                    job.attempted = false;
                }
                job.choice = choice;
                job.requested = choice;
                job.error = "";
            }
            job.checked = checked;
            state.message = state.summary(state.phase == Phase.READY);
            saveEdit();
            return;
        }
    }

    public static void returnToOriginal(String operation, String id) {
        returnToOriginal(operation, id, false);
    }

    public static void returnToOriginal(String operation, String id, boolean discardCurrent) {
        if (!editable(operation)) return;
        for (int index = 0; index < state.jobs.size(); index++) {
            Job job = state.jobs.get(index);
            if (!job.id.equals(id) || !job.canReturn()) continue;
            if (!job.hasOriginalCheckpoint() || job.hasCheckpoint() && !discardCurrent) return;
            job.previous.directory = state.directory;
            state.jobs.set(index, job.previous);
            retire(job);
            rebuildInput(state);
            state.phase = state.hasUncommittedWork() ? Phase.PAUSED : Phase.READY;
            state.message = "已返回原任务，原选择和断点已保留";
            saveEdit();
            return;
        }
    }

    public static void retryJournal(String operation) {
        if (editable(operation) && state.writeFailed) persist();
    }

    public static boolean chooseDirectory(String operation, File directory) {
        if (!editable(operation) || !storage.allowed(directory)) return false;
        state.directory = directory.getAbsolutePath();
        if (state.warning.startsWith("保存目录不可用")) state.warning = "";
        for (Job job : state.jobs) if (job.path == null) {
            job.directory = state.directory;
            if (job.previous != null) job.previous.directory = state.directory;
        }
        saveEdit();
        return true;
    }

    private static boolean editable(String operation) {
        return !state.loading && !state.blocked && !state.busy()
                && DownloadCommandPolicy.current(operation, state.operation);
    }

    private static void saveEdit() {
        state.operation = UUID.randomUUID().toString();
        persist();
        changed();
    }
    @Override public void onCreate() {
        super.onCreate(); liveServices++; restore(this);
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "视频下载", NotificationManager.IMPORTANCE_LOW));
    }
    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) { if (!state.busy()) stopSelfResult(startId); return START_NOT_STICKY; }
        String action = intent.getAction();
        if (state.loading || state.blocked) {
            if (!PAUSE.equals(action) && !CANCEL.equals(action)) {
                startForeground(NOTIFICATION, notification());
                stopForeground(true);
            }
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        if (CANCEL.equals(action) || PAUSE.equals(action)) {
            DownloadCommandPolicy.Stop stop = DownloadCommandPolicy.stop(state.protectedIdle() ? Phase.PAUSED : state.phase, PAUSE.equals(action),
                    intent.getStringExtra(OPERATION), state.operation);
            if (stop == DownloadCommandPolicy.Stop.IGNORE) {
                if (!state.busy()) stopSelfResult(startId);
                return START_NOT_STICKY;
            }
            ArrayList<String> approved = intent.getStringArrayListExtra(DISCARD_LOCAL);
            discardLocal = approved == null ? Collections.emptySet() : new HashSet<>(approved);
            if (stop != DownloadCommandPolicy.Stop.CANCEL_PAUSED) {
                stopReason = action; state.phase = Phase.STOPPING;
                state.message = PAUSE.equals(action)
                        ? (processing ? "当前阶段结束后暂停…" : "正在暂停…") : "正在取消…";
                publish();
                if (processing && PAUSE.equals(action)) return START_NOT_STICKY;
                final String id = processId;
                Thread thread = runningThread; if (thread != null) thread.interrupt();
                if (id != null) new Thread(() -> YoutubeDL.getInstance().destroyProcessById(id), "yt-dlp-stop").start();
            } else {
                ArrayList<Job> checked = new ArrayList<>();
                for (Job job : state.jobs) if (job.selectedForDiscard()) checked.add(job);
                cancelDownloads(checked);
                completedOperation();
            }
            return START_NOT_STICKY;
        }
        // A share may race a pause. Reject replacement here too, even if the UI saw an older phase.
        boolean current = DownloadCommandPolicy.current(intent.getStringExtra(OPERATION), state.operation);
        if (!current || state.busy() || state.awaitingRegistration() || (state.protectedIdle() && !DOWNLOAD.equals(action) && !RETRY_RESOLVE.equals(action) && !UPDATE.equals(action) && !FROM_PAGE.equals(action))) {
            if (!state.busy()) startForeground(NOTIFICATION, notification());
            if (current && (RESOLVE.equals(action) || APPEND.equals(action))) {
                String input = intent.getStringExtra("url");
                if (input != null && !input.trim().isEmpty()) {
                    rememberDraft(input);
                    publish();
                }
            }
            if (!state.busy()) {
                stopForeground(true);
                stopSelfResult(startId);
            }
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION, notification());
        final List<Job> jobs = new ArrayList<>();
        candidate = null;
        if (FROM_PAGE.equals(action)) {
            Job old = state.pageTarget(intent.getStringExtra(OPERATION), intent.getStringExtra(PAGE_JOB));
            if (old == null) { finishForeground(); return START_NOT_STICKY; }
            if (old.hasTwoCheckpoints() && !intent.getBooleanExtra(DISCARD_CURRENT, false)) {
                state.message = "原任务和当前任务都有断点，请先确认要放弃的断点";
                publish(); finishForeground(); return START_NOT_STICKY;
            }
            String page;
            try { page = YtDlpMedia.normalizeUrl(intent.getStringExtra(PAGE_URL)); }
            catch (IllegalArgumentException invalid) {
                state.message = "返回的页面地址无效，已保留原任务";
                publish(); finishForeground(); return START_NOT_STICKY;
            }
            for (Job other : state.jobs) if (old != other && other.path == null && page.equals(other.url)) {
                state.message = "此页面已在本批中，未替换原任务";
                publish(); finishForeground(); return START_NOT_STICKY;
            }
            Job replacement = new Job(page, storage.newWork());
            replacement.id = old.id;
            replacement.checked = old.checked;
            replacement.attempts = old.attempts;
            replacement.directory = old.directory;
            replacement.requested = old.requested != null ? old.requested : old.choice;
            // The live batch and its checkpoint keep the original item until resolution succeeds.
            replacement.previous = old;
            candidate = replacement;
            jobs.add(replacement);
            state.phase = Phase.RESOLVING;
            state.message = "正在重新解析此页面…";
        } else if (RETRY_RESOLVE.equals(action)) {
            for (Job job : state.jobs) if (job.retryable()) {
                if (job.work == null) job.work = storage.newWork();
                jobs.add(job);
            }
            if (jobs.isEmpty()) { finishForeground(); return START_NOT_STICKY; }
            state.phase = Phase.RESOLVING; state.message = "正在重试未完成条目…";
        } else if (RESOLVE.equals(action) || APPEND.equals(action)) {
            List<String> urls;
            try { urls = YtDlpMedia.normalizeUrls(intent.getStringExtra("url")); }
            catch (Exception error) { fail(error); return START_NOT_STICKY; }
            boolean append = APPEND.equals(action);
            for (String url : urls) {
                boolean active = false;
                if (append) for (Job job : state.jobs)
                    if (job.path == null && job.url.equals(url)) { active = true; break; }
                if (!active) {
                    Job job = new Job(url, storage.newWork());
                    job.directory = state.directory;
                    jobs.add(job);
                }
            }
            if (jobs.isEmpty() || append && jobs.size() + state.jobs.size() > 20) {
                state.message = jobs.isEmpty() ? "链接已在本批中" : "每批最多 20 条，请分批添加";
                publish(); finishForeground(); return START_NOT_STICKY;
            }
            if (!append) {
                clean(state.jobs);
                state.jobs.clear();
                state.batch = UUID.randomUUID().toString();
            }
            state.jobs.addAll(jobs);
            rebuildInput(state);
            state.phase = Phase.RESOLVING; state.message = "正在逐个解析链接…";
        } else if (DOWNLOAD.equals(action)) {
            for (Job job : state.jobs) if (job.pending()) {
                job.attempted = true;
                if (job.work == null) job.work = storage.newWork();
                jobs.add(job);
            }
            if (jobs.isEmpty()) {
                state.message = getString(R.string.download_paused_no_choice);
                publish(); finishForeground();
                return START_NOT_STICKY;
            }
            state.phase = Phase.DOWNLOADING;
            state.message = "正在检查保存目录…";
        } else if (UPDATE.equals(action)) {
            state.phase = Phase.UPDATING; state.message = "正在更新下载引擎…";
        } else { finishForeground(); return START_NOT_STICKY; }
        state.operation = UUID.randomUUID().toString();
        stopReason = null; state.progress = -1; state.transfer = null;
        final Phase operation = state.phase;
        activeOperation = operation;
        activeDownloads = operation == Phase.DOWNLOADING ? jobs : Collections.emptyList();
        for (Job job : jobs) job.attempts++;
        wakeLock = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CleanRecovery:yt-dlp");
        wakeLock.acquire(6 * 60 * 60 * 1000L);
        final String submitted = intent.getStringExtra("url");
        persist(() -> {
            if (finishStopped()) return;
            if (worker.isShutdown()) { fail(new IOException("任务已中断，请重试")); return; }
            if (submitted != null && submitted.equals(state.draft)) { rememberDraft(""); publish(); }
            worker.execute(() -> run(operation, jobs));
        }, () -> {
            state.phase = Phase.ERROR;
            state.message = "未能记录本批任务，未启动传输。请检查存储空间后重试";
            state.operation = UUID.randomUUID().toString();
            publish(); finishForeground();
        });
        publish();
        return START_NOT_STICKY;
    }
    private static void rebuildInput(State state) {
        StringBuilder all = new StringBuilder();
        for (Job job : state.jobs) {
            if (all.length() != 0) all.append('\n');
            all.append(job.url);
        }
        state.url = all.toString();
    }

    private void run(Phase operation, List<Job> jobs) {
        runningThread = Thread.currentThread();
        try {
            checkStopped();
            if (operation == Phase.UPDATING) {
                boolean changed = YtDlpEngine.updateIfNeeded(storage.context);
                main.post(() -> {
                    if (finishStopped()) return;
                    state.phase = state.hasUncommittedWork() ? Phase.PAUSED : state.jobs.isEmpty() ? Phase.IDLE : Phase.READY;
                    state.message = changed ? "下载引擎已更新，请按需重新解析" : "下载引擎已是最新版本";
                    completedOperation();
                });
                return;
            }
            boolean engineReady = false;
            for (int index = 0; index < jobs.size(); index++) {
                Job job = jobs.get(index);
                final File jobWork = job.work;
                checkStopped();
                if (!storage.owns(jobWork)) throw new IOException("暂存目录异常，请检查应用存储空间");
                if (!job.local && !engineReady) {
                    try { YtDlpEngine.init(storage.context); engineReady = true; }
                    catch (Exception | LinkageError failure) {
                        throw new IOException("下载引擎启动失败，请检查可用空间或更新引擎：" + errorText(failure));
                    }
                }
                String id = UUID.randomUUID().toString();
                processId = id;
                final String prefix = "(" + (index + 1) + "/" + jobs.size() + ") ";
                stage(operation, prefix + (operation == Phase.RESOLVING ? "正在解析…" : "检查保存目录…"));
                try {
                    if (operation == Phase.RESOLVING) {
                        YtDlpMedia media = YtDlpEngine.resolve(storage.context, job.url, jobWork, id);
                        main.post(() -> {
                            job.resolved(media);
                            if (job != candidate) { persist(); publish(); }
                        });
                    } else {
                        transfer(job, jobWork, id, prefix);
                    }
                } catch (LinkageError engine) {
                    throw new IOException("下载引擎不可用，请更新引擎或检查安装包");
                } catch (Exception error) {
                    checkStopped();
                    String detail = errorText(error);
                    main.post(() -> {
                        job.error = job.local ? "成品已暂存，请检查目录后重试保存 · " + detail : detail;
                        if (job != candidate) { persist(); publish(); }
                    });
                } finally {
                    processing = false;
                    processId = null;
                }
            }
            // Drain item registrations before enabling the next command or announcing completion.
            main.post(() -> journal.execute(() -> main.post(() -> {
                if (finishStopped()) return;
                if (candidate != null) { finishCandidate(); return; }
                state.phase = operation == Phase.RESOLVING ? Phase.READY : Phase.COMPLETE;
                state.message = state.summary(operation == Phase.RESOLVING);
                state.progress = -1;
                state.transfer = null;
                completedOperation();
            })));
        } catch (Exception | LinkageError error) {
            main.post(() -> { if (!finishStopped()) fail(error); });
        } finally { runningThread = null; Thread.interrupted(); }
    }

    private void finishCandidate() {
        Job next = candidate;
        int index = state.jobs.indexOf(next.previous);
        if (next.media == null || index < 0) {
            state.phase = state.hasUncommittedWork() ? Phase.PAUSED : Phase.READY;
            state.message = "页面解析失败，已保留原任务 · " + next.error;
            completedOperation();
            return;
        }
        Job old = next.previous;
        // A browser handoff keeps the original checkpoint. Replacing an intermediate checkpoint
        // requires explicit consent, and only the successful journal commit retires that work.
        Job retained = old.hasOriginalCheckpoint() ? old.previous : old.hasCheckpoint() ? old : null;
        next.previous = retained == null ? null : new Job(retained);
        if (next.previous != null) next.previous.previous = null;
        State committed = snapshot();
        committed.jobs.set(index, next);
        rebuildInput(committed);
        committed.phase = Phase.READY;
        committed.message = committed.summary(true);
        // A cancellation before this point keeps the original. No new attempt can start mid-commit.
        state.phase = Phase.STOPPING;
        state.message = "正在保存新页面的解析结果…";
        publish();
        writeSnapshot(committed, () -> {
            state.jobs.set(index, next);
            if (old != retained) retire(old);
            state.url = committed.url;
            state.phase = committed.phase;
            state.message = committed.message;
            candidate = null;
            completedOperation();
        }, () -> {
            state.phase = state.hasUncommittedWork() ? Phase.PAUSED : Phase.READY;
            state.message = "新页面记录未保存，已返回原任务";
            retire(next);
            candidate = null;
            state.operation = UUID.randomUUID().toString();
            publish(); finishForeground();
        });
    }

    private void stage(Phase expected, String message) {
        main.post(() -> {
            if (state.phase != expected) return;
            state.message = message;
            state.transfer = null;
            state.progress = -1;
            publish();
        });
    }

    private void transfer(Job job, File work, String id, String prefix) throws Exception {
        File destination = new File(job.directory);
        if (!storage.allowed(destination)) throw new IOException("保存目录不可用，请更换目录");
        YtDlpDelivery delivery = YtDlpDelivery.open(work);
        if (delivery == null) {
            if (job.local) throw new IOException("请核对应用内已处理的文件");
            if (job.choice.selector.endsWith("+bestaudio") && job.choice.companion() == null && work.exists()) {
                String[] old = work.list((dir, name) -> !"cookies.txt".equals(name));
                if (old == null || old.length != 0) throw new IOException(UNBOUND_TRACK);
            }
            YtDlpSpace space = new YtDlpSpace(storage.context, work, YtDlpDelivery.directory(destination), job.media, job.choice);
            stage(Phase.DOWNLOADING, prefix + (job.choice.incompleteSize ? "大小未知，下载时检查可用空间…" : "正在连接…"));
            long[] last = {0, 0};
            java.util.concurrent.atomic.AtomicReference<IOException> shortage = new java.util.concurrent.atomic.AtomicReference<>();
            YtDlpEngine.Progress monitor = (percent, eta, line) -> {
                if (!id.equals(processId) || line == null || shortage.get() != null) return;
                boolean merge = line.startsWith("[Merger]") || line.startsWith("[ExtractAudio]");
                YtDlpTransferProgress transfer = YtDlpTransferProgress.parse(line);
                long now = SystemClock.elapsedRealtime();
                if (merge || transfer != null && (now - last[1] >= 500 || transfer.percent() == 100)) {
                    last[1] = now;
                    try {
                        space.progress(transfer);
                    } catch (IOException insufficient) {
                        // Stop only this engine process. This is a retryable failure, not a batch cancellation.
                        if (shortage.compareAndSet(null, insufficient)) {
                            new Thread(() -> YoutubeDL.getInstance().destroyProcessById(id), "yt-dlp-space").start();
                        }
                        return;
                    }
                }
                if (merge) {
                    processing = true;
                    stage(Phase.DOWNLOADING, prefix + "合并并处理音视频…");
                    return;
                }
                if (transfer == null || processing) return;
                if (now - last[0] < 160 && transfer.percent() != 100) return;
                last[0] = now;
                main.post(() -> {
                    if (state.phase != Phase.DOWNLOADING || !id.equals(processId)) return;
                    state.transfer = transfer;
                    state.progress = Math.min(99, transfer.percent());
                    state.message = prefix + (transfer.audio ? "下载音轨…" : "下载视频轨…");
                    for (Listener listener : new ArrayList<>(listeners))
                        listener.progress(state.operation, state.message, state.progress, transfer);
                    notifyProgress();
                });
            };
            File source;
            try {
                source = YtDlpEngine.download(storage.context, job.url, job.choice, work, id, monitor);
            } catch (Exception failure) {
                if (shortage.get() != null) throw shortage.get();
                throw failure;
            }
            processing = true;
            delivery = YtDlpDelivery.prepare(work, source);
            main.post(() -> { job.local = true; job.error = ""; persist(); publish(); });
        }
        checkStopped();
        processing = true;
        stage(Phase.DOWNLOADING, prefix + "核验并保存文件…");
        File saved = delivery.publish(destination);
        long bytes = saved.length();
        String digest = delivery.digest();
        main.post(() -> {
            job.path = saved.getAbsolutePath();
            job.digest = digest;
            job.bytes = bytes;
            job.error = "";
            job.local = false;
            retireCompleted(job);
            persist(); publish();
        });
        if (!storage.isolated()) {
            try { MediaScannerConnection.scanFile(this, new String[]{saved.getAbsolutePath()}, null, null); }
            catch (RuntimeException ignored) { /* A confirmed file does not depend on indexing. */ }
        }
    }

    private void checkStopped() throws InterruptedException {
        if (stopReason != null || Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }
    private boolean finishStopped() {
        if (stopReason == null) return false;
        boolean paused = PAUSE.equals(stopReason);
        if (activeOperation != Phase.DOWNLOADING) {
            state.phase = state.hasUncommittedWork() ? Phase.PAUSED : state.jobs.isEmpty() ? Phase.IDLE : Phase.READY;
            state.message = activeOperation == Phase.UPDATING ? "已停止更新，现有任务已保留" : "解析已中断，未完成的链接可继续解析";
        } else if (paused) {
            // A pause may arrive after the last save callback but before the batch callback.
            state.phase = DownloadCommandPolicy.afterPause(state.hasUncommittedWork());
            state.message = state.phase == Phase.PAUSED ? "已暂停，可继续本批下载" : "本批下载结束";
        } else {
            cancelDownloads(activeDownloads);
        }
        completedOperation(); return true;
    }
    private static String errorText(Throwable error) {
        String detail = error.getMessage(); if (detail == null || detail.isEmpty()) detail = error.getClass().getSimpleName();
        detail = detail.replaceAll("https?://\\S+", "[链接]");
        int at = detail.lastIndexOf("ERROR:"); if (at >= 0) detail = detail.substring(at + 6).trim();
        detail = publicLinkMessage(detail);
        String normalized = detail.toLowerCase(Locale.ROOT);
        if (normalized.contains("requested format") || normalized.contains("no video formats"))
            return "此格式已失效，请重新解析并选择可用格式";
        if (normalized.contains("no space left")) return "存储空间不足，请释放空间后重试";
        if (normalized.contains("protocol not found") || normalized.contains("protocol not on whitelist")
                || normalized.contains("https protocol not found"))
            return "此来源需要额外的媒体传输协议，请改选网页中的普通视频或原始文件";
        return detail.substring(0, Math.min(detail.length(), 1000));
    }
    static String publicLinkMessage(String detail) {
        String text = detail.toLowerCase(Locale.ROOT);
        if (text.contains("drm protected") || text.contains("drm-protected") || text.contains("protected by drm"))
            return "此视频受 DRM 保护，无法下载";
        if (text.contains("http error 429") || text.contains("too many requests"))
            return "访问过于频繁，请稍后重试";
        if (text.contains("network is unreachable") || text.contains("timed out") || text.contains("timeout")
                || text.contains("failed to resolve") || text.contains("connection refused")
                || text.contains("connection reset") || text.contains("name resolution"))
            return "网络连接失败，可重试或在浏览器中检查页面";
        if (text.contains("http error 403") || text.contains("403 forbidden"))
            return "网站拒绝了访问请求（403），可在浏览器中查看原页面";
        if (text.contains("cookie") || text.contains("sign in") || text.contains("log in")
                || text.contains("captcha") || text.contains("confirm you're not a bot")
                || text.contains("login") || text.contains("登录") || text.contains("浏览器会话")
                || text.contains("http error 401") || text.contains("http error 412") || text.contains("http 412")) {
            return "站点要求验证。可在浏览器中查看公开链接，下载不会使用浏览器登录状态";
        }
        if (text.contains("unsupported url") || text.contains("no suitable extractor"))
            return "暂不支持此页面，可在浏览器中选择页面视频";
        return detail;
    }
    private void fail(Throwable error) { state.message = (state.phase == Phase.UPDATING ? "引擎更新失败 · " : "") + errorText(error); state.phase = Phase.ERROR; completedOperation(); }
    private static final Set<File> retired = new LinkedHashSet<>();
    private void cancelDownloads(List<Job> requested) {
        List<Job> selected = new ArrayList<>();
        boolean keptLocal = false;
        for (Job job : requested) {
            if (!job.selectedForDiscard()) continue;
            if (job.local && !discardLocal.contains(job.id)) keptLocal = true;
            else selected.add(job);
        }
        discardLocal = Collections.emptySet();
        boolean restoredPrevious = false;
        for (Job job : selected) {
            if (!job.hasOriginalCheckpoint()) continue;
            int index = state.jobs.indexOf(job);
            if (index >= 0) {
                job.previous.directory = state.directory;
                state.jobs.set(index, job.previous);
                restoredPrevious = true;
            }
        }
        clean(selected);
        if (restoredPrevious) rebuildInput(state);
        state.phase = state.hasUncommittedWork() ? Phase.PAUSED : Phase.IDLE;
        if (state.phase == Phase.IDLE) for (Job job : state.jobs) {
            if (!selected.contains(job) && job.path == null) { state.phase = Phase.READY; break; }
        }
        state.message = restoredPrevious ? "已取消当前任务，原任务和断点已恢复"
                : keptLocal ? "已停止下载，尚未确认放弃的成品已保留"
                : selected.isEmpty() ? "请先勾选需要取消的条目" : "已取消所选任务，未勾选的条目和已保存文件均保留";
    }

    private void clean(List<Job> selected) {
        for (Job job : selected) {
            retire(job);
            if (job.path == null) {
                job.media = null;
                job.choice = job.requested = null;
                job.local = job.attempted = false;
                job.error = "";
            }
        }
    }

    private static void retireCompleted(Job job) {
        Job original = job.previous;
        if (job.path != null && original != null && original.id.equals(job.id)
                && original.hasCheckpoint() && !original.work.equals(job.work)) {
            retire(original);
            job.previous = null;
        }
        retire(job);
    }

    private static void retire(Job job) {
        if (job.work != null) retired.add(job.work);
        job.work = null;
    }

    private void completedOperation() {
        if (candidate != null) { retire(candidate); candidate = null; }
        state.operation = UUID.randomUUID().toString();
        persist(); publish(); finishForeground();
        if (state.phase == Phase.COMPLETE && !state.awaitingRegistration() && !storage.isolated()) {
            Notification notice = new NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_download)
                    .setContentTitle("本批下载结束").setContentText(state.message).setAutoCancel(true).setContentIntent(openIntent()).build();
            try { getSystemService(NotificationManager.class).notify(NOTIFICATION + 1, notice); } catch (SecurityException ignored) { }
        }
    }
    private static void persist() { persist(null, null); }

    private static void persist(Runnable committed, Runnable failed) {
        state.revision++;
        writeSnapshot(snapshot(), committed, failed);
    }

    private static void writeSnapshot(State copy, Runnable committed, Runnable failed) {
        Set<File> stale = new LinkedHashSet<>(retired);
        Handler handler = new Handler(Looper.getMainLooper());
        outstanding++;
        journal.execute(() -> {
            boolean written;
            try {
                YtDlpJournal.write(storage, copy);
                written = true;
            } catch (Exception error) { written = false; }
            if (written) for (File file : stale) storage.clean(file);
            final boolean success = written;
            handler.post(() -> {
                outstanding--;
                if (success) retired.removeAll(stale);
                boolean notify = state.writeFailed == success;
                if (success && copy.awaitingRegistration()) {
                    for (Job published : copy.jobs) {
                        if (published.path == null || published.registered) continue;
                        for (Job job : state.jobs) {
                            if (job.id.equals(published.id) && published.path.equals(job.path) && !job.registered) {
                                job.registered = true;
                                notify = true;
                                state.revision++;
                            }
                        }
                    }
                }
                state.writeFailed = !success;
                if (success && committed != null) committed.run();
                else if (!success && failed != null) failed.run();
                if (notify) changed();
            });
        });
    }
    private void finishForeground() { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); stopForeground(true); stopSelf(); }
    private void publish() {
        changed();
        notifyProgress();
    }
    private void notifyProgress() {
        if (state.busy() && SystemClock.elapsedRealtime() - lastNotification > 1000) {
            lastNotification = SystemClock.elapsedRealtime();
            try { getSystemService(NotificationManager.class).notify(NOTIFICATION, notification()); }
            catch (SecurityException ignored) { /* Keep in-app progress available without notifications. */ }
        }
    }
    private PendingIntent openIntent() { return PendingIntent.getActivity(this, 0, new Intent(this, UniversalDownloadActivity.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT); }
    private Notification notification() {
        // Extras are ignored for PendingIntent identity. Keep a stale notification tied to its operation.
        boolean canPause = state.phase == Phase.DOWNLOADING;
        Intent cancelIntent = command(this, canPause ? PAUSE : CANCEL).setData(android.net.Uri.fromParts("download", state.operation, null));
        PendingIntent cancel = PendingIntent.getService(this, 1, cancelIntent, PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_download).setContentTitle("视频下载")
                .setContentText(state.message).setContentIntent(openIntent()).setOngoing(true).setOnlyAlertOnce(true)
                .setProgress(100, Math.max(0, state.progress), state.progress < 0).addAction(0, canPause ? "暂停" : "取消", cancel).build();
    }
    @Override public void onTimeout(int startId, int fgsType) {
        if (state.busy() && stopReason == null) {
            stopReason = PAUSE;
            state.phase = Phase.STOPPING;
            state.message = "后台任务已超时，正在保留进度…";
            publish();
            Thread thread = runningThread;
            if (thread != null) thread.interrupt();
            String id = processId;
            if (id != null) new Thread(() -> YoutubeDL.getInstance().destroyProcessById(id), "yt-dlp-timeout").start();
        }
        finishForeground();
    }
    @Override public void onDestroy() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        worker.shutdown();
        super.onDestroy();
        liveServices--;
    }
}
