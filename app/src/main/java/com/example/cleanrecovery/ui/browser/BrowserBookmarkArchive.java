package com.example.cleanrecovery.ui.browser;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Single Netscape reader/writer for the library and ZIP backups. No HTML is rendered. */
final class BrowserBookmarkArchive {
    private static final int MAX_DEPTH = 64;
    static final int MAX_ITEMS = 50_000;
    private static final Pattern TOKEN = Pattern.compile(
            "(?is)<h3\\b[^>]*>(.*?)</h3\\s*>|<a\\b([^>]*)>(.*?)</a\\s*>|<(\\/?)dl\\b[^>]*>");
    private static final Pattern ATTR = Pattern.compile(
            "(?is)([\\w-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))");

    private static final class Folder {
        final String label;
        final Map<String, Folder> children = new LinkedHashMap<>();
        final List<BrowserDatabaseHelper.Entry> links = new ArrayList<>();
        Folder(String label) { this.label = label; }
    }

    private final Folder root = new Folder("");
    private int folders;
    private int links;
    private int conflicts;

    int count() { return folders + links; }
    int conflicts() { return conflicts; }

    static BrowserBookmarkArchive snapshot(BrowserDatabaseHelper db) {
        BrowserBookmarkArchive archive = new BrowserBookmarkArchive();
        Map<String, Folder> nodes = new LinkedHashMap<>();
        Map<String, String> parents = new HashMap<>();
        nodes.put("", archive.root);
        try (Cursor rows = db.getReadableDatabase().query(BrowserDatabaseHelper.TABLE_FOLDERS,
                new String[]{"name", "parent", "COALESCE(display_name,name)"}, null, null, null, null, "id ASC")) {
            while (rows.moveToNext()) {
                nodes.put(rows.getString(0), new Folder(rows.getString(2)));
                parents.put(rows.getString(0), rows.getString(1));
                archive.addFolder();
            }
        }
        for (Map.Entry<String, Folder> node : nodes.entrySet()) {
            if (node.getValue() == archive.root) continue;
            Folder parent = nodes.get(parents.get(node.getKey()));
            if (parent == null) parent = archive.root;
            parent.children.put(node.getKey(), node.getValue());
        }
        for (BrowserDatabaseHelper.Entry entry : db.listBookmarks()) {
            Folder node = nodes.get(entry.folder);
            if (node == null && entry.folder != null && !"根目录".equals(entry.folder) && !entry.folder.isEmpty()) {
                node = archive.child(archive.root, entry.folder);
                nodes.put(entry.folder, node);
            }
            archive.add(node == null ? archive.root : node, entry);
        }
        return archive;
    }

    void write(Appendable output) throws IOException {
        output.append("<!DOCTYPE NETSCAPE-Bookmark-file-1>\n")
                .append("<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=UTF-8\">\n")
                .append("<TITLE>Bookmarks</TITLE>\n<H1>Bookmarks</H1>\n");
        int written = write(output, root, 0);
        if (written != count()) throw new IOException("书签目录异常，未能完整导出");
    }

    private static int write(Appendable output, Folder folder, int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("书签目录层级过深");
        int total = 0;
        output.append("<DL><p>\n");
        for (Folder child : folder.children.values()) {
            output.append("<DT><H3>").append(escape(child.label)).append("</H3>\n");
            total += 1 + write(output, child, depth + 1);
        }
        for (BrowserDatabaseHelper.Entry entry : folder.links) {
            output.append("<DT><A HREF=\"").append(escape(entry.url))
                    .append("\" ADD_DATE=\"").append(Long.toString(entry.time / 1000))
                    .append("\" DATA-MS=\"").append(Long.toString(entry.time))
                    .append("\">").append(escape(entry.title)).append("</A>\n");
            total++;
        }
        output.append("</DL><p>\n");
        return total;
    }

