package com.example.cleanrecovery.ui.browser;

import android.app.Dialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.widget.TextView;

import androidx.test.platform.app.InstrumentationRegistry;

import com.example.cleanrecovery.ui.activity.BrowserActivity;
import com.example.cleanrecovery.ui.activity.BrowserSettingsActivity;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Run only on the dedicated S0 test installation with -e isolatedS0 true. */
public class BrowserSafetyDeviceTest {
    private static final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private Fixture fixture;

    static final class Fixture extends ContextWrapper {
        final String id;
        final File cache;

        Fixture(Context base, String id) {
            super(base);
            this.id = id;
            cache = new File(base.getCacheDir(), id);
        }

        @Override public SharedPreferences getSharedPreferences(String name, int mode) {
            return super.getSharedPreferences(BrowserPrefs.PREF.equals(name) ? id : name, mode);
        }

        @Override public Context getApplicationContext() { return this; }
        @Override public File getCacheDir() { return cache; }
    }

    @Before public void createFixture() {
        assumeTrue("Requires an isolated test installation",
                "true".equals(InstrumentationRegistry.getArguments().getString("isolatedS0")));
        fixture = new Fixture(instrumentation.getTargetContext(), "safety-" + UUID.randomUUID());
    }

    @After public void disposeFixture() {
        if (fixture != null) fixture.getBaseContext().deleteSharedPreferences(fixture.id);
    }

    @Test public void browserAndLegacyAppCacheFlagsPreserveCandidateBytes() throws Exception {
        assertTrue(fixture.cache.mkdir());
        File candidate = new File(fixture.cache, "candidate.bin");
        byte[] expected = fixture.id.getBytes(StandardCharsets.UTF_8);
        try {
            try (FileOutputStream out = new FileOutputStream(candidate)) { out.write(expected); }
            BrowserPrefs prefs = new BrowserPrefs(fixture);
            fixture.getSharedPreferences(BrowserPrefs.PREF, 0).edit()
                    .putStringSet("exit_clear", new HashSet<>(Arrays.asList("cache", "app_cache", "cookies", "web_storage"))).commit();
            assertEquals(Collections.singleton("cache"), prefs.exitClearFlags());
            main(() -> {
                boolean[] complete = {false};
                BrowserDataCleaner.clear(fixture, new HashSet<>(Arrays.asList("cache", "app_cache")),
                        Collections.emptyList(), () -> complete[0] = true);
                assertTrue(complete[0]);
                return null;
            });
            byte[] actual = new byte[expected.length];
            try (java.io.DataInputStream in = new java.io.DataInputStream(new FileInputStream(candidate))) {
                in.readFully(actual);
                assertEquals(-1, in.read());
            }
            assertArrayEquals(expected, actual);
        } finally {
            if (candidate.exists()) assertTrue(candidate.delete());
            if (fixture.cache.exists()) assertTrue(fixture.cache.delete());
        }
    }

