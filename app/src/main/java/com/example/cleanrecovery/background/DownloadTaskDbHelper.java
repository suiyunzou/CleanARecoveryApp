package com.example.cleanrecovery.background;

import android.app.DownloadManager;
import android.content.ContentValues;
import java.io.File;
import android.database.DatabaseUtils;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Local queue and system download history. Reading history never launches a network request. */
public final class DownloadTaskDbHelper extends SQLiteOpenHelper {

    private static final String TAG = "DownloadTaskDb";
    private static final String DB_NAME = "download_tasks.db";
    private static final int DB_VERSION = 4;
    private static final String TABLE = "tasks";

    // 列名
    static final String COL_ID = "id";
    static final String COL_URL = "url";
    static final String COL_MIME = "mime_type";
    static final String COL_PAGE_URL = "page_url";
    static final String COL_PAGE_TITLE = "page_title";
    static final String COL_PRIORITY = "priority";
    static final String COL_RETRY = "retry_count";
    static final String COL_STATUS = "status";
    static final String COL_ERROR = "error_message";
    static final String COL_RESULT_PATH = "result_path";
    static final String COL_FILE_HASH = "file_hash";
    static final String COL_FILE_SIZE = "file_size";
    static final String COL_CREATED_AT = "created_at";
    // v2：下载页展示用（嗅探下载联动）
    static final String COL_FILE_NAME = "file_name";
    static final String COL_CATEGORY = "category";
    static final String COL_DOWNLOADED = "downloaded";
    static final String COL_TOTAL_SIZE = "total_size";
    // v3：用户发起下载时的请求头快照。
    static final String COL_REQUEST_HEADERS = "request_headers";
    static final String COL_RAW_RESOURCE = "raw_resource";

    private static final String DIRECTORY = "directory", CHECKPOINT = "checkpoint", SYSTEM = "system_id";
    private static final String HLS_CHOICE = "legacy-hls-choice";
    private static final String RESUMABLE = "(checkpoint IS NULL OR checkpoint <> '" + HLS_CHOICE + "')";
    private static final String ACTIVE = "status IN ('RUNNING','PENDING')";
    private final Context context;
    private static volatile DownloadTaskDbHelper sInstance;

    /** 进程级单例（浏览器多处共用，避免多句柄写竞争）。 */
    public static DownloadTaskDbHelper getInstance(Context context) {
        if (sInstance == null) {
            synchronized (DownloadTaskDbHelper.class) {
                if (sInstance == null) {
                    DownloadTaskDbHelper opened = new DownloadTaskDbHelper(context.getApplicationContext());
                    opened.pauseInterrupted();
                    sInstance = opened;
                }
            }
        }
        return sInstance;
    }

