package com.example.cleanrecovery.ui.browser;

import org.junit.Test;

import java.io.ByteArrayOutputStream;

import static org.junit.Assert.*;

public class BrowserSafetyTest {
    @Test public void onlyReviewedPreferencesCanBeBackedUp() {
        java.util.Map<String, Object> values = new java.util.LinkedHashMap<>();
        values.put("home_mode", 3);
        values.put("home_custom_url", "https://home.example.invalid/");
        values.put("night_mode", true);
        java.util.Map<String, Object> expected = new java.util.LinkedHashMap<>(values);
        for (String privateKey : new String[]{"closed_tabs", "session_tabs", "search_history_json",
                "new_unclassified_key", "webdav_url", "webdav_auto_sync", "exit_clear"}) {
            values.put(privateKey, "private");
        }
        assertEquals(expected, BrowserPrefs.portableSettings(values));
        assertTrue(values.containsKey("session_tabs"));
    }

    @Test public void pausedSyncNeverTouchesLocalStateOrNetwork() {
        // It must reject even a stale invocation before reading preferences or opening a socket.
        BrowserWebdav.Result result = BrowserWebdavSynchronizer.sync(null);
        assertFalse(result.ok);
        assertEquals(-1, result.code);
        assertTrue(result.body.contains("暂停"));
    }

    @Test public void invalidSelectionNeverStartsAnArchive() throws Exception {
        for (int mask : new int[]{0, 64, BrowserBackupManager.BOOKMARKS | 64,
                BrowserBackupManager.PASSWORDS | BrowserBackupManager.HISTORY}) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try {
                BrowserBackupManager.exportBackup(null, output, mask);
                fail("Expected invalid selection " + mask);
            } catch (IllegalArgumentException rejected) {
                assertEquals(0, output.size());
            }
        }
    }
}
