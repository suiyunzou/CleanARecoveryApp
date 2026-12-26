package com.example.cleanrecovery.music.download;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.example.cleanrecovery.R;
import com.example.cleanrecovery.music.data.DownloadStore;
import com.example.cleanrecovery.music.data.DownloadedSong;
import com.example.cleanrecovery.music.data.SongInfo;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class ExistingDownloadDeviceTest {
    @Test public void differentQualityCannotReplaceExistingSong() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File directory = new File(context.getCacheDir(), UUID.randomUUID().toString());
        assertTrue(directory.mkdir());
        File saved = new File(directory, "old-track.mp3");
        try (FileOutputStream out = new FileOutputStream(saved)) { out.write(new byte[]{3, 2, 1}); }
        DownloadStore store = new DownloadStore(context);
        SongInfo song = new SongInfo();
        song.hash = UUID.randomUUID().toString();
        song.title = "Local S1 fixture";
        assertFalse(store.exists(song.hash));
        try {
            DownloadedSong old = new DownloadedSong();
            old.hash = song.hash;
            old.title = song.title;
            old.localPath = saved.getAbsolutePath();
            old.sizeBytes = saved.length();
            old.quality = DownloadManager.QUALITY_STANDARD;
            store.upsert(old);
            DownloadManager manager = new DownloadManager(context, null, store) {
                @Override public File downloadsDir() { return directory; }
            };
            CountDownLatch done = new CountDownLatch(1);
            String[] error = new String[1];
            manager.enqueue(song, DownloadManager.QUALITY_LOSSLESS, (s, state, a, b, message) -> {
                if (state == DownloadManager.State.FAILED) { error[0] = message; done.countDown(); }
            });
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals(context.getString(R.string.music_existing_file_kept), error[0]);
            assertEquals(old.localPath, store.localPath(song.hash));
            assertEquals(old.quality, store.get(song.hash).quality);
            assertEquals(1, directory.list().length);
            try (FileInputStream in = new FileInputStream(saved)) {
                assertEquals(3, in.read()); assertEquals(2, in.read()); assertEquals(1, in.read());
                assertEquals(-1, in.read());
            }
        } finally {
            store.delete(song.hash);
            store.close();
            assertTrue(saved.delete());
            assertTrue(directory.delete());
        }
    }
}
