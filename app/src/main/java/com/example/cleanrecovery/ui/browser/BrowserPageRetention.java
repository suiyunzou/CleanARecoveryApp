package com.example.cleanrecovery.ui.browser;

import android.app.ActivityManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.webkit.WebView;

import java.util.ArrayList;
import java.util.List;

/** Foreground and protected documents count towards the target but are never forcibly evicted. */
public final class BrowserPageRetention {
    public interface Host {
        boolean canRelease(TabManager.Tab tab, TabManager.Page page);
        boolean saveAndRelease(TabManager.Tab tab, TabManager.Page page);
    }

    private static final long HISTORY_IDLE_MS = 5 * 60_000L;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final TabManager tabs;
    private final Host host;
    private final int normalTarget;
    private final Runnable review = this::review;
    private final List<Candidate> candidates = new ArrayList<>();
    private boolean visible, closed, busy, changed, retry;
    private int remaining, next;
    private long pressureUntil;
    private long retryMs = 2000;
    private Candidate pending;

    public BrowserPageRetention(ActivityManager memory, TabManager tabs, Host host) {
        this.tabs = tabs;
        this.host = host;
        normalTarget = memory != null && memory.isLowRamDevice() ? 2 : 4;
    }

    public void setVisible(boolean visible) {
        this.visible = visible;
        if (visible) request();
        else if (!changed) handler.removeCallbacks(review);
    }

    public void memoryPressure() {
        pressureUntil = SystemClock.elapsedRealtime() + 15000;
        request();
    }

    public void request() {
        if (closed) return;
        if (changed) return;
        changed = true;
        retryMs = 2000;
        if (!busy) {
            handler.removeCallbacks(review);
            handler.postDelayed(review, 120);
        }
    }

    public void close() {
        closed = true;
        handler.removeCallbacksAndMessages(null);
        candidates.clear();
        pending = null;
    }

    private void review() {
        if (closed) return;
        busy = true;
        changed = false;
        retry = false;
        long now = SystemClock.elapsedRealtime();
        int live = 0;
        for (TabManager.Tab tab : tabs.all()) {
            List<TabManager.Page> pages = tab.pages();
            for (int i = 0; i < pages.size(); i++) {
                TabManager.Page page = pages.get(i);
                if (page.webView == null) continue;
                live++;
                if (tabs.current() == tab && i == tab.pageIndex()) continue;
                // Only internal history entries expire. An ordinary background tab is budgeted by LRU.
                long expiry = i == tab.pageIndex() ? Long.MAX_VALUE : page.lastActiveMs + HISTORY_IDLE_MS;
                boolean old = i < tab.pageIndex() - 3 || i > tab.pageIndex() + 2 || now >= expiry;
                candidates.add(new Candidate(tab, page, old, expiry));
            }
        }
        remaining = live - (now < pressureUntil ? 1 : normalTarget);
        candidates.sort((a, b) -> a.old != b.old ? Boolean.compare(b.old, a.old)
                : Long.compare(a.page.lastActiveMs, b.page.lastActiveMs));
        next = 0;
        advance();
    }

    // One outstanding probe at a time. A timeout or an unavailable frame never means "safe".
    private void advance() {
        while (!changed && next < candidates.size()) {
            Candidate item = candidates.get(next++);
            if (!item.old && remaining <= 0) break;
            if (!item.valid() || !host.canRelease(item.tab, item.page)) {
                retry |= item.old;
                continue;
            }
            if (TextUtils.isEmpty(item.url)) {
                if (host.saveAndRelease(item.tab, item.page)) remaining--;
                continue;
            }
            pending = item;
            handler.postDelayed(item, 1800);
            try {
                item.view.evaluateJavascript(CHECK, result -> item.finish("true".equals(result)));
                return;
            } catch (RuntimeException unavailable) {
                handler.removeCallbacks(item);
                pending = null;
                retry |= item.old;
            }
        }
        busy = false;
        if (changed) {
            changed = false;
            request();
        } else if (visible) {
            // Wake once when the next surviving history entry expires, even within budget.
            // Already expired protected entries use backoff instead of a zero-delay loop.
            long deadline = Long.MAX_VALUE;
            for (Candidate item : candidates) {
                if (!item.old && item.page.webView == item.view) deadline = Math.min(deadline, item.expiry);
            }
            long now = SystemClock.elapsedRealtime();
            if (retry || remaining > 0) {
                deadline = Math.min(deadline, now + retryMs);
                retryMs = Math.min(30000, retryMs * 2);
            }
            if (deadline != Long.MAX_VALUE) handler.postDelayed(review, Math.max(0, deadline - now));
        }
        candidates.clear();
    }

