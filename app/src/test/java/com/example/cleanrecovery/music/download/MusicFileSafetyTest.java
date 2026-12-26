package com.example.cleanrecovery.music.download;

import static org.junit.Assert.*;

import com.example.cleanrecovery.util.NewFileCommit;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class MusicFileSafetyTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void publishedTrackCannotBeOverwrittenEvenWhenInsertedDuringDownload() throws IOException {
        File staging = temp.newFile("fresh.part");
        Files.write(staging.toPath(), new byte[] {1, 2, 3});
        File original = temp.newFile("song.mp3");
        Files.write(original.toPath(), new byte[] {8, 9});
        assertThrows(IOException.class, () -> NewFileCommit.publish(staging, original, 3));
        assertArrayEquals(new byte[] {8, 9}, Files.readAllBytes(original.toPath()));
        assertTrue(staging.exists());
    }

    @Test public void invalidStagingNeverGetsFinalName() throws IOException {
        File staging = temp.newFile("empty.part");
        File original = new File(temp.getRoot(), "song.mp3");
        assertThrows(IOException.class, () -> DownloadManager.checkDownload(staging, -1));
        Files.write(staging.toPath(), "<html>error</html>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThrows(IOException.class, () -> DownloadManager.checkDownload(staging, staging.length()));
        assertThrows(IOException.class, () -> DownloadManager.checkDownload(staging, staging.length() + 10));
        assertFalse(original.exists());
    }
}
