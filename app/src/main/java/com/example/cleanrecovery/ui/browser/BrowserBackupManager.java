package com.example.cleanrecovery.ui.browser;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.content.ContentValues;
import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PushbackInputStream;
import java.util.List;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/** Via-compatible document workflow for bookmark and settings backups. */
public final class BrowserBackupManager {
    public static final int BOOKMARKS = 1;
    public static final int FAVORITES = 2;
    public static final int HISTORY = 4;
    public static final int CLOSED_TABS = 8;
    public static final int SETTINGS = 16;
    public static final int PASSWORDS = 32;

    private BrowserBackupManager() { }

    public static void exportBackup(Context context, OutputStream output, int mask) throws Exception {
        exportBackup(context, output, mask, null);
    }

    /** Check before opening a document in truncate mode, including after activity recreation. */
    public static void validateExport(int mask, String password) {
        int known = BOOKMARKS | FAVORITES | HISTORY | CLOSED_TABS | SETTINGS | PASSWORDS;
        if (mask == 0 || (mask & ~known) != 0) {
            throw new IllegalArgumentException("导出选项已失效，请重新选择");
        }
        if ((mask & PASSWORDS) != 0 && (password == null || password.isEmpty())) {
            throw new IllegalArgumentException("密码备份需要加密口令");
        }
    }

    public static void exportBackup(Context context, OutputStream output, int mask, String password) throws Exception {
        try (StagedExport staged = stage(context, false, mask, password)) {
            staged.copyTo(output);
        }
    }

    /** Always finish and read back the exact bytes before asking a provider to truncate its file. */
    static StagedExport stage(Context context, boolean bookmarksOnly, int mask, String password) throws Exception {
        if (!bookmarksOnly) validateExport(mask, password);
        StagedExport staged = new StagedExport(context);
        boolean valid = false;
        try {
            try (OutputStream file = new FileOutputStream(staged.file)) {
                if (bookmarksOnly) writeBookmarks(context, file);
                else writeBackup(context, file, mask, password);
            }
            try (InputStream input = new FileInputStream(staged.file)) {
                // Use the same parser, category total and uncompressed byte budget as restore.
                preview(context, input, bookmarksOnly, password, false);
            }
            valid = true;
            return staged;
        } finally {
            if (!valid) staged.close();
        }
    }

    static final class StagedExport implements java.io.Closeable {
        private final File file;
        StagedExport(Context context) throws IOException {
            file = File.createTempFile(".browser-export-", ".part", context.getFilesDir());
        }
        void copyTo(OutputStream output) throws IOException {
            try (InputStream input = new FileInputStream(file)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                output.flush();
            }
        }
        @Override public void close() {
            if (!file.delete() && file.exists()) android.util.Log.w("BrowserBackup", "Staging cleanup failed");
        }
    }

