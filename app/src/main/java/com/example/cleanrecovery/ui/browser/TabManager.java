package com.example.cleanrecovery.ui.browser;

import android.webkit.WebView;

import java.util.ArrayList;
import java.util.List;

/**
 * 多标签管理器（内存中维护标签与内部页面栈）。
 *
 * <p>每个标签保留独立页面栈，切换标签或内部页面即切换显示的 WebView。
 * 标签的创建/配置由 {@code BrowserActivity} 负责，本类只负责列表与索引管理。</p>
 */
public final class TabManager {

    public static final class Page {
        public WebView webView;
        public android.os.Bundle savedState;
        // Privacy belongs to the page, surviving eviction of its WebView and tag.
        private boolean privateSearch;
        public int scrollX;
        public int scrollY;
        public long lastActiveMs;
        public int forwardHistoryBudget = Integer.MAX_VALUE;
        public void protectSearchPage() { privateSearch = true; }
        public int pauseGeneration;
        public String title = "";
        public String url = "";
        public Object tag;

        Page(WebView webView) {
            this.webView = webView;
        }
    }

    public static final class Tab {
        public final int id;
        /** Never include download handoff pages in automatic history, suggestions or sessions. */
        public boolean transientSession;
        public WebView webView;
        public String title = "";
        public String url = "";
        /** 自由附加状态（BrowserActivity 用于存放嗅探器/媒体列表等）。 */
        public Object tag;
        private final List<Page> pages = new ArrayList<>();
        private int pageIndex;

        Tab(int id, WebView webView) {
            this.id = id;
            this.webView = webView;
            pages.add(new Page(webView));
        }

        /** 返回页面列表快照；Page 中的状态仍可供页面回调更新。 */
        public List<Page> pages() {
            syncCurrentPage();
            return new ArrayList<>(pages);
        }

        public Page pageFor(WebView webView) {
            if (webView == null) return null;
            syncCurrentPage();
            for (Page page : pages) if (page.webView == webView) return page;
            return null;
        }

        /** 新导航截断前进页面，返回由 Activity 释放的页面。 */
        public List<Page> appendPage(WebView webView) {
            List<Page> removed = discardForwardPages();
            pages.add(new Page(webView));
            pageIndex = pages.size() - 1;
            readCurrentPage();
            return removed;
        }

        public List<Page> discardForwardPages() {
            syncCurrentPage();
            List<Page> removed = new ArrayList<>(pages.subList(pageIndex + 1, pages.size()));
            pages.subList(pageIndex + 1, pages.size()).clear();
            return removed;
        }

        public List<Page> discardOtherPages() {
            syncCurrentPage();
            Page current = pages.get(pageIndex);
            List<Page> removed = new ArrayList<>(pages);
            removed.remove(current);
            pages.clear();
            pages.add(current);
            pageIndex = 0;
            return removed;
        }

        public int pageIndex() { return pageIndex; }

        public boolean privateSearch() {
            return pageIndex >= 0 && pages.get(pageIndex).privateSearch;
        }

        public void protectSearchPage() {
            if (pageIndex >= 0) pages.get(pageIndex).privateSearch = true;
        }

        public void restoreCurrentView(WebView view) {
            webView = view;
            pages.get(pageIndex).webView = view;
        }

        /** 仅切换内部页面；当前 WebView 的原生历史由 Activity 优先处理。 */
        public boolean selectPage(int direction) {
            syncCurrentPage();
            int target = pageIndex + Integer.signum(direction);
            if (direction == 0 || target < 0 || target >= pages.size()) return false;
            pageIndex = target;
            readCurrentPage();
            return true;
        }

        public boolean canGoBack() {
            return webView != null && (webView.canGoBack() || pageIndex > 0);
        }

        public boolean canGoForward() {
            return webView != null && (webView.canGoForward() || pageIndex + 1 < pages.size());
        }

        /** 清空模型并返回所有页面；本类不销毁或加载 WebView。 */
        public List<Page> clearPages() {
            List<Page> removed = pages();
            pages.clear();
            pageIndex = -1;
            webView = null;
            title = "";
            url = "";
            tag = null;
            return removed;
        }

        private void syncCurrentPage() {
            if (pageIndex < 0 || pageIndex >= pages.size()) return;
            Page page = pages.get(pageIndex);
            page.title = title;
            page.url = url;
            page.tag = tag;
        }

        private void readCurrentPage() {
            Page page = pages.get(pageIndex);
            webView = page.webView;
            title = page.title;
            url = page.url;
            tag = page.tag;
        }
    }

    private final List<Tab> tabs = new ArrayList<>();
    private int selectedId = -1;
    private int nextId = 1;

    public Tab add(Tab tab) {
        if (tab == null || find(tab.id) != null) throw new IllegalArgumentException("Duplicate tab");
        nextId = Math.max(nextId, tab.id + 1);
        tabs.add(tab);
        selectedId = tab.id;
        return tab;
    }

    public Tab newTab(WebView webView) { return newTab(webView, true); }

    public Tab newTab(WebView webView, boolean select) {
        Tab tab = new Tab(nextId++, webView);
        tabs.add(tab);
        if (select || selectedId < 0) selectedId = tab.id;
        return tab;
    }

    public Tab find(int id) {
        for (Tab tab : tabs) if (tab.id == id) return tab;
        return null;
    }

    public Tab current() { return find(selectedId); }

    public int currentIndex() { return tabs.indexOf(current()); }

    public int size() { return tabs.size(); }

    public List<Tab> all() { return java.util.Collections.unmodifiableList(tabs); }

    public int indexOf(Tab tab) { return tabs.indexOf(tab); }

    public void select(int index) {
        if (index >= 0 && index < tabs.size()) selectedId = tabs.get(index).id;
    }

    public boolean select(Tab tab) {
        if (tab == null || find(tab.id) != tab) return false;
        selectedId = tab.id;
        return true;
    }

    /** 保留前台 ID，只有关闭选中标签时才选择相邻页面。 */
    public Tab close(int index) {
        if (index < 0 || index >= tabs.size()) return current();
        Tab removed = tabs.remove(index);
        if (removed.id == selectedId) {
            selectedId = tabs.isEmpty() ? -1 : tabs.get(Math.min(index, tabs.size() - 1)).id;
        }
        return current();
    }
}
