package com.example.cleanrecovery.ui.browser;

import android.content.Context;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewDatabase;

import java.io.IOException;
import java.util.Set;

/** Shared targets for settings, browser menu and exit cleanup. Call on the UI thread. */
public final class BrowserDataCleaner {
    private static final Set<WebView> LIVE_VIEWS = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private static final Set<Runnable> HISTORY_OWNERS =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    public static void registerHistory(Runnable owner) { HISTORY_OWNERS.add(owner); }
    public static void unregisterHistory(Runnable owner) { HISTORY_OWNERS.remove(owner); }

    public static void clearHistory(Context context) {
        BrowserPrefs prefs = new BrowserPrefs(context);
        prefs.dbHelper().clearHistory();
        prefs.clearSearchHistory();
        prefs.setSessionTabs("");
        prefs.setSessionSelectedTab(0);
        for (Runnable owner : new java.util.ArrayList<>(HISTORY_OWNERS)) owner.run();
        for (WebView view : new java.util.ArrayList<>(LIVE_VIEWS)) view.clearHistory();
    }

    private BrowserDataCleaner() { }

    static void register(WebView view) { LIVE_VIEWS.add(view); }
    static void unregister(WebView view) { LIVE_VIEWS.remove(view); }

    /** A cancellation, including Back or touching outside, never schedules cleanup. */
    public static android.app.AlertDialog confirmGlobalClear(android.app.Activity activity, Set<String> flags,
                                                            Runnable confirmed) {
        if (!flags.contains("cookies") && !flags.contains("web_storage") && !flags.contains("history")) {
            confirmed.run();
            return null;
        }
        java.util.List<String> labels = new java.util.ArrayList<>();
        if (flags.contains("cache")) labels.add("网页缓存");
        if (flags.contains("form")) labels.add("表单数据");
        if (flags.contains("history")) labels.add("全部访问历史、搜索词和网页返回栈");
        if (flags.contains("closed_tabs")) labels.add("关闭的标签页");
        if (flags.contains("web_storage")) labels.add("网页存储");
        if (flags.contains("cookies")) labels.add("Cookies");
        android.app.AlertDialog dialog = new ViaDialogBuilder(activity)
                .setTitle("清除所有网站的数据？")
                .setMessage("将清除所有网站的" + android.text.TextUtils.join("、", labels)
                        + (flags.contains("cookies") || flags.contains("web_storage")
                        ? "。这可能导致所有网站退出登录，操作无法撤销。" : "。保留当前打开的标签，操作无法撤销。"))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("确认清除", (d, which) -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) confirmed.run();
                }).show();
        dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).requestFocus();
        return dialog;
    }

    public static void clear(Context context, Set<String> flags, Iterable<WebView> views,
                             Runnable complete) throws IOException {
        BrowserPrefs prefs = new BrowserPrefs(context);
        if (flags.contains("history")) clearHistory(context);
        Set<WebView> targets = new java.util.LinkedHashSet<>(LIVE_VIEWS);
        for (WebView view : views) {
            if (view == null || (view instanceof BrowserWebView && !LIVE_VIEWS.contains(view))) continue;
            targets.add(view);
        }
        for (WebView view : targets) {
            if (flags.contains("cache")) view.clearCache(true);
            if (flags.contains("form")) view.clearFormData();
            if (flags.contains("history") && !LIVE_VIEWS.contains(view)) view.clearHistory();
        }
        if (flags.contains("cache")) {
            WebView cache = new WebView(context);
            cache.clearCache(true);
            cache.destroy();
        }
        if (flags.contains("form")) WebViewDatabase.getInstance(context).clearFormData();
        if (flags.contains("closed_tabs")) prefs.setClosedTabs("");
        if (flags.contains("web_storage")) WebStorage.getInstance().deleteAllData();
        // Never traverse Context.getCacheDir(): recovery candidates and pending files share it.
        int[] pending = {1};
        Runnable finished = () -> { if (--pending[0] == 0) complete.run(); };
        if (flags.contains("web_storage")) {
            for (WebView view : targets) {
                pending[0]++;
                view.evaluateJavascript("try{localStorage.clear();sessionStorage.clear()}catch(e){}", value -> finished.run());
            }
        }
        if (flags.contains("cookies")) {
            pending[0]++;
            CookieManager.getInstance().removeAllCookies(removed -> {
                CookieManager.getInstance().flush();
                finished.run();
            });
        }
        finished.run();
    }
}
