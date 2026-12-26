package com.example.cleanrecovery.recovery;

import android.content.Context;
import androidx.core.content.FileProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.UUID;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class RecoveryExportDeviceTest {
    @Test public void uriLengthCheckedBeforePublicationAndExistingFilePreserved() throws Exception {
        assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File dir = new File(app.getCacheDir(), "share/" + UUID.randomUUID());
        assertTrue(dir.mkdirs());
        File original = new File(dir, "original.bin");
        File target = new File(dir, "export.bin");
        try {
            try (FileOutputStream stream = new FileOutputStream(original)) {
                stream.write(new byte[]{7, 8, 9});
            }
            String uri = FileProvider.getUriForFile(app, app.getPackageName() + ".fileprovider", original).toString();
            try {
                RecoveryCopier.copySource(app, item(uri, 4), target);
                fail("Short URI content must be rejected");
            } catch (IOException expected) { assertFalse(target.exists()); }
            assertEquals(1, dir.list().length);
            RecoveryCopier.copySource(app, item(uri, 3), target);
            assertEquals(3, target.length());
            try {
                RecoveryCopier.copySource(app, item(uri, 3), target);
                fail("Must not replace an existing target");
            } catch (IOException expected) { assertEquals(3, target.length()); }
            assertEquals(3, original.length());
            assertEquals(2, dir.list().length);
        } finally {
            if (target.exists()) assertTrue(target.delete());
            if (original.exists()) assertTrue(original.delete());
            // Preserve the first failure if an uncommitted staging file is still present.
            if (dir.list() != null && dir.list().length == 0) assertTrue(dir.delete());
        }
        assertFalse("An export left files behind", dir.exists());
    }
    private static RecoveryItem item(String uri, long length) {
        return new RecoveryItem(RecoveryType.DOCUMENT, "sample.bin", uri, length, 0, 0, 0, true);
    }
}
