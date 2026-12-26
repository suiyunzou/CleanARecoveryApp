package com.example.cleanrecovery.baseline;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.DatabaseErrorHandler;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.os.Debug;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.widget.EditText;
import android.widget.ListView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.example.cleanrecovery.R;
import com.example.cleanrecovery.music.data.SongInfo;
import com.example.cleanrecovery.music.player.PlaybackQueue;
import com.example.cleanrecovery.recovery.RecoveryItem;
import com.example.cleanrecovery.recovery.RecoveryResultsStore;
import com.example.cleanrecovery.recovery.RecoveryState;
import com.example.cleanrecovery.recovery.RecoveryType;
import com.example.cleanrecovery.ui.activity.BrowserActivity;
import com.example.cleanrecovery.ui.browser.AddressSuggestPopup;
import com.example.cleanrecovery.ui.browser.BrowserDatabaseHelper;
import com.example.cleanrecovery.ui.browser.BrowserPrefs;
import com.example.cleanrecovery.ui.browser.TabManager;
import com.google.gson.Gson;
import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Opt-in S0 measurements. PSS covers only the target process, not WebView renderers. */
@RunWith(AndroidJUnit4.class)
public final class CapacityBaselineDeviceTest {
    private static final String TAG = "S0Capacity";
    private final Instrumentation runner = InstrumentationRegistry.getInstrumentation();
    private final Context app = runner.getTargetContext();

    @Before public void requireIsolatedApp() {
        CoreBaselineDeviceTest.requireCleanInstall(app);
    }

    private <T> T main(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        runner.runOnMainSync(task);
        return task.get();
    }

    private static long micros(long start) { return (SystemClock.elapsedRealtimeNanos() - start) / 1000; }

    private static String pss(long before) {
        long after = Debug.getPss();
        return " beforeKiB=" + before + " afterKiB=" + after + " deltaKiB=" + (after - before);
    }

    private static File folder(Context app) {
        File dir = new File(app.getCacheDir(), "capacity-" + UUID.randomUUID());
        assertTrue(dir.mkdir());
        return dir;
    }

    // SQLiteOpenHelper resolves the path through getDatabasePath on newer Android versions.
    // Override both open methods too, so earlier versions cannot fall back to via_browser.db.
    private static final class FixtureContext extends ContextWrapper {
        final File dir, db;

        FixtureContext(Context app) {
            super(app);
            dir = folder(app);
            db = new File(dir, "capacity.db");
        }

