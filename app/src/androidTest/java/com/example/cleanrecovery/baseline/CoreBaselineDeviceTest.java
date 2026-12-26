package com.example.cleanrecovery.baseline;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry;
import androidx.test.runner.lifecycle.Stage;
import com.example.cleanrecovery.R;
import com.example.cleanrecovery.music.ui.MusicHomeActivity;
import com.example.cleanrecovery.scan.ScanHistoryStore;
import com.example.cleanrecovery.ui.activity.AppStartup;
import com.example.cleanrecovery.ui.activity.BrowserActivity;
import com.example.cleanrecovery.ui.activity.MainActivity;
import com.example.cleanrecovery.ui.activity.UniversalDownloadActivity;

import java.io.File;
import java.util.concurrent.FutureTask;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Opt-in, clean-install baseline. Launch overhead prior to Activity dispatch is measured separately. */
@RunWith(AndroidJUnit4.class)
public final class CoreBaselineDeviceTest {
    private static final String TAG = "S0Entry";
    private final Instrumentation runner = InstrumentationRegistry.getInstrumentation();
    private final Context app = runner.getTargetContext();
    private final String[] modules = {"home", "music", "browser", "download"};
    private final Class<?>[] screens = {MainActivity.class, MusicHomeActivity.class, BrowserActivity.class,
            UniversalDownloadActivity.class};
    private SharedPreferences history, startup, updates, browser;
    private Object toolbarMode, logoSize;
    private Object done, setup, chosen, module, auto;