    static BrowserBookmarkArchive parse(BrowserDatabaseHelper db, String text) {
        BrowserBookmarkArchive archive = new BrowserBookmarkArchive();
        Set<String> urls = new HashSet<>();
        try (Cursor rows = db.getReadableDatabase().query(BrowserDatabaseHelper.TABLE_BOOKMARKS,
                new String[]{"url"}, null, null, null, null, null)) {
            while (rows.moveToNext()) urls.add(rows.getString(0));
        }
        Matcher tokens = TOKEN.matcher(text);
        ArrayDeque<Folder> stack = new ArrayDeque<>();
        stack.push(archive.root);
        String pending = null;
        boolean html = false;
        while (tokens.find()) {
            html = true;
            if (tokens.group(1) != null) {
                pending = decode(tokens.group(1).replaceAll("<[^>]+>", "")).trim();
            } else if (tokens.group(2) != null) {
                Map<String, String> attributes = attributes(tokens.group(2));
                String url = attributes.get("href");
                if (url == null) continue;
                String title = decode(tokens.group(3).replaceAll("<[^>]+>", ""));
                Folder folder = stack.peek();
                if (folder == archive.root && attributes.containsKey("data-folder"))
                    folder = archive.child(folder, attributes.get("data-folder"));
                long time = System.currentTimeMillis();
                try {
                    if (attributes.containsKey("data-ms")) time = Long.parseLong(attributes.get("data-ms"));
                    else if (attributes.containsKey("add_date")) time = Long.parseLong(attributes.get("add_date")) * 1000L;
                } catch (NumberFormatException ignored) { }
                archive.link(folder, urls, title, url, time);
            } else if ("/".equals(tokens.group(4))) {
                if (stack.size() > 1) stack.pop();
            } else {
                if (stack.size() > MAX_DEPTH + 1) throw new IllegalArgumentException("书签目录层级过深");
                stack.push(archive.child(stack.peek(), pending));
                pending = null;
            }
        }
        if (!html) {
            for (String line : text.split("\\r?\\n")) {
                if (line.trim().isEmpty()) continue;
                String[] parts = line.split("\\t", 3);
                if (parts.length < 2) throw new IllegalArgumentException("请选择 HTML 或制表符分隔的书签文件");
                Folder folder = archive.child(archive.root, parts.length == 3 ? parts[2] : "");
                archive.link(folder, urls, parts[0], parts[1], System.currentTimeMillis());
            }
        }
        return archive;
    }

    private void link(Folder folder, Set<String> urls, String title, String url, long time) {
        if (url.trim().isEmpty()) throw new IllegalArgumentException("书签地址为空");
        if (!urls.add(url)) conflicts++;
        add(folder, new BrowserDatabaseHelper.Entry(0, title, url, time));
    }

    private void addFolder() {
        if (++folders + links > MAX_ITEMS) throw new IllegalArgumentException("书签数量超出限制");
    }

    private void add(Folder folder, BrowserDatabaseHelper.Entry entry) {
        if (++links + folders > MAX_ITEMS) throw new IllegalArgumentException("书签数量超出限制");
        folder.links.add(entry);
    }

    private Folder child(Folder parent, String name) {
        if (name == null || name.trim().isEmpty() || "根目录".equals(name)) return parent;
        String label = name.trim();
        Folder child = parent.children.get(label);
        if (child != null) return child;
        addFolder();
        child = new Folder(label);
        parent.children.put(label, child);
        return child;
    }

    int merge(BrowserDatabaseHelper db) { return merge(db, root, ""); }

    private int merge(BrowserDatabaseHelper db, Folder folder, String key) {
        int count = 0;
        for (Folder child : folder.children.values()) {
            String childKey = db.folderKey(child.label, key);
            if (childKey == null) {
                childKey = db.createFolder(child.label, key);
                if (childKey == null) throw new IllegalStateException("无法创建书签目录");
                count++;
            }
            count += merge(db, child, childKey);
        }
        SQLiteDatabase database = db.getWritableDatabase();
        for (BrowserDatabaseHelper.Entry link : folder.links) {
            if (db.isBookmarked(link.url)) continue;
            ContentValues values = new ContentValues();
            values.put("folder", key.isEmpty() ? "根目录" : key);
            values.put("title", link.title);
            values.put("url", link.url);
            values.put("add_time", link.time);
            database.insertOrThrow(BrowserDatabaseHelper.TABLE_BOOKMARKS, null, values);
            count++;
        }
        return count;
    }

    private static Map<String, String> attributes(String input) {
        Matcher matcher = ATTR.matcher(input);
        Map<String, String> result = new HashMap<>();
        while (matcher.find()) {
            String value = matcher.group(2) != null ? matcher.group(2)
                    : matcher.group(3) != null ? matcher.group(3) : matcher.group(4);
            result.put(matcher.group(1).toLowerCase(java.util.Locale.ROOT), decode(value));
        }
        return result;
    }

    private static String escape(String text) {
        return text == null ? "" : text.replace("&", "&amp;").replace("\"", "&quot;")
                .replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;");
    }

    private static String decode(String text) {
        return text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&apos;", "'").replace("&amp;", "&");
    }
}
