package com.example.cleanrecovery.music.data;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.List;

/** SQLite store for downloaded songs. Tracks local paths, quality, and sizes. */
public class DownloadStore extends SQLiteOpenHelper {

    private static final String DB = "music_downloads.db";
    private static final int VERSION = 2;
    private static final String SELECT_COLUMNS =
            "hash,title,artist,album,duration,quality,local_path,size_bytes,downloaded_at,img_url,content_sha256";
    private final com.google.gson.Gson gson = new com.google.gson.Gson();

    public DownloadStore(Context ctx) {
        super(ctx, DB, null, VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE downloads (" +
                "hash TEXT PRIMARY KEY," +
                "title TEXT NOT NULL," +
                "artist TEXT," +
                "album TEXT," +
                "duration INTEGER DEFAULT 0," +
                "quality TEXT," +
                "local_path TEXT NOT NULL," +
                "size_bytes INTEGER DEFAULT 0," +
                "downloaded_at INTEGER DEFAULT 0," +
                "img_url TEXT,content_sha256 TEXT)");
        createPending(db);
    }

    private static void createPending(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE pending_downloads (hash TEXT PRIMARY KEY, staging TEXT NOT NULL, "
                + "target TEXT NOT NULL UNIQUE, metadata TEXT NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE downloads ADD COLUMN content_sha256 TEXT");
            createPending(db);
        }
    }

    public static final class Pending {
        public final DownloadedSong song;
        public final String staging;
        private final String metadata;
        Pending(DownloadedSong song, String staging, String metadata) {
            this.song = song;
            this.staging = staging;
            this.metadata = metadata;
        }
    }

    /** A conflicting intent must be reconciled before another publisher can claim the path. */
    public void beginPublish(DownloadedSong song, java.io.File staging) {
        beginPublish(song, staging, null);
    }