    private final class Candidate implements Runnable {
        final TabManager.Tab tab;
        final TabManager.Page page;
        final boolean old;
        final long expiry;
        final int generation;
        final WebView view;
        final Object owner;
        final String url;

        Candidate(TabManager.Tab tab, TabManager.Page page, boolean old, long expiry) {
            this.tab = tab;
            this.page = page;
            this.old = old;
            this.expiry = expiry;
            generation = page.pauseGeneration;
            view = page.webView;
            owner = page.tag;
            url = page.url;
        }

        boolean valid() {
            return generation == page.pauseGeneration && page.webView == view
                    && tabs.indexOf(tab) >= 0 && tab.pageFor(view) == page
                    && page.tag == owner && TextUtils.equals(page.url, url)
                    && !(tabs.current() == tab && tab.webView == view);
        }

        @Override public void run() { finish(false); }

        void finish(boolean safe) {
            if (closed || pending != this) return;
            pending = null;
            handler.removeCallbacks(this);
            if (safe && !changed && valid() && host.canRelease(tab, page) && host.saveAndRelease(tab, page)) {
                remaining--;
            } else retry |= old;
            advance();
        }
    }

    // Check live state, not only markup. An ordinary single-select implicitly selects its first
    // enabled option when no default is declared. Never return form values to Java.
    static final String CHECK = """
        (function(){
          var nodesLeft=12000;
          function unchanged(s){
            var options=s.options, expected=-1, first=-1;
            if(options.length>nodesLeft)return false;
            for(var i=0;i<options.length;i++){
              var o=options[i];
              if(s.multiple && o.selected!==o.defaultSelected)return false;
              if(o.defaultSelected)expected=i;
              if(first<0&&!o.matches(':disabled'))first=i;
            }
            if(expected<0&&s.size<2)expected=first;
            return s.multiple||s.selectedIndex===expected;
          }
          function check(root,depth){
            if(!root||depth>8)return false;
            var doc=root.nodeType===9?root:root.ownerDocument;
            if(!doc||doc.readyState!=='complete'||doc.designMode==='on')return false;
            var walker=doc.createTreeWalker(root,NodeFilter.SHOW_ELEMENT);
            for(var e=walker.nextNode();e;e=walker.nextNode()){
              if(--nodesLeft<0||e.isContentEditable)return false;
              var shadow=e.shadowRoot;
              if(shadow&&(shadow.nodeType!==11||!check(shadow,depth+1)))return false;
              switch(e.localName){
                case 'object':case 'embed':return false;
                case 'iframe':case 'frame':if(!check(e.contentDocument,depth+1))return false;break;
                case 'video':case 'audio':
                  if(!e.paused||e.hasAttribute('via-data-playing')||e.srcObject||(!e.ended&&e.currentTime>0))return false;
                  break;
                case 'select':if(root.activeElement===e||!unchanged(e))return false;break;
                case 'input':case 'textarea':
                  if(e.type==='hidden')break;
                  if(root.activeElement===e)return false;
                  if(e.type==='file'){if(!e.files||e.files.length)return false;}
                  else if(e.type==='radio'||e.type==='checkbox'){
                    if(e.checked!==e.defaultChecked||e.indeterminate)return false;
                  }else if(e.value!==e.defaultValue)return false;
                  break;
              }
            }
            return true;
          }
          try{return check(document,0);}catch(error){return false;}
        })()
        """;
}
