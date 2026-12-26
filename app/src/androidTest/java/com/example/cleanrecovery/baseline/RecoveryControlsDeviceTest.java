package com.example.cleanrecovery.baseline;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import android.graphics.Bitmap;
import android.graphics.pdf.PdfDocument;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.example.cleanrecovery.algorithm.FileSignatureProbe;
import com.example.cleanrecovery.experiment.RecoveryCandidate;
import com.example.cleanrecovery.experiment.cache.CacheProfileScanner;
import com.example.cleanrecovery.recycle.RecycleBin;
import com.example.cleanrecovery.scan.CacheProfilePathWalker;

import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;

import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * S0 emulator controls. The denominator is three test objects per scenario.
 * No device-wide search, raw partition, cloud backup or post-delete reinjection.
 * The packaged video seed is outside the isolated search space.
 */
@RunWith(AndroidJUnit4.class)
public final class RecoveryControlsDeviceTest {
    private static final String TAG = "S0Recovery";
    private enum Group { APP_TRASH, KNOWN_COPY, NO_KNOWN_COPY }
    private static final String[] FILES = {"sample.png", "sample.pdf", "sample.mp4"};
    private static final String[] MIMES = {"image/png", "application/pdf", "video/mp4"};

    @Test public void appTrashRestoresThreeOriginals() throws Exception {
        exercise(Group.APP_TRASH);
    }

    @Test public void deletedWithPreexistingCopies() throws Exception {
        exercise(Group.KNOWN_COPY);
    }

    @Test public void permanentlyDeletedWithoutAccessibleCopies() throws Exception {
        exercise(Group.NO_KNOWN_COPY);
    }