        @Override public Context getApplicationContext() { return this; }
        @Override public File getFilesDir() { return dir; }
        @Override public File getDatabasePath(String name) { return db; }
        @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory) {
            return super.openOrCreateDatabase(db.getAbsolutePath(), mode, factory);
        }
        @Override public SQLiteDatabase openOrCreateDatabase(String name, int mode, SQLiteDatabase.CursorFactory factory,
                                                              DatabaseErrorHandler handler) {
            return super.openOrCreateDatabase(db.getAbsolutePath(), mode, factory, handler);
        }
    }

    private interface BrowserBody { void run(BrowserActivity screen, BrowserDatabaseHelper helper) throws Exception; }

    private static void blankSession(String json) throws Exception {
        if (json.isEmpty()) return;
        JSONArray rows = new JSONArray(json);
        for (int i = 0; i < rows.length(); i++) {
            String url = rows.getJSONObject(i).optString("u", "");
            assumeTrue("Non-blank browser session", url.isEmpty() || url.equals("about:blank"));
        }
    }

    private static void restoreInt(SharedPreferences.Editor edit, String key, Integer value) {
        if (value == null) edit.remove(key); else edit.putInt(key, value);
    }

    private void browser(BrowserBody body) throws Exception {
        BrowserPrefs prefs = new BrowserPrefs(app);
        blankSession(prefs.sessionTabs());
        blankSession(prefs.closedTabs());
        assumeTrue("Requires default local homepage and offline preferences",
                prefs.homeMode() == 0 && prefs.exitClearFlags().isEmpty() && prefs.adBlockSubUpdateInterval() == 0
                        && prefs.searchHistory().isEmpty());
        File existing = app.getDatabasePath("via_browser.db");
        if (existing.exists()) {
            try (SQLiteDatabase database = SQLiteDatabase.openDatabase(existing.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY)) {
                for (String table : new String[]{"bookmarks", "quicklinks", "offline_pages"})
                    assumeTrue("Requires empty browser library", DatabaseUtils.queryNumEntries(database, table) == 0);
                assumeTrue("Requires blank history", DatabaseUtils.queryNumEntries(database,
                        "history", "url NOT IN ('', 'about:blank')") == 0);
            }
        }
        SharedPreferences sp = app.getSharedPreferences("via_browser_prefs", 0);
        SharedPreferences updates = app.getSharedPreferences("app_updates", 0);
        Boolean auto = updates.contains("automatic") ? updates.getBoolean("automatic", false) : null;
        String session = sp.getString("session_tabs", null), closed = sp.getString("closed_tabs", null);
        Integer selected = sp.contains("session_selected_tab") ? prefs.sessionSelectedTab() : null;
        Integer restore = sp.contains("restore_tabs") ? prefs.restoreTabs() : null;
        Integer flags = sp.contains("search_suggestions") ? prefs.searchSuggestions() : null;
        FixtureContext fixture = new FixtureContext(app);
        Constructor<BrowserDatabaseHelper> constructor = BrowserDatabaseHelper.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        Field field = BrowserActivity.class.getDeclaredField("dbHelper");
        field.setAccessible(true);
        try (BrowserDatabaseHelper helper = constructor.newInstance(fixture)) {
            assertEquals(fixture.db.getCanonicalFile(), new File(helper.getWritableDatabase().getPath()).getCanonicalFile());
            assertTrue(updates.edit().putBoolean("automatic", false).commit());
            assertTrue(sp.edit().putInt("restore_tabs", 0).putInt("search_suggestions", 2).commit());
            BrowserActivity screen = (BrowserActivity) runner.startActivitySync(new Intent(app, BrowserActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Object previous = main(() -> field.get(screen));
            try {
                main(() -> { field.set(screen, helper); return null; });
                body.run(screen, helper);
            } finally {
                main(() -> { screen.finish(); return null; });
                long deadline = SystemClock.elapsedRealtime() + 12000;
                while (!main(screen::isDestroyed) && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50);
                main(() -> { field.set(screen, previous); return null; });
                assertTrue("Browser must finish before restoring preferences", main(screen::isDestroyed));
            }
        } finally {
            SharedPreferences.Editor edit = sp.edit().putString("session_tabs", session).putString("closed_tabs", closed);
            restoreInt(edit, "session_selected_tab", selected);
            restoreInt(edit, "restore_tabs", restore);
            restoreInt(edit, "search_suggestions", flags);
            boolean prefsRestored = edit.commit();
            assertTrue(auto == null ? updates.edit().remove("automatic").commit() : updates.edit().putBoolean("automatic", auto).commit());
            assertTrue(prefsRestored);
            if (fixture.db.exists()) assertTrue(SQLiteDatabase.deleteDatabase(fixture.db));
            assertTrue(fixture.dir.delete());
        }
    }

    @Test public void homeLinksPreserveExistingBookmarksAndKeepNewItemsVisible() throws Exception {
        FixtureContext fixture = new FixtureContext(app);
        Constructor<BrowserDatabaseHelper> constructor = BrowserDatabaseHelper.class.getDeclaredConstructor(Context.class);
        constructor.setAccessible(true);
        try (BrowserDatabaseHelper helper = constructor.newInstance(fixture)) {
            assertEquals(fixture.db.getCanonicalFile(), new File(helper.getWritableDatabase().getPath()).getCanonicalFile());
            String url = "https://example.invalid/kept";
            assertTrue(helper.addBookmark("保留标题", url, "资料"));
            long original = helper.listBookmarks().get(0).id;
            assertFalse(helper.addHomeEntry("不能替换", url, true));
            BrowserDatabaseHelper.Entry kept = helper.listBookmarks().get(0);
            assertEquals(original, kept.id);
            assertEquals("保留标题", kept.title);
            assertEquals("资料", kept.folder);
            assertTrue(helper.addHomeEntry("新书签", "https://example.invalid/new", true));
            for (int i = 0; i < 33; i++) assertTrue(helper.addHomeEntry("网站" + i, url + i, false));
            assertEquals(32, helper.homeEntries(false).size());
            assertEquals("网站32", helper.homeEntries(false).get(31).title);
            assertEquals(33, helper.listQuickLinks().size());
        } finally {
            if (fixture.db.exists()) assertTrue(SQLiteDatabase.deleteDatabase(fixture.db));
            assertTrue(fixture.dir.delete());
        }
    }

    @Test public void bookmarks10000() throws Exception {
        browser((screen, helper) -> {
            long before = Debug.getPss();
            long seed = SystemClock.elapsedRealtimeNanos();
            SQLiteDatabase database = helper.getWritableDatabase();
            database.beginTransaction();
            try {
                for (int i = 10000; i < 20000; i++) {
                    assertTrue(helper.addBookmark("容量样本" + i, "https://example.invalid/" + i, ""));
                }
                database.setTransactionSuccessful();
            } finally { database.endTransaction(); }
            long seedUs = micros(seed);
            assertEquals(10000, DatabaseUtils.queryNumEntries(database, "bookmarks"));
            long[] times = new long[20];
            for (int i = 0; i < times.length; i++) {
                int id = 10000 + i * 487;
                long start = SystemClock.elapsedRealtimeNanos();
                List<BrowserDatabaseHelper.Entry> rows = helper.suggestions(
                        BrowserDatabaseHelper.TABLE_BOOKMARKS, "容量样本" + id);
                times[i] = micros(start);
                assertEquals(1, rows.size());
                assertEquals("https://example.invalid/" + id, rows.get(0).url);
            }
            Arrays.sort(times);
            Log.i(TAG, "bookmarks=10000 hits=20 seedUs=" + seedUs + " p50Us=" + times[9]
                    + " p95Us=" + times[18] + " maxUs=" + times[19] + pss(before));
            measureVisibleSuggestions(screen);
        });
    }

    private void measureVisibleSuggestions(BrowserActivity screen) throws Exception {
        Method focus = BrowserActivity.class.getDeclaredMethod("focusAddressBar");
        Field popupField = BrowserActivity.class.getDeclaredField("suggestPopup");
        Field listField = AddressSuggestPopup.class.getDeclaredField("list");
        focus.setAccessible(true);
        popupField.setAccessible(true);
        listField.setAccessible(true);
        EditText input = main(() -> {
            focus.invoke(screen);
            return screen.findViewById(R.id.browser_url_input);
        });
        runner.waitForIdleSync();
        ListView list = main(() -> (ListView) listField.get(popupField.get(screen)));
        long[] times = new long[20];
        for (int i = 0; i < times.length; i++) {
            String query = "容量样本" + (10000 + i * 487);
            main(() -> { input.setText("容量"); return null; });
            main(() -> { input.append(query.substring(2, query.length() - 1)); return null; });
            long start = main(() -> {
                long t = SystemClock.elapsedRealtimeNanos();
                input.append(query.substring(query.length() - 1));
                return t;
            });
            while (!main(() -> {
                if (!list.isShown() || list.getChildCount() != 1 || list.isLayoutRequested()) return false;
                ArrayList<View> matches = new ArrayList<>();
                list.getChildAt(0).findViewsWithText(matches, query, View.FIND_VIEWS_WITH_TEXT);
                return !matches.isEmpty() && matches.get(0).getGlobalVisibleRect(new android.graphics.Rect());
            })) {
                assertTrue("Final local suggestion was not visible", micros(start) < 4_000_000);
                SystemClock.sleep(8);
            }
            times[i] = micros(start);
        }
        Arrays.sort(times);
        Log.i(TAG, "visibleBookmarks=10000 hits=20 p50Us=" + times[9] + " p95Us=" + times[18]
                + " maxUs=" + times[19]);
    }

    @Test public void tabs30() throws Exception {
        browser((screen, helper) -> {
            Field field = BrowserActivity.class.getDeclaredField("tabs");
            field.setAccessible(true);
            TabManager tabs = main(() -> (TabManager) field.get(screen));
            Method remove = BrowserActivity.class.getDeclaredMethod("closeAndDestroyTab", int.class);
            Method restore = BrowserActivity.class.getDeclaredMethod("restoreSession", String.class);
            remove.setAccessible(true);
            restore.setAccessible(true);
            JSONArray entries = new JSONArray();
            for (int i = 0; i < 30; i++)
                entries.put(new JSONObject().put("u", "about:blank").put("t", "S0 " + i));
            String session = entries.toString();
            main(() -> {
                assertEquals(1, tabs.size());
                remove.invoke(screen, 0);
                assertEquals(0, tabs.size());
                return null;
            });
            long before = Debug.getPss();
            long elapsed = main(() -> {
                long start = SystemClock.elapsedRealtimeNanos();
                assertEquals(Boolean.TRUE, restore.invoke(screen, session));
                return micros(start);
            });
            runner.waitForIdleSync();
            int live = main(() -> {
                assertEquals(30, tabs.size());
                int count = 0;
                for (TabManager.Tab tab : tabs.all()) {
                    assertEquals("about:blank", tab.url);
                    if (tab.webView != null) count++;
                }
                return count;
            });
            assertEquals("Only the selected tab should be initialized", 1, live);
            assertNotNull(main(() -> tabs.current().webView));
            Log.i(TAG, "tabs=30 liveWebViews=" + live + " restoreUs=" + elapsed + pss(before));
        });
    }

    @Test public void queue1000() {
        long before = Debug.getPss();
        List<SongInfo> songs = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            SongInfo song = new SongInfo();
            song.title = "Local sample " + i;
            song.artist = "S0";
            song.hash = "s0-" + i;
            songs.add(song);
        }
        PlaybackQueue queue = new PlaybackQueue();
        long start = SystemClock.elapsedRealtimeNanos();
        for (int i = 0; i < 4; i++) queue.replace(songs, 0, "LOCAL_PLAYLIST", "Fixture " + i, "s0:" + i);
        long replaceUs = micros(start);
        assertEquals(1000, queue.size());
        assertEquals(3, queue.history().size());
        Gson gson = new Gson();
        long[] times = new long[20];
        String snapshot = "";
        for (int i = 0; i < times.length; i++) {
            start = SystemClock.elapsedRealtimeNanos();
            queue.next(false, false);
            snapshot = gson.toJson(queue.snapshot());
            times[i] = micros(start);
            assertEquals(i + 1, queue.index());
        }
        Arrays.sort(times);
        PlaybackQueue copy = new PlaybackQueue();
        copy.restore(gson.fromJson(snapshot, PlaybackQueue.Snapshot.class), queue.history());
        assertEquals(1000, copy.size());
        assertEquals("s0-20", copy.current().hash);
        assertEquals(3, copy.history().size());
        Log.i(TAG, "queue=1000 history=3 nextAndSerialize=20 replace4Us=" + replaceUs + " p50Us=" + times[9]
                + " p95Us=" + times[18] + " maxUs=" + times[19] + pss(before));
    }

    @Test public void recovery50000() {
        Runtime runtime = Runtime.getRuntime();
        long before = Debug.getPss();
        long room = runtime.maxMemory() - runtime.totalMemory() + runtime.freeMemory();
        Log.i(TAG, "recovery target=50000 freeHeapKiB=" + room / 1024 + " limitKiB=" + runtime.maxMemory() / 1024);
        assumeTrue("Full JSON snapshot needs an isolated process with adequate heap", room >= 144L * 1024 * 1024);
        FixtureContext fixture = new FixtureContext(app);
        File file = new File(fixture.dir, "latest_recovery_results.json");
        try {
            RecoveryState state = new RecoveryState();
            long start = SystemClock.elapsedRealtimeNanos();
            for (int batch = 0; batch < 100; batch++) {
                List<RecoveryItem> items = new ArrayList<>();
                for (int i = 0; i < 500; i++) {
                    int id = 500 * batch + i;
                    items.add(new RecoveryItem(RecoveryType.IMAGE, id + ".jpg", "/s0/" + id + ".jpg",
                            4096L + id, 1700000000000L + id, 320, 200, true));
                }
                assertTrue(state.addAll(items));
            }
            long addUs = micros(start);
            assertEquals(50000, state.getVisibleItems().size());
            Log.i(TAG, "recovery added=50000 addUs=" + addUs + pss(before));
            start = SystemClock.elapsedRealtimeNanos();
            RecoveryResultsStore.saveFrom(fixture, state, RecoveryType.IMAGE, false, false, 50000, 50000);
            long writeUs = micros(start);
            assertTrue(file.isFile() && file.length() > 0);
            Log.i(TAG, "recovery written=50000 bytes=" + file.length() + " writeUs=" + writeUs + pss(before));
            state.clear();
            start = SystemClock.elapsedRealtimeNanos();
            RecoveryResultsStore.Snapshot copy = RecoveryResultsStore.read(fixture);
            long readUs = micros(start);
            assertNotNull(copy);
            assertEquals(50000, copy.foundCount);
            assertEquals(50000, copy.items.size());
            for (int i = 0; i < copy.items.size(); i++) {
                assertEquals("/s0/" + i + ".jpg", copy.items.get(i).path);
                assertEquals(4096L + i, copy.items.get(i).size);
            }
            Log.i(TAG, "recovery verified=50000 readUs=" + readUs + pss(before));
        } finally {
            if (file.exists()) assertTrue(file.delete());
            assertTrue(fixture.dir.delete());
        }
    }
}