    static void requireCleanInstall(Context app) {
        assumeTrue("Test requires an isolated clean install",
                "true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        File files = app.getFilesDir();
        for (String name : new String[]{"media-download-state.json", "media-download-draft.txt"}) {
            for (String suffix : new String[]{"", ".new", ".bak"}) {
                assumeTrue("An existing task is present", !new File(files, name + suffix).exists());
            }
        }
        File work = new File(files, "media-downloads");
        assumeTrue("Existing task directory", !work.exists() || (work.list() != null && work.list().length == 0));
        assumeTrue("A scan snapshot is present", !new File(files, "latest_recovery_results.json").exists());
        requireEmptyPlayer(app.getSharedPreferences("music_player_prefs", 0));
    }

    public static void requireEmptyPlayer(SharedPreferences prefs) {
        String saved = prefs.getString("last_playback_session", null);
        if (saved == null) return;
        // clearQueue() persists an empty snapshot before a test can restore the previous preference.
        // An unknown format or even a single current or historical entry must stop the run.
        try {
            org.json.JSONObject session = new org.json.JSONObject(saved);
            assumeTrue("An existing music session is present", !session.has("queue")
                    && session.getJSONArray("history").length() == 0
                    && session.getJSONObject("playback").getJSONArray("entries").length() == 0);
        } catch (org.json.JSONException ignored) {
            assumeTrue("Cannot identify playback session", false);
        }
    }

    @Before public void isolate() {
        requireCleanInstall(app);
        history = app.getSharedPreferences("clean_recovery_scan_history", 0);
        startup = app.getSharedPreferences("app_startup", 0);
        updates = app.getSharedPreferences("app_updates", 0);
        done = history.getAll().get("onboarding_done");
        setup = history.getAll().get("permission_setup_version");
        chosen = startup.getAll().get("choice_made");
        module = startup.getAll().get("module");
        auto = updates.getAll().get("automatic");
        assertTrue(updates.edit().putBoolean("automatic", false).commit());
        ScanHistoryStore.setOnboardingComplete(app);
        AppStartup.markChoiceMade(app);
    }

    @After public void restore() {
        if (history == null) return;
        restoreKey(history, "onboarding_done", done);
        restoreKey(history, "permission_setup_version", setup);
        restoreKey(startup, "choice_made", chosen);
        restoreKey(startup, "module", module);
        restoreKey(updates, "automatic", auto);
        if (browser != null) {
            restoreKey(browser, "toolbar_mode", toolbarMode);
            restoreKey(browser, "home_logo_size", logoSize);
        }
    }

    private static void restoreKey(SharedPreferences prefs, String key, Object value) {
        SharedPreferences.Editor editor = prefs.edit();
        if (value == null) editor.remove(key);
        else if (value instanceof Integer) editor.putInt(key, (Integer) value);
        else if (value instanceof Boolean) editor.putBoolean(key, (Boolean) value);
        else editor.putString(key, (String) value);
        assertTrue(editor.commit());
    }

    @Test public void coldEntry() throws Exception {
        String target = InstrumentationRegistry.getArguments().getString("entry");
        int index = java.util.Arrays.asList(modules).indexOf(target);
        assertTrue("Specify entry home/music/browser/download", index >= 0);
        AppStartup.setModule(app, target);
        long ms = launch(0, index, false);
        Log.i(TAG, "cold module=" + target + " pid=" + Process.myPid()
                + " readyMs=" + ms + " pssKiB=" + Debug.getPss());
    }

    @Test public void preferredLaunchAndDrawer() throws Exception {
        int[] ids = {R.id.core_nav_home, R.id.core_nav_music, R.id.core_nav_browser, R.id.core_nav_download, R.id.core_nav_settings};
        if ("true".equals(InstrumentationRegistry.getArguments().getString("customHome"))) {
            // An old skin preference must not select a second, HTML-based home after upgrade.
            browser = app.getSharedPreferences("via_browser_prefs", Context.MODE_PRIVATE);
            toolbarMode = browser.getAll().get("toolbar_mode");
            logoSize = browser.getAll().get("home_logo_size");
            assertTrue(browser.edit().putInt("toolbar_mode", 3).putInt("home_logo_size", 73).commit());
        }
        // Start at a non-default destination, visit every drawer destination, and go back to the first instance.
        AppStartup.setModule(app, "download");
        launch(0, 3, false);
        String capture = InstrumentationRegistry.getArguments().getString("capturePages");
        File directory = null;
        if (capture != null && capture.matches("[a-z0-9-]{1,32}")) {
            directory = new File(app.getExternalFilesDir(null), capture);
            assertTrue(directory.mkdir());
        }
        int[] order = {3, 0, 1, 4, 2, 3};
        Activity first = null;
        for (int pass = 0; pass < order.length; pass++) {
            int target = order[pass];
            String name = target == 4 ? "settings" : modules[target];
            Activity page = awaitPage(target == 4 ? com.example.cleanrecovery.ui.activity.AboutActivity.class : screens[target]);
            if (pass == 0) first = page;
            if (pass == order.length - 1) {
                assertSame(first, page);
                break;
            }
            runner.waitForIdleSync();
            if (directory != null) {
                SystemClock.sleep(400);
                android.graphics.Bitmap shot = runner.getUiAutomation().takeScreenshot();
                assertNotNull(shot);
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(directory, name + ".png"))) {
                    assertTrue(shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out));
                } finally { shot.recycle(); }
            }
            if (target == 0 && android.os.Build.VERSION.SDK_INT >= 29) checkRecoveryOptions(page, directory);
            int next = order[pass + 1];
            FutureTask<android.app.Dialog> open = new FutureTask<>(() -> {
                float density = page.getResources().getDisplayMetrics().density;
                if (target == 3) {
                    assertFalse(page.findViewById(R.id.universal_url_input).hasFocus());
                    assertTrue(page.findViewById(R.id.core_download_engine) instanceof android.widget.ImageButton);
                }
                if (target == 2) {
                    android.view.View tabs = page.findViewById(R.id.browser_tabs);
                    int[] location = new int[2];
                    tabs.getLocationOnScreen(location);
                    assertTrue("Browser tools belong in header", tabs.isShown()
                            && location[1] < page.getWindow().getDecorView().getHeight() / 2);
                    assertFalse(page.findViewById(R.id.browser_nav_back).isShown());
                    assertFalse(page.findViewById(R.id.browser_nav_forward).isShown());
                    android.view.View address = page.findViewById(R.id.browser_home_search);
                    address.getLocationOnScreen(location);
                    assertTrue("Native address field stays within reach at the bottom", address.isShown()
                            && location[1] > page.getWindow().getDecorView().getHeight() / 2
                            && address.getHeight() >= 48 * density);
                    assertFalse(page.findViewById(R.id.browser_url_input).isShown());
                    for (int id : new int[]{ R.id.core_browser_scan, R.id.core_browser_add_link,
                            R.id.core_browser_protection }) {
                        android.view.View control = page.findViewById(id);
                        assertTrue(control.isShown() && control.isClickable());
                    }
                    assertEquals(4, ((android.view.ViewGroup) page.findViewById(R.id.core_browser_actions)).getChildCount());
                }
                android.view.View opener = page.findViewById(R.id.core_nav_open);
                assertTrue(name + " menu", opener != null && opener.isShown() && opener.isClickable());
                assertTrue(opener.getWidth() >= 48 * density && opener.getHeight() >= 48 * density);
                assertTrue(opener.performClick());
                return (android.app.Dialog) opener.getTag(R.id.core_drawer);
            });
            runner.runOnMainSync(open);
            android.app.Dialog drawer = open.get();
            assertNotNull(drawer);
            runner.waitForIdleSync();
            if ((target == 2 || target == 0) && directory != null) {
                SystemClock.sleep(350);
                android.graphics.Bitmap shot = runner.getUiAutomation().takeScreenshot();
                assertNotNull(shot);
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(directory,
                        target == 2 ? "drawer.png" : "drawer-home.png"))) {
                    assertTrue(shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out));
                } finally { shot.recycle(); }
            }
            FutureTask<Void> select = new FutureTask<>(() -> {
                assertTrue(drawer.isShowing());
                for (int n = 0; n < ids.length; n++) {
                    android.view.View item = drawer.findViewById(ids[n]);
                    assertTrue(item != null && item.isShown() && item.isClickable());
                    assertEquals(n == target, item.isSelected());
                    assertTrue(item.getHeight() >= 48 * page.getResources().getDisplayMetrics().density);
                }
                assertTrue(drawer.findViewById(ids[target == 2 ? target : next]).performClick());
                assertFalse(drawer.isShowing());
                return null;
            });
            runner.runOnMainSync(select);
            select.get();
            if (target == 2) {
                assertSame(page, awaitPage(BrowserActivity.class));
                runner.runOnMainSync(() -> page.findViewById(R.id.browser_app_home).performClick());
            }
        }
        assertEquals("download", AppStartup.module(app));
    }

    @androidx.annotation.RequiresApi(29)
    private void checkRecoveryOptions(Activity page, File directory) throws Exception {
        FutureTask<Void> open = new FutureTask<>(() -> {
            android.view.View folder = page.findViewById(R.id.core_recovery_folder);
            assertTrue(folder instanceof android.widget.ImageButton && folder.isClickable());
            assertNotNull(folder.getContentDescription());
            for (int id : new int[]{R.id.card_images, R.id.card_videos, R.id.card_audio, R.id.card_documents}) {
                android.view.View type = page.findViewById(id);
                assertTrue(type.isShown() && type.isClickable());
                assertNotNull(((android.widget.ImageView) type.findViewById(R.id.category_icon)).getDrawable());
            }
            assertTrue(page.findViewById(R.id.core_recovery_options).performClick());
            return null;
        });
        runner.runOnMainSync(open);
        open.get();
        runner.waitForIdleSync();
        if (directory != null) {
            SystemClock.sleep(400);
            android.graphics.Bitmap sheet = runner.getUiAutomation().takeScreenshot();
            assertNotNull(sheet);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(new File(directory, "options.png"))) {
                assertTrue(sheet.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out));
            } finally { sheet.recycle(); }
        }
        FutureTask<Void> check = new FutureTask<>(() -> {
            for (android.view.View root : android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                android.widget.CompoundButton toggle = root.findViewById(R.id.core_recovery_deep);
                if (toggle == null) continue;
                android.widget.TextView scan = page.findViewById(R.id.core_recovery_scan_label);
                String before = scan.getText().toString();
                toggle.performClick();
                assertNotEquals(before, scan.getText().toString());
                toggle.performClick();
                assertEquals(before, scan.getText().toString());
                assertTrue(root.findViewById(R.id.permission_banner).isShown());
                assertTrue(root.findViewById(R.id.core_recovery_close).performClick());
                return null;
            }
            throw new AssertionError("Scan options were not shown");
        });
        runner.runOnMainSync(check);
        check.get();
        awaitPage(MainActivity.class);
    }

    private Activity awaitPage(Class<?> expected) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 8000;
        do {
            FutureTask<Activity> ready = new FutureTask<>(() -> {
                for (Activity screen : ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)) {
                    if (screen.getClass() == expected && screen.hasWindowFocus()
                            && screen.getWindow().getDecorView().getWidth() > 0) return screen;
                }
                return null;
            });
            runner.runOnMainSync(ready);
            if (ready.get() != null) return ready.get();
            SystemClock.sleep(16);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("No visible landing page for " + expected.getSimpleName());
    }

    @Test public void switchModules() throws Exception {
        int idleMs = Integer.parseInt(InstrumentationRegistry.getArguments().getString("idleMs", "60000"));
        assertTrue(idleMs >= 0 && idleMs <= 60000);
        AppStartup.setModule(app, "home");
        launch(0, 0, false);
        for (int round = 1; round <= 10; round++) {
            for (int hop = 1; hop <= 4; hop++) {
                // Include the speed of the underlying page dispatch, excluding the drawer animation.
                int target = hop % 4;
                long ms = launch(target, target, true);
                Log.i(TAG, "switch round=" + round + " module=" + modules[target] + " readyMs=" + ms);
            }
            SystemClock.sleep(idleMs);
            Log.i(TAG, "idle round=" + round + " idleMs=" + idleMs + " pid=" + Process.myPid()
                    + " pssKiB=" + Debug.getPss() + " threads=" + Thread.getAllStackTraces().size());
        }
    }

    private long launch(int source, int target, boolean reorder) throws Exception {
        Intent intent = new Intent(app, screens[source]).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (reorder) intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_NO_ANIMATION).putExtra("module_switch", true);
        else intent.setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        long begin = SystemClock.elapsedRealtime();
        app.startActivity(intent);
        do {
            FutureTask<Boolean> ready = new FutureTask<>(() -> {
                for (Activity screen : ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)) {
                    if (screen.getClass() == screens[target] && screen.hasWindowFocus()
                            && screen.getWindow().getDecorView().isShown()
                            && screen.getWindow().getDecorView().getWidth() > 0) return true;
                }
                return false;
            });
            runner.runOnMainSync(ready);
            if (ready.get()) return SystemClock.elapsedRealtime() - begin;
            SystemClock.sleep(16);
        } while (SystemClock.elapsedRealtime() - begin < 15000);
        throw new AssertionError("Timed out waiting for an interactive " + modules[target]);
    }
}