    private static void exercise(Group group) throws Exception {
        assumeTrue("Isolated S0 device only",
                "true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        File privateRoot = InstrumentationRegistry.getInstrumentation().getTargetContext().getNoBackupFilesDir();
        // Resolve the trusted platform alias before creating any sample paths. RecycleBin
        // continues to reject aliases under the fixture, including replaced payloads.
        File parent = privateRoot.getCanonicalFile();
        Log.i(TAG, "fixture=noBackup platform_alias=" + !privateRoot.equals(parent));
        TemporaryFolder workspace = new TemporaryFolder(parent);
        workspace.create();
        try {
            assertEquals(parent, workspace.getRoot().getCanonicalFile().getParentFile());
            File originals = workspace.newFolder("originals");
            File copies = workspace.newFolder(".thumbnails");
            File trash = workspace.newFolder("bin");
            Map<String, byte[]> expected = new HashMap<>();
            Map<String, String> mimeByName = new HashMap<>();
            for (int i = 0; i < FILES.length; i++) {
                File source = new File(originals, FILES[i]);
                generate(source, group, i);
                assertEquals(MIMES[i], signature(source));
                expected.put(source.getName(), digest(source));
                mimeByName.put(source.getName(), MIMES[i]);
                if (group == Group.KNOWN_COPY) {
                    File copy = new File(copies, source.getName());
                    try (InputStream in = new FileInputStream(source);
                         OutputStream out = new FileOutputStream(copy)) {
                        copyBytes(in, out);
                    }
                    assertArrayEquals(expected.get(source.getName()), digest(copy));
                }
            }
            Log.i(TAG, "group=" + group + " originals=" + expected.size()
                    + " SHA256_precomputed=true format=PNG,PDF,MP4 scope=private_test_tree"
                    + " raw_partition=false apk_seed_excluded=true device=" + Build.MODEL
                    + " sdk=" + Build.VERSION.SDK_INT);
            deleteOriginals(group, originals, trash);
            assertEmpty(originals);
            // From here on, observations come only from the remaining private test tree.
            RecycleBin reopened = new RecycleBin(trash, RecycleBin.DEFAULT_RETENTION_MILLIS,
                    RecycleBin.DEFAULT_MAX_BYTES);
            int restored;
            try {
                List<RecycleBin.RecycleEntry> entries = reopened.listSync();
                assertEquals(group == Group.APP_TRASH ? FILES.length : 0, entries.size());
                Set<String> restoredNames = new HashSet<>();
                for (RecycleBin.RecycleEntry entry : entries) {
                    assertFalse(entry.quarantined);
                    File actual = reopened.restoreExpectedSync(entry);
                    assertEquals(new File(originals, entry.originalName), actual);
                    assertTrue(restoredNames.add(actual.getName()));
                    assertArrayEquals(expected.get(actual.getName()), digest(actual));
                }
                restored = restoredNames.size();
                assertTrue(reopened.listSync().isEmpty());
                assertEmpty(trash);
            } finally {
                reopened.shutdown();
            }

            // The generic signature probe and the image-only cache profile are separate measurements.
            int inPlace = exactFiles(originals, expected, mimeByName);
            int visibleCopies = exactFiles(copies, expected, mimeByName);
            assertEquals(restored, inPlace);
            assertEquals(group == Group.KNOWN_COPY ? FILES.length : 0, visibleCopies);
            List<RecoveryCandidate> candidates = new ArrayList<>();
            CacheProfileScanner scanner = new CacheProfileScanner();
            int checked = new CacheProfilePathWalker().walk(workspace.getRoot(),
                    new CacheProfilePathWalker.Callback() {
                        @Override public boolean isCancelled() { return false; }
                        @Override public void onProfileFile(File file, int scannedSoFar) {
                            assertEquals(copies, file.getParentFile());
                            candidates.addAll(scanner.scanFile(file, null));
                        }
                    });
            assertEquals(visibleCopies, checked);
            assertEquals(group == Group.KNOWN_COPY ? 1 : 0, candidates.size());
            for (RecoveryCandidate candidate : candidates) {
                assertEquals("image/png", candidate.mimeDetected);
                File found = new File(candidate.sourceUriOrPath);
                assertEquals(new File(copies, FILES[0]), found);
                assertArrayEquals(expected.get(FILES[0]), digest(found));
            }
            int exactTargets = inPlace + visibleCopies;
            assertEquals(group == Group.NO_KNOWN_COPY ? 0 : FILES.length, exactTargets);
            Log.i(TAG, "group=" + group + " n=" + FILES.length + " restored=" + inPlace
                    + " signature_verified_copies=" + visibleCopies + " profile_checked=" + checked
                    + " image_profile_hits=" + candidates.size() + " exact_targets=" + exactTargets
                    + " not_found=" + (FILES.length - exactTargets)
                    + " scope=private_test_tree raw_partition=false");
        } finally {
            workspace.delete();
        }
    }

    private static void deleteOriginals(Group group, File originals, File trash) throws Exception {
        RecycleBin bin = new RecycleBin(trash, RecycleBin.DEFAULT_RETENTION_MILLIS,
                RecycleBin.DEFAULT_MAX_BYTES);
        try {
            for (String name : FILES) {
                File original = new File(originals, name);
                RecycleBin.RecycleEntry entry = bin.trashSync(original);
                assertFalse(original.exists());
                if (group != Group.APP_TRASH) {
                    assertEquals(1, bin.emptyConfirmedSync(java.util.Collections.singletonList(entry)));
                    assertFalse(entry.dataFile(trash).exists());
                }
            }
        } finally {
            bin.shutdown();
        }
    }

    private static int exactFiles(File directory, Map<String, byte[]> expected,
                                  Map<String, String> mimeByName) throws Exception {
        File[] files = directory.listFiles();
        assertNotNull(files);
        for (File file : files) {
            assertTrue(file.isFile());
            assertTrue(expected.containsKey(file.getName()));
            assertEquals(mimeByName.get(file.getName()), signature(file));
            assertArrayEquals(expected.get(file.getName()), digest(file));
        }
        return files.length;
    }

    private static void assertEmpty(File directory) {
        String[] entries = directory.list();
        assertNotNull(entries);
        assertEquals(0, entries.length);
    }

    private static String signature(File file) throws Exception {
        FileSignatureProbe.ProbeResult probe = FileSignatureProbe.probe(file);
        assertNotNull(probe);
        return probe.mimeDetected;
    }

    private static byte[] digest(File file) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[16384];
            int read;
            while ((read = in.read(buffer)) != -1) sha.update(buffer, 0, read);
        }
        return sha.digest();
    }

    private static void generate(File source, Group group, int index) throws Exception {
        int color = 0xff135ca1 + group.ordinal();
        try (DataOutputStream out = new DataOutputStream(new FileOutputStream(source))) {
            if (index == 0) {
                Bitmap bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888);
                try {
                    bitmap.eraseColor(color);
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
                } finally {
                    bitmap.recycle();
                }
            } else if (index == 1) {
                PdfDocument pdf = new PdfDocument();
                try {
                    PdfDocument.Page page = pdf.startPage(new PdfDocument.PageInfo.Builder(96, 96, 1).create());
                    page.getCanvas().drawColor(color);
                    pdf.finishPage(page);
                    pdf.writeTo(out);
                } finally { pdf.close(); }
            } else {
                try (InputStream seed = InstrumentationRegistry.getInstrumentation().getContext()
                        .getAssets().open("ytdlp/sample.mp4")) {
                    copyBytes(seed, out);
                }
                // One valid ISO BMFF free-space box distinguishes each exact target from the seed.
                out.writeInt(12);
                out.writeBytes("free");
                out.writeInt(group.ordinal());
            }
        }
        if (index == 2) {
            MediaExtractor media = new MediaExtractor();
            try (FileInputStream input = new FileInputStream(source)) {
                media.setDataSource(input.getFD());
                boolean video = false;
                for (int i = 0; i < media.getTrackCount(); i++) {
                    String mime = media.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("video/")) video = true;
                }
                assertTrue("MP4 fixture must have a readable video track", video);
            } finally {
                media.release();
            }
        }
    }

    private static void copyBytes(InputStream in, OutputStream out) throws Exception {
        byte[] buffer = new byte[16384];
        int read;
        while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
    }
}
