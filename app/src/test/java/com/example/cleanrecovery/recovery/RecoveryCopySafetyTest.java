package com.example.cleanrecovery.recovery;

import static org.junit.Assert.*;

import com.example.cleanrecovery.experiment.jpeg.JpegFixture;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class RecoveryCopySafetyTest {
    @Rule public final TemporaryFolder tmp = new TemporaryFolder();

    private RecoveryItem item(String path, long length, boolean slice) {
        return new RecoveryItem(RecoveryType.IMAGE, "sample.jpg", path, length, 0, 0, 0,
                true, slice ? RecoverySourceKind.CARVED_FROM_KNOWN_BLOB
                            : RecoverySourceKind.VISIBLE_SHARED_FILE);
    }

    private File source() throws IOException {
        File file = tmp.newFile("sample.bin");
        Files.write(file.toPath(), new byte[] {9, 1, 2, 3, 8});
        return file;
    }

    @Test public void changedEmbeddedImageOfSameLengthCannotBeExported() throws Exception {
        File file = tmp.newFile("photo_blob");
        Files.write(file.toPath(), JpegFixture.pair());
        com.example.cleanrecovery.experiment.RecoveryCandidate candidate =
                new com.example.cleanrecovery.experiment.cache.CacheProfileScanner().scanFile(file, null).get(0);
        RecoveryItem scanned = RecoveryCandidateMapper.anyType(candidate);
        assertNotNull(scanned);
        assertEquals(candidate.sha256, scanned.expectedSha256);
        byte[] data = Files.readAllBytes(file.toPath());
        data[(int) candidate.extractionOffsetStart] ^= 1;
        Files.write(file.toPath(), data);
        File dest = new File(tmp.getRoot(), "stale.jpg");
        assertThrows(IOException.class, () -> RecoveryCopier.copySource(null, scanned, dest));
        assertFalse(dest.exists());
    }

    @Test public void retryUsesOnlyMatchingSealedStagingAndKeepsUnsealedData() throws Exception {
        File file = source();
        RecoveryItem source = item(file.getPath(), file.length(), false);
        File root = tmp.newFolder("operations");
        File stage = tmp.newFile(".recovery-verified.part");
        File pending = tmp.newFile(".recovery-incomplete.part");
        File output = new File(tmp.getRoot(), "export.jpg");
        Files.write(stage.toPath(), Files.readAllBytes(file.toPath()));
        Files.write(pending.toPath(), new byte[]{9});
        File alias = new File(new File(root.getParentFile(), "."), root.getName());
        RecoveryExportJournal journal = new RecoveryExportJournal(alias);
        journal.begin(source, pending, new File(tmp.getRoot(), "other.jpg"));
        String hash = RecoveryExportJournal.digest(stage);
        journal.begin(source, stage, output).ready(stage.length(), hash);

        java.util.List<RecoveryCopier.PendingExport> todo = new java.util.ArrayList<>();
        assertEquals(0, journal.reconcile(todo));
        assertEquals(2, todo.size());
        assertTrue(stage.exists());
        assertNull(journal.previous(source, tmp.getRoot(), RecoveryExportJournal.digest(pending)));
        assertNull(journal.previous(source, tmp.newFolder("other"), hash));
        assertFalse(output.exists());
        assertEquals(output, journal.previous(source, tmp.getRoot(), hash));
        assertArrayEquals(Files.readAllBytes(file.toPath()), Files.readAllBytes(output.toPath()));
        assertFalse(stage.exists());
        assertTrue(pending.exists());
        todo.clear();
        assertEquals(0, journal.reconcile(todo));
        assertEquals(1, todo.size());
        assertEquals(pending.getAbsolutePath(), todo.get(0).staging);
        assertFalse(todo.get(0).sealed);
    }

    @Test public void temporarySourceFailureDoesNotMakeAnEligibleSourceIndexOnlyForever() throws Exception {
        File file = new File(tmp.getRoot(), "disconnected.jpg");
        RecoveryItem missing = RecoveryCopier.checked(null, item(file.getPath(), 3, false));
        assertFalse(missing.recoverable);
        assertTrue(missing.sourceEligible);
        Files.write(file.toPath(), new byte[]{1, 2, 3});
        assertTrue(RecoveryCopier.checked(null, missing).recoverable);
        RecoveryItem clue = new RecoveryItem(RecoveryType.IMAGE, "note", file.getPath(), 3, 0, 0, 0, false,
                RecoverySourceKind.LOG_EVIDENCE_ONLY, false, 0);
        assertFalse(RecoveryCopier.checked(null, clue).recoverable);
        File empty = tmp.newFile("empty.txt");
        assertTrue(RecoveryCopier.checked(null, new RecoveryItem(RecoveryType.DOCUMENT,
                empty.getName(), empty.getPath(), 0, 0, 0, 0, false)).recoverable);
    }

    @Test public void interruptedRegistrationRecognizesOnlyExactFinalFile() throws Exception {
        File file = source();
        RecoveryItem source = item(file.getPath(), file.length(), false);
        File root = tmp.newFolder("operations");
        File stage = tmp.newFile(".recovery-sample.part");
        File output = new File(tmp.getRoot(), "export.jpg");
        Files.write(stage.toPath(), Files.readAllBytes(file.toPath()));
        RecoveryExportJournal journal = new RecoveryExportJournal(root);
        RecoveryExportJournal.Record record = journal.begin(source, stage, output);
        String hash = RecoveryExportJournal.digest(stage);
        record.ready(stage.length(), hash);
        assertEquals(0, journal.reconcile());
        assertTrue(stage.exists());
        Files.move(stage.toPath(), output.toPath());
        assertEquals(1, new RecoveryExportJournal(root).reconcile());
        assertEquals(0, journal.reconcile());
        assertEquals(output, journal.previous(source, output.getParentFile(), hash));
        Files.write(output.toPath(), new byte[]{1, 2, 3, 4, 5});
        assertNull(journal.previous(source, output.getParentFile(), hash));
        assertArrayEquals(new byte[]{1, 2, 3, 4, 5}, Files.readAllBytes(output.toPath()));
    }

    @Test public void truncatedRangeDoesNotPublishPartialOutput() throws IOException {
        File file = source();
        File target = new File(tmp.getRoot(), "export");
        assertThrows(IOException.class, () -> RecoveryCopier.copySource(null, item(file + "#2", 4, true), target));
        assertFalse(target.exists());
        assertEquals(5, file.length());
    }

    @Test public void zeroOrOverflowingRangeRejected() throws IOException {
        File file = source();
        File target = new File(tmp.getRoot(), "export");
        for (long size : new long[] {0, -1, Long.MAX_VALUE}) {
            assertThrows(IOException.class, () -> RecoveryCopier.copySource(null, item(file + "#1", size, true), target));
            assertFalse(target.exists());
        }
    }

    @Test public void staleLengthOrIndexOnlyDoesNotCountAsSuccess() throws IOException {
        File file = source();
        File target = new File(tmp.getRoot(), "export");
        assertThrows(IOException.class, () -> RecoveryCopier.copySource(null, item(file.getPath(), 6, false), target));
        RecoveryItem hint = new RecoveryItem(RecoveryType.IMAGE, "sample.jpg", file.getPath(), 5, 0, 0, 0,
                true, RecoverySourceKind.LOG_EVIDENCE_ONLY, false, 0);
        assertThrows(IOException.class, () -> RecoveryCopier.copySource(null, hint, target));
        assertFalse(target.exists());
    }

    @Test public void existingDestinationIsNeverTruncated() throws IOException {
        File file = source();
        File target = tmp.newFile("export");
        Files.write(target.toPath(), new byte[] {7});
        assertThrows(IOException.class, () -> RecoveryCopier.copySource(null, item(file.getPath(), 5, false), target));
        assertArrayEquals(new byte[] {7}, Files.readAllBytes(target.toPath()));
    }

    @Test public void ordinaryFilenameEndingWithNumericHashIsNotASlice() throws IOException {
        File file = source();
        File real = tmp.newFile("sample.bin#2");
        Files.write(real.toPath(), new byte[] {6, 7, 8});
        File target = new File(tmp.getRoot(), "export");
        RecoveryCopier.copySource(null, item(real.getPath(), 3, false), target);
        assertArrayEquals(new byte[] {6, 7, 8}, Files.readAllBytes(target.toPath()));
        assertEquals(5, file.length());
    }

    @Test public void streamLengthsAndShortReadsAreVerified() throws IOException {
        byte[] payload = new byte[] {2, 9, 7, 8};
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayInputStream limited = new java.io.ByteArrayInputStream(payload) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 1));
            }
        };
        assertEquals(4, RecoveryCopier.copyChecked(limited, out, -1, false));
        assertArrayEquals(payload, out.toByteArray());
        assertThrows(IOException.class, () -> RecoveryCopier.copyChecked(
                new java.io.ByteArrayInputStream(payload), out, 3, false));
        assertThrows(IOException.class, () -> RecoveryCopier.copyChecked(
                new java.io.ByteArrayInputStream(payload), out, 5, false));
    }

    @Test public void profileScannerSlicesAndOlderSnapshotsRetainExactBytes() throws IOException {
        File file = tmp.newFile("photo_blob");
        Files.write(file.toPath(), JpegFixture.pair());
        com.example.cleanrecovery.experiment.RecoveryCandidate candidate =
                new com.example.cleanrecovery.experiment.cache.CacheProfileScanner().scanFile(file, null).get(0);
        RecoveryItem fromScanner = RecoveryCandidateMapper.toRecoveryItem(candidate, RecoveryType.IMAGE);
        assertEquals(RecoverySourceKind.CARVED_FROM_KNOWN_BLOB, fromScanner.sourceKind);
        RecoveryItem old = new RecoveryItem(RecoveryType.IMAGE, "photo.jpg", file + "#4", JpegFixture.image(0xff1100).length, 0, 0, 0, true,
                RecoverySourceKind.OEM_GALLERY_CACHE);
        for (RecoveryItem item : new RecoveryItem[] {fromScanner, old}) {
            File target = new File(tmp.getRoot(), item.sourceKind.name());
            RecoveryCopier.copySource(null, item, target);
            assertArrayEquals(JpegFixture.image(0xff1100),
                    Files.readAllBytes(target.toPath()));
        }
    }

    @Test public void knownSliceCopyIsExact() throws IOException {
        File file = source();
        File target = new File(tmp.getRoot(), "export");
        RecoveryCopier.copySource(null, item(file + "#1", 3, true), target);
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(target.toPath()));
    }
}
