package com.example.cleanrecovery.recovery;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.pdf.PdfDocument;
import android.net.Uri;
import androidx.core.content.FileProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** A sparse, private FAT32 fixture with actual media payloads. Never uses a physical device volume. */
@RunWith(AndroidJUnit4.class)
public final class FatImageRecoveryDeviceTest {
    private static final int SECTOR = 512, DATA = 32 + 2 * 512;
    private static final int[] STARTS = {4, 20, 64};

    private static byte[] read(InputStream stream) throws Exception {
        try (InputStream in = stream; ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int read;
            while ((read = in.read(buf)) != -1) bytes.write(buf, 0, read);
            return bytes.toByteArray();
        }
    }

    private static byte[][] samples() throws Exception {
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        Bitmap image = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
        image.eraseColor(0xff247efc);
        assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, png));
        image.recycle();
        ByteArrayOutputStream pdf = new ByteArrayOutputStream();
        PdfDocument doc = new PdfDocument();
        try {
            PdfDocument.Page page = doc.startPage(new PdfDocument.PageInfo.Builder(100, 100, 1).create());
            page.getCanvas().drawColor(0xff247efc);
            doc.finishPage(page);
            doc.writeTo(pdf);
        } finally {
            doc.close();
        }
        return new byte[][] {png.toByteArray(), pdf.toByteArray(), read(InstrumentationRegistry
                .getInstrumentation().getContext().getAssets().open("ytdlp/sample.mp4"))};
    }

    private static void create(File source, byte[][] bodies) throws Exception {
        ByteBuffer header = ByteBuffer.allocate((DATA + 1) * SECTOR).order(ByteOrder.LITTLE_ENDIAN);
        header.put(0, (byte) 0xeb).put(1, (byte) 0x58).put(2, (byte) 0x90);
        header.putShort(11, (short) SECTOR).put(13, (byte) 1).putShort(14, (short) 32);
        header.put(16, (byte) 2).put(21, (byte) 0xf8).putInt(32, DATA + 65525);
        header.putInt(36, 512).putInt(44, 2).putShort(510, (short) 0xaa55);
        for (int copy = 0; copy < 2; copy++) {
            int table = (32 + copy * 512) * SECTOR;
            header.putInt(table, 0x0ffffff8).putInt(table + 4, 0x0fffffff).putInt(table + 8, 0x0fffffff);
        }
        String[] types = {"PNG", "PDF", "MP4"};
        try (RandomAccessFile image = new RandomAccessFile(source, "rw")) {
            image.setLength((DATA + 65525L) * SECTOR);
            for (int i = 0; i < types.length; i++) {
                int entry = DATA * SECTOR + i * 32;
                header.position(entry);
                header.put(("SAMPLE  " + types[i]).getBytes(StandardCharsets.US_ASCII));
                header.put(entry, (byte) 0xe5).put(entry + 11, (byte) 0x20);
                header.putShort(entry + 26, (short) STARTS[i]).putInt(entry + 28, bodies[i].length);
                image.seek((DATA + STARTS[i] - 2L) * SECTOR);
                image.write(bodies[i]);
            }
            image.seek(0);
            image.write(header.array());
        }
    }

    @Test public void deletedPngPdfAndMp4ExportExactOriginalRanges() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dir = new File(app.getCacheDir(), "share/" + UUID.randomUUID());
        assertTrue(dir.mkdirs());
        File source = new File(dir, "fixture.img");
        List<File> outputs = new ArrayList<>();
        try {
            byte[][] original = samples();
            create(source, original);
            String before = RecoveryExportJournal.digest(source);
            Uri document = FileProvider.getUriForFile(app, app.getPackageName() + ".fileprovider", source);
            List<Fat32DeletedFiles.Entry> entries = new ArrayList<>();
            int count = FatImageSource.scan(app, document, new Fat32DeletedFiles.Callback() {
                public boolean cancelled() { return false; }
                public void progress(int dirs, int entries) {}
                public void found(Fat32DeletedFiles.Entry entry) { entries.add(entry); }
            });
            assertEquals(3, count);
            for (int i = 0; i < entries.size(); i++) {
                Fat32DeletedFiles.Entry entry = entries.get(i);
                assertEquals((DATA + STARTS[i] - 2L) * SECTOR, entry.offset);
                RecoveryItem item = FatImageSource.prepare(app, document, entry);
                File target = new File(dir, "copy-" + i);
                outputs.add(target);
                RecoveryCopier.copySource(app, item, target);
                assertArrayEquals(original[i], read(new FileInputStream(target)));
            }
            assertEquals(before, RecoveryExportJournal.digest(source));
            // Modify only the isolated fixture. Do not publish changed bytes after the user selects a row.
            RecoveryItem stale = FatImageSource.prepare(app, document, entries.get(0));
            try (RandomAccessFile image = new RandomAccessFile(source, "rw")) {
                image.seek(entries.get(0).offset);
                image.write(0);
            }
            File rejected = new File(dir, "stale");
            outputs.add(rejected);
            try {
                RecoveryCopier.copySource(app, stale, rejected);
                fail("Changed source should be rejected");
            } catch (java.io.IOException changed) { assertFalse(rejected.exists()); }
        } finally {
            for (File output : outputs) if (output.exists()) assertTrue(output.delete());
            if (source.exists()) assertTrue(source.delete());
            // Preserve the first failure if an uncommitted staging file is still present.
            if (dir.list() != null && dir.list().length == 0) assertTrue(dir.delete());
        }
        assertFalse("An export left files behind", dir.exists());
    }
}
