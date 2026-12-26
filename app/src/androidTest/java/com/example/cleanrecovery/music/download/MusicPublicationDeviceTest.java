package com.example.cleanrecovery.music.download;

import android.content.Context;
import android.content.ContextWrapper;
import android.database.sqlite.SQLiteDatabase;
import android.database.DatabaseErrorHandler;
import android.system.Os;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.example.cleanrecovery.background.IntegrityVerifier;
import com.example.cleanrecovery.music.data.DownloadStore;
import com.example.cleanrecovery.music.data.DownloadedSong;
import com.example.cleanrecovery.music.data.SongInfo;
import com.example.cleanrecovery.util.NewFileCommit;
import java.io.File;
import java.io.FileOutputStream;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class MusicPublicationDeviceTest {
    private static void writeHeader(File staged) throws Exception {
        // Header fixture only. This test never contacts a music service.
        try (FileOutputStream out = new FileOutputStream(staged)) {
            out.write(new byte[]{'I','D','3',4,0,0,0,0,0,0});
            out.getFD().sync();
        }
    }

    @Test public void v1UpgradeAndUnregisteredPublicationPreserveEveryOtherFile() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dir = new File(app.getCacheDir().getCanonicalFile(), "music-test-" + UUID.randomUUID());
        assertTrue(dir.mkdir());
        File database = new File(dir, "fixture.db");
        Context context = new ContextWrapper(app) {
            @Override public File getDatabasePath(String name) { return database; }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory) {
                return SQLiteDatabase.openOrCreateDatabase(database, factory);
            }
            @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory,
                                                                  DatabaseErrorHandler errorHandler) {
                return SQLiteDatabase.openOrCreateDatabase(database.getAbsolutePath(), factory, errorHandler);
            }
        };
        File staged = new File(dir, ".music-test.part");
        File target = new File(dir, "fixture.mp3");
        File legacy = new File(dir, "old.mp3");
        try {
            try (FileOutputStream out = new FileOutputStream(legacy)) { out.write(2); }
            try (SQLiteDatabase old = SQLiteDatabase.openOrCreateDatabase(database, null)) {
                old.execSQL("CREATE TABLE downloads (hash TEXT PRIMARY KEY,title TEXT NOT NULL,artist TEXT,"
                        + "album TEXT,duration INTEGER DEFAULT 0,quality TEXT,local_path TEXT NOT NULL,"
                        + "size_bytes INTEGER DEFAULT 0,downloaded_at INTEGER DEFAULT 0,img_url TEXT)");
                old.execSQL("INSERT INTO downloads(hash,title,local_path,size_bytes) VALUES('legacy','old',?,1)",
                        new Object[]{legacy.getAbsolutePath()});
                old.setVersion(1);
            }
            DownloadedSong song = new DownloadedSong();
            song.hash = "fixture";
            song.title = "Metadata fixture";
            song.localPath = target.getAbsolutePath();
            song.quality = DownloadManager.QUALITY_STANDARD;
            writeHeader(staged);
            song.sizeBytes = staged.length();
            song.downloadedAt = System.currentTimeMillis();
            song.contentSha256 = IntegrityVerifier.computeSha256(staged);
            try (DownloadStore first = new DownloadStore(context)) {
                assertTrue(first.exists("legacy"));
                // The earlier recording disappeared, leaving its row behind. A clock adjustment
                // means the row being replaced can have a newer timestamp than the retry.
                DownloadedSong missing = new DownloadedSong();
                missing.hash = song.hash;
                missing.title = "Old recording";
                missing.quality = DownloadManager.QUALITY_HIGH;
                missing.localPath = song.localPath;
                missing.downloadedAt = song.downloadedAt + 1;
                first.upsert(missing);
                assertFalse(target.exists());
                first.beginPublish(song, staged, first.get(song.hash));
                NewFileCommit.publish(staged, target, song.sizeBytes);
            }
            try (DownloadStore reopened = new DownloadStore(context)) {
                DownloadManager manager = new DownloadManager(context, null, reopened) {
                    @Override public File downloadsDir() { return dir; }
                };
                assertFalse(manager.deleteConfirmedItem(reopened.get("legacy")));
                assertTrue(legacy.isFile());
                assertEquals(DownloadManager.QUALITY_HIGH, reopened.get(song.hash).quality);
                assertNotNull(manager.reconcile(song.hash, false));
                assertEquals(song.contentSha256, reopened.get(song.hash).contentSha256);
                assertEquals(song.quality, reopened.get(song.hash).quality);
                assertNull(manager.reconcile(song.hash, false));
                assertEquals(2, reopened.count());
                long time = target.lastModified();
                try (FileOutputStream out = new FileOutputStream(target)) { out.write(new byte[(int) song.sizeBytes]); }
                assertTrue(target.setLastModified(time));
                assertFalse(manager.deleteConfirmedItem(reopened.get(song.hash)));
                assertTrue(target.exists());
                assertTrue(target.delete());
                assertFalse(reopened.exists(song.hash));
                assertTrue(manager.deleteConfirmedItem(reopened.get(song.hash)));
                assertEquals(1, reopened.count());

                // An interrupted publication lost both files. Startup must leave the intent untouched.
                writeHeader(staged);
                reopened.beginPublish(song, staged);
                DownloadStore.Pending stale = reopened.pending(song.hash);
                assertTrue(staged.delete());
                assertNull(manager.reconcile(song.hash, false));
                assertNotNull(reopened.pending(song.hash));
                Os.symlink(new File(dir, "absent").getPath(), target.getPath());
                try {
                    try {
                        manager.reconcile(song.hash, true);
                        fail("A dangling link must not release the publication");
                    } catch (java.io.IOException expected) {
                        assertNotNull(reopened.pending(song.hash));
                    }
                } finally { Os.remove(target.getPath()); }
                assertNull(manager.reconcile(song.hash, true));
                assertNull(reopened.pending(song.hash));
                assertFalse(staged.exists());
                assertFalse(target.exists());

                // A retry at the same paths cannot be released by a stale snapshot.
                writeHeader(staged);
                song.downloadedAt++;
                reopened.beginPublish(song, staged);
                assertFalse(reopened.releasePending(stale));
                NewFileCommit.publish(staged, target, song.sizeBytes);
                // A later registration for the same hash must not be overwritten at commit.
                DownloadedSong concurrent = new DownloadedSong();
                concurrent.hash = song.hash;
                concurrent.title = "Later registration";
                concurrent.quality = DownloadManager.QUALITY_LOSSLESS;
                concurrent.localPath = new File(dir, "other.flac").getPath();
                concurrent.downloadedAt = song.downloadedAt - 1;
                reopened.upsert(concurrent);
                try {
                    manager.reconcile(song.hash, true);
                    fail("An unrelated older record cannot authorize a replacement");
                } catch (java.io.IOException expected) {
                    assertEquals(concurrent.localPath, reopened.localPath(song.hash));
                    assertNotNull(reopened.pending(song.hash));
                    assertEquals(song.contentSha256, IntegrityVerifier.computeSha256(target));
                }
                try {
                    reopened.finishPublish(reopened.pending(song.hash), reopened.get(song.hash));
                    fail("A changed registration must prevent commit");
                } catch (IllegalStateException expected) {
                    assertEquals(concurrent.localPath, reopened.localPath(song.hash));
                    assertNotNull(reopened.pending(song.hash));
                }
                assertTrue(reopened.deleteMatching(concurrent));

                SongInfo request = new SongInfo();
                request.hash = song.hash;
                CountDownLatch done = new CountDownLatch(1);
                String[] message = new String[1];
                manager.enqueue(request, DownloadManager.QUALITY_HIGH, (s, state, n, total, detail) -> {
                    if (state == DownloadManager.State.RUNNING || state == DownloadManager.State.QUEUED) return;
                    if (state == DownloadManager.State.FAILED) message[0] = detail;
                    done.countDown();
                });
                assertTrue(done.await(5, TimeUnit.SECONDS));
                assertNotNull(message[0]);
                assertTrue(message[0].contains("128") && message[0].contains("320"));
                assertEquals(DownloadManager.QUALITY_STANDARD, reopened.get(song.hash).quality);
                assertEquals(song.contentSha256, IntegrityVerifier.computeSha256(target));
                assertNull(reopened.pending(song.hash));
                assertEquals(legacy.getPath(), reopened.localPath("legacy"));
                assertEquals(1, legacy.length());
                assertEquals(2, reopened.count());
            }
        } finally {
            SQLiteDatabase.deleteDatabase(database);
            for (File file : new File[]{legacy, staged, target}) if (file.exists()) assertTrue(file.delete());
            assertTrue(dir.delete());
        }
    }
}
