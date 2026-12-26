package com.example.cleanrecovery.baseline;

import android.app.usage.StorageStats;
import android.app.usage.StorageStatsManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Process;
import android.os.storage.StorageManager;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import com.example.cleanrecovery.scan.ScanHistoryStore;
import com.example.cleanrecovery.ui.activity.AppStartup;

import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Paired setup/restore for launching the real launcher process without instrumentation. */
public final class LauncherBaselineDeviceTest {
    private final Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private SharedPreferences marker, history, startup, updates;
    private String id;

    @Before public void requireSyntheticRun() {
        assumeTrue("true".equals(argument("isolatedS0")));
        id = argument("launcherFixture");
        assumeTrue(id.matches("[0-9a-f]{32}"));
        marker = app.getSharedPreferences("s0-launcher-fixture", 0);
        history = app.getSharedPreferences("clean_recovery_scan_history", 0);
        startup = app.getSharedPreferences("app_startup", 0);
        updates = app.getSharedPreferences("app_updates", 0);
    }

    private static String argument(String key) {
        return InstrumentationRegistry.getArguments().getString(key, "");
    }

    @Test public void configureEntry() throws Exception {
        String entry = argument("entry");
        assertTrue(Arrays.asList("home", "music", "browser", "download").contains(entry));
        CoreBaselineDeviceTest.requireCleanInstall(app);
        if (!marker.contains("owner")) {
            // Never replace an existing user's preferences, even on a supposedly empty AVD.
            assertFalse(history.contains("onboarding_done"));
            assertFalse(history.contains("permission_setup_version"));
            assertFalse(startup.contains("choice_made"));
            assertFalse(startup.contains("module"));
            assertFalse(updates.contains("automatic"));
            assertTrue(marker.edit().putString("owner", id).commit());
        }
        assertEquals("Only the owning run may switch modules", id, marker.getString("owner", ""));
        assertTrue(updates.edit().putBoolean("automatic", false).commit());
        ScanHistoryStore.setOnboardingComplete(app);
        AppStartup.markChoiceMade(app);
        AppStartup.setModule(app, entry);
        assertTrue(history.edit().commit() && startup.edit().commit());
        assertEquals(entry, AppStartup.module(app));
        assertTrue(ScanHistoryStore.isOnboardingComplete(app) && AppStartup.choiceMade(app));
        if (Build.VERSION.SDK_INT >= 26) {
            StorageStats stats = app.getSystemService(StorageStatsManager.class)
                    .queryStatsForUid(StorageManager.UUID_DEFAULT, Process.myUid());
            Log.i("S0Entry", "storage module=" + entry + " codeBytes=" + stats.getAppBytes()
                    + " dataBytes=" + stats.getDataBytes() + " cacheBytes=" + stats.getCacheBytes());
        }
    }

    @Test public void restoreEntry() {
        assertEquals("No matching isolated run", id, marker.getString("owner", ""));
        assertTrue(history.edit().remove("onboarding_done").remove("permission_setup_version").commit());
        assertTrue(startup.edit().remove("choice_made").remove("module").commit());
        assertTrue(updates.edit().remove("automatic").commit());
        assertTrue(marker.edit().remove("owner").commit());
        assertFalse(ScanHistoryStore.isOnboardingComplete(app) || AppStartup.choiceMade(app));
    }
}