    private static void writeBackup(Context context, OutputStream output, int mask, String password) throws Exception {
        BrowserPrefs prefs = new BrowserPrefs(context);
        BrowserDatabaseHelper db = prefs.dbHelper();
        try (ZipOutputStream zip = new ZipOutputStream(output, StandardCharsets.UTF_8) {
            private int remaining = MAX_BYTES;
            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                if (length > remaining) throw new IOException("备份展开后超过 12 MB 限制");
                remaining -= length;
                super.write(bytes, offset, length);
            }
        }) {
            if ((mask & BOOKMARKS) != 0) {
                zip.putNextEntry(new ZipEntry("bookmarks.html"));
                writeBookmarks(context, zip);
                zip.closeEntry();
            }
            if ((mask & FAVORITES) != 0) put(zip, "favorites.txt", entriesJson(db.listQuickLinks()));
            if ((mask & HISTORY) != 0) exportHistory(zip, db);
            if ((mask & CLOSED_TABS) != 0) put(zip, "tabs.txt", prefs.closedTabs());
            if ((mask & SETTINGS) != 0) put(zip, "settings.txt", settingsJson(context));
            if ((mask & PASSWORDS) != 0) {
                String salt = UUID.randomUUID().toString().replace("-", "");
                putBytes(zip, "info.enc", xorSalt(salt.getBytes(StandardCharsets.UTF_8)));
                putBytes(zip, "pass.enc", encryptBackup(
                        BrowserPasswordStore.exportCsv(context).getBytes(StandardCharsets.UTF_8), password, salt));
            }
            if ((mask & 31) == 31) put(zip, "data-for-older-versions.txt", "via-backup-v1");
        }
    }

    public static int importBackup(Context context, InputStream input) throws Exception {
        return importBackup(context, input, null);
    }

    public static int importBackup(Context context, InputStream input, String password) throws Exception {
        return preview(context, input, false, password).apply();
    }

    private static final int MAX_BYTES = 12 * 1024 * 1024;
    private static final int MAX_ITEMS = BrowserBookmarkArchive.MAX_ITEMS;

    public static final class PasswordRequired extends IllegalArgumentException {
        PasswordRequired() { super("请输入备份密码"); }
    }

    public static Preview preview(Context context, InputStream input, boolean bookmarksOnly,
                                  String password) throws Exception {
        return preview(context, input, bookmarksOnly, password, true);
    }

    private static Preview preview(Context context, InputStream input, boolean bookmarksOnly,
                                   String password, boolean checkConflicts) throws Exception {
        Preview preview = new Preview(context);
        PushbackInputStream source = new PushbackInputStream(input, 2);
        int one = source.read(), two = source.read();
        if (two >= 0) source.unread(two);
        if (one >= 0) source.unread(one);
        if (one == 'P' && two == 'K') {
            int remaining = MAX_BYTES;
            Set<String> files = new HashSet<>();
            byte[] salt = null, encrypted = null;
            try (ZipInputStream zip = new ZipInputStream(source, StandardCharsets.UTF_8)) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    String name = entry.getName();
                    if (files.size() >= 24 || !files.add(name)) throw new IOException("备份项目重复或过多");
                    byte[] bytes = readAll(zip, remaining);
                    remaining -= bytes.length;
                    if (bookmarksOnly && !"bookmarks.html".equals(name)) continue;
                    if ("info.enc".equals(name)) salt = bytes;
                    else if ("pass.enc".equals(name)) encrypted = bytes;
                    else preview.read(name, new String(bytes, StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
            }
            if (encrypted != null) {
                if (salt == null) throw new IOException("密码备份不完整");
                if (password == null || password.isEmpty()) throw new PasswordRequired();
                preview.passwordCsv = new String(decryptBackup(encrypted, password,
                        new String(xorSalt(salt), StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
            }
        } else {
            preview.read("bookmarks.html", new String(readAll(source, MAX_BYTES), StandardCharsets.UTF_8));
        }
        preview.finish(checkConflicts);
        return preview;
    }

    public static final class Preview {
        private final Context context;
        private final BrowserDatabaseHelper db;
        private BrowserBookmarkArchive bookmarks;
        private final List<BrowserDatabaseHelper.Entry> favorites = new ArrayList<>();
        private final List<BrowserDatabaseHelper.Entry> history = new ArrayList<>();
        private final Map<String, Object> settings = new LinkedHashMap<>();
        private final JSONArray closed = new JSONArray();
        private String passwordCsv;
        private int conflicts;
        private boolean applied;

        private Preview(Context context) {
            this.context = context.getApplicationContext();
            this.db = BrowserDatabaseHelper.getInstance(context);
        }

        private void read(String name, String body) throws Exception {
            switch (name) {
                case "bookmarks.html":
                    bookmarks = BrowserBookmarkArchive.parse(db, body);
                    conflicts += bookmarks.conflicts();
                    break;
                case "favorites.txt": readEntries(body, favorites); break;
                case "history.txt": readEntries(body, history); break;
                case "settings.txt": settings.putAll(checkedSettings(body)); break;
                case "tabs.txt":
                    if (body.trim().isEmpty()) break;
                    JSONArray tabs = new JSONArray(body);
                    BrowserPrefs prefs = new BrowserPrefs(context);
                    for (int i = 0; i < tabs.length() && closed.length() < 20; i++) {
                        JSONObject item = tabs.getJSONObject(i);
                        String url = item.getString("u");
                        if (!webAddress(url) || prefs.effectiveIncognito(url)) continue;
                        closed.put(new JSONObject().put("u", url).put("t", item.optString("t", "")));
                    }
                    break;
                default: break;
            }
        }

        private void readEntries(String body, List<BrowserDatabaseHelper.Entry> out) throws Exception {
            try (android.util.JsonReader reader = new android.util.JsonReader(new java.io.StringReader(body))) {
                reader.beginArray();
                while (reader.hasNext()) {
                    if (out.size() >= MAX_ITEMS) throw new IOException("备份数量超出限制");
                    String title = "", url = null;
                    long time = 0;
                    reader.beginObject();
                    while (reader.hasNext()) {
                        String key = reader.nextName();
                        if (reader.peek() == android.util.JsonToken.NULL) { reader.nextNull(); continue; }
                        switch (key) {
                            case "url": url = reader.nextString(); break;
                            case "title": title = reader.nextString(); break;
                            case "time": time = reader.nextLong(); break;
                            default: reader.skipValue();
                        }
                    }
                    reader.endObject();
                    if (url == null || url.trim().isEmpty()) throw new IOException("备份中缺少网址");
                    out.add(new BrowserDatabaseHelper.Entry(0, title, url, time));
                }
                reader.endArray();
                if (reader.peek() != android.util.JsonToken.END_DOCUMENT) throw new IOException("备份中有无效数据");
            }
        }

        private void finish(boolean checkConflicts) throws Exception {
            int total = bookmarkCount() + favorites.size() + history.size() + settings.size() + closed.length();
            if (total == 0 && passwordCsv == null) throw new IOException("没有可导入的所选数据");
            if (total > MAX_ITEMS) throw new IOException("单次备份最多支持 5 万项");
            if (!checkConflicts) return;
            Set<String> known = new HashSet<>();
            for (BrowserDatabaseHelper.Entry entry : db.listQuickLinks()) known.add(entry.url);
            for (BrowserDatabaseHelper.Entry entry : favorites) if (!known.add(entry.url)) conflicts++;
            conflicts += history.size() - missingVisits().size();
            SharedPreferences sp = context.getSharedPreferences(BrowserPrefs.PREF, Context.MODE_PRIVATE);
            for (String key : settings.keySet()) if (sp.contains(key)) conflicts++;
        }

        private int bookmarkCount() { return bookmarks == null ? 0 : bookmarks.count(); }

        public String summary() {
            StringBuilder summary = new StringBuilder();
            if (bookmarks != null) summary.append("书签与文件夹 ").append(bookmarkCount()).append(" 项\n");
            if (!favorites.isEmpty()) summary.append("主页收藏 ").append(favorites.size()).append(" 项\n");
            if (!history.isEmpty()) summary.append("访问历史 ").append(history.size()).append(" 条\n");
            if (closed.length() > 0) summary.append("关闭标签 ").append(closed.length()).append(" 条，合并后保留 20 条\n");
            if (!settings.isEmpty()) summary.append("将更新 ").append(settings.size()).append(" 项设置或脚本字段\n");
            if (settings.containsKey("script_names") && !((Set<?>) settings.get("script_names")).isEmpty())
                summary.append("包含可执行脚本，同名脚本将替换。请确认来源可信。\n");
            if (passwordCsv != null) summary.append("包含保存的密码，同名账号将更新。\n");
            return summary.append("检测到 ").append(conflicts)
                    .append(" 项重复记录或已有设置。重复书签和收藏保留本机内容，历史仅补缺失记录。").toString();
        }

        private List<BrowserDatabaseHelper.Entry> missingVisits() {
            if (history.isEmpty()) return history;
            Map<String, Integer> existing = new java.util.HashMap<>();
            long from = Long.MAX_VALUE, to = Long.MIN_VALUE;
            for (BrowserDatabaseHelper.Entry entry : history) {
                from = Math.min(from, entry.time);
                to = Math.max(to, entry.time);
                existing.put(visitKey(entry.time, entry.url, entry.title), 0);
            }
            try (Cursor rows = db.getReadableDatabase().query(BrowserDatabaseHelper.TABLE_HISTORY,
                    new String[]{"visit_time","url","title"}, "visit_time BETWEEN ? AND ?",
                    new String[]{Long.toString(from), Long.toString(to)}, null, null, null)) {
                while (rows.moveToNext()) {
                    String key = visitKey(rows.getLong(0), rows.getString(1), rows.getString(2));
                    Integer n = existing.get(key);
                    if (n != null) existing.put(key, n + 1);
                }
            }
            List<BrowserDatabaseHelper.Entry> result = new ArrayList<>();
            for (BrowserDatabaseHelper.Entry entry : history) {
                String key = visitKey(entry.time, entry.url, entry.title);
                int n = existing.get(key);
                if (n > 0) existing.put(key, n - 1);
                else result.add(entry);
            }
            return result;
        }

        private static String visitKey(long time, String url, String title) {
            return time + ":" + url.length() + ":" + url + (title == null ? "" : title);
        }

        public synchronized int apply() throws Exception {
            if (applied) throw new IOException("该导入已完成");
            SQLiteDatabase database = db.getWritableDatabase();
            int count = 0;
            database.beginTransaction();
            try {
                if (bookmarks != null) count += bookmarks.merge(db);
                for (BrowserDatabaseHelper.Entry entry : favorites) {
                    try (Cursor found = database.query(BrowserDatabaseHelper.TABLE_QUICKLINKS,
                            new String[]{"id"}, "url=?", new String[]{entry.url}, null, null, null)) {
                        if (found.moveToFirst()) continue;
                    }
                    insert(database, entry, false);
                    count++;
                }
                for (BrowserDatabaseHelper.Entry entry : missingVisits()) {
                    insert(database, entry, true);
                    count++;
                }
                if (closed.length() > 0) settings.put("closed_tabs", mergedTabs());
                if (!settings.isEmpty()) {
                    writeSettings(context, settings);
                    count += settings.size();
                }
                if (passwordCsv != null) count += new BrowserPasswordStore(context).importCsv(passwordCsv);
                database.setTransactionSuccessful();
            } finally {
                database.endTransaction();
            }
            applied = true;
            return count;
        }

        private String mergedTabs() throws Exception {
            String local = new BrowserPrefs(context).closedTabs();
            JSONArray tabs = local.isEmpty() ? new JSONArray() : new JSONArray(local);
            Set<String> urls = new HashSet<>();
            for (int i = 0; i < tabs.length(); i++) urls.add(tabs.getJSONObject(i).optString("u"));
            for (int i = 0; i < closed.length() && tabs.length() < 20; i++) {
                JSONObject item = closed.getJSONObject(i);
                if (urls.add(item.getString("u"))) tabs.put(item);
            }
            return tabs.toString();
        }

        private static void insert(SQLiteDatabase database, BrowserDatabaseHelper.Entry entry, boolean visit) {
            ContentValues values = new ContentValues();
            values.put("title", entry.title);
            values.put("url", entry.url);
            values.put(visit ? "visit_time" : "add_time", entry.time);
            database.insertOrThrow(visit ? BrowserDatabaseHelper.TABLE_HISTORY
                    : BrowserDatabaseHelper.TABLE_QUICKLINKS, null, values);
        }
    }

    private static boolean webAddress(String url) {
        return url.startsWith("https://") || url.startsWith("http://");
    }

    public static String bookmarksHtml(java.util.List<BrowserDatabaseHelper.Entry> entries) {
        StringBuilder html = new StringBuilder("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n")
                .append("<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">\n")
                .append("<TITLE>Bookmarks</TITLE>\n<H1>Bookmarks</H1>\n<DL><p>\n");
        for (BrowserDatabaseHelper.Entry entry : entries) {
            html.append("<DT><A HREF=\"").append(escape(entry.url)).append("\"")
                    .append(" ADD_DATE=\"").append(entry.time / 1000).append("\"")
                    .append(" DATA-FOLDER=\"").append(escape(entry.folder)).append("\">")
                    .append(escape(entry.title)).append("</A>\n");
        }
        return html.append("</DL><p>\n").toString();
    }

    public static int importBookmarks(Context context, String htmlOrText) {
        BrowserDatabaseHelper db = BrowserDatabaseHelper.getInstance(context);
        BrowserBookmarkArchive archive = BrowserBookmarkArchive.parse(db, htmlOrText);
        SQLiteDatabase database = db.getWritableDatabase();
        database.beginTransaction();
        try {
            int result = archive.merge(db);
            database.setTransactionSuccessful();
            return result;
        } finally {
            database.endTransaction();
        }
    }

    public static void exportBookmarks(Context context, OutputStream output) throws Exception {
        try (StagedExport staged = stage(context, true, BOOKMARKS, null)) {
            staged.copyTo(output);
        }
    }

    private static void writeBookmarks(Context context, OutputStream output) throws Exception {
        OutputStreamWriter writer = new OutputStreamWriter(output, StandardCharsets.UTF_8);
        BrowserBookmarkArchive.snapshot(BrowserDatabaseHelper.getInstance(context)).write(writer);
        writer.flush();
    }

    private static void exportHistory(ZipOutputStream zip, BrowserDatabaseHelper db) throws IOException {
        zip.putNextEntry(new ZipEntry("history.txt"));
        android.util.JsonWriter writer = new android.util.JsonWriter(new OutputStreamWriter(zip, StandardCharsets.UTF_8));
        writer.beginArray();
        int count = 0;
        try (Cursor rows = db.getReadableDatabase().query(BrowserDatabaseHelper.TABLE_HISTORY,
                new String[]{"title","url","visit_time"}, null, null, null, null, "visit_time ASC,id ASC")) {
            while (rows.moveToNext()) {
                if (++count > MAX_ITEMS) throw new IOException("历史数量超出单次备份限制");
                writer.beginObject().name("title").value(rows.getString(0))
                        .name("url").value(rows.getString(1)).name("time").value(rows.getLong(2)).endObject();
            }
        }
        writer.endArray();
        writer.flush();
        zip.closeEntry();
    }

    private static String entriesJson(java.util.List<BrowserDatabaseHelper.Entry> entries) throws Exception {
        JSONArray array = new JSONArray();
        for (BrowserDatabaseHelper.Entry e : entries) {
            array.put(new JSONObject().put("title", e.title).put("url", e.url).put("time", e.time));
        }
        return array.toString();
    }

    public static String settingsJson(Context context) throws Exception {
        SharedPreferences sp = context.getSharedPreferences(BrowserPrefs.PREF, Context.MODE_PRIVATE);
        BrowserScriptDatabase scripts = BrowserScriptDatabase.getInstance(context);
        scripts.migrate(sp);
        Map<String, Object> settings = BrowserPrefs.portableSettings(sp.getAll());
        settings.putAll(scripts.backupSettings());
        JSONArray values = new JSONArray();
        for (Map.Entry<String, ?> entry : settings.entrySet()) {
            Object value = entry.getValue();
            JSONObject item = new JSONObject().put("key", entry.getKey());
            if (value instanceof Boolean) item.put("type", "b").put("value", value);
            else if (value instanceof Integer) item.put("type", "i").put("value", value);
            else if (value instanceof Long) item.put("type", "l").put("value", value);
            else if (value instanceof Float) item.put("type", "f").put("value", value);
            else if (value instanceof Set) item.put("type", "s").put("value", new JSONArray((Set<?>) value));
            else item.put("type", "t").put("value", String.valueOf(value));
            values.put(item);
        }
        return new JSONObject().put("version", 1).put("settings", values).toString();
    }

    public static void restoreSettings(Context context, String body) throws Exception {
        writeSettings(context, checkedSettings(body));
    }

    private static Map<String, Object> checkedSettings(String body) throws Exception {
        JSONObject source = new JSONObject(body);
        if (source.optInt("version", 1) != 1) throw new IOException("不支持该设置版本");
        JSONArray values = source.getJSONArray("settings");
        if (values.length() > MAX_ITEMS) throw new IOException("设置数量超出限制");
        Map<String, String> scriptFields = new LinkedHashMap<>();
        for (int i = 0; i < values.length(); i++) {
            JSONObject item = values.getJSONObject(i);
            if (!"script_names".equals(item.getString("key"))) continue;
            JSONArray names = item.getJSONArray("value");
            if (names.length() > 500) throw new IOException("脚本数量超出限制");
            scriptFields.put("script_names", "s");
            for (int j = 0; j < names.length(); j++) {
                String name = names.getString(j);
                if (name.trim().isEmpty() || name.length() > 512) throw new IOException("脚本名称无效");
                for (String field : new String[]{"code","match","id","match_override","run_override","exclude_override"})
                    scriptFields.put("script_" + field + "_" + name, "t");
                scriptFields.put("script_enabled_" + name, "b");
                scriptFields.put("script_created_" + name, "l");
                scriptFields.put("script_updated_" + name, "l");
            }
        }
        Map<String, Object> accepted = new LinkedHashMap<>();
        for (int i = 0; i < values.length(); i++) {
            JSONObject item = values.getJSONObject(i);
            String key = item.getString("key");
            String type = BrowserPrefs.portableType(key);
            if (type == null) type = scriptFields.get(key);
            if (type == null) continue;
            if (!type.equals(item.getString("type")) || accepted.containsKey(key))
                throw new IOException("设置类型不匹配或字段重复");
            switch (type) {
                case "b": accepted.put(key, item.getBoolean("value")); break;
                case "i":
                    int number = item.getInt("value");
                    if (!key.endsWith("_color") && (number < -1 || number > 4096))
                        throw new IOException("设置数值超出支持范围");
                    accepted.put(key, number);
                    break;
                case "l": accepted.put(key, item.getLong("value")); break;
                case "s":
                    JSONArray array = item.getJSONArray("value");
                    Set<String> set = new java.util.LinkedHashSet<>();
                    for (int j = 0; j < array.length(); j++) set.add(array.getString(j));
                    accepted.put(key, set);
                    break;
                case "t":
                    String text = item.getString("value");
                    if ("home_custom_url".equals(key) && !text.isEmpty() && !webAddress(text)) continue;
                    accepted.put(key, text);
                    break;
                default: throw new IOException("不支持该设置类型");
            }
        }
        if (accepted.containsKey("script_names")) {
            for (Object name : (Set<?>) accepted.get("script_names")) {
                if (!accepted.containsKey("script_code_" + name)) throw new IOException("脚本内容缺失");
            }
        }
        return accepted;
    }

    @SuppressWarnings("unchecked")
    private static void putSetting(SharedPreferences.Editor editor, String key, Object value) {
        if (value == null) editor.remove(key);
        else if (value instanceof Boolean) editor.putBoolean(key, (Boolean) value);
        else if (value instanceof Integer) editor.putInt(key, (Integer) value);
        else if (value instanceof Long) editor.putLong(key, (Long) value);
        else if (value instanceof Set) editor.putStringSet(key, (Set<String>) value);
        else if (value instanceof String) editor.putString(key, (String) value);
    }

    private static void writeSettings(Context context, Map<String, Object> settings) throws Exception {
        SharedPreferences sp = context.getSharedPreferences(BrowserPrefs.PREF, Context.MODE_PRIVATE);
        SharedPreferences.Editor edit = sp.edit();
        Map<String, ?> before = sp.getAll();
        for (Map.Entry<String, Object> setting : settings.entrySet())
            putSetting(edit, setting.getKey(), setting.getValue());
        try {
            if (!edit.commit()) throw new IOException("设置恢复写入失败");
            if (settings.containsKey("script_names")) BrowserScriptDatabase.getInstance(context).migrate(sp, true);
        } catch (Exception error) {
            SharedPreferences.Editor rollback = sp.edit();
            for (String key : settings.keySet()) putSetting(rollback, key, before.get(key));
            if (!rollback.commit()) throw new IOException("恢复设置失败，本机偏好无法回滚", error);
            throw error;
        }
    }

    private static void put(ZipOutputStream zip, String name, String value) throws Exception {
        putBytes(zip, name, (value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
    }

    private static void putBytes(ZipOutputStream zip, String name, byte[] value) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(value == null ? new byte[0] : value);
        zip.closeEntry();
    }

    private static byte[] xorSalt(byte[] value) {
        byte[] copy = value.clone();
        byte[] key = {90, 60, 127, (byte) 0xA7};
        for (int i = 0; i < copy.length; i++) copy[i] ^= key[i % key.length];
        return copy;
    }

    private static byte[] backupKey(String password, String salt) throws Exception {
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
                .generateSecret(new PBEKeySpec(password.toCharArray(), salt.getBytes(StandardCharsets.UTF_8),
                        10000, 256)).getEncoded();
    }

    private static byte[] encryptBackup(byte[] plain, String password, String salt) throws Exception {
        byte[] iv = new byte[16];
        new SecureRandom().nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(backupKey(password, salt), "AES"), new IvParameterSpec(iv));
        byte[] encrypted = cipher.doFinal(plain);
        byte[] out = new byte[iv.length + encrypted.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(encrypted, 0, out, iv.length, encrypted.length);
        return out;
    }

    private static byte[] decryptBackup(byte[] encoded, String password, String salt) throws Exception {
        if (encoded == null || encoded.length <= 16) throw new IllegalArgumentException("密码备份已损坏");
        byte[] iv = java.util.Arrays.copyOfRange(encoded, 0, 16);
        byte[] encrypted = java.util.Arrays.copyOfRange(encoded, 16, encoded.length);
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(backupKey(password, salt), "AES"), new IvParameterSpec(iv));
        return cipher.doFinal(encrypted);
    }

    private static byte[] readAll(InputStream input, int remaining) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = input.read(buffer)) >= 0) {
            if (n > remaining) throw new IOException("备份展开后超过 12 MB 限制");
            remaining -= n;
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static String escape(String s) {
        return (s == null ? "" : s).replace("&", "&amp;").replace("\"", "&quot;")
                .replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String unescape(String s) {
        return (s == null ? "" : s).replace("&quot;", "\"").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&amp;", "&");
    }
}
