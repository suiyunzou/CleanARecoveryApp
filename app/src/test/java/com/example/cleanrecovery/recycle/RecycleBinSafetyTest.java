package com.example.cleanrecovery.recycle;

import static org.junit.Assert.*;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.List;

public class RecycleBinSafetyTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private File root() { return new File(folder.getRoot(), "bin"); }

    private RecycleBin bin() {
        return new RecycleBin(root(), RecycleBin.DEFAULT_RETENTION_MILLIS, RecycleBin.DEFAULT_MAX_BYTES);
    }

    private File sample(String name, int value) throws IOException {
        File file = new File(folder.getRoot(), name);
        Files.write(file.toPath(), new byte[]{(byte) value});
        return file;
    }

    @Test public void fullBinNeverEvictsExistingItemsOrNewSource() throws Exception {
        RecycleBin small = new RecycleBin(root(), RecycleBin.DEFAULT_RETENTION_MILLIS, 1024);
        File older = sample("older", 11);
        assertTrue(small.moveToTrashSync(older));
        RecycleBin.RecycleEntry first = small.listSync().get(0);
        File source = sample("current", 33);
        try (RandomAccessFile bytes = new RandomAccessFile(source, "rw")) {
            bytes.setLength(1024);
        }
        try {
            assertFalse(small.moveToTrashSync(source));
        } catch (IOException rejected) {
            assertTrue(source.exists());
        }
        assertEquals(1024, source.length());
        assertArrayEquals(new byte[]{11}, Files.readAllBytes(first.dataFile(root()).toPath()));
        assertEquals(1, small.listSync().size());
    }

    @Test public void damagedIndexSurvivesStartupListAndNextInsertion() throws Exception {
        RecycleBin initial = bin();
        assertTrue(initial.moveToTrashSync(sample("kept", 42)));
        RecycleBin.RecycleEntry original = initial.listSync().get(0);
        Files.write(original.metaFile(root()).toPath(), new byte[]{'{'});
        RecycleBin restarted = bin();
        assertEquals(0, restarted.cleanupExpiredSync());
        List<RecycleBin.RecycleEntry> visible = restarted.listSync();
        assertEquals(1, visible.size());
        assertTrue(restarted.moveToTrashSync(sample("another", 9)));
        assertArrayEquals(new byte[]{42}, Files.readAllBytes(original.dataFile(root()).toPath()));
    }

    @Test public void legacyNonEmptyFolderIsReadOnlyAndExportsOnlyReviewedChildren() throws Exception {
        RecycleBin bin = bin();
        File dir = new File(root(), "old-folder");
        File data = new File(dir, "data");
        File child = new File(data, "sub/kept.txt");
        assertTrue(child.getParentFile().mkdirs());
        Files.write(child.toPath(), new byte[]{7});
        Files.write(new File(dir, "meta.json").toPath(), new byte[]{'{'});
        RecycleBin.RecycleEntry entry = bin.listSync().get(0);
        assertTrue(entry.canBrowseFolder());
        assertTrue(entry.quarantined);
        assertFalse(entry.canExport());
        assertFalse(bin.permanentDeleteSync(entry.id));
        assertEquals(0, bin.emptyConfirmedSync(bin.listSync()));
        assertEquals(0, bin.cleanupExpiredSync());
        RecycleBin.FolderFile folderRow = bin.folderFilesSync(entry, null).get(0);
        RecycleBin.FolderFile fileRow = bin.folderFilesSync(entry, folderRow).get(0);
        RecycleBin.FolderFile selected = bin.reviewFolderFileSync(entry, fileRow);
        File destination = folder.newFolder("recovered");
        File output = bin.exportFolderFileSync(entry, selected, destination);
        assertArrayEquals(new byte[]{7}, Files.readAllBytes(output.toPath()));
        Files.write(child.toPath(), new byte[]{8});
        assertThrows(IOException.class, () -> bin.exportFolderFileSync(entry, selected, destination));
        assertArrayEquals(new byte[]{8}, Files.readAllBytes(child.toPath()));
        assertArrayEquals(new byte[]{7}, Files.readAllBytes(output.toPath()));
    }

    @Test public void emptyFolderRetainsTypeAfterRename() throws Exception {
        File dir = folder.newFolder("empty");
        RecycleBin bin = bin();
        assertTrue(bin.moveToTrashSync(dir));
        RecycleBin.RecycleEntry entry = bin.listSync().get(0);
        assertTrue(entry.isDirectory);
        assertTrue(bin.restoreSync(entry.id).isDirectory());
    }

    @Test public void capacityMatrixReservesSpaceForMetadataWithoutEviction() throws Exception {
        for (int mebibytes : new int[]{499, 500, 501}) {
            for (boolean occupied : new boolean[]{false, true}) {
                File dir = folder.newFolder("case-" + mebibytes + "-" + occupied);
                File isolatedRoot = new File(dir, "bin");
                RecycleBin bin = new RecycleBin(isolatedRoot, RecycleBin.DEFAULT_RETENTION_MILLIS,
                        RecycleBin.DEFAULT_MAX_BYTES);
                File other = new File(dir, "older");
                if (occupied) {
                    sparse(other, 1024L * 1024);
                    assertTrue(bin.moveToTrashSync(other));
                }
                File source = new File(dir, "large");
                long length = mebibytes * 1024L * 1024;
                sparse(source, length);
                if (mebibytes == 499 && !occupied) {
                    RecycleBin.RecycleEntry entry = bin.trashSync(source);
                    assertTrue(bin.usageBytes() <= RecycleBin.DEFAULT_MAX_BYTES);
                    assertEquals(length, entry.dataFile(isolatedRoot).length());
                    assertFalse(source.exists());
                } else {
                    assertThrows(RecycleBin.CapacityException.class, () -> bin.trashSync(source));
                    assertEquals(length, source.length());
                    assertEquals(occupied ? 1 : 0, bin.listSync().size());
                    if (occupied) assertEquals(1024L * 1024, bin.listSync().get(0).size);
                }
            }
        }
    }

    private static void sparse(File file, long length) throws IOException {
        try (java.nio.channels.SeekableByteChannel channel = Files.newByteChannel(file.toPath(),
                java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.SPARSE)) {
            channel.position(length - 1);
            channel.write(java.nio.ByteBuffer.wrap(new byte[]{42}));
        }
    }

    @Test public void exactCapacityIncludesTheCommittedIndex() throws Exception {
        RecycleBin bin = bin();
        File file = sample("edge", 1);
        RecycleBin.RecycleEntry first = bin.trashSync(file);
        long required = bin.usageBytes();
        bin.restoreExpectedSync(first);
        RecycleBin almost = new RecycleBin(root(), RecycleBin.DEFAULT_RETENTION_MILLIS, required - 1);
        assertThrows(RecycleBin.CapacityException.class, () -> almost.trashSync(file));
        assertTrue(file.exists());
        RecycleBin exact = new RecycleBin(root(), RecycleBin.DEFAULT_RETENTION_MILLIS, required);
        assertTrue(exact.moveToTrashSync(file));
        assertEquals(required, exact.usageBytes());
    }

    @Test public void interruptionBeforeCommitAllowsOnlyNonDestructiveExport() throws Exception {
        RecycleBin bin = bin();
        RecycleBin.RecycleEntry saved = bin.trashSync(sample("pending", 18));
        File meta = saved.metaFile(root());
        Files.move(meta.toPath(), new File(meta.getParentFile(), "pending.json").toPath());
        RecycleBin restarted = bin();
        List<RecycleBin.RecycleEntry> current = restarted.listSync();
        assertEquals(1, current.size());
        assertTrue(current.get(0).quarantined);
        assertEquals(0, restarted.cleanupExpiredSync());
        assertFalse(restarted.permanentDeleteSync(saved.id));
        assertEquals(0, restarted.emptyConfirmedSync(current));
        assertThrows(IOException.class, () -> restarted.restoreExpectedSync(saved));
        File exported = restarted.exportSync(current.get(0), folder.newFolder("exports"));
        assertArrayEquals(new byte[]{18}, Files.readAllBytes(exported.toPath()));
        assertTrue(saved.dataFile(root()).exists());
    }

    @Test public void damagedIndexAndLengthMismatchRemainExportable() throws Exception {
        RecycleBin bin = bin();
        RecycleBin.RecycleEntry a = bin.trashSync(sample("bad-json", 11));
        RecycleBin.RecycleEntry b = bin.trashSync(sample("wrong-size", 22));
        Files.write(a.metaFile(root()).toPath(), new byte[]{'{'});
        Files.write(b.dataFile(root()).toPath(), new byte[]{1, 2});
        File output = folder.newFolder("output");
        List<RecycleBin.RecycleEntry> entries = bin.listSync();
        assertEquals(2, entries.size());
        for (RecycleBin.RecycleEntry entry : entries) {
            assertTrue(entry.quarantined);
            File export = bin.exportSync(entry, output);
            assertArrayEquals(Files.readAllBytes(entry.dataFile(root()).toPath()), Files.readAllBytes(export.toPath()));
        }
        assertEquals(0, bin.emptyConfirmedSync(entries));
    }

    @Test public void clearOnlyRemovesConfirmedUnchangedEntries() throws Exception {
        RecycleBin one = bin();
        RecycleBin two = bin();
        RecycleBin.RecycleEntry unchanged = one.trashSync(sample("old", 1));
        RecycleBin.RecycleEntry replaced = one.trashSync(sample("changed", 2));
        RecycleBin.RecycleEntry revision = two.trashSync(sample("metadata", 3));
        List<RecycleBin.RecycleEntry> confirmed = one.listSync();
        RecycleBin.RecycleEntry recent = two.trashSync(sample("new", 4));
        File data = replaced.dataFile(root());
        long time = data.lastModified();
        Files.write(data.toPath(), new byte[]{7});
        assertTrue(data.setLastModified(time));
        Files.write(revision.metaFile(root()).toPath(), new byte[]{' '},
                java.nio.file.StandardOpenOption.APPEND);
        assertEquals(1, one.emptyConfirmedSync(confirmed));
        assertFalse(unchanged.dataFile(root()).exists());
        assertArrayEquals(new byte[]{7}, Files.readAllBytes(data.toPath()));
        assertTrue(revision.dataFile(root()).exists());
        assertTrue(recent.dataFile(root()).exists());
        assertEquals(0, two.emptyConfirmedSync(confirmed));
    }

    @Test public void expiredLegacyIndexStillAllowsManualRestore() throws Exception {
        RecycleBin bin = bin();
        RecycleBin.RecycleEntry entry = bin.trashSync(sample("legacy", 61));
        File meta = entry.metaFile(root());
        org.json.JSONObject old = new org.json.JSONObject(new String(
                Files.readAllBytes(meta.toPath()), java.nio.charset.StandardCharsets.UTF_8));
        old.remove("sha256");
        old.remove("entryChecksum");
        old.put("deletedAt", 1L);
        old.put("expiresAt", 2L);
        Files.write(meta.toPath(), old.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(0, bin.cleanupExpiredSync());
        assertFalse(bin.listSync().get(0).quarantined);
        assertArrayEquals(new byte[]{61}, Files.readAllBytes(bin.restoreSync(entry.id).toPath()));
    }

    @Test public void expiredNewEntryRequiresVerifiedIndexAndPayload() throws Exception {
        RecycleBin bin = new RecycleBin(root(), 1, 4096);
        RecycleBin.RecycleEntry ok = bin.trashSync(sample("good", 1));
        RecycleBin.RecycleEntry bad = bin.trashSync(sample("bad", 2));
        Files.write(bad.dataFile(root()).toPath(), new byte[]{5});
        while (System.currentTimeMillis() <= bad.expiresAt) Thread.sleep(2);
        assertEquals(1, bin.cleanupExpiredSync());
        assertFalse(ok.dataFile(root()).exists());
        assertTrue(bad.dataFile(root()).exists());
    }

    @Test public void duplicateNamesUndoOnlyTheSelectedOperation() throws Exception {
        RecycleBin bin = bin();
        File first = new File(folder.newFolder("a"), "same");
        File second = new File(folder.newFolder("b"), "same");
        Files.write(first.toPath(), new byte[]{1});
        Files.write(second.toPath(), new byte[]{2});
        FileOperation receipt = FileOperation.perform(bin, FileOperation.Kind.TRASH, first, null);
        FileOperation other = FileOperation.perform(bin, FileOperation.Kind.TRASH, second, null);
        assertNotEquals(receipt.id, other.id);
        receipt.undo(bin);
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(first.toPath()));
        assertFalse(second.exists());
        assertThrows(IOException.class, () -> receipt.undo(bin));
        Files.write(second.toPath(), new byte[]{3});
        assertThrows(IOException.class, () -> other.undo(bin));
        assertArrayEquals(new byte[]{3}, Files.readAllBytes(second.toPath()));
        assertEquals(1, bin.listSync().size());
    }

    @Test public void undoNeverDeletesAReplacementOrOverwritesReoccupiedSource() throws Exception {
        for (FileOperation.Kind kind : new FileOperation.Kind[]{FileOperation.Kind.MOVE, FileOperation.Kind.COPY}) {
            RecycleBin bin = bin();
            File source = sample("from-" + kind, 7);
            File target = new File(folder.getRoot(), "to-" + kind);
            FileOperation receipt = FileOperation.perform(bin, kind, source, target);
            Files.write(target.toPath(), new byte[]{8});
            assertThrows(IOException.class, () -> receipt.undo(bin));
            assertArrayEquals(new byte[]{8}, Files.readAllBytes(target.toPath()));

            File original = sample("original-" + kind, 10);
            File result = new File(folder.getRoot(), "result-" + kind);
            FileOperation other = FileOperation.perform(bin, kind, original, result);
            Files.write(original.toPath(), new byte[]{11});
            assertThrows(IOException.class, () -> other.undo(bin));
            assertArrayEquals(new byte[]{11}, Files.readAllBytes(original.toPath()));
            assertArrayEquals(new byte[]{10}, Files.readAllBytes(result.toPath()));
        }
    }

    @Test public void undoValidCopyAndMoveKeepsOriginalReadable() throws Exception {
        RecycleBin bin = bin();
        File original = sample("original", 7);
        for (FileOperation.Kind kind : new FileOperation.Kind[]{FileOperation.Kind.MOVE, FileOperation.Kind.COPY}) {
            File target = new File(folder.getRoot(), "result-" + kind);
            FileOperation receipt = FileOperation.perform(bin, kind, original, target);
            receipt.undo(bin);
            assertArrayEquals(new byte[]{7}, Files.readAllBytes(original.toPath()));
            assertFalse(target.exists());
        }
    }

    @Test public void shortReadsAreRetriedButTruncatedInputFails() throws Exception {
        byte[] expected = new byte[]{1, 2, 3, 4};
        java.io.InputStream partial = new java.io.ByteArrayInputStream(expected) {
            @Override public int read(byte[] bytes, int off, int len) {
                return super.read(bytes, off, Math.min(1, len));
            }
        };
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        CheckedFiles.transferExactly(partial, out, expected.length);
        assertArrayEquals(expected, out.toByteArray());
        assertThrows(IOException.class, () -> CheckedFiles.transferExactly(
                new java.io.ByteArrayInputStream(expected), out, expected.length + 1));
        assertThrows(IOException.class, () -> CheckedFiles.transferExactly(
                new java.io.ByteArrayInputStream(expected), out, expected.length - 1));
    }

    @Test public void unreadableOrNonemptyDirectoryNeverMoves() throws Exception {
        File directory = folder.newFolder("contains-data");
        File child = new File(directory, "child");
        Files.write(child.toPath(), new byte[]{55});
        assertThrows(IOException.class, () -> bin().trashSync(directory));
        assertArrayEquals(new byte[]{55}, Files.readAllBytes(child.toPath()));
        assertTrue(bin().listSync().isEmpty());
    }

    @Test public void parallelAdmissionCannotOversubscribeRemainingQuota() throws Exception {
        RecycleBin a = new RecycleBin(root(), RecycleBin.DEFAULT_RETENTION_MILLIS, 1200);
        RecycleBin b = new RecycleBin(root(), RecycleBin.DEFAULT_RETENTION_MILLIS, 1200);
        File first = new File(folder.getRoot(), "first");
        File second = new File(folder.getRoot(), "second");
        sparse(first, 680);
        sparse(second, 680);
        java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(3);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        try {
            java.util.concurrent.Future<Boolean> aResult = pool.submit(() -> admit(a, first, start));
            java.util.concurrent.Future<Boolean> bResult = pool.submit(() -> admit(b, second, start));
            java.util.concurrent.Future<Integer> count = pool.submit(() -> {
                start.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return bin().cleanupExpiredSync();
            });
            assertNotEquals(aResult.get(), bResult.get());
            assertEquals(0, (int) count.get());
            assertNotEquals(first.exists(), second.exists());
            assertEquals(1, a.listSync().size());
            assertEquals(680, a.listSync().get(0).size);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test public void renamePreservesOccupiedTargetAndSupportsNonemptyDirectory() throws Exception {
        RecycleBin bin = bin();
        File from = sample("renaming", 7);
        File taken = sample("occupied", 8);
        assertThrows(IOException.class, () -> FileOperation.rename(bin, from, taken));
        assertArrayEquals(new byte[]{7}, Files.readAllBytes(from.toPath()));
        assertArrayEquals(new byte[]{8}, Files.readAllBytes(taken.toPath()));
        File dir = folder.newFolder("dir");
        Files.write(new File(dir, "child").toPath(), new byte[]{9});
        File renamed = new File(folder.getRoot(), "renamed");
        FileOperation.rename(bin, dir, renamed);
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(new File(renamed, "child").toPath()));
        assertThrows(IOException.class, () -> FileOperation.rename(bin, from, new File(renamed, "moved")));
    }

    @Test public void interruptedEmptyReservationIsNotARecoverableFile() throws Exception {
        RecycleBin bin = bin();
        RecycleBin.RecycleEntry saved = bin.trashSync(sample("pending-original", 22));
        File meta = saved.metaFile(root());
        Files.move(meta.toPath(), new File(meta.getParentFile(), "pending.json").toPath());
        File source = sample("pending-original", 22);
        File exports = folder.newFolder("copies");
        File data = saved.dataFile(root());
        for (byte[] invalid : new byte[][]{new byte[0], new byte[]{33}}) {
            Files.write(data.toPath(), invalid);
            RecycleBin restarted = bin();
            RecycleBin.RecycleEntry reserved = restarted.listSync().get(0);
            assertTrue(reserved.quarantined);
            assertFalse(reserved.canExport());
            assertEquals(invalid.length > 0, reserved.canExportUnverified());
            if (invalid.length == 0) {
                assertThrows(IOException.class, () -> restarted.exportUnverifiedSync(reserved, exports));
            }
            assertThrows(IOException.class, () -> restarted.exportSync(reserved, exports));
            assertEquals(0, restarted.cleanupExpiredSync());
            assertEquals(0, restarted.emptyConfirmedSync(restarted.listSync()));
            assertArrayEquals(new byte[]{22}, Files.readAllBytes(source.toPath()));
            assertArrayEquals(invalid, Files.readAllBytes(data.toPath()));
            assertEquals(0, exports.listFiles().length);
        }
    }

    @Test public void brokenPendingIntentKeepsOnlyCopyForExplicitUnverifiedExport() throws Exception {
        RecycleBin bin = bin();
        File source = sample("only-copy", 79);
        RecycleBin.RecycleEntry saved = bin.trashSync(source);
        File meta = saved.metaFile(root());
        File pending = new File(meta.getParentFile(), "pending.json");
        Files.move(meta.toPath(), pending.toPath());
        Files.write(pending.toPath(), new byte[]{'{'});
        File output = folder.newFolder("copies");
        RecycleBin restarted = bin();
        RecycleBin.RecycleEntry current = restarted.listSync().get(0);
        assertTrue(current.quarantined);
        assertFalse(current.canExport());
        assertTrue(current.canExportUnverified());
        assertThrows(IOException.class, () -> restarted.restoreExpectedSync(current));
        assertThrows(IOException.class, () -> restarted.exportSync(current, output));
        assertEquals(0, restarted.cleanupExpiredSync());
        assertEquals(0, restarted.emptyConfirmedSync(restarted.listSync()));
        assertFalse(restarted.permanentDeleteSync(current.id));
        File exported = restarted.exportUnverifiedSync(current, output);
        assertTrue(exported.getName().startsWith("unverified-"));
        assertArrayEquals(new byte[]{79}, Files.readAllBytes(exported.toPath()));
        assertArrayEquals(new byte[]{79}, Files.readAllBytes(current.dataFile(root()).toPath()));
        assertFalse(source.exists());
        Files.write(current.dataFile(root()).toPath(), new byte[]{80});
        assertThrows(IOException.class, () -> restarted.exportUnverifiedSync(current, output));
        assertEquals(1, output.listFiles().length);
    }

    @Test public void occupiedLegacyRestoreDestinationIsNeverReplaced() throws Exception {
        RecycleBin bin = bin();
        RecycleBin.RecycleEntry saved = bin.trashSync(sample("kept", 8));
        File replacement = sample("kept", 13);
        assertThrows(IOException.class, () -> bin.restoreSync(saved.id));
        assertThrows(IOException.class, () -> bin.restoreByNameSync("kept"));
        assertArrayEquals(new byte[]{13}, Files.readAllBytes(replacement.toPath()));
        assertArrayEquals(new byte[]{8}, Files.readAllBytes(saved.dataFile(root()).toPath()));
    }

    private static boolean admit(RecycleBin bin, File source, java.util.concurrent.CyclicBarrier start)
            throws Exception {
        start.await(5, java.util.concurrent.TimeUnit.SECONDS);
        try {
            return bin.moveToTrashSync(source);
        } catch (RecycleBin.CapacityException full) {
            return false;
        }
    }
}