    public DownloadTaskDbHelper(@Nullable Context context) {
        super(context, DB_NAME, null, DB_VERSION);
        this.context = context;
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + TABLE + " (" +
                COL_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, " +
                COL_URL + " TEXT NOT NULL, " +
                COL_MIME + " TEXT, " +
                COL_PAGE_URL + " TEXT, " +
                COL_PAGE_TITLE + " TEXT, " +
                COL_PRIORITY + " INTEGER DEFAULT 0, " +
                COL_RETRY + " INTEGER DEFAULT 0, " +
                COL_STATUS + " TEXT NOT NULL DEFAULT 'PENDING', " +
                COL_ERROR + " TEXT, " +
                COL_RESULT_PATH + " TEXT, " +
                COL_FILE_HASH + " TEXT, " +
                COL_FILE_SIZE + " INTEGER DEFAULT 0, " +
                COL_CREATED_AT + " INTEGER NOT NULL, " +
                COL_FILE_NAME + " TEXT, " +
                COL_CATEGORY + " TEXT, " +
                COL_DOWNLOADED + " INTEGER DEFAULT 0, " +
                COL_TOTAL_SIZE + " INTEGER DEFAULT 0, " +
                COL_REQUEST_HEADERS + " TEXT NOT NULL DEFAULT '{}', " +
                COL_RAW_RESOURCE + " INTEGER NOT NULL DEFAULT 0, " +
                DIRECTORY + " TEXT, " + CHECKPOINT + " TEXT, " + SYSTEM + " INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX idx_tasks_url ON tasks(url,status)");
        // 按状态查询的索引
        db.execSQL("CREATE INDEX idx_tasks_status ON " + TABLE + "(" + COL_STATUS + ")");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion >= 4) return;
        // SQLiteOpenHelper wraps this entire copy in one transaction. Keep every ID and legacy field.
        String columns = "id,url,mime_type,page_url,page_title,priority,retry_count,status,error_message,"
                + "result_path,file_hash,file_size,created_at";
        if (oldVersion >= 2) columns += ",file_name,category,downloaded,total_size";
        if (oldVersion >= 3) columns += ",request_headers,raw_resource";
        db.execSQL("ALTER TABLE tasks RENAME TO tasks_before_v4");
        db.execSQL("DROP INDEX IF EXISTS idx_tasks_status");
        onCreate(db);
        db.execSQL("INSERT INTO tasks (" + columns + ") SELECT " + columns + " FROM tasks_before_v4");
        if (DatabaseUtils.queryNumEntries(db, TABLE) != DatabaseUtils.queryNumEntries(db, "tasks_before_v4"))
            throw new IllegalStateException("Download history migration was incomplete");
        if (oldVersion == 3) {
            // Legacy sniffed links were sent to downloadSmart. The URL, including query and fragment
            // handling, must select the same HLS branch as that implementation. Never auto-save a playlist.
            String sniffed = "raw_resource=0 AND category IS NOT NULL AND file_name IS NOT NULL "
                    + "AND page_title='' AND page_url IS NULL AND priority=0";
            try (Cursor rows = db.query(TABLE, new String[]{COL_ID, COL_URL, COL_STATUS}, sniffed,
                    null, null, null, "id ASC")) {
                while (rows.moveToNext()) {
                    ContentValues values = new ContentValues();
                    if (com.example.cleanrecovery.extractor.HlsDownloader.isHlsUrl(rows.getString(1))) {
                        String status = rows.getString(2);
                        if ("COMPLETED".equals(status) || "CANCELLED".equals(status)) continue;
                        values.put(COL_STATUS, "PAUSED");
                        values.put(CHECKPOINT, HLS_CHOICE);
                        values.put(COL_ERROR, "旧版 HLS 任务，请选择转视频下载或另存清单");
                    } else values.put(COL_RAW_RESOURCE, 1);
                    db.update(TABLE, values, "id=?", new String[]{rows.getString(0)});
                }
            }
        }
        if (oldVersion >= 3) {
            try (Cursor rows = db.query(TABLE, new String[]{COL_ID, COL_REQUEST_HEADERS},
                    "request_headers != '{}'", null, null, null, "id ASC")) {
                while (rows.moveToNext()) {
                    ContentValues values = new ContentValues();
                    values.put(COL_REQUEST_HEADERS, savedHeaders(requestHeaders(rows)));
                    db.update(TABLE, values, "id=?", new String[]{rows.getString(0)});
                }
            }
        }
        db.execSQL("DROP TABLE tasks_before_v4");
    }

    private static String savedHeaders(Map<String, String> headers) {
        Map<String, String> safe = new HashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String key = entry.getKey(), value = entry.getValue();
            if (key == null || value == null) continue;
            if ("User-Agent".equalsIgnoreCase(key) || "Accept".equalsIgnoreCase(key)
                    || "Accept-Language".equalsIgnoreCase(key)) safe.put(key, value);
            else if ("Referer".equalsIgnoreCase(key) || "Origin".equalsIgnoreCase(key)) {
                try {
                    java.net.URI uri = java.net.URI.create(value);
                    if (uri.getHost() != null && uri.getUserInfo() == null
                            && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme())))
                        safe.put(key, uri.getScheme() + "://" + uri.getRawAuthority() + uri.getRawPath());
                } catch (IllegalArgumentException ignored) { /* Invalid request context isn't persisted. */ }
            }
        }
        return new JSONObject(safe).toString();
    }

    void pauseInterrupted() {
        ContentValues values = new ContentValues();
        values.put(COL_STATUS, "PAUSED");
        values.put(COL_ERROR, "上次任务已中断，点击继续");
        getWritableDatabase().update(TABLE, values, SYSTEM + "=0 AND " + ACTIVE, null);
    }

    public boolean hasActiveUrl(String url) {
        syncSystem(url);
        return DatabaseUtils.queryNumEntries(getReadableDatabase(), TABLE,
                "url=? AND " + ACTIVE, new String[]{url}) > 0;
    }

    /** 插入新任务（PENDING 状态）。 */
    public long insertTask(DownloadQueueManager.DownloadTask task) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        if (task.id > 0) cv.put(COL_ID, task.id);
        cv.put(DIRECTORY, task.directory);
        cv.put(COL_URL, task.url);
        cv.put(COL_MIME, task.mimeType);
        cv.put(COL_PAGE_URL, task.pageUrl);
        cv.put(COL_PAGE_TITLE, task.pageTitle);
        cv.put(COL_PRIORITY, task.priority);
        cv.put(COL_RETRY, task.retryCount);
        cv.put(COL_STATUS, task.status.name());
        cv.put(COL_REQUEST_HEADERS, savedHeaders(task.requestHeaders));
        cv.put(COL_RAW_RESOURCE, task.rawResource ? 1 : 0);
        if (task.fileName != null) cv.put(COL_FILE_NAME, task.fileName);
        cv.put(COL_CREATED_AT, System.currentTimeMillis());
        try {
            long rowId = db.insertOrThrow(TABLE, null, cv);
            Log.d(TAG, "插入任务#" + task.id + " rowId=" + rowId);
            return rowId;
        } catch (Exception e) {
            Log.w(TAG, "插入任务失败");
            return -1;
        }
    }

    /** 更新任务状态。 */
    public void updateStatus(int taskId, DownloadQueueManager.DownloadTask.TaskStatus status,
                              String errorMessage) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put(COL_STATUS, status.name());
        if (errorMessage != null) cv.put(COL_ERROR, errorMessage);
        try {
            db.update(TABLE, cv, COL_ID + "=?", new String[]{String.valueOf(taskId)});
        } catch (Exception e) {
            Log.w(TAG, "更新状态失败: " + e.getMessage());
        }
    }

    /** 更新下载结果（路径 + 大小 + 哈希 + 状态 COMPLETED）。 */
    public void updateResult(int taskId, String resultPath, long fileSize, String fileHash) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put(COL_STATUS, "COMPLETED");
        cv.put(COL_RESULT_PATH, resultPath);
        cv.put(COL_FILE_SIZE, fileSize);
        cv.put(COL_FILE_HASH, fileHash);
        try {
            db.update(TABLE, cv, COL_ID + "=?", new String[]{String.valueOf(taskId)});
        } catch (Exception e) {
            Log.w(TAG, "更新结果失败: " + e.getMessage());
        }
    }

    /** Existing API returns copies only. Reading them does not enqueue anything. */
    public List<DownloadQueueManager.DownloadTask> getRestorableTasks() {
        List<DownloadQueueManager.DownloadTask> tasks = readTasks(SYSTEM + "=0 AND status IN ('PENDING','RUNNING','PAUSED') AND " + RESUMABLE, null);
        for (DownloadQueueManager.DownloadTask task : tasks) task.status = DownloadQueueManager.DownloadTask.TaskStatus.PENDING;
        return tasks;
    }

    DownloadQueueManager.DownloadTask forResume(int id) {
        List<DownloadQueueManager.DownloadTask> tasks = readTasks(
                SYSTEM + "=0 AND id=? AND status IN ('FAILED','PAUSED') AND " + RESUMABLE, new String[]{String.valueOf(id)});
        return tasks.isEmpty() ? null : tasks.get(0);
    }

    boolean claim(DownloadQueueManager.DownloadTask task) {
        ContentValues values = new ContentValues();
        values.put(COL_STATUS, "PENDING");
        return getWritableDatabase().update(TABLE, values, "id=? AND system_id=0 AND status IN ('FAILED','PAUSED') AND " + RESUMABLE,
                new String[]{String.valueOf(task.id)}) == 1;
    }

    boolean cancelPaused(int id) {
        ContentValues values = new ContentValues();
        values.put(COL_STATUS, "CANCELLED");
        values.put(COL_ERROR, "已取消");
        return getWritableDatabase().update(TABLE, values, "id=? AND system_id=0 AND status='PAUSED'",
                new String[]{String.valueOf(id)}) == 1;
    }

    boolean progressState(DownloadQueueManager.DownloadTask task) {
        ContentValues cv = new ContentValues();
        cv.put(COL_STATUS, task.status.name());
        cv.put(COL_RETRY, task.retryCount);
        cv.put(COL_ERROR, task.errorMessage);
        return getWritableDatabase().update(TABLE, cv, "id=? AND system_id=0 AND " + ACTIVE,
                new String[]{String.valueOf(task.id)}) == 1;
    }

    void checkpoint(DownloadQueueManager.DownloadTask task, JSONObject record) throws java.io.IOException {
        ContentValues cv = new ContentValues();
        cv.put(DIRECTORY, task.directory);
        String saved = record.toString();
        cv.put(CHECKPOINT, saved);
        if (getWritableDatabase().update(TABLE, cv, "id=? AND system_id=0 AND status='RUNNING'",
                new String[]{String.valueOf(task.id)}) != 1) throw new java.io.IOException("无法保存断点信息");
        task.checkpoint = saved;
    }

    boolean complete(DownloadQueueManager.DownloadTask task) {
        ContentValues cv = new ContentValues();
        cv.put(COL_STATUS, "COMPLETED");
        cv.put(COL_RESULT_PATH, task.resultPath);
        cv.put(COL_FILE_NAME, new File(task.resultPath).getName());
        cv.put(COL_FILE_HASH, task.fileHash);
        cv.put(COL_FILE_SIZE, task.fileSize);
        cv.put(COL_DOWNLOADED, task.fileSize);
        cv.put(COL_TOTAL_SIZE, task.fileSize);
        cv.putNull(COL_ERROR);
        cv.putNull(CHECKPOINT);
        try {
            return getWritableDatabase().update(TABLE, cv, "id=? AND system_id=0 AND " + ACTIVE,
                    new String[]{String.valueOf(task.id)}) == 1;
        } catch (RuntimeException unavailable) { return false; }
    }

    /** 查询数据库中最大的任务 ID（用于恢复 taskIdGenerator）。 */
    public int getMaxTaskId() {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.rawQuery("SELECT MAX(" + COL_ID + ") FROM " + TABLE, null)) {
            if (c.moveToFirst() && !c.isNull(0)) {
                return c.getInt(0);
            }
        } catch (Exception e) {
            Log.w(TAG, "查询 max id 失败: " + e.getMessage());
        }
        return 0;
    }

    /** 删除已完成/失败的任务记录（清理历史，保留 PENDING/RUNNING）。 */
    public int clearFinishedTasks() {
        SQLiteDatabase db = getWritableDatabase();
        try {
            int deleted = db.delete(TABLE,
                    COL_STATUS + " IN ('COMPLETED','FAILED','CANCELLED')", null);
            Log.i(TAG, "清理已完成/失败任务: " + deleted + " 条");
            return deleted;
        } catch (Exception e) {
            Log.w(TAG, "清理任务失败: " + e.getMessage());
            return 0;
        }
    }

    /** 查询全部下载任务（浏览器「下载」管理页使用）。 */
    public List<DownloadQueueManager.DownloadTask> getAllTasks() { return readTasks(null, null); }

    private List<DownloadQueueManager.DownloadTask> readTasks(String where, String[] args) {
        List<DownloadQueueManager.DownloadTask> tasks = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(TABLE, null, where, args, null, null, COL_CREATED_AT + " DESC")) {
            while (c.moveToNext()) {
                int id = c.getInt(c.getColumnIndexOrThrow(COL_ID));
                String url = c.getString(c.getColumnIndexOrThrow(COL_URL));
                String mime = c.getString(c.getColumnIndexOrThrow(COL_MIME));
                String pageUrl = c.getString(c.getColumnIndexOrThrow(COL_PAGE_URL));
                String pageTitle = c.getString(c.getColumnIndexOrThrow(COL_PAGE_TITLE));
                int priority = c.getInt(c.getColumnIndexOrThrow(COL_PRIORITY));
                int retry = c.getInt(c.getColumnIndexOrThrow(COL_RETRY));

                DownloadQueueManager.DownloadTask task =
                        new DownloadQueueManager.DownloadTask(id, url, mime, pageUrl,
                                pageTitle, priority, requestHeaders(c),
                                c.getInt(c.getColumnIndexOrThrow(COL_RAW_RESOURCE)) != 0);
                task.fileName = c.getString(c.getColumnIndexOrThrow(COL_FILE_NAME));
                task.retryCount = Math.max(0, retry);
                task.directory = c.getString(c.getColumnIndexOrThrow(DIRECTORY));
                task.checkpoint = c.getString(c.getColumnIndexOrThrow(CHECKPOINT));
                try {
                    task.status = DownloadQueueManager.DownloadTask.TaskStatus.valueOf(
                            c.getString(c.getColumnIndexOrThrow(COL_STATUS)));
                } catch (Exception ignored) {
                    task.status = DownloadQueueManager.DownloadTask.TaskStatus.PAUSED;
                }
                task.errorMessage = c.getString(c.getColumnIndexOrThrow(COL_ERROR));
                task.resultPath = c.getString(c.getColumnIndexOrThrow(COL_RESULT_PATH));
                task.fileHash = c.getString(c.getColumnIndexOrThrow(COL_FILE_HASH));
                task.fileSize = c.getLong(c.getColumnIndexOrThrow(COL_FILE_SIZE));
                tasks.add(task);
            }
        } catch (Exception e) {
            Log.w(TAG, "查询全部任务失败: " + e.getMessage());
        }
        return tasks;
    }

    private static Map<String, String> requestHeaders(Cursor cursor) {
        String value = cursor.getString(cursor.getColumnIndexOrThrow(COL_REQUEST_HEADERS));
        if (value == null || value.isEmpty()) return Collections.emptyMap();
        try {
            JSONObject json = new JSONObject(value);
            Map<String, String> headers = new HashMap<>();
            Iterator<String> names = json.keys();
            while (names.hasNext()) {
                String name = names.next();
                Object header = json.opt(name);
                if (header instanceof String) headers.put(name, (String) header);
            }
            return headers;
        } catch (JSONException e) {
            Log.w(TAG, "下载任务请求头无效，使用默认请求头");
            return Collections.emptyMap();
        }
    }

    // ===== 嗅探下载联动（下载页展示：分类/进度/大小） =====

    /** 下载页条目（含 v2 展示列）。 */
    public static final class DownloadRow {
        public int id;
        public String url, mimeType, pageTitle, fileName, category, status, errorMessage, resultPath;
        public long downloaded, totalSize, createdAt, systemId;
        public String directory;
        public int retryCount;
        public boolean needsHlsChoice;

        public boolean running() { return "RUNNING".equals(status) || "PENDING".equals(status); }
    }

    /** 记录嗅探下载开始（RUNNING）。返回任务 id。 */
    public int startSniffedTask(String url, String mime, String pageTitle,
                                String fileName, String category) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put(COL_URL, url);
        cv.put(COL_MIME, mime);
        cv.put(COL_PAGE_TITLE, pageTitle);
        cv.put(COL_STATUS, "RUNNING");
        cv.put(COL_FILE_NAME, fileName);
        cv.put(COL_CATEGORY, category);
        cv.put(COL_RAW_RESOURCE, 1);
        cv.put(COL_CREATED_AT, System.currentTimeMillis());
        try {
            return (int) db.insertOrThrow(TABLE, null, cv);
        } catch (Exception e) {
            Log.w(TAG, "嗅探任务插入失败: " + e.getMessage());
            return -1;
        }
    }

    public void updateProgress(int taskId, long downloaded, long totalSize) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put(COL_DOWNLOADED, downloaded);
        if (totalSize > 0) cv.put(COL_TOTAL_SIZE, totalSize);
        try {
            db.update(TABLE, cv, COL_ID + "=?", new String[]{String.valueOf(taskId)});
        } catch (Exception ignored) {
        }
    }

    /** 嗅探下载完成：路径 + 大小 + COMPLETED。 */
    public void finishSniffedTask(int taskId, String resultPath, long size) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put(COL_STATUS, "COMPLETED");
        cv.put(COL_RESULT_PATH, resultPath);
        cv.put(COL_DOWNLOADED, size);
        if (size > 0) {
            cv.put(COL_TOTAL_SIZE, size);
            cv.put(COL_FILE_SIZE, size);
        }
        try {
            db.update(TABLE, cv, COL_ID + "=?", new String[]{String.valueOf(taskId)});
        } catch (Exception ignored) {
        }
    }

    public void failSniffedTask(int taskId, String message) {
        updateStatus(taskId, DownloadQueueManager.DownloadTask.TaskStatus.FAILED, message);
    }

    /** 下载页查询：全部行（新到旧），含展示列。 */
    public List<DownloadRow> listRows() {
        syncSystem(null);
        List<DownloadRow> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query(TABLE, null, null, null, null, null,
                COL_CREATED_AT + " DESC")) {
            while (c.moveToNext()) {
                DownloadRow r = new DownloadRow();
                r.id = c.getInt(c.getColumnIndexOrThrow(COL_ID));
                r.needsHlsChoice = HLS_CHOICE.equals(c.getString(c.getColumnIndexOrThrow(CHECKPOINT)));
                r.directory = c.getString(c.getColumnIndexOrThrow(DIRECTORY));
                r.retryCount = c.getInt(c.getColumnIndexOrThrow(COL_RETRY));
                r.systemId = c.getLong(c.getColumnIndexOrThrow(SYSTEM));
                r.url = c.getString(c.getColumnIndexOrThrow(COL_URL));
                r.mimeType = c.getString(c.getColumnIndexOrThrow(COL_MIME));
                r.pageTitle = c.getString(c.getColumnIndexOrThrow(COL_PAGE_TITLE));
                r.status = c.getString(c.getColumnIndexOrThrow(COL_STATUS));
                r.errorMessage = c.getString(c.getColumnIndexOrThrow(COL_ERROR));
                r.resultPath = c.getString(c.getColumnIndexOrThrow(COL_RESULT_PATH));
                r.downloaded = c.getLong(c.getColumnIndexOrThrow(COL_DOWNLOADED));
                r.totalSize = c.getLong(c.getColumnIndexOrThrow(COL_TOTAL_SIZE));
                r.createdAt = c.getLong(c.getColumnIndexOrThrow(COL_CREATED_AT));
                int fn = c.getColumnIndex(COL_FILE_NAME);
                r.fileName = fn >= 0 ? c.getString(fn) : null;
                int cat = c.getColumnIndex(COL_CATEGORY);
                r.category = cat >= 0 ? c.getString(cat) : null;
                if (r.fileName == null || r.fileName.isEmpty()) {
                    // 队列任务没有 file_name 列值：从路径或 URL 推导
                    String src = (r.resultPath != null && !r.resultPath.isEmpty())
                            ? r.resultPath : r.url;
                    if (src != null) {
                        int slash = src.lastIndexOf('/');
                        r.fileName = slash >= 0 ? src.substring(slash + 1) : src;
                        int q = r.fileName.indexOf('?');
                        if (q > 0) r.fileName = r.fileName.substring(0, q);
                    }
                }
                if (r.category == null || r.category.isEmpty()) {
                    r.category = categoryOf(r.url, r.mimeType);
                }
                out.add(r);
            }
        } catch (Exception e) {
            Log.w(TAG, "查询下载行失败: " + e.getMessage());
        }
        return out;
    }

    public int recordSystem(long systemId, String url, String mime, String fileName, File target) {
        if (systemId <= 0 || target == null || !target.isAbsolute() || url == null) return -2;
        ContentValues cv = new ContentValues();
        cv.put(COL_URL, url);
        cv.put(COL_STATUS, "PENDING");
        cv.put(COL_MIME, mime);
        cv.put(COL_FILE_NAME, fileName == null ? target.getName() : fileName);
        cv.put(DIRECTORY, target.getParent());
        cv.put(SYSTEM, systemId);
        cv.put(COL_CREATED_AT, System.currentTimeMillis());
        try { return (int) getWritableDatabase().insertOrThrow(TABLE, null, cv); }
        catch (RuntimeException unavailable) { return -2; }
    }

    private void syncSystem(String url) {
        if (context == null) return;
        SQLiteDatabase db = getWritableDatabase();
        Map<Long, Integer> active = new HashMap<>();
        String filter = SYSTEM + ">0 AND " + ACTIVE + (url == null ? "" : " AND url=?");
        try (Cursor rows = db.query(TABLE, new String[]{SYSTEM, COL_ID}, filter,
                url == null ? null : new String[]{url}, null, null, null)) {
            while (rows.moveToNext()) active.put(rows.getLong(0), rows.getInt(1));
        }
        if (active.isEmpty()) return;
        DownloadManager manager = context.getSystemService(DownloadManager.class);
        if (manager == null) return;
        long[] ids = new long[active.size()];
        int index = 0;
        for (long id : active.keySet()) ids[index++] = id;
        try (Cursor rows = manager.query(new DownloadManager.Query().setFilterById(ids))) {
            if (rows == null) return;
            while (rows.moveToNext()) {
                long systemId = rows.getLong(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_ID));
                Integer id = active.remove(systemId);
                if (id == null) continue;
                int status = rows.getInt(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                ContentValues cv = new ContentValues();
                long received = rows.getLong(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                cv.put(COL_DOWNLOADED, received);
                cv.put(COL_TOTAL_SIZE, rows.getLong(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)));
                cv.putNull(COL_ERROR);
                switch (status) {
                    case DownloadManager.STATUS_SUCCESSFUL:
                        cv.put(COL_STATUS, "COMPLETED");
                        cv.put(COL_FILE_SIZE, received);
                        String local = rows.getString(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI));
                        if (local != null && "file".equals(android.net.Uri.parse(local).getScheme())) {
                            File file = new File(android.net.Uri.parse(local).getPath());
                            cv.put(COL_RESULT_PATH, file.getAbsolutePath());
                            cv.put(DIRECTORY, file.getParent());
                            cv.put(COL_FILE_NAME, file.getName());
                        }
                        break;
                    case DownloadManager.STATUS_FAILED:
                        cv.put(COL_STATUS, "FAILED");
                        cv.put(COL_ERROR, "系统下载失败，原因代码 " + rows.getInt(rows.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)));
                        break;
                    case DownloadManager.STATUS_RUNNING:
                        cv.put(COL_STATUS, "RUNNING");
                        break;
                    default:
                        cv.put(COL_STATUS, "PENDING");
                        if (status == DownloadManager.STATUS_PAUSED) cv.put(COL_ERROR, "系统等待网络或重试");
                }
                db.update(TABLE, cv, "id=? AND " + ACTIVE, new String[]{String.valueOf(id)});
            }
            for (int absent : active.values()) {
                ContentValues cv = new ContentValues();
                cv.put(COL_STATUS, "CANCELLED");
                cv.put(COL_ERROR, "系统下载记录已移除");
                db.update(TABLE, cv, "id=? AND " + ACTIVE, new String[]{String.valueOf(absent)});
            }
        } catch (RuntimeException unavailable) {
            // If the provider is temporarily unavailable, keep the last acknowledged status.
        }
    }

    /** 删除单条下载记录。 */
    public int deleteRow(int id) {
        return getWritableDatabase().delete(TABLE, COL_ID + "=? AND NOT (" + ACTIVE + ")",
                new String[]{String.valueOf(id)});
    }

    /** 七分类（对齐真 Via 下载页 chips）：文档/压缩包/安装包/图片/视频/音频，其余=文档。 */
    public static String categoryOf(String url, String mime) {
        String u = (url == null ? "" : url).toLowerCase(Locale.ROOT);
        String m = (mime == null ? "" : mime).toLowerCase(Locale.ROOT);
        if (m.startsWith("video/") || u.contains(".m3u8") || u.contains(".mp4")
                || u.contains(".mkv") || u.contains(".webm") || u.contains(".flv")
                || u.contains(".ts")) return "视频";
        if (m.startsWith("audio/") || u.contains(".mp3") || u.contains(".m4a")
                || u.contains(".flac") || u.contains(".wav") || u.contains(".aac")
                || u.contains(".ogg")) return "音频";
        if (u.contains(".apk") || m.contains("android.package-archive")
                || u.contains(".ipa") || u.contains(".exe")) return "安装包";
        if (u.contains(".zip") || u.contains(".rar") || u.contains(".7z")
                || u.contains(".tar") || u.contains(".gz")) return "压缩包";
        if (m.startsWith("image/") || u.contains(".jpg") || u.contains(".jpeg")
                || u.contains(".png") || u.contains(".gif") || u.contains(".webp")) return "图片";
        return "文档";
    }
}
