package com.example.cleanrecovery.algorithm;

import com.example.cleanrecovery.experiment.CandidateSourceKind;
import com.example.cleanrecovery.experiment.RecoveryCandidate;
import com.example.cleanrecovery.experiment.jpeg.JpegFixture;
import com.example.cleanrecovery.recovery.RecoveryCandidateMapper;
import com.example.cleanrecovery.recovery.RecoveryCopier;
import com.example.cleanrecovery.recovery.RecoveryItem;
import com.example.cleanrecovery.recovery.RecoverySourceKind;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public final class CacheProfileAlgorithmTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private File fixture(String name, byte[] data) throws IOException {
        File target = new File(temporary.getRoot(), name);
        Files.createDirectories(target.getParentFile().toPath());
        Files.write(target.toPath(), data);
        return target.getCanonicalFile();
    }

    private static List<RecoveryCandidate> scan(File source) {
        List<RecoveryCandidate> found = new ArrayList<>();
        new CacheProfileAlgorithm().scanFile(source, new AlgorithmCallback() {
            @Override public boolean isCancelled() { return false; }
            @Override public void onCandidate(RecoveryCandidate candidate) { found.add(candidate); }
            @Override public void onProgress(int processed, String currentPath) {}
            @Override public void onAlgorithmEvent(AlgorithmEvent event) {}
        });
        return found;
    }

    @Test public void normalScanRecoversOnlyExactRangesFromThumbnailStore() throws IOException {
        byte[] data = JpegFixture.pair();
        File thumbdata = fixture("DCIM/.thumbnails/.thumbdata3-123", data);
        List<RecoveryCandidate> hits = scan(thumbdata);
        assertEquals(2, hits.size());
        RecoveryItem first = RecoveryCandidateMapper.anyType(hits.get(0));
        assertNotNull(first);
        assertEquals(RecoverySourceKind.CARVED_FROM_KNOWN_BLOB, first.sourceKind);
        assertEquals(thumbdata.getAbsolutePath() + "#4", first.path);
        assertEquals("carved_4.jpg", first.name);
        assertEquals(64, first.expectedSha256.length());
        assertTrue(RecoveryCopier.checked(null, first).recoverable);
        data[40] ^= 1;
        Files.write(thumbdata.toPath(), data);
        assertFalse(RecoveryCopier.checked(null, first).recoverable);
        assertTrue(RecoveryCopier.checked(null, RecoveryCandidateMapper.anyType(hits.get(1))).recoverable);
    }

    @Test public void directThumbnailKeepsProvenanceButCompositeAtZeroIsNotAWholeImage() throws IOException {
        byte[] pair = JpegFixture.pair();
        File source = fixture("DCIM/.thumbnails/456", Arrays.copyOfRange(pair, 4, pair.length));
        List<RecoveryCandidate> hits = scan(source);
        assertEquals(2, hits.size());
        assertEquals(source.getAbsolutePath() + "#0", hits.get(0).sourceUriOrPath);
        Files.write(source.toPath(), JpegFixture.image(0x123456));
        hits = scan(source);
        assertEquals(1, hits.size());
        assertEquals(CandidateSourceKind.GENERIC_THUMBNAIL, hits.get(0).sourceKind);
        assertEquals(source.getAbsolutePath(), hits.get(0).sourceUriOrPath);
        assertEquals(64, RecoveryCandidateMapper.anyType(hits.get(0)).expectedSha256.length());
        Files.write(source.toPath(), new byte[]{-1, -40, -1, -39});
        assertTrue(scan(source).isEmpty());
    }

    @Test public void opaqueGalleryCacheAcceptedButPublicPhotosAreNeverCacheRemnants() throws IOException {
        byte[] pair = JpegFixture.pair();
        assertEquals(2, scan(fixture("Pictures/.cache/part.dat", pair)).size());
        assertEquals(2, scan(fixture("MIUI/photo_blob_1", pair)).size());
        assertTrue(scan(fixture("Documents/part.dat", pair)).isEmpty());
        byte[] image = JpegFixture.image(0x991122);
        assertTrue(scan(fixture("Android/media/com.example.app/gallery/holiday.jpg", image)).isEmpty());
        assertTrue(scan(fixture("Pictures/imgcache_beach.jpg", image)).isEmpty());
    }
}
