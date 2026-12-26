package com.example.cleanrecovery.experiment.jpeg;

import com.example.cleanrecovery.experiment.FakeCorpus;
import com.example.cleanrecovery.experiment.RecoveryCandidate;
import org.junit.Test;

import java.util.List;
import java.io.File;
import java.io.OutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class JpegBlobCarverTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void distinctJpegsUseExactOffsets() throws IOException {
        byte[] pair = JpegFixture.pair();
        List<RecoveryCandidate> found = new JpegBlobCarver().carveBytes("blob.bin", pair, null);
        assertEquals(2, found.size());
        assertEquals(4L, found.get(0).extractionOffsetStart);
        assertEquals(found.get(0).extractionOffsetEnd, found.get(1).extractionOffsetStart);
        assertEquals(pair.length, found.get(1).extractionOffsetEnd);
        assertEquals("structured_jpeg_parser", found.get(0).extractionMethod);
    }

    @Test public void splitStartMarkerAndLargeFrameAreHashedOnceWithExactRange() throws Exception {
        File file = temporary.newFile();
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        byte[] jpeg = JpegFixture.image(0x123456);
        int prefix = JpegCarveLimits.READ_CHUNK_BYTES - 1;
        int blocks = 65;
        byte[] payload = new byte[65533];
        // Embedded marker-shaped bytes in an APP segment are not standalone images.
        System.arraycopy(jpeg, 0, payload, 60, jpeg.length);
        try (FileOutputStream raw = new FileOutputStream(file)) {
            raw.write(new byte[prefix]);
            DigestOutputStream out = new DigestOutputStream(raw, hash);
            out.write(jpeg, 0, 2);
            for (int i = 0; i < blocks; i++) {
                out.write(new byte[]{-1, -30, -1, -1});
                out.write(payload);
            }
            out.write(jpeg, 2, jpeg.length - 2);
            raw.write(new byte[]{1, 2, 3});
        }
        List<RecoveryCandidate> found = new JpegBlobCarver().carve(file, null);
        assertEquals(1, found.size());
        RecoveryCandidate result = found.get(0);
        assertEquals(prefix, result.extractionOffsetStart);
        assertEquals(file.length() - 3, result.extractionOffsetEnd);
        assertEquals(jpeg.length + 65537L * blocks, result.byteLength);
        assertEquals(8, result.width);
        assertEquals(8, result.height);
        assertEquals("STRUCTURE_ONLY", result.decodeStatus);
        StringBuilder expected = new StringBuilder();
        for (byte b : hash.digest()) expected.append(String.format("%02x", b & 255));
        assertEquals(expected.toString(), result.sha256);
    }

    @Test public void cancellationDuringLargeFrameStopsBeforeCompletion() throws Exception {
        File file = temporary.newFile();
        byte[] jpeg = JpegFixture.image(1);
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(jpeg, 0, jpeg.length - 2);
            byte[] block = new byte[65536];
            for (int i = 0; i < 48; i++) out.write(block);
            out.write(jpeg, jpeg.length - 2, 2);
        }
        List<RecoveryCandidate> found = new JpegBlobCarver().carve(file, new JpegBlobCarver.Progress() {
            int polls;
            @Override public boolean isCancelled() { return ++polls >= 8; }
            @Override public void onCandidateFound(RecoveryCandidate item) { throw new AssertionError(); }
        });
        assertTrue(found.isEmpty());
    }

    @Test public void truncatedOrBrokenFramesNeverBecomeCompleteAndFollowingImageSurvives() throws IOException {
        JpegBlobCarver carver = new JpegBlobCarver();
        byte[] jpeg = JpegFixture.image(0x4499ff);
        for (int n : new int[] {2, 5, 19, jpeg.length - 2, jpeg.length - 1}) {
            assertTrue(carver.carveBytes("x", Arrays.copyOf(jpeg, n), null).isEmpty());
        }
        assertTrue(carver.carveBytes("x", new byte[]{-1, -40, -1, -39}, null).isEmpty());
        byte[] corrupt = jpeg.clone();
        corrupt[4] = 0;
        corrupt[5] = 1;
        assertTrue(carver.carveBytes("x", corrupt, null).isEmpty());
        byte[] mixed = Arrays.copyOf(jpeg, 3 * jpeg.length - 2);
        System.arraycopy(jpeg, 0, mixed, jpeg.length - 2, jpeg.length);
        System.arraycopy(jpeg, 0, mixed, 2 * jpeg.length - 2, jpeg.length);
        List<RecoveryCandidate> found = carver.carveBytes("x", mixed, null);
        assertEquals(1, found.size());
        assertEquals(jpeg.length - 2, found.get(0).extractionOffsetStart);
    }

    @Test public void missingEntropyIsNotMadeValidByAppendingAnEndMarker() throws IOException {
        byte[] image = JpegFixture.image(0xccaa44);
        int scan = 0;
        while (scan < image.length - 4 && (image[scan] != -1 || image[scan + 1] != -38)) scan++;
        assertTrue(scan < image.length - 4);
        int payload = scan + 2 + ((image[scan + 2] & 255) << 8) + (image[scan + 3] & 255);
        byte[] broken = Arrays.copyOf(image, payload + 2);
        broken[payload] = -1;
        broken[payload + 1] = -39;
        assertTrue(new JpegBlobCarver().carveBytes("x", broken, null).isEmpty());
        byte[] shortScan = Arrays.copyOf(image, payload + 4);
        shortScan[payload] = shortScan[payload + 1] = 0;
        shortScan[payload + 2] = -1;
        shortScan[payload + 3] = -39;
        for (RecoveryCandidate hit : new JpegBlobCarver().carveBytes("x", shortScan, null)) {
            assertEquals("STRUCTURE_ONLY", hit.decodeStatus);
            assertTrue(!hit.exactGroundTruthMatch);
        }
    }

    @Test public void oversizedMalformedAppSegmentsDoNotHideLaterFrame() throws IOException {
        byte[] data = new byte[70 * 1024];
        byte[] noise = {-1, -40, -1, -32, -1, -1};
        for (int i = 0; i < 5; i++) System.arraycopy(noise, 0, data, noise.length * i, noise.length);
        byte[] jpeg = JpegFixture.image(0x119955);
        int start = data.length - jpeg.length;
        System.arraycopy(jpeg, 0, data, start, jpeg.length);
        File file = temporary.newFile();
        java.nio.file.Files.write(file.toPath(), data);
        List<RecoveryCandidate> hits = new JpegBlobCarver().carve(file, null);
        assertEquals(1, hits.size());
        assertEquals(start, hits.get(0).extractionOffsetStart);
        assertEquals(jpeg.length, hits.get(0).byteLength);
    }

    @Test public void repeatedPhysicalRewindsReportTheLocalLimitAndScanFurtherPages() throws IOException {
        byte[] data = new byte[220 * 1024];
        byte[] noise = {-1, -40, -1, -32, -1, -1};
        for (int i = 0; i < 10; i++) {
            int start = i * 8;
            System.arraycopy(noise, 0, data, start, noise.length);
            System.arraycopy(noise, 2, data, start + 65539, 4);
        }
        byte[] jpeg = JpegFixture.image(0x115544);
        System.arraycopy(jpeg, 0, data, data.length - jpeg.length, jpeg.length);
        final int[] limits = {0};
        List<RecoveryCandidate> hits = new JpegBlobCarver().carveBytes("mixed", data,
                new JpegBlobCarver.Progress() {
                    @Override public void onLimitReached() { limits[0]++; }
                    @Override public boolean isCancelled() { return false; }
                    @Override public void onCandidateFound(RecoveryCandidate hit) {
                        assertEquals(data.length - jpeg.length, hit.extractionOffsetStart);
                    }
                });
        assertEquals(1, hits.size());
        assertEquals(1, limits[0]);
    }

    @Test
    public void headerFooterBaselineCanOverSegment() {
        byte[] blob = new byte[]{
                (byte) 0xFF, (byte) 0xD8,
                0x00, 0x00,
                (byte) 0xFF, (byte) 0xD9
        };
        JpegBlobCarver carver = new JpegBlobCarver();
        List<RecoveryCandidate> baseline = carver.carveHeaderFooterBaseline("blob.bin", blob);

        assertTrue(baseline.size() >= 1);
        assertEquals("header_footer_baseline", baseline.get(0).extractionMethod);
    }

    @Test
    public void skipsInvalidHeaderNoiseWithoutPartialFlag() {
        byte[] blob = FakeCorpus.corruptedJpegBytes();
        JpegBlobCarver carver = new JpegBlobCarver();
        List<RecoveryCandidate> structured = carver.carveBytes("corrupt.bin", blob, null);

        assertTrue(structured.isEmpty());
    }
}
