package com.example.cleanrecovery.algorithm;

import com.example.cleanrecovery.recovery.RecoveryType;
import com.example.cleanrecovery.experiment.RecoveryCandidate;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class LostDirOrphanSnifferAlgorithmTest {
    @Test
    public void lostDirFixtureEmitsCandidate() throws IOException {
        File root = createTempDir("lost-dir");
        File lostDir = new File(root, "LOST.DIR");
        assertTrue(lostDir.mkdir());
        File orphan = new File(lostDir, "12345");
        writeBytes(new File(lostDir, "broken"), 255, 216, 255, 224);
        java.nio.file.Files.write(orphan.toPath(),
                com.example.cleanrecovery.experiment.jpeg.JpegFixture.image(0x5599aa));

        List<RecoveryCandidate> candidates = runScan(root, RecoveryType.IMAGE);
        assertEquals(1, candidates.size());
        assertEquals(orphan.getAbsolutePath(), candidates.get(0).sourceUriOrPath);
        assertEquals("STRUCTURE_ONLY", candidates.get(0).decodeStatus);
        assertEquals(64, candidates.get(0).sha256.length());
    }

    @Test
    public void ordinaryKnownExtensionFileIsIgnored() throws IOException {
        File root = createTempDir("lost-dir-skip");
        File photo = new File(root, "photo.jpg");
        writeBytes(photo, (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0);

        assertTrue(runScan(root, RecoveryType.IMAGE).isEmpty());
    }

    private static List<RecoveryCandidate> runScan(File root, RecoveryType type) {
        LostDirOrphanSnifferAlgorithm algorithm = new LostDirOrphanSnifferAlgorithm();
        AlgorithmContext context = new AlgorithmContext(null, type);
        final List<RecoveryCandidate> candidates = new ArrayList<>();
        algorithm.scanRoot(root, context, new AlgorithmCallback() {
            @Override
            public boolean isCancelled() {
                return false;
            }

            @Override
            public void onCandidate(RecoveryCandidate candidate) {
                candidates.add(candidate);
            }

            @Override
            public void onProgress(int processed, String currentPath) {
            }

            @Override
            public void onAlgorithmEvent(AlgorithmEvent event) {
            }
        });
        return candidates;
    }

    private static File createTempDir(String prefix) throws IOException {
        File dir = File.createTempFile(prefix, "-dir");
        if (!dir.delete() || !dir.mkdir()) {
            throw new IOException("Failed to create temp dir");
        }
        return dir;
    }

    private static void writeBytes(File file, int... values) throws IOException {
        byte[] bytes = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            bytes[i] = (byte) values[i];
        }
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(bytes);
        }
    }
}