    public Pending beginPublish(DownloadedSong song, java.io.File staging, DownloadedSong previous) {
        if (song.contentSha256 == null || song.sizeBytes <= 0) throw new IllegalArgumentException("Unverified audio");
        ContentValues row = new ContentValues();
        row.put("hash", song.hash);
        row.put("staging", staging.getAbsolutePath());
        row.put("target", song.localPath);
        // Keep the original song fields at the top level for existing readers.
        JsonObject publication = gson.toJsonTree(song).getAsJsonObject();
        publication.addProperty("publicationVersion", 1);
        publication.add("previousDownload", gson.toJsonTree(previous));
        String metadata = publication.toString();
        row.put("metadata", metadata);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            requireUnchanged(song, previous);
            db.insertOrThrow("pending_downloads", null, row);
            db.setTransactionSuccessful();
            return new Pending(song, staging.getAbsolutePath(), metadata);
        } finally { db.endTransaction(); }
    }

    public List<String> pendingIds() {
        List<String> keys = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT hash FROM pending_downloads", null)) {
            while (c.moveToNext()) keys.add(c.getString(0));
        }
        return keys;
    }

    public Pending pending(String hash) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT metadata,staging,target FROM pending_downloads WHERE hash=?", new String[]{hash})) {
            if (!c.moveToFirst()) return null;
            DownloadedSong song = gson.fromJson(c.getString(0), DownloadedSong.class);
            if (song == null || !hash.equals(song.hash) || !c.getString(2).equals(song.localPath)
                    || song.contentSha256 == null || song.sizeBytes <= 0) {
                throw new IllegalStateException("Cannot verify pending publication");
            }
            return new Pending(song, c.getString(1), c.getString(0));
        }
    }

    private void requireUnchanged(DownloadedSong song, DownloadedSong previous) {
        if (sharedPath(song) || !gson.toJson(previous).equals(gson.toJson(get(song.hash)))) {
            throw new IllegalStateException("Download registration changed");
        }
    }

    /** A legacy intent cannot prove which registration it was allowed to replace. */
    public boolean matchesSnapshot(Pending expected, DownloadedSong current) {
        JsonObject publication = JsonParser.parseString(expected.metadata).getAsJsonObject();
        if (!publication.has("publicationVersion") && !publication.has("previousDownload")) {
            return current == null;
        }
        return gson.toJsonTree(1).equals(publication.get("publicationVersion"))
                && gson.toJsonTree(current).equals(publication.get("previousDownload"));
    }

    /** Only release the exact intent inspected by the caller, never a later retry. */
    public boolean releasePending(Pending expected) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (!matchesSnapshot(expected, get(expected.song.hash)) || !removePending(db, expected)) return false;
            db.setTransactionSuccessful();
            return true;
        } finally { db.endTransaction(); }
    }

    private boolean removePending(SQLiteDatabase db, Pending expected) {
        return db.delete("pending_downloads",
                "hash=? AND target=? AND staging=? AND metadata=?",
                new String[]{expected.song.hash, expected.song.localPath, expected.staging, expected.metadata}) == 1;
    }

    public void finishPublish(DownloadedSong song) {
        Pending expected = pending(song.hash);
        if (expected == null || !gson.toJson(song).equals(gson.toJson(expected.song))) {
            throw new IllegalStateException("Pending publication changed");
        }
        finishPublish(expected, get(song.hash));
    }

    public void finishPublish(Pending expected, DownloadedSong previous) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            DownloadedSong song = gson.fromJson(expected.metadata, DownloadedSong.class);
            requireUnchanged(song, previous);
            if (!matchesSnapshot(expected, previous) || !removePending(db, expected)) {
                throw new IllegalStateException("Pending publication changed");
            }
            upsert(song);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    public boolean sharedPath(DownloadedSong song) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT 1 FROM downloads WHERE local_path=? AND hash<>? LIMIT 1",
                new String[]{song.localPath, song.hash})) {
            return c.moveToFirst();
        }
    }

    /** Insert or replace a completed download record. */
    public void upsert(DownloadedSong song) {
        if (song == null || song.hash == null) return;
        ContentValues cv = new ContentValues();
        cv.put("hash", song.hash);
        cv.put("title", song.title == null ? "" : song.title);
        cv.put("artist", song.artist);
        cv.put("album", song.album);
        cv.put("duration", song.duration);
        cv.put("quality", song.quality);
        cv.put("local_path", song.localPath);
        cv.put("size_bytes", song.sizeBytes);
        cv.put("downloaded_at", song.downloadedAt);
        cv.put("img_url", song.imgUrl);
        cv.put("content_sha256", song.contentSha256);
        if (getWritableDatabase().insertWithOnConflict("downloads", null, cv,
                SQLiteDatabase.CONFLICT_REPLACE) == -1) {
            throw new android.database.sqlite.SQLiteException("Downloaded file was not recorded");
        }
    }

    public boolean exists(String hash) {
        if (hash == null) return false;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT local_path,size_bytes FROM downloads WHERE hash=?", new String[]{hash})) {
            if (!c.moveToFirst()) return false;
            java.io.File file = new java.io.File(c.getString(0));
            return file.isFile() && file.canRead() && file.length() > 0
                    && (c.getLong(1) <= 0 || file.length() == c.getLong(1));
        }
    }

    /** Return the local path for a downloaded hash, or null if not present. */
    public String localPath(String hash) {
        if (hash == null) return null;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT local_path FROM downloads WHERE hash=?", new String[]{hash})) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    public DownloadedSong get(String hash) {
        if (hash == null) return null;
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT " + SELECT_COLUMNS + " "
                        + "FROM downloads WHERE hash=?", new String[]{hash})) {
            if (!c.moveToFirst()) return null;
            return read(c);
        }
    }

    public List<DownloadedSong> all() {
        List<DownloadedSong> list = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT " + SELECT_COLUMNS + " "
                        + "FROM downloads ORDER BY downloaded_at DESC", null)) {
            while (c.moveToNext()) list.add(read(c));
        }
        return list;
    }

    /** The row may have been replaced while confirmation was open. */
    public boolean deleteMatching(DownloadedSong item) {
        return getWritableDatabase().delete("downloads",
                "hash=? AND local_path=? AND size_bytes=? AND downloaded_at=? AND COALESCE(content_sha256,'')=?",
                new String[]{item.hash, item.localPath, Long.toString(item.sizeBytes),
                        Long.toString(item.downloadedAt), item.contentSha256 == null ? "" : item.contentSha256}) == 1;
    }

    public void delete(String hash) {
        if (hash == null) return;
        getWritableDatabase().delete("downloads", "hash=?", new String[]{hash});
    }

    public int count() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM downloads", null)) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        }
    }

    /** Total bytes used by all downloaded songs (according to the DB). */
    public long totalSizeBytes() {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT COALESCE(SUM(size_bytes),0) FROM downloads", null)) {
            return c.moveToFirst() ? c.getLong(0) : 0;
        }
    }

    private static DownloadedSong read(Cursor c) {
        DownloadedSong d = new DownloadedSong();
        d.hash = c.getString(0);
        d.title = c.getString(1);
        d.artist = c.getString(2);
        d.album = c.getString(3);
        d.duration = c.getInt(4);
        d.quality = c.getString(5);
        d.localPath = c.getString(6);
        d.sizeBytes = c.getLong(7);
        d.downloadedAt = c.getLong(8);
        d.imgUrl = c.getString(9);
        d.contentSha256 = c.getString(10);
        return d;
    }
}
