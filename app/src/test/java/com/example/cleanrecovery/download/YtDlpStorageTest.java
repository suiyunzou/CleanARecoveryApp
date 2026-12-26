package com.example.cleanrecovery.download;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.nio.file.Files;
import static org.junit.Assert.*;

public class YtDlpStorageTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void coldJournalBackupAndPendingWriteEachStopDeviceSetupWithoutOpeningThem() throws Exception {
        for (String key : new String[]{"media-download-state.json", "media-download-draft.txt"}) {
            for (String suffix : new String[]{"", ".bak", ".new"}) {
                File root = temporary.newFolder();
                assertFalse(YtDlpStorage.hasSavedData(root));
                File journal = new File(root, key + suffix);
                byte[] bytes = new byte[]{2, 24, 8};
                Files.write(journal.toPath(), bytes);
                assertTrue(YtDlpStorage.hasSavedData(root));
                assertArrayEquals(bytes, Files.readAllBytes(journal.toPath()));
                assertArrayEquals(new String[]{journal.getName()}, root.list());
            }
        }
    }

    @Test public void orphanedCheckpointBlocksDeviceSetupEvenWhenJournalWasLost() throws Exception {
        File work = temporary.newFolder("media-downloads");
        assertFalse(YtDlpStorage.hasSavedData(temporary.getRoot()));
        File checkpoint = new File(work, "sample.mp4.part");
        byte[] bytes = new byte[]{1, 2, 3};
        Files.write(checkpoint.toPath(), bytes);
        assertTrue(YtDlpStorage.hasSavedData(temporary.getRoot()));
        assertArrayEquals(bytes, Files.readAllBytes(checkpoint.toPath()));
    }
}
