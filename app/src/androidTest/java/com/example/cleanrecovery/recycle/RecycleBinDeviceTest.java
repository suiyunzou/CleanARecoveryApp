package com.example.cleanrecovery.recycle;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;

/** Exercises Android lstat, fsync and rename on throwaway data only. */
@RunWith(AndroidJUnit4.class)
public final class RecycleBinDeviceTest {
    private TemporaryFolder temporary;
    private File root;
    private RecycleBin bin;

    @Before public void setUp() throws IOException {
        assumeTrue("Requires isolated application data",
                "true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        File cache = InstrumentationRegistry.getInstrumentation().getTargetContext().getCacheDir();
        // /data/user/0 may be a platform alias. Resolve only the Context-provided parent,
        // never a caller-supplied source or the trash directory itself.
        File parent = cache.getCanonicalFile();
        android.util.Log.i("S0Recovery", "fixture=cache platform_alias=" + !cache.equals(parent));
        temporary = new TemporaryFolder(parent);
        temporary.create();
        assertEquals(parent, temporary.getRoot().getCanonicalFile().getParentFile());
        root = temporary.newFolder("bin");
        assertTrue("Private bin must exist", root.isDirectory());
        assertTrue("Private bin must have no further aliases", root.equals(root.getCanonicalFile()));
        bin = new RecycleBin(root, RecycleBin.DEFAULT_RETENTION_MILLIS, 8192);
        File child = new File(temporary.getRoot(), "probe");
        assertTrue("Missing destination resolves under fixture parent",
                child.getAbsoluteFile().equals(child.getCanonicalFile()));
        assertTrue("Private child must pass storage boundary", bin.allowed(child));
    }

    @After public void tearDown() {
        if (bin != null) bin.shutdown();
        if (temporary != null) temporary.delete();
    }

    @Test public void moveRestoreAndUndoUseTheExactObject() throws Exception {
        File source = create("原文件.pdf", 81);
        FileOperation removal = FileOperation.perform(bin, FileOperation.Kind.TRASH, source, null);
        assertFalse(source.exists());
        assertEquals(removal.id, bin.listSync().get(0).id);
        removal.undo(bin);
        check(source, 81);
        File copy = new File(temporary.getRoot(), "copy.pdf");
        FileOperation duplicate = FileOperation.perform(bin, FileOperation.Kind.COPY, source, copy);
        check(copy, 81);
        duplicate.undo(bin);
        check(source, 81);
        assertFalse(copy.exists());

        File moved = new File(temporary.getRoot(), "moved.pdf");
        FileOperation movement = FileOperation.perform(bin, FileOperation.Kind.MOVE, source, moved);
        create("原文件.pdf", 99);
        try {
            movement.undo(bin);
            fail("Reoccupied path must not be overwritten");
        } catch (IOException expected) {
            check(source, 99);
            check(moved, 81);
        }
    }

    @Test public void realDirectoryTypeSurvivesRoundTrip() throws Exception {
        File original = temporary.newFolder("empty");
        RecycleBin.RecycleEntry saved = bin.trashSync(original);
        assertTrue(saved.isDirectory);
        assertTrue(bin.restoreExpectedSync(saved).isDirectory());
    }

    @Test public void clearKeepsNewCorruptAndChangedEntries() throws Exception {
        RecycleBin.RecycleEntry before = bin.trashSync(create("unchanged", 1));
        RecycleBin.RecycleEntry changed = bin.trashSync(create("changed", 2));
        RecycleBin.RecycleEntry broken = bin.trashSync(create("damaged", 3));
        List<RecycleBin.RecycleEntry> confirmed = bin.listSync();
        write(changed.dataFile(root), 12);
        write(broken.metaFile(root), 13);
        RecycleBin restarted = new RecycleBin(root, RecycleBin.DEFAULT_RETENTION_MILLIS, 8192);
        try {
            assertEquals(0, restarted.cleanupExpiredSync());
            RecycleBin.RecycleEntry late = restarted.trashSync(create("new", 4));
            assertEquals(1, bin.emptyConfirmedSync(confirmed));
            assertFalse(before.dataFile(root).exists());
            check(changed.dataFile(root), 12);
            check(broken.dataFile(root), 3);
            check(late.dataFile(root), 4);
            File out = temporary.newFolder("exports");
            int exported = 0;
            for (RecycleBin.RecycleEntry entry : restarted.listSync()) {
                if (!entry.quarantined) continue;
                check(restarted.exportSync(entry, out), entry.id.equals(broken.id) ? 3 : 12);
                exported++;
            }
            assertEquals(2, exported);
        } finally {
            restarted.shutdown();
        }
    }

    @Test public void limitedSpaceLeavesTheSourceUntouched() throws Exception {
        File original = create("cannot-fit", 33);
        RecycleBin tiny = new RecycleBin(root, RecycleBin.DEFAULT_RETENTION_MILLIS, 2);
        try {
            tiny.trashSync(original);
            fail("The entry index alone cannot fit in 2 bytes");
        } catch (RecycleBin.CapacityException expected) {
            check(original, 33);
            assertTrue(tiny.listSync().isEmpty());
        } finally {
            tiny.shutdown();
        }
    }

    @Test public void aliasBelowThePrivateFixtureRootIsStillRejected() throws Exception {
        File dir = temporary.newFolder("normal");
        File original = new File(dir, "fixture");
        write(original, 42);
        File alias = new File(temporary.getRoot(), "alias");
        try {
            android.system.Os.symlink(dir.getAbsolutePath(), alias.getAbsolutePath());
            try {
                bin.trashSync(new File(alias, original.getName()));
                fail("A user-selected alias must not be accepted as the real path");
            } catch (IOException expected) {
                check(original, 42);
                assertTrue(bin.listSync().isEmpty());
            }
        } finally {
            if (alias.exists()) android.system.Os.remove(alias.getAbsolutePath());
        }
    }

    @Test public void renameDoesNotOverwriteAnExistingName() throws Exception {
        File source = create("before", 51);
        File taken = create("taken", 52);
        try {
            FileOperation.rename(bin, source, taken);
            fail("An occupied path cannot be replaced");
        } catch (IOException expected) {
            check(source, 51);
            check(taken, 52);
        }
        File target = new File(temporary.getRoot(), "after");
        FileOperation.rename(bin, source, target);
        assertFalse(source.exists());
        check(target, 51);
    }

    @Test public void interruptedReservationCannotBeReportedAsARecoveredCopy() throws Exception {
        RecycleBin.RecycleEntry entry = bin.trashSync(create("original", 1));
        File data = entry.dataFile(root);
        File meta = entry.metaFile(root);
        assertTrue(meta.renameTo(new File(meta.getParentFile(), "pending.json")));
        File original = create("original", 1);
        File destination = temporary.newFolder("exports");
        for (int size = 0; size <= 1; size++) {
            try (FileOutputStream out = new FileOutputStream(data)) {
                if (size == 1) out.write(2);
            }
            RecycleBin.RecycleEntry current = bin.listSync().get(0);
            assertTrue(current.quarantined);
            assertFalse(current.canExport());
            assertEquals(size != 0, current.canExportUnverified());
            try {
                bin.exportSync(current, destination);
                fail("Length or digest mismatch must block export");
            } catch (IOException expected) {
                assertEquals(0, destination.listFiles().length);
                assertEquals(0, bin.emptyConfirmedSync(bin.listSync()));
                assertEquals(size, data.length());
                check(original, 1);
            }
        }
        write(data, 1);
        RecycleBin.RecycleEntry complete = bin.listSync().get(0);
        assertTrue(complete.quarantined);
        assertTrue(complete.canExport());
        check(bin.exportSync(complete, destination), 1);
        check(data, 1);
    }

    @Test public void brokenIntentAllowsOnlyExplicitUnverifiedCopy() throws Exception {
        File original = create("lonely", 63);
        RecycleBin.RecycleEntry entry = bin.trashSync(original);
        File meta = entry.metaFile(root);
        File pending = new File(meta.getParentFile(), "pending.json");
        assertTrue(meta.renameTo(pending));
        write(pending, '{');
        File destination = temporary.newFolder("exports");
        RecycleBin.RecycleEntry isolated = bin.listSync().get(0);
        assertTrue(isolated.quarantined);
        assertFalse(isolated.canExport());
        assertTrue(isolated.canExportUnverified());
        assertFalse(bin.permanentDeleteSync(isolated.id));
        assertEquals(0, bin.emptyConfirmedSync(bin.listSync()));
        File copy = bin.exportUnverifiedSync(isolated, destination);
        assertTrue(copy.getName().startsWith("unverified-"));
        check(copy, 63);
        check(entry.dataFile(root), 63);
        assertFalse(original.exists());
    }

    private File create(String name, int value) throws IOException {
        File file = temporary.newFile(name);
        write(file, value);
        return file;
    }

    private static void write(File file, int value) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(value);
            out.getFD().sync();
        }
    }

    private static void check(File file, int value) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            assertEquals(value, in.read());
            assertEquals(-1, in.read());
        }
    }
}
