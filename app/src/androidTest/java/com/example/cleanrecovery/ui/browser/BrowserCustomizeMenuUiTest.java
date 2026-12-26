package com.example.cleanrecovery.ui.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.widget.GridLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import androidx.recyclerview.widget.RecyclerView;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.example.cleanrecovery.R;
import com.example.cleanrecovery.ui.activity.BrowserActivity;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.concurrent.FutureTask;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class BrowserCustomizeMenuUiTest {
    private final android.app.Instrumentation instrument = InstrumentationRegistry.getInstrumentation();
    interface Work<T> { T run() throws Exception; }
    private <T> T main(Work<T> work) throws Exception {
        FutureTask<T> task = new FutureTask<>(work::run); instrument.runOnMainSync(task); return task.get();
    }
    private Activity launch(Class<? extends Activity> type) {
        return instrument.startActivitySync(new Intent(instrument.getTargetContext(), type).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }
    private Object field(Object object, String name) throws Exception {
        java.lang.reflect.Field f = object.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(object);
    }
    private View text(View root, String title) {
        if (root instanceof TextView && title.contentEquals(((TextView) root).getText())) return root;
        if (root instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) root).getChildCount(); i++) {
            View result = text(((ViewGroup) root).getChildAt(i), title); if (result != null) return result;
        }
        return null;
    }
    private void snapshot(String name) throws Exception {
        Thread.sleep(750);
        android.graphics.Bitmap image = instrument.getUiAutomation().takeScreenshot();
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(instrument.getTargetContext().getExternalFilesDir(null), name + ".png"))) {
            image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
        } image.recycle();
    }
    @Test public void automaticExpansionNeverClicksWebMenus() throws Exception {
        Activity activity = launch(BrowserActivity.class);
        android.webkit.WebView[] page = {null};
        java.util.concurrent.CountDownLatch loaded = new java.util.concurrent.CountDownLatch(1);
        try {
            main(() -> {
                page[0] = new android.webkit.WebView(activity);
                page[0].getSettings().setJavaScriptEnabled(true);
                page[0].setWebViewClient(new android.webkit.WebViewClient() {
                    @Override public void onPageFinished(android.webkit.WebView view, String url) { loaded.countDown(); }
                });
                page[0].loadDataWithBaseURL("https://fixture.invalid", "<script>window.clicks=0</script>"
                    + "<button aria-expanded='false' aria-controls='tools' onclick='window.clicks++'>Tools</button>"
                    + "<div id='tools'></div><details><summary>Article</summary>Content</details>", "text/html", "UTF-8", null);
                return null;
            });
            assertTrue(loaded.await(15, java.util.concurrent.TimeUnit.SECONDS));
            java.util.concurrent.CountDownLatch checked = new java.util.concurrent.CountDownLatch(1);
            String[] result = {null};
            main(() -> {
                java.lang.reflect.Method expand = BrowserActivity.class.getDeclaredMethod("expandCollapsedContent", android.webkit.WebView.class);
                expand.setAccessible(true);
                expand.invoke(activity, page[0]);
                expand.invoke(activity, page[0]);
                page[0].evaluateJavascript("JSON.stringify([window.clicks,document.querySelector('details').open])",
                    value -> { result[0] = value; checked.countDown(); });
                return null;
            });
            assertTrue(checked.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("\"[0,true]\"", result[0]);
        } finally { main(() -> { if (page[0] != null) page[0].destroy(); activity.finish(); return null; }); }
    }

    @Test public void toolbarDragOrderPersistsAndMatchesBrowserChips() throws Exception {
        BrowserPrefs prefs = new BrowserPrefs(instrument.getTargetContext());
        java.util.List<Integer> oldOrder = prefs.searchToolbarOrder();
        Activity settings = instrument.startActivitySync(new Intent(instrument.getTargetContext(),
                com.example.cleanrecovery.ui.activity.BrowserSearchSettingsActivity.class)
                .putExtra("page", "toolbar").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        Activity[] browser = {null};
        try {
            instrument.waitForIdleSync();
            main(() -> {
                RecyclerView rv = (RecyclerView) field(settings, "toolbarRv");
                androidx.recyclerview.widget.ItemTouchHelper helper = (androidx.recyclerview.widget.ItemTouchHelper) field(settings, "toolbarTouchHelper");
                java.lang.reflect.Field callbackField = androidx.recyclerview.widget.ItemTouchHelper.class.getDeclaredField("mCallback");
                callbackField.setAccessible(true);
                androidx.recyclerview.widget.ItemTouchHelper.Callback callback = (androidx.recyclerview.widget.ItemTouchHelper.Callback) callbackField.get(helper);
                assertTrue("Whole-row long press enables dragging", callback.isLongPressDragEnabled());
                java.util.List<Integer> before = prefs.searchToolbarOrder();
                assertTrue(callback.onMove(rv, rv.findViewHolderForAdapterPosition(2), rv.findViewHolderForAdapterPosition(5)));
                before.add(3, before.remove(0));
                assertEquals(before, new BrowserPrefs(settings).searchToolbarOrder());
                return null;
            });
            browser[0] = launch(BrowserActivity.class);
            main(() -> {
                java.lang.reflect.Method rebuild = BrowserActivity.class.getDeclaredMethod("rebuildSearchEngineRow");
                rebuild.setAccessible(true); rebuild.invoke(browser[0]);
                ViewGroup chips = browser[0].findViewById(R.id.browser_search_toolbar_chips);
                java.util.List<Integer> order = prefs.searchToolbarEngines();
                for (int i = 0; i < order.size(); i++) assertEquals(SearchEngines.label(order.get(i)), ((TextView) chips.getChildAt(i)).getText().toString());
                assertEquals(order.size() + 1, chips.getChildCount());
                View first = chips.getChildAt(0), last = chips.getChildAt(chips.getChildCount() - 1);
                assertEquals(first.getLayoutParams().height, last.getLayoutParams().height);
                assertEquals(first.getPaddingLeft(), last.getPaddingLeft());
                assertEquals(first.getBackground().getClass(), last.getBackground().getClass());
                return null;
            });
        } finally { main(() -> { prefs.setSearchToolbarOrder(oldOrder); settings.finish(); if (browser[0] != null) browser[0].finish(); return null; }); }
    }

    @Test public void oldConvenienceActionsStayOutOfMenuAndPanelMatchesViaHeight() throws Exception {
        Activity activity = launch(BrowserActivity.class);
        BrowserPrefs prefs = new BrowserPrefs(activity);
        java.util.List<String> oldOrder = prefs.menuOrder();
        java.util.Set<String> oldHidden = prefs.hiddenMenuItems();
        Dialog[] dialog = {null};
        try {
            main(() -> {
                prefs.saveMenuConfiguration(java.util.Arrays.asList("menu_new_tab", "menu_close_tab", "menu_screenshot", "menu_exit", "menu_douyin_mode"), java.util.Collections.emptySet());
                java.lang.reflect.Method builder = BrowserActivity.class.getDeclaredMethod("buildMenuEntries"); builder.setAccessible(true);
                BrowserBottomMenu menu = new BrowserBottomMenu(activity, prefs, (java.util.List<BrowserBottomMenu.Entry>) builder.invoke(activity), id -> {});
                for (BrowserBottomMenu.Entry entry : (java.util.List<BrowserBottomMenu.Entry>) field(menu, "visibleEntries")) {
                    assertFalse(java.util.Arrays.asList("menu_new_tab", "menu_close_tab", "menu_screenshot", "menu_exit").contains(entry.resourceName));
                    if ("menu_douyin_mode".equals(entry.resourceName)) assertNotNull(entry.icon);
                }
                menu.show(); dialog[0] = (Dialog) field(menu, "dialog");
                return null;
            });
            instrument.waitForIdleSync();
            main(() -> {
                ViewGroup content = dialog[0].findViewById(android.R.id.content);
                assertEquals(Math.round(242 * activity.getResources().getDisplayMetrics().density), content.getChildAt(0).getHeight());
                return null;
            });
            snapshot("feedback-menu-via-height");
        } finally { main(() -> { if (dialog[0] != null) dialog[0].dismiss(); if (oldOrder.isEmpty()) prefs.resetMenuConfiguration(); else prefs.saveMenuConfiguration(oldOrder, oldHidden); activity.finish(); return null; }); }
    }

    @Test public void searchEditingHidesScannerAndToolbarEndsWithSettings() throws Exception {
        Activity activity = launch(BrowserActivity.class);
        try {
            main(() -> {
                java.lang.reflect.Method focus = BrowserActivity.class.getDeclaredMethod("focusAddressBar");
                focus.setAccessible(true); focus.invoke(activity);
                assertEquals(View.GONE, activity.findViewById(R.id.browser_edit_scan).getVisibility());
                java.lang.reflect.Method rebuild = BrowserActivity.class.getDeclaredMethod("rebuildSearchEngineRow");
                rebuild.setAccessible(true); rebuild.invoke(activity);
                ViewGroup chips = activity.findViewById(R.id.browser_search_toolbar_chips);
                TextView settings = (TextView) chips.getChildAt(chips.getChildCount() - 1);
                assertEquals(activity.getString(R.string.via_menu_settings), settings.getText().toString());
                assertTrue(settings.isClickable());
                return null;
            });
        } finally { main(() -> { activity.finish(); return null; }); }
    }

    @Test public void hiddenItemMovesToAvailablePoolAndCanBeRestoredAfterReopening() throws Exception {
        Activity activity = launch(BrowserActivity.class);
        BrowserPrefs prefs = new BrowserPrefs(activity);
        java.util.List<String> oldOrder = prefs.menuOrder();
        java.util.Set<String> oldHidden = prefs.hiddenMenuItems();
        Dialog[] dialog = {null};
        java.util.List<BrowserBottomMenu.Entry> entries = new java.util.ArrayList<>();
        entries.add(new BrowserBottomMenu.Entry(1, "fixture_restore", "恢复测试", activity.getDrawable(R.drawable.via_menu_power)));
        try {
            main(() -> {
                prefs.saveMenuConfiguration(java.util.Arrays.asList("fixture_restore"), java.util.Collections.emptySet());
                dialog[0] = BrowserBottomMenu.showCustomizer(activity, prefs, entries);
                return null;
            });
            instrument.waitForIdleSync();
            main(() -> {
                View label = text(dialog[0].getWindow().getDecorView(), "恢复测试");
                assertNotNull(label);
                ((View) label.getParent()).performClick();
                return null;
            });
            instrument.waitForIdleSync();
            main(() -> {
                View label = text(dialog[0].getWindow().getDecorView(), "恢复测试");
                assertNotNull("Hidden item remains rendered in the available pool", label);
                Rect rect = new Rect();
                assertTrue("Initially empty pool expands after hiding", label.getGlobalVisibleRect(rect));
                assertTrue(prefs.hiddenMenuItems().contains("fixture_restore"));
                dialog[0].dismiss();
                dialog[0] = BrowserBottomMenu.showCustomizer(activity, prefs, entries);
                return null;
            });
            instrument.waitForIdleSync();
            main(() -> {
                View label = text(dialog[0].getWindow().getDecorView(), "恢复测试");
                assertNotNull("Hidden entry survives reopening", label);
                ((View) label.getParent()).performClick();
                assertFalse(prefs.hiddenMenuItems().contains("fixture_restore"));
                return null;
            });
        } finally {
            main(() -> {
                if (dialog[0] != null) dialog[0].dismiss();
                if (oldOrder.isEmpty()) prefs.resetMenuConfiguration();
                else prefs.saveMenuConfiguration(oldOrder, oldHidden);
                activity.finish();
                return null;
            });
        }
    }

    @Test public void everyMenuPageRendersBothRowsInsideClickableCells() throws Exception {
        Activity activity = launch(BrowserActivity.class);
        Dialog[] dialog = {null};
        try {
            BrowserBottomMenu menu = main(() -> {
                java.util.List<BrowserBottomMenu.Entry> entries = new java.util.ArrayList<>();
                for (int i = 0; i < 30; i++) entries.add(new BrowserBottomMenu.Entry(i, "fixture_" + i, "菜单 " + i, activity.getDrawable(R.drawable.via_menu_power)));
                BrowserBottomMenu result = new BrowserBottomMenu(activity, entries, id -> {}); result.show();
                dialog[0] = (Dialog) field(result, "dialog"); return result;
            });
            RecyclerView pager = main(() -> (RecyclerView) field(menu, "pager"));
            for (int page = 0; page < 3; page++) {
                int position = page; main(() -> { pager.scrollToPosition(position); return null; });
                instrument.waitForIdleSync(); Thread.sleep(300);
                main(() -> {
                    Rect viewport = new Rect(); assertTrue(pager.getGlobalVisibleRect(viewport));
                    for (int i = position * 10; i < position * 10 + 10; i++) {
                        View label = text(dialog[0].getWindow().getDecorView(), "菜单 " + i); assertNotNull(label);
                        ViewGroup cell = (ViewGroup) label.getParent();
                        for (int child = 0; child < cell.getChildCount(); child++) {
                            View content = cell.getChildAt(child); Rect visible = new Rect();
                            assertTrue("Visible icon/text for item " + i, content.getGlobalVisibleRect(visible));
                            assertTrue("Content width for " + i, visible.width() > 0);
                            assertEquals("No vertical clipping for " + i, content.getHeight(), visible.height());
                            assertTrue("Content stays in page " + i, viewport.contains(visible));
                        }
                        assertTrue("Cell remains clickable", cell.isClickable());
                    } return null;
                });
                snapshot("menu-page-" + page);
            }
        } finally { main(() -> { if (dialog[0] != null) dialog[0].dismiss(); activity.finish(); return null; }); }
    }
    @Test public void realMenuSecondRowSurvivesLargeFontAndDensityChanges() throws Exception {
        Activity activity = launch(BrowserActivity.class);
        android.content.res.Configuration original = new android.content.res.Configuration(activity.getResources().getConfiguration());
        try {
            for (float scale : new float[]{1f, 1.5f, 2f}) {
                final float font = scale;
                BrowserBottomMenu menu = main(() -> {
                    android.content.res.Configuration config = new android.content.res.Configuration(original);
                    config.fontScale = font; config.densityDpi = font == 1 ? 480 : 560;
                    activity.getResources().updateConfiguration(config, null);
                    java.lang.reflect.Method builder = BrowserActivity.class.getDeclaredMethod("buildMenuEntries"); builder.setAccessible(true);
                    BrowserBottomMenu result = new BrowserBottomMenu(activity, new BrowserPrefs(activity),
                        (java.util.List<BrowserBottomMenu.Entry>) builder.invoke(activity), id -> {});
                    result.show(); return result;
                });
                try {
                    RecyclerView pager = main(() -> (RecyclerView) field(menu, "pager"));
                    main(() -> { pager.scrollToPosition(1); return null; }); instrument.waitForIdleSync(); Thread.sleep(500);
                    main(() -> {
                        View page = pager.getLayoutManager().findViewByPosition(1); assertNotNull(page);
                        java.util.List<TextView> labels = new java.util.ArrayList<>(); collectLabels(page, labels);
                        assertEquals("All ten actual menu labels", 10, labels.size());
                        Rect pageRect = new Rect(); assertTrue(page.getGlobalVisibleRect(pageRect));
                        for (TextView label : labels) {
                            Rect rect = new Rect(); assertTrue(label.getText().toString(), label.getGlobalVisibleRect(rect));
                            assertEquals(label.getText().toString(), label.getHeight(), rect.height());
                            assertTrue(pageRect.contains(rect));
                            ViewGroup cell = (ViewGroup) label.getParent(); Rect icon = new Rect();
                            assertTrue(cell.getChildAt(0).getGlobalVisibleRect(icon));
                            assertEquals(cell.getChildAt(0).getHeight(), icon.height());
                        } return null;
                    });
                    snapshot("menu-real-font-" + font);
                } finally { main(() -> { ((Dialog) field(menu, "dialog")).dismiss(); return null; }); }
            }
        } finally { main(() -> { activity.getResources().updateConfiguration(original, null); activity.finish(); return null; }); }
    }
    private void collectLabels(View view, java.util.List<TextView> labels) {
        if (view instanceof TextView) labels.add((TextView) view);
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) collectLabels(((ViewGroup) view).getChildAt(i), labels);
    }

    @Test public void homepageBookmarksUseFixedColumnsForSingleAndIncompleteRows() throws Exception {
        Activity activity = launch(BrowserActivity.class);
        try {
            main(() -> {
                java.lang.reflect.Method home = BrowserActivity.class.getDeclaredMethod("showHome");
                home.setAccessible(true);
                home.invoke(activity);
                return null;
            });
            instrument.waitForIdleSync();
            int[] single = checkHomeGrid(activity, 1);
            assertTrue("Room for more than one column", single[0] > 1);
            int[] partial = checkHomeGrid(activity, single[0] + 1);
            assertArrayEquals("Adding shortcuts must not move or stretch the first column", single, partial);
        } finally { main(() -> { activity.finish(); return null; }); }
    }

    private int[] checkHomeGrid(Activity activity, int count) throws Exception {
        java.lang.reflect.Method build = BrowserActivity.class.getDeclaredMethod(
                "buildQuickLinkItem", BrowserDatabaseHelper.Entry.class, boolean.class);
        java.lang.reflect.Method layout = BrowserActivity.class.getDeclaredMethod("layoutHomeBookmarks");
        build.setAccessible(true);
        layout.setAccessible(true);
        // The initial database read can finish after showHome. Only inspect our in-memory rows.
        long deadline = android.os.SystemClock.uptimeMillis() + 5000;
        do {
            java.util.concurrent.CountDownLatch laidOut = new java.util.concurrent.CountDownLatch(1);
            View first = main(() -> {
                GridLayout grid = activity.findViewById(R.id.browser_home_grid);
                grid.removeAllViews();
                grid.setVisibility(View.VISIBLE);
                for (int i = 0; i < count; i++) {
                    BrowserDatabaseHelper.Entry link = new BrowserDatabaseHelper.Entry(
                            -1 - i, "书签 " + i, "about:blank#" + i, 0);
                    grid.addView((View) build.invoke(activity, link, false));
                }
                layout.invoke(activity);
                View item = grid.getChildAt(0);
                item.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> laidOut.countDown());
                return item;
            });
            if (!laidOut.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)) continue;
            int[] result = main(() -> {
                GridLayout grid = activity.findViewById(R.id.browser_home_grid);
                if (grid.getChildAt(0) != first || !first.isLaidOut()) return null;
                ScrollView scroll = activity.findViewById(R.id.browser_home_content);
                assertTrue(scroll.isShown());
                assertTrue(grid.getWidth() <= scroll.getWidth());
                assertEquals(count, grid.getChildCount());
                int columns = grid.getColumnCount();
                int minimum = ViaUi.dp(activity, 48);
                Rect[] cells = new Rect[count];
                for (int i = 0; i < count; i++) {
                    View cell = grid.getChildAt(i);
                    assertTrue("Shortcut supports tap and long press", cell.isClickable() && cell.isLongClickable());
                    assertTrue("Shortcut touch target", cell.getWidth() >= minimum && cell.getHeight() >= minimum);
                    cells[i] = new Rect(cell.getLeft(), cell.getTop(), cell.getRight(), cell.getBottom());
                    assertTrue(cells[i].left >= 0 && cells[i].right <= grid.getWidth());
                    for (int j = 0; j < i; j++) assertFalse("Overlapping shortcuts", Rect.intersects(cells[i], cells[j]));
                    if (i >= columns) {
                        assertEquals(cells[i % columns].left, cells[i].left);
                        assertTrue(cells[i].top >= cells[i - columns].bottom);
                    }
                    assertTrue("Visible shortcut name or initial", visibleLabel(cell, "书签 " + i) || visibleLabel(cell, "书"));
                }
                return new int[]{columns, first.getLeft(), first.getWidth()};
            });
            if (result != null) return result;
            Thread.sleep(32);
        } while (android.os.SystemClock.uptimeMillis() < deadline);
        throw new AssertionError("Home grid did not lay out the fixture rows");
    }

    private boolean visibleLabel(View cell, String title) {
        View label = text(cell, title);
        if (label == null || !label.isShown() || label.getAlpha() <= 0) return false;
        Rect bounds = new Rect(0, 0, label.getWidth(), label.getHeight());
        if (label != cell) ((ViewGroup) cell).offsetDescendantRectToMyCoords(label, bounds);
        return bounds.intersect(0, 0, cell.getWidth(), cell.getHeight());
    }

    @Test public void closingCurrentStartTabDoesNotCarryItsDraftToTheNextTab() throws Exception {
        Activity activity = launch(BrowserActivity.class);
        try {
            main(() -> {
                TabManager tabs = (TabManager) field(activity, "tabs");
                java.lang.reflect.Method add = BrowserActivity.class.getDeclaredMethod("newTab", String.class);
                java.lang.reflect.Method close = BrowserActivity.class.getDeclaredMethod("closeAndDestroyTab", int.class);
                java.lang.reflect.Method show = BrowserActivity.class.getDeclaredMethod("showTab", TabManager.Tab.class);
                add.setAccessible(true);
                close.setAccessible(true);
                show.setAccessible(true);
                TabManager.Tab first = (TabManager.Tab) add.invoke(activity, "");
                TabManager.Tab second = (TabManager.Tab) add.invoke(activity, "");
                android.widget.EditText address = activity.findViewById(R.id.browser_home_search);
                address.setText("second tab draft");
                TabManager.Tab survivor = (TabManager.Tab) close.invoke(activity, tabs.indexOf(second));
                assertSame(first, survivor);
                show.invoke(activity, survivor);
                assertEquals("", address.getText().toString());
                TabManager.Tab extra = (TabManager.Tab) add.invoke(activity, "");
                address.setText("keep current");
                close.invoke(activity, tabs.indexOf(first));
                assertSame(extra, tabs.current());
                assertEquals("keep current", address.getText().toString());
                return null;
            });
        } finally { main(() -> { activity.finish(); return null; }); }
    }

    @Test public void bothSearchInputsReleaseFocusOnBackAndCanBeUsedAgain() throws Exception {
        Activity activity = launch(BrowserActivity.class);
        try {
            main(() -> { java.lang.reflect.Method home = BrowserActivity.class.getDeclaredMethod("showHome"); home.setAccessible(true); home.invoke(activity); return null; });
            for (int id : new int[]{R.id.browser_url_input, R.id.browser_home_search}) {
                android.widget.EditText input = activity.findViewById(id);
                for (int attempt = 0; attempt < 2; attempt++) {
                    main(() -> {
                        assertTrue("No input-method fullscreen extraction", (input.getImeOptions() & android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI) != 0);
                        if (id == R.id.browser_url_input) {
                            java.lang.reflect.Method focus = BrowserActivity.class.getDeclaredMethod("focusAddressBar"); focus.setAccessible(true); focus.invoke(activity);
                        } else {
                            input.requestFocus(); ((android.view.inputmethod.InputMethodManager) activity.getSystemService(Activity.INPUT_METHOD_SERVICE)).showSoftInput(input, 0);
                        }
                        input.setText("输入测试"); return null;
                    });
                    long deadline = System.currentTimeMillis() + 4000;
                    while (System.currentTimeMillis() < deadline && !main(() -> {
                        androidx.core.view.WindowInsetsCompat insets = androidx.core.view.ViewCompat.getRootWindowInsets(activity.getWindow().getDecorView());
                        return insets != null && insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime());
                    })) Thread.sleep(50);
                    main(() -> {
                        assertTrue("Keyboard has opened", androidx.core.view.ViewCompat.getRootWindowInsets(
                                activity.getWindow().getDecorView()).isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()));
                        assertTrue("Edited input remains visible", input.isShown() && input.hasFocus());
                        int other = id == R.id.browser_url_input ? R.id.browser_home_search : R.id.browser_url_input;
                        assertFalse("Only one search field is visible", activity.findViewById(other).isShown());
                        return null;
                    });
                    instrument.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
                    Thread.sleep(650); instrument.waitForIdleSync();
                    main(() -> {
                        assertFalse("Back releases input focus", input.hasFocus());
                        assertFalse("Address editing is no longer active", (boolean) field(activity, "addressBarEditing"));
                        assertFalse("Closing the keyboard must not close the browser", activity.isFinishing());
                        return null;
                    });
                }
            }
            snapshot("search-focus-after-back");
        } finally { main(() -> { activity.finish(); return null; }); }
    }

    @Test public void searchSubmitAndOutsideTapReleaseBothInputs() throws Exception {
        Activity activity = launch(BrowserActivity.class);
        try {
            main(() -> {
                java.lang.reflect.Method home = BrowserActivity.class.getDeclaredMethod("showHome"); home.setAccessible(true); home.invoke(activity);
                android.widget.EditText middle = activity.findViewById(R.id.browser_home_search); middle.requestFocus();
                View page = (View) field(activity, "webContainer"); int[] location = new int[2]; page.getLocationOnScreen(location);
                long now = android.os.SystemClock.uptimeMillis();
                android.view.MotionEvent down = android.view.MotionEvent.obtain(now, now, 0, location[0] + 8, location[1] + 8, 0);
                android.view.MotionEvent up = android.view.MotionEvent.obtain(now, now + 10, 1, location[0] + 8, location[1] + 8, 0);
                activity.dispatchTouchEvent(down); activity.dispatchTouchEvent(up); down.recycle(); up.recycle();
                assertFalse("Tapping page space releases the middle input", middle.hasFocus());
                java.lang.reflect.Method focus = BrowserActivity.class.getDeclaredMethod("focusAddressBar"); focus.setAccessible(true); focus.invoke(activity);
                android.widget.EditText address = activity.findViewById(R.id.browser_url_input); address.setText("about:blank");
                java.lang.reflect.Method submit = BrowserActivity.class.getDeclaredMethod("loadUrlFromInput"); submit.setAccessible(true); submit.invoke(activity);
                assertFalse(address.hasFocus()); assertFalse(middle.hasFocus());
                assertFalse((boolean) field(activity, "addressBarEditing")); return null;
            });
        } finally { main(() -> { activity.finish(); return null; }); }
    }

}
