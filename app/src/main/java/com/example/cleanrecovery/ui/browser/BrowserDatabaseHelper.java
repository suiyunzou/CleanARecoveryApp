package com.example.cleanrecovery.ui.browser;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * 浏览器数据库（书签 + 历史）。
 *
 * <p>纯 SQLite 实现，不引入新依赖。两张表：</p>
 * <ul>
 *   <li>{@code bookmarks}：title / url / add_time</li>
 *   <li>{@code history}：title / url / visit_time</li>
 * </ul>
 */
public final class BrowserDatabaseHelper extends SQLiteOpenHelper {

    private static final String DB_NAME = "via_browser.db";
    private static final int DB_VERSION = 7;

    public static final String TABLE_BOOKMARKS = "bookmarks";
    public static final String TABLE_HISTORY = "history";
    public static final String TABLE_QUICKLINKS = "quicklinks";
    public static final String TABLE_OFFLINE = "offline_pages";
    public static final String TABLE_FOLDERS = "bookmark_folders";

    private static volatile BrowserDatabaseHelper instance;

    public static synchronized BrowserDatabaseHelper getInstance(Context ctx) {
        if (instance == null) {
            instance = new BrowserDatabaseHelper(ctx.getApplicationContext());
        }
        return instance;
    }

    private BrowserDatabaseHelper(Context ctx) {
        super(ctx, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE " + TABLE_BOOKMARKS + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "title TEXT NOT NULL,"
                + "url TEXT NOT NULL UNIQUE,"
                + "folder TEXT NOT NULL DEFAULT '根目录',"
                + "add_time INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_FOLDERS + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "name TEXT NOT NULL UNIQUE,"
                + "parent TEXT NOT NULL DEFAULT '',"
                + "display_name TEXT,"
                + "add_time INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE " + TABLE_HISTORY + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "title TEXT,"
                + "url TEXT NOT NULL,"
                + "visit_time INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX idx_history_time ON " + TABLE_HISTORY + "(visit_time)");
        db.execSQL("CREATE TABLE " + TABLE_QUICKLINKS + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "title TEXT NOT NULL,"
                + "url TEXT NOT NULL UNIQUE,"
                + "add_time INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE " + TABLE_OFFLINE + " ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "title TEXT NOT NULL,"
                + "url TEXT NOT NULL,"
                + "file_path TEXT NOT NULL UNIQUE,"
                + "add_time INTEGER NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        if (oldV < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_QUICKLINKS + " ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "title TEXT NOT NULL,"
                    + "url TEXT NOT NULL UNIQUE,"
                    + "add_time INTEGER NOT NULL)");
        }
        if (oldV < 3) {
            // VIA 默认主页只露出 Logo + 搜索框；历史版本预置的六个快捷方式会让
            // 首页显得更像常规导航页。升级时删除这些内置种子，用户之后仍可手动添加。
            String[] builtIns = {
                    "https://www.baidu.com",
                    "https://www.bing.com",
                    "https://github.com",
                    "https://www.youtube.com",
                    "https://www.zhihu.com",
                    "https://m.weibo.cn"
            };
            for (String url : builtIns) {
                db.delete(TABLE_QUICKLINKS, "url=?", new String[]{url});
            }
        }
        if (oldV < 5) {
            db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_FOLDERS + " ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "name TEXT NOT NULL UNIQUE,"
                    + "add_time INTEGER NOT NULL)");
            try {
                db.execSQL("ALTER TABLE " + TABLE_BOOKMARKS
                        + " ADD COLUMN folder TEXT NOT NULL DEFAULT '根目录'");
            } catch (Exception ignored) {
                // 列已存在
            }
        }
        if (oldV < 4) {
            db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE_OFFLINE + " ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "title TEXT NOT NULL,"
                    + "url TEXT NOT NULL,"
                    + "file_path TEXT NOT NULL UNIQUE,"
                    + "add_time INTEGER NOT NULL)");
        }
        if (oldV < 6) db.execSQL("ALTER TABLE " + TABLE_FOLDERS + " ADD COLUMN parent TEXT NOT NULL DEFAULT ''");
        if (oldV < 7) db.execSQL("ALTER TABLE " + TABLE_FOLDERS + " ADD COLUMN display_name TEXT");
    }

    // ===== 快捷链接（主页九宫格） =====

    public boolean addQuickLink(String title, String url) {
        return insertLink(title, url, TABLE_QUICKLINKS, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** An add on the start page must never move an existing bookmark out of its folder. */
    public boolean addHomeEntry(String title, String url, boolean bookmark) {
        return insertLink(title, url, bookmark ? TABLE_BOOKMARKS : TABLE_QUICKLINKS,
                SQLiteDatabase.CONFLICT_IGNORE);
    }

    private boolean insertLink(String title, String url, String table, int conflict) {
        if (url == null || url.isEmpty()) return false;
        ContentValues cv = new ContentValues();
        cv.put("title", title == null || title.isEmpty() ? url : title);
        cv.put("url", url);
        cv.put("add_time", System.currentTimeMillis());
        try {
            return getWritableDatabase().insertWithOnConflict(table, null, cv, conflict) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean removeQuickLink(long id) {
        return getWritableDatabase().delete(TABLE_QUICKLINKS, "id=?",
                new String[]{String.valueOf(id)}) > 0;
    }

    public List<Entry> listQuickLinks() {
        List<Entry> out = new ArrayList<>();
        Cursor c = getReadableDatabase().query(TABLE_QUICKLINKS, null, null, null,
                null, null, "add_time ASC");
        try {
            while (c.moveToNext()) {
                int fIdx = c.getColumnIndex("folder");
                out.add(new Entry(c.getLong(c.getColumnIndexOrThrow("id")),
                        c.getString(c.getColumnIndexOrThrow("title")),
                        c.getString(c.getColumnIndexOrThrow("url")),
                        c.getLong(c.getColumnIndexOrThrow("add_time")),
                        fIdx >= 0 ? c.getString(fIdx) : "根目录"));
            }
        } finally {
            c.close();
        }
        return out;
    }


    // ===== 离线页面 =====

    public boolean addOfflinePage(String title, String url, String filePath) {
        if (filePath == null || filePath.isEmpty()) return false;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("title", title == null || title.isEmpty() ? filePath : title);
        cv.put("url", url == null ? "" : url);
        cv.put("file_path", filePath);
        cv.put("add_time", System.currentTimeMillis());
        try {
            return db.insertWithOnConflict(TABLE_OFFLINE, null, cv,
                    SQLiteDatabase.CONFLICT_REPLACE) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean removeOfflinePage(long id) {
        return getWritableDatabase().delete(TABLE_OFFLINE, "id=?",
                new String[]{String.valueOf(id)}) > 0;
    }

    public List<OfflineEntry> listOfflinePages() {
        List<OfflineEntry> out = new ArrayList<>();
        Cursor c = getReadableDatabase().query(TABLE_OFFLINE, null, null, null,
                null, null, "add_time DESC");
        try {
            while (c.moveToNext()) {
                out.add(new OfflineEntry(c.getLong(c.getColumnIndexOrThrow("id")),
                        c.getString(c.getColumnIndexOrThrow("title")),
                        c.getString(c.getColumnIndexOrThrow("url")),
                        c.getString(c.getColumnIndexOrThrow("file_path")),
                        c.getLong(c.getColumnIndexOrThrow("add_time"))));
            }
        } finally {
            c.close();
        }
        return out;
    }

    // ===== 书签 =====

    public boolean addBookmark(String title, String url, String folder) {
        SQLiteDatabase database = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("title", title == null ? "" : title);
        cv.put("url", url);
        cv.put("folder", folder == null || folder.isEmpty() ? "根目录" : folder);
        cv.put("add_time", System.currentTimeMillis());
        long r = database.insertWithOnConflict(TABLE_BOOKMARKS, null, cv,
                SQLiteDatabase.CONFLICT_REPLACE);
        return r != -1;
    }

    // ===== 书签文件夹 =====

    public List<String> listFolders() {
        List<String> out = new ArrayList<>();
        SQLiteDatabase database = getReadableDatabase();
        Cursor c = database.query(TABLE_FOLDERS, new String[]{"name"}, null, null,
                null, null, "add_time ASC");
        try {
            while (c.moveToNext()) out.add(c.getString(0));
        } finally {
            c.close();
        }
        return out;
    }

    public boolean addFolder(String name) {
        return createFolder(name, "") != null;
    }

    /** Legacy storage keys remain valid. Only same-name folders need a distinct ID-based key. */
    public String createFolder(String title, String parent) {
        if (title == null || title.trim().isEmpty() || "根目录".equals(title.trim())) return null;
        title = title.trim();
        String target = parent == null || "根目录".equals(parent) ? "" : parent;
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            if (!target.isEmpty() && !hasFolderKey(target)) return null;
            if (folderKey(title, target) != null) return null;
            boolean collision = hasFolderKey(title);
            ContentValues values = new ContentValues();
            values.put("parent", target);
            values.put("name", collision ? java.util.UUID.randomUUID().toString() : title);
            values.put("display_name", title);
            values.put("add_time", System.currentTimeMillis());
            long id = database.insertOrThrow(TABLE_FOLDERS, null, values);
            String key = title;
            if (collision) {
                key = title + " · " + id;
                while (hasFolderKey(key)) key += "_";
                values.clear();
                values.put("name", key);
                if (database.update(TABLE_FOLDERS, values, "id=?", new String[]{Long.toString(id)}) != 1)
                    throw new IllegalStateException("创建书签目录失败");
            }
            database.setTransactionSuccessful();
            return key;
        } finally {
            database.endTransaction();
        }
    }

    private boolean hasFolderKey(String key) {
        try (Cursor row = getReadableDatabase().query(TABLE_FOLDERS, new String[]{"id"},
                "name=?", new String[]{key}, null, null, null)) {
            return row.moveToFirst();
        }
    }

    String folderKey(String title, String parent) {
        try (Cursor row = getReadableDatabase().query(TABLE_FOLDERS, new String[]{"name"},
                "parent=? AND COALESCE(display_name,name)=?", new String[]{parent, title}, null, null, null)) {
            return row.moveToFirst() ? row.getString(0) : null;
        }
    }

    public String folderTitle(String key) {
        if (key == null || key.isEmpty() || "根目录".equals(key)) return "根目录";
        try (Cursor row = getReadableDatabase().query(TABLE_FOLDERS, new String[]{"COALESCE(display_name,name)"},
                "name=?", new String[]{key}, null, null, null)) {
            return row.moveToFirst() ? row.getString(0) : key;
        }
    }

    public String folderPath(String key) {
        if (key == null || key.isEmpty() || "根目录".equals(key)) return "根目录";
        java.util.Set<String> visited = new java.util.HashSet<>();
        String path = "";
        while (!key.isEmpty() && visited.add(key)) {
            path = folderTitle(key) + (path.isEmpty() ? "" : " / " + path);
            key = folderParent(key);
        }
        return path;
    }

    public String folderParent(String name) {
        try (Cursor cursor = getReadableDatabase().query(TABLE_FOLDERS, new String[]{"parent"},
                "name=?", new String[]{name}, null, null, null)) {
            return cursor.moveToFirst() ? cursor.getString(0) : "";
        }
    }

    public boolean isFolderWithin(String folder, String ancestor) {
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        while (folder != null && !folder.isEmpty() && !folder.equals("根目录") && seen.add(folder)) {
            if (folder.equals(ancestor)) return true;
            folder = folderParent(folder);
        }
        return false;
    }

    /** A failed folder move must not leave part of the selected tree at the new location. */
    public boolean moveSelection(java.util.Set<String> selected, String folder, boolean create) {
        if (selected.isEmpty() || folder == null) return false;
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            String target = create ? createFolder(folder, "") : folder;
            if (target == null || (!"根目录".equals(target) && !hasFolderKey(target))) return false;
            ContentValues values = new ContentValues();
            values.put("folder", target);
            for (String key : selected) {
                if (key.startsWith("b:")) {
                    if (database.update(TABLE_BOOKMARKS, values, "id=?", new String[]{key.substring(2)}) != 1)
                        return false;
                } else if (key.startsWith("f:")) {
                    if (!moveFolder(key.substring(2), target)) return false;
                } else return false;
            }
            database.setTransactionSuccessful();
            return true;
        } finally {
            database.endTransaction();
        }
    }

    public boolean moveFolder(String name, String parent) {
        String target = parent == null || parent.equals("根目录") ? "" : parent;
        if (isFolderWithin(target, name) || (!target.isEmpty() && !hasFolderKey(target))) return false;
        String conflict = folderKey(folderTitle(name), target);
        if (conflict != null && !conflict.equals(name)) return false;
        ContentValues values = new ContentValues();
        values.put("parent", target);
        return getWritableDatabase().update(TABLE_FOLDERS, values, "name=?", new String[]{name}) > 0;
    }

    public void removeFolder(String name) {
        SQLiteDatabase database = getWritableDatabase();
        ContentValues children = new ContentValues();
        children.put("parent", folderParent(name));
        database.update(TABLE_FOLDERS, children, "parent=?", new String[]{name});
        database.delete(TABLE_FOLDERS, "name=?", new String[]{name});
        ContentValues cv = new ContentValues();
        cv.put("folder", "根目录");
        database.update(TABLE_BOOKMARKS, cv, "folder=?", new String[]{name});
    }

    /** 重命名文件夹并同步其下书签的 folder 列（名称唯一，冲突时返回 false）。 */
    public boolean renameFolder(String oldName, String newName) {
        if (oldName == null || newName == null) return false;
        String nn = newName.trim();
        if (nn.isEmpty() || "根目录".equals(nn) || nn.equals(oldName)
                || folderKey(nn, folderParent(oldName)) != null) return false;
        try {
            SQLiteDatabase database = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put("name", nn);
            cv.put("display_name", nn);
            boolean ok = database.update(TABLE_FOLDERS, cv, "name=?",
                    new String[]{oldName}) > 0;
            if (ok) {
                cv.clear();
                cv.put("folder", nn);
                database.update(TABLE_BOOKMARKS, cv, "folder=?", new String[]{oldName});
                cv.clear();
                cv.put("parent", nn);
                database.update(TABLE_FOLDERS, cv, "parent=?", new String[]{oldName});
            }
            return ok;
        } catch (Exception e) {
            return false;
        }
    }

    /** 删除文件夹并连带删除其内书签（对齐真 Via：fg 文案明示连带删除）。 */
    public int deleteFolderWithBookmarks(String name) {
        SQLiteDatabase database = getWritableDatabase();
        List<String> folders = new ArrayList<>();
        for (String folder : listFolders()) if (isFolderWithin(folder, name)) folders.add(folder);
        int count = 0;
        database.beginTransaction();
        try {
            for (String folder : folders) {
                count += database.delete(TABLE_BOOKMARKS, "folder=?", new String[]{folder});
                database.delete(TABLE_FOLDERS, "name=?", new String[]{folder});
            }
            database.setTransactionSuccessful();
        } finally { database.endTransaction(); }
        return count;
    }

    public boolean addBookmark(String title, String url) {
        if (url == null || url.isEmpty()) return false;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("title", title == null ? url : title);
        cv.put("url", url);
        cv.put("add_time", System.currentTimeMillis());
        try {
            return db.insertWithOnConflict(TABLE_BOOKMARKS, null, cv,
                    SQLiteDatabase.CONFLICT_REPLACE) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean removeBookmark(long id) {
        return getWritableDatabase().delete(TABLE_BOOKMARKS, "id=?",
                new String[]{String.valueOf(id)}) > 0;
    }

    /** 编辑书签（标题/地址/所在文件夹）。 */
    public boolean updateBookmark(long id, String title, String url, String folder) {
        if (url == null || url.trim().isEmpty()) return false;
        SQLiteDatabase database = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("title", title == null ? "" : title.trim());
        cv.put("url", url.trim());
        cv.put("folder", folder == null || folder.trim().isEmpty() ? "根目录" : folder.trim());
        try {
            return database.update(TABLE_BOOKMARKS, cv, "id=?",
                    new String[]{String.valueOf(id)}) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean removeBookmarkByUrl(String url) {
        return getWritableDatabase().delete(TABLE_BOOKMARKS, "url=?",
                new String[]{url}) > 0;
    }

    public boolean isBookmarked(String url) {
        Cursor c = getReadableDatabase().query(TABLE_BOOKMARKS, null, "url=?",
                new String[]{url}, null, null, null);
        try {
            return c.moveToFirst();
        } finally {
            c.close();
        }
    }

    public List<Entry> suggestions(String table, String input) {
        boolean history = TABLE_HISTORY.equals(table);
        boolean bookmarks = TABLE_BOOKMARKS.equals(table);
        if (!history && !bookmarks && !TABLE_QUICKLINKS.equals(table))
            throw new IllegalArgumentException("Unknown browser source");
        if (input == null || input.trim().isEmpty()) return java.util.Collections.emptyList();
        String needle = input.trim().toLowerCase(java.util.Locale.ROOT);
        String order = history ? "visit_time DESC,id DESC" : bookmarks ? "add_time DESC,id DESC" : "add_time,id";
        List<Entry> result = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().query(table,
                new String[]{"id", "title", "url", history ? "MAX(visit_time) AS visit_time" : "add_time"},
                "instr(lower(title),?)>0 OR instr(lower(url),?)>0", new String[]{needle, needle},
                history ? "url" : null, null, order, history ? "6" : bookmarks ? "5" : "3")) {
            while (rows.moveToNext()) result.add(new Entry(rows.getLong(0), rows.getString(1),
                    rows.getString(2), rows.getLong(3)));
        }
        return result;
    }

    public List<Entry> homeEntries(boolean bookmarks) {
        List<Entry> result = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().query(bookmarks ? TABLE_BOOKMARKS : TABLE_QUICKLINKS,
                new String[]{"id", "title", "url", "add_time"}, null, null, null, null,
                "add_time DESC,id DESC", "32")) {
            while (rows.moveToNext()) result.add(new Entry(rows.getLong(0), rows.getString(1),
                    rows.getString(2), rows.getLong(3)));
        }
        // Keep the old grid order inside the newest window. Older entries remain searchable.
        if (!bookmarks) java.util.Collections.reverse(result);
        return result;
    }

    public List<Entry> bookmarksInFolderTree(String name) {
        if (name == null || name.isEmpty() || "根目录".equals(name)) return listBookmarks();
        // UNION also terminates on cycles in legacy folder trees.
        String sql = "WITH RECURSIVE tree(name) AS (SELECT ? UNION SELECT f.name FROM "
                + TABLE_FOLDERS + " f JOIN tree t ON f.parent=t.name) "
                + "SELECT id,title,url,add_time,folder FROM " + TABLE_BOOKMARKS
                + " WHERE folder IN (SELECT name FROM tree) ORDER BY add_time DESC,id DESC";
        List<Entry> result = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery(sql, new String[]{name})) {
            while (rows.moveToNext()) result.add(new Entry(rows.getLong(0), rows.getString(1),
                    rows.getString(2), rows.getLong(3), rows.getString(4)));
        }
        return result;
    }

    public List<Entry> listBookmarks() {
        List<Entry> out = new ArrayList<>();
        Cursor c = getReadableDatabase().query(TABLE_BOOKMARKS, null, null, null,
                null, null, "add_time DESC");
        try {
            while (c.moveToNext()) {
                int fIdx = c.getColumnIndex("folder");
                out.add(new Entry(c.getLong(c.getColumnIndexOrThrow("id")),
                        c.getString(c.getColumnIndexOrThrow("title")),
                        c.getString(c.getColumnIndexOrThrow("url")),
                        c.getLong(c.getColumnIndexOrThrow("add_time")),
                        fIdx >= 0 ? c.getString(fIdx) : "根目录"));
            }
        } finally {
            c.close();
        }
        return out;
    }

    /** Atomically replaces the two data sets that Via cloud sync treats as snapshots. */
    public void replaceCloudEntries(List<Entry> bookmarks, List<Entry> favorites) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (bookmarks != null) {
                db.delete(TABLE_BOOKMARKS, null, null);
                db.delete(TABLE_FOLDERS, null, null);
                for (Entry entry : bookmarks) {
                    String folder = entry.folder == null || entry.folder.isEmpty() ? "根目录" : entry.folder;
                    if (!"根目录".equals(folder)) {
                        ContentValues fv = new ContentValues();
                        fv.put("name", folder);
                        fv.put("add_time", entry.time);
                        db.insertWithOnConflict(TABLE_FOLDERS, null, fv, SQLiteDatabase.CONFLICT_IGNORE);
                    }
                    ContentValues value = new ContentValues();
                    value.put("title", entry.title);
                    value.put("url", entry.url);
                    value.put("folder", folder);
                    value.put("add_time", entry.time);
                    db.insertWithOnConflict(TABLE_BOOKMARKS, null, value, SQLiteDatabase.CONFLICT_REPLACE);
                }
            }
            if (favorites != null) {
                db.delete(TABLE_QUICKLINKS, null, null);
                for (Entry entry : favorites) {
                    ContentValues value = new ContentValues();
                    value.put("title", entry.title);
                    value.put("url", entry.url);
                    value.put("add_time", entry.time);
                    db.insertWithOnConflict(TABLE_QUICKLINKS, null, value, SQLiteDatabase.CONFLICT_REPLACE);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    // ===== 历史 =====

    public void recordHistory(String title, String url) {
        if (url == null || url.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("title", title == null ? "" : title);
        cv.put("url", url);
        cv.put("visit_time", System.currentTimeMillis());
        try {
            db.insert(TABLE_HISTORY, null, cv);
        } catch (Exception ignored) {
        }
    }

    /** 删除单条历史。 */
    public boolean removeHistory(long id) {
        SQLiteDatabase database = getWritableDatabase();
        int n = database.delete(TABLE_HISTORY, "id=?", new String[]{String.valueOf(id)});
        return n > 0;
    }

    public void clearHistory() {
        getWritableDatabase().delete(TABLE_HISTORY, null, null);
    }

    /** 清除指定时间点起的浏览历史（对齐 Via「清除浏览历史」时间范围；sinceMs<=0 = 全部）。 */
    public int clearHistorySince(long sinceMs) {
        if (sinceMs <= 0) {
            return getWritableDatabase().delete(TABLE_HISTORY, null, null);
        }
        return getWritableDatabase().delete(TABLE_HISTORY, "visit_time >= ?",
                new String[]{String.valueOf(sinceMs)});
    }

    public List<Entry> listHistory() { return historyPage("", 0, -1); }

    public int historyCountSince(long sinceMs) {
        String filter = sinceMs > 0 ? "visit_time >= ?" : null;
        String[] args = sinceMs > 0 ? new String[]{Long.toString(sinceMs)} : null;
        long count = android.database.DatabaseUtils.queryNumEntries(getReadableDatabase(), TABLE_HISTORY, filter, args);
        return (int) Math.min(Integer.MAX_VALUE, count);
    }

    public List<Entry> historyPage(String query, int offset, int limit) {
        String filter = query.isEmpty() ? null : "instr(lower(title),?)>0 OR instr(lower(url),?)>0";
        String[] args = query.isEmpty() ? null : new String[]{query, query};
        List<Entry> out = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().query(TABLE_HISTORY,
                new String[]{"id","title","url","visit_time"}, filter, args, null, null,
                "visit_time DESC,id DESC", limit <= 0 ? null : Math.max(0, offset) + "," + limit)) {
            while (rows.moveToNext()) out.add(new Entry(rows.getLong(0), rows.getString(1),
                    rows.getString(2), rows.getLong(3)));
        }
        return out;
    }

    /** 离线页面条目。 */
    public static final class OfflineEntry {
        public final long id;
        public final String title;
        public final String url;
        public final String filePath;
        public final long time;

        public OfflineEntry(long id, String title, String url, String filePath, long time) {
            this.id = id;
            this.title = title;
            this.url = url;
            this.filePath = filePath;
            this.time = time;
        }
    }

    /** 书签/历史条目。 */
    public static final class Entry {
        public final long id;
        public final String title;
        public final String url;
        public final long time;
        /** 所属书签文件夹（v5 起）。 */
        public final String folder;

        public Entry(long id, String title, String url, long time) {
            this(id, title, url, time, "根目录");
        }

        public Entry(long id, String title, String url, long time, String folder) {
            this.id = id;
            this.title = title;
            this.url = url;
            this.time = time;
            this.folder = folder == null || folder.isEmpty() ? "根目录" : folder;
        }
    }
}