    @Test public void settingsOnlyKeepsHomepageButOmitsSearchHistoryAndSessions() throws Exception {
        BrowserPrefs prefs = new BrowserPrefs(fixture);
        prefs.setHomeMode(3);
        prefs.setHomeCustomUrl("https://home.example.invalid/");
        prefs.rememberSearch("normal-" + fixture.id);
        prefs.setSessionTabs(fixture.id);
        prefs.setClosedTabs(fixture.id);
        fixture.getSharedPreferences(BrowserPrefs.PREF, 0).edit()
                .putString("future_unclassified_preference", fixture.id).commit();
        prefs.setIncognitoMode(true);
        prefs.rememberSearch("private-" + fixture.id);
        assertEquals(Collections.singletonList("normal-" + fixture.id), new BrowserPrefs(fixture).searchHistory());

        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        BrowserBackupManager.exportBackup(fixture, archive, BrowserBackupManager.SETTINGS);
        try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(archive.toByteArray()))) {
            assertEquals("settings.txt", zip.getNextEntry().getName());
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = zip.read(buffer)) != -1; ) data.write(buffer, 0, n);
            String body = data.toString("UTF-8");
            assertTrue(body.contains("home_custom_url"));
            assertFalse(body.contains(fixture.id));
            assertNull(zip.getNextEntry());
        }
    }

    @Test public void privateAddressAndSuggestionNeverBecomeRecentSearches() throws Exception {
        runPrivateSearch(fixture);
        assertNoPrivateTrace(fixture);
    }

    static void runPrivateSearch(Fixture fixture) throws Exception {
        BrowserPrefs prefs = new BrowserPrefs(fixture);
        prefs.setSearchEngine(SearchEngines.CUSTOM);
        prefs.setSearchSuggestions(32 | 8 | 4);
        prefs.setRestoreTabs(1);
        prefs.setIncognitoMode(true);
        prefs.setBackNoReload(false);
        String publicPage = "public-" + UUID.randomUUID();
        try (BrowserRetainedPagesTest.PageServer hidden = new BrowserRetainedPagesTest.PageServer(fixture.id);
             BrowserRetainedPagesTest.PageServer visible = new BrowserRetainedPagesTest.PageServer(publicPage)) {
            BrowserActivity activity = (BrowserActivity) instrumentation.startActivitySync(
                    new Intent(fixture.getBaseContext(), BrowserActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            try {
                Field currentPrefs = BrowserActivity.class.getDeclaredField("prefs");
                currentPrefs.setAccessible(true);
                Method input = method("loadAddress", String.class);
                Method suggestion = method("onSuggestionPicked", AddressSuggestPopup.Row.class);
                Method action = method("performBrowserAction", int.class);
                Field tabsField = BrowserActivity.class.getDeclaredField("tabs");
                tabsField.setAccessible(true);
                TabManager tabs = main(() -> (TabManager) tabsField.get(activity));
                main(() -> {
                    currentPrefs.set(activity, prefs);
                    prefs.setSearchPrefix(hidden.url(1).replace(fixture.id, "%s"));
                    input.invoke(activity, fixture.id);
                    return null;
                });
                awaitPage(tabs, hidden, 1);
                main(() -> {
                    prefs.setSearchPrefix(hidden.url(2).replace(fixture.id, "%s"));
                    suggestion.invoke(activity, new AddressSuggestPopup.Row(
                            AddressSuggestPopup.KIND_SUGGEST, fixture.id, ""));
                    return null;
                });
                awaitPage(tabs, hidden, 2);
                main(() -> {
                    assertTrue(prefs.searchHistory().isEmpty());
                    method("applyIncognitoMode", boolean.class).invoke(activity, false);
                    input.invoke(activity, visible.url(1));
                    return null;
                });
                awaitPage(tabs, visible, 1);
                TabManager.Page privatePage = main(() -> {
                    TabManager.Tab tab = tabs.current();
                    assertFalse("An ordinary page must not inherit private state", tab.privateSearch());
                    TabManager.Page prior = tab.pages().get(tab.pageIndex() - 1);
                    assertEquals(hidden.url(2), prior.url);
                    prior.lastActiveMs = -300001;
                    method("trimRetainedPages", TabManager.Tab.class).invoke(activity, tab);
                    return prior;
                });
                BrowserRetainedPagesTest.awaitReleased(privatePage);
                main(() -> {
                    assertNotNull(privatePage.savedState);
                    action.invoke(activity, 12); // Back
                    return null;
                });
                awaitPage(tabs, hidden, 2);
                main(() -> {
                    assertTrue(tabs.current().privateSearch());
                    action.invoke(activity, 27); // Duplicate retained search in another tab.
                    return null;
                });
                awaitPage(tabs, hidden, 2);
                main(() -> {
                    assertTrue(tabs.current().privateSearch());
                    assertNoSuggestion(activity, fixture.id);
                    action.invoke(activity, 9); // Close the duplicate, keeping the original for session saving.
                    assertFalse(prefs.closedTabs().contains(fixture.id));
                    return null;
                });
                assertNoPrivateTrace(fixture);
                assertTrue("A public control visit should be recorded",
                        prefs.dbHelper().listHistory().stream().anyMatch(e -> visible.url(1).equals(e.url)));
            } finally {
                main(() -> { activity.finish(); return null; });
                instrumentation.waitForIdleSync();
                prefs.dbHelper().getWritableDatabase().delete("history", "url=?", new String[]{visible.url(1)});
            }
        }
    }

    @Test public void privateTabCannotSupplyAnotherTabsQueryOrRemoteSuggestions() throws Exception {
        BrowserPrefs prefs = new BrowserPrefs(fixture);
        prefs.setSearchToolbarEnabled(true);
        prefs.setSearchSuggestions(16);
        prefs.setSearchEngine(SearchEngines.GOOGLE);
        String normalId = "public-" + UUID.randomUUID();
        try (BrowserRetainedPagesTest.PageServer hidden = new BrowserRetainedPagesTest.PageServer(fixture.id);
             BrowserRetainedPagesTest.PageServer visible = new BrowserRetainedPagesTest.PageServer(normalId)) {
            BrowserActivity activity = (BrowserActivity) instrumentation.startActivitySync(
                    new Intent(fixture.getBaseContext(), BrowserActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            try {
                Field currentPrefs = BrowserActivity.class.getDeclaredField("prefs");
                currentPrefs.setAccessible(true);
                Field tabsField = BrowserActivity.class.getDeclaredField("tabs");
                tabsField.setAccessible(true);
                TabManager tabs = main(() -> (TabManager) tabsField.get(activity));
                Method input = method("loadAddress", String.class);
                Method mode = method("applyIncognitoMode", boolean.class);
                Method newTab = method("newTab", String.class);
                Method showTab = method("showTab", TabManager.Tab.class);
                AddressSuggestPopup.Host host = main(() -> {
                    currentPrefs.set(activity, prefs);
                    input.invoke(activity, visible.url(1));
                    return (AddressSuggestPopup.Host) method("suggestHost").invoke(activity);
                });
                awaitPage(tabs, visible, 1);
                TabManager.Tab normal = main(() -> {
                    TabManager.Tab tab = tabs.current();
                    assertNotNull("Ordinary engine suggestions remain available", host.engineEndpoint("ordinary"));
                    String site = BrowserPrefs.siteKey(tab.url);
                    prefs.setSiteSettingsEnabled(site, true);
                    prefs.setSiteIncognitoMode(site, 1);
                    assertNull(host.engineEndpoint("private site"));
                    prefs.setSiteSettingsEnabled(site, false);
                    String target = BrowserPrefs.siteKey(hidden.url(1));
                    prefs.setSiteSettingsEnabled(target, true);
                    prefs.setSiteIncognitoMode(target, 1);
                    assertNull(host.engineEndpoint(hidden.url(1)));
                    prefs.setSiteSettingsEnabled(target, false);
                    mode.invoke(activity, true);
                    assertNull(host.engineEndpoint("global private"));
                    newTab.invoke(activity, "");
                    prefs.setSearchEngine(SearchEngines.CUSTOM);
                    prefs.setSearchPrefix(hidden.url(1).replace(fixture.id, "%s"));
                    input.invoke(activity, fixture.id);
                    return tab;
                });
                awaitPage(tabs, hidden, 1);
                main(() -> {
                    mode.invoke(activity, false);
                    prefs.setSearchEngine(SearchEngines.GOOGLE);
                    assertTrue(tabs.current().privateSearch());
                    assertNull("A kept search must not send suggestions", host.engineEndpoint(fixture.id));
                    ViewGroup chips = activity.findViewById(com.example.cleanrecovery.R.id.browser_search_toolbar_chips);
                    View toolbar = activity.findViewById(com.example.cleanrecovery.R.id.browser_search_toolbar_container);
                    assertEquals(View.VISIBLE, toolbar.getVisibility());
                    View previousChip = findLabel(chips, "谷歌");
                    assertNotNull(previousChip);
                    tabs.select(tabs.indexOf(normal));
                    showTab.invoke(activity, normal);
                    assertEquals(View.GONE, toolbar.getVisibility());
                    assertNotNull(host.engineEndpoint("ordinary"));
                    android.webkit.WebView original = normal.webView;
                    android.webkit.WebView recording = new android.webkit.WebView(activity) {
                        @Override public void loadUrl(String url) { }
                        @Override public void loadUrl(String url, java.util.Map<String, String> headers) { }
                    };
                    try {
                        normal.webView = recording;
                        previousChip.performClick();
                        assertEquals("A stale engine button cannot navigate another tab", visible.url(1), normal.url);
                    } finally {
                        normal.webView = original;
                        recording.destroy();
                    }
                    assertNoSuggestion(activity, fixture.id);
                    return null;
                });
            } finally {
                main(() -> { activity.finish(); return null; });
                instrumentation.waitForIdleSync();
                prefs.dbHelper().getWritableDatabase().delete("history", "url=?", new String[]{visible.url(1)});
            }
            assertNoPrivateTrace(fixture);
        }
    }

    @Test public void switchingTabsDoesNotCancelOrTransferAPendingFileChoice() throws Exception {
        BrowserActivity activity = (BrowserActivity) instrumentation.startActivitySync(
                new Intent(fixture.getBaseContext(), BrowserActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        try {
            main(() -> {
                Field currentPrefs = BrowserActivity.class.getDeclaredField("prefs");
                currentPrefs.setAccessible(true);
                currentPrefs.set(activity, new BrowserPrefs(fixture));
                TabManager.Tab owner = (TabManager.Tab) method("newTab", String.class).invoke(activity, "");
                Field generation = owner.tag.getClass().getDeclaredField("documentGeneration");
                generation.setAccessible(true);
                Field source = BrowserActivity.class.getDeclaredField("uploadOwner");
                Field result = BrowserActivity.class.getDeclaredField("uploadResult");
                Field version = BrowserActivity.class.getDeclaredField("uploadGeneration");
                source.setAccessible(true);
                result.setAccessible(true);
                version.setAccessible(true);
                source.set(activity, owner.webView);
                version.setInt(activity, generation.getInt(owner.tag));
                java.util.List<android.net.Uri[]> results = new java.util.ArrayList<>();
                result.set(activity, (android.webkit.ValueCallback<android.net.Uri[]>) results::add);
                method("newTab", String.class).invoke(activity, "");
                assertTrue("A tab switch must not cancel the picker", results.isEmpty());
                TabManager.Page page = owner.pageFor(owner.webView);
                Method canRelease = method("canReleasePage", TabManager.Tab.class, TabManager.Page.class);
                assertEquals(false, canRelease.invoke(activity, owner, page));
                android.net.Uri[] selected = {android.net.Uri.parse("content://fixture/" + fixture.id)};
                method("finishPageUpload", android.net.Uri[].class).invoke(activity, (Object) selected);
                assertEquals(1, results.size());
                assertSame(selected, results.get(0));
                assertEquals("After delivery the page could still be uploading", false,
                        canRelease.invoke(activity, owner, page));
                return null;
            });
        } finally {
            main(() -> { activity.finish(); return null; });
            instrumentation.waitForIdleSync();
        }
    }

    @Test public void modeChangesCancelDebounceAndDoNotReplayPrivateKeystrokes() throws Exception {
        BrowserActivity activity = (BrowserActivity) instrumentation.startActivitySync(
                new Intent(fixture.getBaseContext(), BrowserActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        try (java.net.ServerSocket listener = new java.net.ServerSocket(
                0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(750);
            BrowserPrefs prefs = new BrowserPrefs(fixture);
            prefs.setSearchEngine(SearchEngines.GOOGLE);
            prefs.setSearchSuggestions(16);
            Method mode = method("applyIncognitoMode", boolean.class);
            Field currentPrefs = BrowserActivity.class.getDeclaredField("prefs");
            currentPrefs.setAccessible(true);
            Field popupField = BrowserActivity.class.getDeclaredField("suggestPopup");
            popupField.setAccessible(true);
            main(() -> {
                currentPrefs.set(activity, prefs);
                AddressSuggestPopup.Host real = (AddressSuggestPopup.Host) method("suggestHost").invoke(activity);
                AddressSuggestPopup popup = new AddressSuggestPopup(activity, new AddressSuggestPopup.Host() {
                    @Override public void buildLocalRows(String query, java.util.List<AddressSuggestPopup.Row> out) { }
                    @Override public String engineEndpoint(String query) {
                        return real.engineEndpoint(query) == null ? null :
                                "http://127.0.0.1:" + listener.getLocalPort() + "/suggest";
                    }
                    @Override public java.util.List<String> parseEngineResponse(String endpoint, String body) {
                        return Collections.emptyList();
                    }
                    @Override public void onPick(AddressSuggestPopup.Row row) { }
                });
                ((AddressSuggestPopup) popupField.get(activity)).destroy();
                popupField.set(activity, popup);
                assertNotNull(real.engineEndpoint("draft"));
                popup.onTextChanged("draft");
                mode.invoke(activity, true);
                mode.invoke(activity, false);
                return null;
            });
            expectNoRequest(listener);
            main(() -> {
                AddressSuggestPopup popup = (AddressSuggestPopup) popupField.get(activity);
                prefs.setIncognitoMode(true);
                popup.onTextChanged(fixture.id);
                prefs.setIncognitoMode(false);
                return null;
            });
            expectNoRequest(listener);
        } finally {
            main(() -> { activity.finish(); return null; });
            instrumentation.waitForIdleSync();
        }
    }

    private static void expectNoRequest(java.net.ServerSocket listener) throws Exception {
        try (java.net.Socket ignored = listener.accept()) {
            fail("A stale or private query reached the suggestion server");
        } catch (java.net.SocketTimeoutException expected) {
            instrumentation.waitForIdleSync();
        }
    }

    private static Method method(String name, Class<?>... types) throws Exception {
        Method m = BrowserActivity.class.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m;
    }

    private static void awaitPage(TabManager tabs, BrowserRetainedPagesTest.PageServer server, int page)
            throws Exception {
        long deadline = android.os.SystemClock.elapsedRealtime() + 10000;
        do {
            if (main(() -> {
                TabManager.Tab tab = tabs.current();
                return tab != null && tab.webView != null && server.url(page).equals(tab.url)
                        && server.url(page).equals(tab.webView.getUrl())
                        && server.title(page).equals(tab.webView.getTitle()) && tab.webView.getProgress() == 100;
            })) {
                instrumentation.waitForIdleSync();
                return;
            }
            Thread.sleep(25);
        } while (android.os.SystemClock.elapsedRealtime() < deadline);
        fail("Loopback page did not finish loading: " + server.url(page));
    }

    static void assertNoPrivateTrace(Fixture fixture) throws Exception {
        BrowserPrefs fresh = new BrowserPrefs(fixture);
        assertTrue(fresh.searchHistory().isEmpty());
        assertFalse(fresh.sessionTabs().contains(fixture.id));
        assertFalse(fresh.closedTabs().contains(fixture.id));
        assertFalse(BrowserBackupManager.settingsJson(fixture).contains(fixture.id));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BrowserBackupManager.exportBackup(fixture, out,
                BrowserBackupManager.HISTORY | BrowserBackupManager.CLOSED_TABS | BrowserBackupManager.SETTINGS);
        try (ZipInputStream zip = new ZipInputStream(new java.io.ByteArrayInputStream(out.toByteArray()))) {
            for (java.util.zip.ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                for (int n; (n = zip.read(buffer)) != -1; ) body.write(buffer, 0, n);
                assertFalse(entry.getName(), body.toString("UTF-8").contains(fixture.id));
            }
        }
        try (android.database.Cursor rows = fresh.dbHelper().getReadableDatabase().rawQuery(
                "SELECT 1 FROM history WHERE instr(url, ?) > 0 OR instr(title, ?) > 0 LIMIT 1",
                new String[]{fixture.id, fixture.id})) {
            assertFalse(rows.moveToFirst());
        }
    }

    static void assertNoSuggestion(BrowserActivity activity, String id) throws Exception {
        Method suggestions = BrowserActivity.class.getDeclaredMethod("buildSuggestionRows", String.class, java.util.List.class);
        suggestions.setAccessible(true);
        java.util.List<AddressSuggestPopup.Row> rows = new java.util.ArrayList<>();
        suggestions.invoke(activity, id, rows);
        Method host = BrowserActivity.class.getDeclaredMethod("suggestHost");
        host.setAccessible(true);
        ((AddressSuggestPopup.Host) host.invoke(activity)).queryDatabase(id, rows);
        assertTrue(rows.isEmpty());
    }

    @Test public void pausedSyncRejectsSavedConfigurationWithoutOpeningConnection() throws Exception {
        BrowserPrefs prefs = new BrowserPrefs(fixture);
        try (java.net.ServerSocket listener = new java.net.ServerSocket(
                0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(500);
            prefs.setWebdavUrl("http://127.0.0.1:" + listener.getLocalPort() + "/");
            prefs.setWebdavSyncData(BrowserBackupManager.BOOKMARKS);
            prefs.setWebdavAutoSync(true);
            prefs.setSessionTabs(fixture.id);
            BrowserWebdav.Result result = BrowserWebdavSynchronizer.sync(fixture);
            assertFalse(result.ok);
            assertTrue(result.body.contains("暂停"));
            assertEquals(fixture.id, new BrowserPrefs(fixture).sessionTabs());
            try (java.net.Socket ignored = listener.accept()) {
                fail("Paused sync opened a network connection");
            } catch (java.net.SocketTimeoutException expected) {
                assertTrue(prefs.webdavAutoSync());
            }
        }
    }

    @Test public void globalDeletionRequiresExplicitConfirmation() throws Exception {
        BrowserSettingsActivity settings = (BrowserSettingsActivity) instrumentation.startActivitySync(
                new Intent(fixture.getBaseContext(), BrowserSettingsActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        try {
            int[] calls = {0};
            main(() -> {
                java.util.Set<String> flags = new HashSet<>(Arrays.asList("history", "cookies", "web_storage"));
                android.app.AlertDialog prompt = BrowserDataCleaner.confirmGlobalClear(settings, flags, () -> calls[0]++);
                assertNotNull(prompt);
                assertEquals(0, calls[0]);
                assertTrue(prompt.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick());
                assertEquals(0, calls[0]);
                prompt.dismiss();
                prompt = BrowserDataCleaner.confirmGlobalClear(settings, flags, () -> calls[0]++);
                assertTrue(prompt.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick());
                return null;
            });
            instrumentation.waitForIdleSync();
            assertEquals(1, calls[0]);
        } finally {
            main(() -> { settings.finish(); return null; });
        }
    }

    @Test public void siteActionDoesNotClearEitherSite() throws Exception {
        String host = fixture.id + ".example.invalid";
        String a = "https://" + host + "/";
        String b = "https://" + fixture.id + ".other.invalid/";
        BrowserSettingsActivity settings = (BrowserSettingsActivity) instrumentation.startActivitySync(
                new Intent(fixture.getBaseContext(), BrowserSettingsActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
        CookieManager manager = main(CookieManager::getInstance);
        boolean original = main(manager::acceptCookie);
        try {
            main(() -> { manager.setAcceptCookie(true); return null; });
            setFixture(manager, a, "safety=one; Path=/; Secure");
            setFixture(manager, b, "safety=two; Path=/; Secure");
            main(() -> {
                Method method = BrowserSettingsActivity.class.getDeclaredMethod("showSiteDetailDialog", String.class);
                method.setAccessible(true);
                Dialog dialog = (Dialog) method.invoke(settings, host);
                try {
                    View control = findLabel(dialog.getWindow().getDecorView(), "删除网站数据");
                    assertNotNull(control);
                    assertTrue(((View) control.getParent()).performClick());
                } finally { dialog.dismiss(); }
                return null;
            });
            instrumentation.waitForIdleSync();
            assertEquals("safety=one", manager.getCookie(a));
            assertEquals("safety=two", manager.getCookie(b));
        } finally {
            try {
                setFixture(manager, a, "safety=; Path=/; Secure; Max-Age=0");
                setFixture(manager, b, "safety=; Path=/; Secure; Max-Age=0");
            } finally {
                main(() -> { manager.setAcceptCookie(original); settings.finish(); return null; });
            }
        }
    }

    private void setFixture(CookieManager manager, String url, String value) throws Exception {
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        main(() -> { manager.setCookie(url, value, accepted -> done.countDown()); return null; });
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    private static View findLabel(View root, String prefix) {
        if (root instanceof TextView && ((TextView) root).getText().toString().startsWith(prefix)) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = findLabel(group.getChildAt(i), prefix);
                if (match != null) return match;
            }
        }
        return null;
    }

    static <T> T main(Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        instrumentation.runOnMainSync(task);
        return task.get(10, TimeUnit.SECONDS);
    }
}
