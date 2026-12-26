package com.example.cleanrecovery.ui.browser;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Process;

import androidx.test.platform.app.InstrumentationRegistry;

import com.example.cleanrecovery.ui.activity.BrowserActivity;

import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;

import static com.example.cleanrecovery.ui.browser.BrowserSafetyDeviceTest.*;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Invoke the two methods separately with the same isolated S0 ID and a force-stop between calls. */
public class BrowserSearchRestartDeviceTest {
    private Fixture fixture;
    private SharedPreferences records;

    @Before public void requireIsolatedRun() {
        Bundle args = InstrumentationRegistry.getArguments();
        assumeTrue("Requires an isolated test installation", "true".equals(args.getString("isolatedS0")));
        String id = args.getString("browserRestartId", "");
        assumeTrue("Requires an explicit 32-digit lowercase hex ID", id.matches("[0-9a-f]{32}"));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        fixture = new Fixture(context, "s0-browser-search-" + id);
        records = fixture.getSharedPreferences(BrowserPrefs.PREF, Context.MODE_PRIVATE);
    }

    @Test public void preparePrivateSearch() throws Exception {
        assertTrue("Use a fresh browserRestartId", records.getAll().isEmpty());
        runPrivateSearch(fixture);
        assertNoPrivateTrace(fixture);
        assertTrue(records.edit().putInt("prepared_in_pid", Process.myPid()).commit());
    }

    @Test public void verifyAfterRestart() throws Exception {
        int originalPid = records.getInt("prepared_in_pid", 0);
        assertTrue("Missing completed preparation run", originalPid > 0);
        assertNotEquals("The target process was not replaced", originalPid, Process.myPid());
        assertNoPrivateTrace(fixture);
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        BrowserActivity browser = (BrowserActivity) instrumentation.startActivitySync(
                new Intent(fixture.getBaseContext(), BrowserActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        try {
            main(() -> {
                Field currentPrefs = BrowserActivity.class.getDeclaredField("prefs");
                currentPrefs.setAccessible(true);
                currentPrefs.set(browser, new BrowserPrefs(fixture));
                assertNoSuggestion(browser, fixture.id);
                return null;
            });
        } finally {
            main(() -> { browser.finish(); return null; });
            instrumentation.waitForIdleSync();
        }
        assertNoPrivateTrace(fixture);
        assertTrue(fixture.getBaseContext().deleteSharedPreferences(fixture.id));
    }
}
