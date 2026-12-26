package com.example.cleanrecovery.ui.browser;

import android.app.Instrumentation;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/** Opt-in API 35 diagnostics. Use isolated WebView data and never the user’s browser profile. */
public final class PublicPageVideoProbeTest {
    private static final String TAG = "PublicVideoProbe";
    private static final String STATIC_HOSTS = "https://www.yangshipin.cn https://m.yangshipin.cn"
            + " https://s.yangshipin.cn https://sapi.yangshipin.cn";
    private static final String[] ERRORS = {"none", "redirect", "http", "not_html", "network",
            "verification", "size_limit", "result_timeout", "script", "isolation_suffix", "destroy",
            "webview_start", "webview_settings", "container_timeout"};

    private final Instrumentation runner = InstrumentationRegistry.getInstrumentation();
    private static final String TEST_SUFFIX = "public_page_video_probe";
    private final AtomicBoolean mainRequest = new AtomicBoolean();
    private final AtomicInteger scripts = new AtomicInteger();
    private final CompletableFuture<Integer> ready = new CompletableFuture<>();
    private WebView view;
    private android.app.Activity host;

    private static boolean allowed(String site, String page) {
        if (BrowserInternalUrls.isHome(page) || page.length() > 512) return false;
        switch (site) {
            case "bili": return page.matches("https://(?:www|m)\\.bilibili\\.com/video/BV[A-Za-z0-9]+/?");
            case "youtube": return page.matches("https://(?:www|m)\\.youtube\\.com/watch\\?v=[A-Za-z0-9_-]+");
            case "douyin": return page.matches("https://www\\.douyin\\.com/video/[0-9]+");
            case "cctv": return page.matches("https://www\\.yangshipin\\.cn/video/home\\?vid=[a-z0-9]+&cid=[a-z0-9]+");
            case "specified": return page.matches("https://supjav\\.com/zh/[0-9]+\\.html");
            default: return false;
        }
    }

    @Test public void publicPage() {
        Bundle args = InstrumentationRegistry.getArguments();
        String site = args.getString("site", "");
        String page = args.getString("page", "");
        assumeTrue(Build.VERSION.SDK_INT == 35 && "true".equals(args.getString("isolatedS0"))
                && !site.isEmpty() && !page.isEmpty());
        assertTrue("Only a supported public page is permitted", allowed(site, page));
        boolean dynamic = "cctv".equals(site);
        JSONArray counts = new JSONArray();
        int error = 9;
        try {
            runner.runOnMainSync(() -> {
                // Must be the first WebKit call in this fresh, single-test instrumentation process.
                // Never instantiate a default-profile view if the provider was already initialized.
                try { WebView.setDataDirectorySuffix(TEST_SUFFIX); }
                catch (RuntimeException | LinkageError unavailable) { ready.complete(9); return; }
                try { view = new WebView(runner.getTargetContext()); }
                catch (RuntimeException | LinkageError unavailable) { ready.complete(11); return; }
                try { start(page, dynamic); }
                catch (RuntimeException | LinkageError unavailable) { ready.complete(12); }
            });
            error = ready.get(8, TimeUnit.SECONDS);
            if (error == 0) {
                for (int n = 0; n < 60; n++) {
                    Thread.sleep(250);
                    CompletableFuture<String> response = new CompletableFuture<>();
                    runner.runOnMainSync(() -> {
                        try { view.evaluateJavascript("window.__probeResult", response::complete); }
                        catch (RuntimeException invalid) { response.complete(null); }
                    });
                    String json = response.get(2, TimeUnit.SECONDS);
                    if (json == null || "null".equals(json)) { error = 7; continue; }
                    if (json.length() > 128) { error = 8; break; }
                    counts = new JSONArray(json);
                    error = counts.optInt(1, 8);
                    if (error < 0 || error > 6) error = 8;
                    break;
                }
            }
        } catch (java.util.concurrent.TimeoutException ignored) {
            error = ready.isDone() ? 7 : 13;
        } catch (Exception ignored) {
            error = 8;
        } finally {
            AtomicBoolean cleaned = new AtomicBoolean();
            runner.runOnMainSync(() -> {
                try {
                    if (view != null) view.destroy();
                    cleaned.set(true);
                } catch (RuntimeException | LinkageError ignored) { }
            });
            if (!cleaned.get()) error = 10;
        }
        int status = counts.optInt(0);
        Log.i(TAG, "site=" + site + " http_status=" + (status >= 100 && status <= 599 ? status : 0)
                + " error=" + ERRORS[error] + " verification=" + counts.optBoolean(2)
                + " video=" + counts.optInt(3) + " source=" + counts.optInt(4) + " iframe=" + counts.optInt(5)
                + " https=" + counts.optBoolean(6) + " blob=" + counts.optBoolean(7));
        assertTrue("Isolated probe could not start or finish", error < 9);
    }

    /** Real page execution, restricted to static resources and public player metadata.
     * Never allow the WebView to stream video, follow app links, show popups, or use the main profile. */
    @Test public void inspectPlayer() {
        Bundle args = InstrumentationRegistry.getArguments();
        String site = args.getString("site", "");
        String page = args.getString("page", "");
        assumeTrue(Build.VERSION.SDK_INT == 35 && "true".equals(args.getString("isolatedS0"))
                && !site.isEmpty() && !page.isEmpty());
        assertTrue(allowed(site, page) && ("youtube".equals(site) || "douyin".equals(site) || "cctv".equals(site)));
        boolean desktop = "true".equals(args.getString("desktop"));
        String result = "timeout", sample = "media_status=none bytes=0 decoded=false";
        AtomicInteger http = new AtomicInteger();
        AtomicBoolean exited = new AtomicBoolean();
        AtomicInteger location = new AtomicInteger();
        int video = 0, count = 0, blobs = 0, visible = 0, declared = 0, parsed = 0, documentState = 0, layout = 0;
        try {
            // A detached WebView is a background document. Players may defer source creation indefinitely.
            runner.runOnMainSync(() -> WebView.setDataDirectorySuffix(TEST_SUFFIX + "_player"));
            host = runner.startActivitySync(new android.content.Intent(runner.getTargetContext(),
                    com.example.cleanrecovery.ui.activity.AboutActivity.class)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            runner.runOnMainSync(() -> {
                try {
                    view = new WebView(host);
                    configure();
                    view.getSettings().setDomStorageEnabled(true);
                    view.getSettings().setUseWideViewPort(true);
                    view.getSettings().setLoadWithOverviewMode(true);
                    if (desktop) view.getSettings().setUserAgentString(
                            BrowserPrefs.getPresetUaString(BrowserPrefs.UA_ID_WINDOWS_CHROME));
                    view.setWebViewClient(new WebViewClient() {
                        @Override public void onReceivedSslError(WebView w, SslErrorHandler h, SslError e) { h.cancel(); }
                        @Override public boolean onRenderProcessGone(WebView w, android.webkit.RenderProcessGoneDetail d) {
                            exited.set(true);
                            ready.complete(8);
                            return true;
                        }
                        @Override public boolean shouldOverrideUrlLoading(WebView w, WebResourceRequest r) {
                            if (!r.isForMainFrame()) return true;
                            if (samePage(page, r.getUrl().toString())) return false;
                            location.set(locationStatus(page, r.getUrl().toString()));
                            return true;
                        }
                        @Override public void onReceivedHttpError(WebView w, WebResourceRequest r, WebResourceResponse error) {
                            if (r.isForMainFrame()) {
                                http.set(error.getStatusCode());
                                ready.complete(2);
                            }
                        }
                        @Override public void onReceivedError(WebView w, WebResourceRequest r, android.webkit.WebResourceError error) {
                            if (r.isForMainFrame()) ready.complete(4);
                        }
                        @Override public WebResourceResponse shouldInterceptRequest(WebView w, WebResourceRequest r) {
                            if (r.isForMainFrame() ? "GET".equals(r.getMethod()) && samePage(page, r.getUrl().toString())
                                    : playerAsset(site, r)) return null;
                            return new WebResourceResponse("text/plain", "utf-8", 403, "Skipped",
                                    java.util.Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
                        }
                        @Override public void onPageFinished(WebView w, String url) {
                            boolean expected = samePage(page, url);
                            if (!expected) location.set(locationStatus(page, url));
                            ready.complete(expected ? 0 : 1);
                        }
                    });
                    host.setContentView(view);
                    view.loadUrl(page);
                } catch (RuntimeException | LinkageError invalid) { ready.complete(11); }
            });
            int state = ready.get(24, TimeUnit.SECONDS);
            result = state == 0 ? "no_source" : ERRORS[state];
            String previous = "";
            for (int i = 0; state == 0 && !exited.get() && i < 24; i++) {
                Thread.sleep(650);
                CompletableFuture<String> response = new CompletableFuture<>();
                runner.runOnMainSync(() -> {
                    if (!samePage(page, view.getUrl())) {
                        location.set(locationStatus(page, view.getUrl()));
                        response.complete(null);
                        return;
                    }
                    view.evaluateJavascript(PLAYER, response::complete);
                });
                String json = response.get(3, TimeUnit.SECONDS);
                if (json == null || json.length() > 108 * 1024) { result = "navigation"; break; }
                JSONArray flags = new JSONArray(json);
                video = flags.getInt(0);
                visible = flags.optInt(3);
                declared = flags.optInt(4);
                documentState = flags.optInt(5);
                layout = flags.optInt(6);
                parsed = flags.optJSONArray(2) == null ? -1 : flags.getJSONArray(2).length();
                int signal = flags.getInt(1);
                if (signal != 0) {
                    result = signal == 1 ? "verification" : signal == 2 ? "page_network_error" : "unavailable";
                    break;
                }
                java.util.List<BrowserVideoSources.Source> sources = BrowserVideoSources.parse(flags.optString(2));
                if (sources == null || sources.isEmpty()) {
                    previous = "";
                    result = sources == null ? "no_eligible_source" : "no_source";
                    continue;
                }
                count = 0;
                blobs = 0;
                String selected = "";
                long pixels = -1;
                for (BrowserVideoSources.Source source : sources) {
                    if (source.blob()) { blobs++; continue; }
                    if (source.playlist() || !source.url.startsWith("https://")) continue;
                    count++;
                    long size = (long) source.width * source.height;
                    if (size > pixels) { pixels = size; selected = source.url; }
                }
                if (selected.isEmpty()) { result = "no_direct_source"; previous = ""; continue; }
                result = "unstable_source";
                if (selected.equals(previous)) {
                    result = "visible_source";
                    if ("cctv".equals(site)) {
                        sample = com.example.cleanrecovery.download.PublicMediaSampleDeviceTest.probeCctvFrame(page, selected);
                    } else if ("true".equals(args.getString("allowMuxed"))) {
                        sample = com.example.cleanrecovery.download.PublicMediaSampleDeviceTest.probeOceanSource(page, selected);
                    }
                    break;
                }
                previous = selected;
            }
            if (exited.get()) result = "renderer";
        } catch (java.util.concurrent.TimeoutException ignored) {
            result = "timeout";
        } catch (Exception ignored) {
            result = "probe_error";
        } finally {
            runner.runOnMainSync(() -> {
                if (view != null) {
                    if (!exited.get()) view.stopLoading();
                    if (view.getParent() instanceof android.view.ViewGroup)
                        ((android.view.ViewGroup) view.getParent()).removeView(view);
                    view.destroy();
                }
                if (host != null) host.finishAndRemoveTask();
            });
        }
        Log.i(TAG, "site=" + site + " desktop=" + desktop + " result=" + result + " http_error=" + http.get()
                + " location=" + location.get() + " scripts=" + scripts.get() + " video=" + video + " visible=" + visible
                + " declared=" + declared + " parsed=" + parsed + " document=" + documentState
                + " layout=" + layout + " eligible=" + count + " blob=" + blobs + " " + sample);
        assertTrue("Player probe failed", !result.equals("webview_start") && !result.equals("probe_error") && !exited.get());
    }

    private static int locationStatus(String page, String current) {
        if (current == null || current.isEmpty()) return 1;
        android.net.Uri origin = android.net.Uri.parse(page), next = android.net.Uri.parse(current);
        if (!"https".equals(next.getScheme())) return 2;
        if (!origin.getHost().equals(next.getHost())) return 3;
        if (!origin.getPath().equals(next.getPath())) {
            if (next.getPath() != null && next.getPath().matches("(?i).*(error|404|fail|invalid|unavailable).*")) return 7;
            if (next.getPath() != null && next.getPath().matches("(?i).*(captcha|verify|login|challenge).*")) return 8;
            if ("/".equals(next.getPath())) return 9;
            if (origin.getQueryParameters("vid").equals(next.getQueryParameters("vid"))) return 10;
            return 4;
        }
        for (String key : origin.getQueryParameterNames())
            if (!origin.getQueryParameters(key).equals(next.getQueryParameters(key))) return 5;
        return 6;
    }

    private static boolean samePage(String page, String current) {
        if (current == null || current.length() > 4096) return false;
        if (page.equals(current)) return true;
        android.net.Uri origin = android.net.Uri.parse(page), next = android.net.Uri.parse(current);
        if (!"https".equals(next.getScheme()) || next.getUserInfo() != null
                || (next.getPort() != -1 && next.getPort() != 443)) return false;
        if ("www.yangshipin.cn".equals(origin.getHost()) && ("www.yangshipin.cn".equals(next.getHost())
                || "m.yangshipin.cn".equals(next.getHost())) && (origin.getPath().equals(next.getPath())
                || "/video".equals(next.getPath()) || "/video/home/".equals(next.getPath()))
                && origin.getQueryParameters("vid").equals(next.getQueryParameters("vid"))
                && (next.getQueryParameter("cid") == null || origin.getQueryParameters("cid").equals(next.getQueryParameters("cid"))))
            return ViaSnifferStateMachine.publicPageUrl(current);
        // The mobile share page is the same public post only if its numeric ID is unchanged.
        if ("www.douyin.com".equals(origin.getHost()) && origin.getPath().matches("/video/[0-9]+")
                && ("www.iesdouyin.com".equals(next.getHost()) || "m.douyin.com".equals(next.getHost()))) {
            String share = "/share" + origin.getPath();
            return (share.equals(next.getPath()) || (share + "/").equals(next.getPath())
                    || origin.getPath().equals(next.getPath())) && ViaSnifferStateMachine.publicPageUrl(current);
        }
        if (!origin.getHost().equals(next.getHost()) && !("www.youtube.com".equals(origin.getHost())
                && "m.youtube.com".equals(next.getHost()))) return false;
        if (!origin.getPath().equals(next.getPath())) return false;
        for (String key : origin.getQueryParameterNames()) {
            if (!origin.getQueryParameters(key).equals(next.getQueryParameters(key))) return false;
        }
        return ViaSnifferStateMachine.publicPageUrl(current);
    }

    private boolean playerAsset(String site, WebResourceRequest r) {
        android.net.Uri uri = r.getUrl();
        String host = uri.getHost(), path = uri.getPath();
        if (!"https".equals(uri.getScheme()) || host == null || path == null || uri.getUserInfo() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)) return false;
        String[] domains = "youtube".equals(site) ? new String[]{"youtube.com", "ytimg.com"}
                : "cctv".equals(site) ? new String[]{"yangshipin.cn", "cctv.com", "gtimg.cn", "gtimg.com", "alicdn.com", "xuexi.cn"}
                : new String[]{"douyin.com", "www.iesdouyin.com", "douyinstatic.com", "bytecdn.cn", "byteimg.com", "bytednsdoc.com", "douyincdn.com",
                        "bytetos.com", "bytegoofy.com", "bytescm.com", "bytedance.com", "yhgfb-cn-static.com", "bdstatic.com"};
        boolean owned = false;
        for (String domain : domains) if (host.equals(domain) || host.endsWith("." + domain)) owned = true;
        if (!owned || path.length() > 1024 || !r.getMethod().matches("GET|POST|OPTIONS")
                || path.matches("(?i).*[/_.-](ads?|track|analytics|captcha|verify|challenge|login|videoplayback|stream)[/_.-].*")
                || path.matches("(?i).*\\.(mp4|webm|m4v|mpeg|mov|m4s|m3u8|mpd|mp3|aac|m4a|flv|ts|bin)$")
                || path.matches("(?i).*/(?:play|playwm|video/play)(?:/.*)?")) return false;
        for (java.util.Map.Entry<String,String> entry : r.getRequestHeaders().entrySet()) {
            if ("Range".equalsIgnoreCase(entry.getKey()) || "Authorization".equalsIgnoreCase(entry.getKey())) return false;
            if ("Accept".equalsIgnoreCase(entry.getKey()) && entry.getValue().matches("(?i).*(video/|audio/).*")) return false;
        }
        if (path.matches("(?i).*\\.(js|css|json|mjs)$")) return scripts.incrementAndGet() <= 448;
        if (path.matches("(?i).*/media(?:/.*)?")) return false;
        // Some public players use short binary metadata responses for their initial page state.
        // Only the public application origins may fetch metadata. Video CDN requests stay blocked.
        if ("cctv".equals(site) && host.endsWith(".yangshipin.cn")) return true;
        if ("douyin".equals(site) && host.equals("www.douyin.com") && path.contains("/web/")) return true;
        return path.matches("(?i).*/(?:api|web|v[0-9]+)/[a-z0-9_/-]*(?:detail|info|metadata|config)/?");
    }

    private static final String PLAYER = """
        (function(){
          const text=(document.body?.innerText||'').slice(0,24000);
          const blocked=/请登录.{0,24}(?:机器人|观看|播放)|登录后(?:观看|播放)|人机验证|请完成验证|安全验证|请先完成下列验证|验证后继续|sign in to confirm|confirm you.{0,3}re not a bot|sign in to watch|verify you are human/i.test(text);
          const error=blocked?1:/网络异常|网络连接失败|网络错误|network error/i.test(text)?2:/视频已失效|视频不存在|视频已下架|视频暂不可用|video unavailable/i.test(text)?3:0;
          const videos=Array.from(document.querySelectorAll('video'));
          const shown=videos.filter(v=>{const b=v.getBoundingClientRect();
            return b.right>0&&b.bottom>0&&b.top<innerHeight&&b.left<innerWidth&&b.width>16&&b.height>16;});
          const declared=videos.reduce((n,v)=>n+Number(!!(v.currentSrc||v.src))+v.querySelectorAll('source[src]').length,0);
          const state=/打开抖音|打开App|应用内打开|客户端观看/i.test(text)?1:/浏览器版本|不支持此浏览器|请升级浏览器/i.test(text)?2:
             /海浪|主角|[oO]cean/.test(text)?3:text.length>80?4:text.length>0?5:6;
          const box=videos[0]?.getBoundingClientRect();
          const layout=!box?0:box.width<16||box.height<16?1:box.bottom<=0||box.top>=innerHeight?2:
             box.right<=0||box.left>=innerWidth?3:4;
          return [videos.length,error,error?null:SNAPSHOT,shown.length,declared,state,layout];
        })()
        """.replace("SNAPSHOT", BrowserVideoSources.script());

    /** Exercise the same script and URL policy on deterministic HTML, without any outgoing requests. */
    @Test public void visibleSourcesAndReplacement() throws Exception {
        assumeTrue(Build.VERSION.SDK_INT == 35 && "true".equals(
                InstrumentationRegistry.getArguments().getString("isolatedS0")));
        try {
            runner.runOnMainSync(() -> {
                WebView.setDataDirectorySuffix(TEST_SUFFIX + "_fixture");
                view = new WebView(runner.getTargetContext());
                configure();
                view.getSettings().setBlockNetworkLoads(true);
                view.setWebViewClient(new WebViewClient() {
                    @Override public void onPageFinished(WebView w, String url) { ready.complete(0); }
                });
                layoutPlayer();
                view.loadDataWithBaseURL("https://example.org/demo",
                        "<!doctype html><body><video id='main' width='240' height='140' preload='none'>"
                        + "<source src='/play/first' type='video/mp4'><source src='/play/second'></video>"
                        + "<video hidden preload='none' src='/advert.mp4'></video></body>",
                        "text/html", "utf-8", null);
            });
            ready.get(10, TimeUnit.SECONDS);
            java.util.List<BrowserVideoSources.Source> before = snapshot("");
            assertTrue("Visible alternatives", before != null && before.size() == 2
                    && before.get(0).url.equals("https://example.org/play/first")
                    && before.get(1).url.equals("https://example.org/play/second"));
            assertTrue("Blocked player", snapshot("v.setAttribute('data-drm','true');") == null);
            assertTrue("Hidden video cannot replace the visible one", snapshot("v.remove();") == null);
            java.util.List<BrowserVideoSources.Source> after = snapshot("document.querySelector('video[hidden]').remove();");
            assertTrue("Playback disappeared", after != null && after.isEmpty()
                    && !BrowserVideoSources.samePlayback(before, after));
        } finally {
            runner.runOnMainSync(() -> { if (view != null) view.destroy(); });
        }
    }

    private java.util.List<BrowserVideoSources.Source> snapshot(String action) throws Exception {
        CompletableFuture<String> result = new CompletableFuture<>();
        runner.runOnMainSync(() -> view.evaluateJavascript("(()=>{const v=document.querySelector('#main');"
                + action + "return " + BrowserVideoSources.script().trim() + ";})()", result::complete));
        return BrowserVideoSources.parse(result.get(3, TimeUnit.SECONDS));
    }

    private void layoutPlayer() {
        int width = android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY);
        int height = android.view.View.MeasureSpec.makeMeasureSpec(2100, android.view.View.MeasureSpec.EXACTLY);
        view.measure(width, height);
        view.layout(0, 0, 1080, 2100);
    }

    private void configure() {
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false);
        view.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        WebSettings settings = view.getSettings();
        settings.setDomStorageEnabled(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setGeolocationEnabled(false);
        settings.setBlockNetworkImage(true);
        settings.setMediaPlaybackRequiresUserGesture(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(false);
        settings.setSupportMultipleWindows(true);
        settings.setJavaScriptEnabled(true);
        view.setDownloadListener((url, agent, disposition, mime, size) -> { });
        view.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage message) { return true; }
            @Override public void onPermissionRequest(PermissionRequest request) { request.deny(); }
            @Override public boolean onJsAlert(WebView w, String u, String m, JsResult r) { r.cancel(); return true; }
            @Override public boolean onJsConfirm(WebView w, String u, String m, JsResult r) { r.cancel(); return true; }
            @Override public boolean onJsPrompt(WebView w, String u, String m, String d, JsPromptResult r) {
                r.cancel(); return true;
            }
        });
    }

    private void start(String page, boolean dynamic) {
        configure();
        view.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView w, WebResourceRequest r) { return true; }
            @Override public boolean onRenderProcessGone(WebView w, android.webkit.RenderProcessGoneDetail detail) {
                ready.complete(8);
                return true;
            }
            @Override public void onReceivedSslError(WebView w, SslErrorHandler h, SslError e) { h.cancel(); }
            @Override public WebResourceResponse shouldInterceptRequest(WebView w, WebResourceRequest r) {
                if (!r.isForMainFrame() && !r.isRedirect() && "GET".equals(r.getMethod())) {
                    String url = r.getUrl().toString();
                    if (page.equals(url) && mainRequest.compareAndSet(false, true)) return null;
                    if (dynamic && mainRequest.get() && url.length() < 512
                            && url.matches("https://(?:www|m|s|sapi)\\.yangshipin\\.cn/[a-zA-Z0-9_./-]+\\.js(?:\\?v=[a-zA-Z0-9_.-]+)?")
                            && !url.matches("(?i).*[/_.-](ad[s]?|track|analytics|captcha|verify|challenge)[/_.-].*")
                            && scripts.incrementAndGet() <= 12) return null;
                }
                return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
            }
            @Override public void onPageFinished(WebView w, String url) {
                if (ready.isDone()) return;
                try {
                    w.evaluateJavascript(PROBE.replace("DYNAMIC", Boolean.toString(dynamic)), null);
                    ready.complete(0);
                } catch (RuntimeException ignored) { ready.complete(8); }
            }
        });
        // A direct loadUrl could execute challenge scripts and start media before onPageFinished.
        String policy = "default-src 'none'; base-uri 'none'; form-action 'none'; connect-src 'self';"
                + " frame-src 'none'; worker-src 'none'; media-src 'none'; script-src "
                + (dynamic ? STATIC_HOSTS : "'none'");
        view.loadDataWithBaseURL(page, "<!doctype html><meta name=referrer content=no-referrer>"
                + "<meta http-equiv=Content-Security-Policy content=\"" + policy + "\"><body>",
                "text/html", "utf-8", null);
    }

    private static final String PROBE = """
        (async function(){
          let status=0, root=null, verification=false;
          function done(error){
            const nodes=s=>root?Array.from(root.querySelectorAll(s)):[];
            const urls=nodes('video,video source').map(n=>n.currentSrc||n.src||'');
            window.__probeResult=[status,error,verification,nodes('video').length,nodes('source').length,
              nodes('iframe').length,urls.some(s=>s.startsWith('https://')),urls.some(s=>s.startsWith('blob:'))];
          }
          try {
            const res=await fetch(document.baseURI,{credentials:'omit',redirect:'manual',cache:'no-store',
              referrerPolicy:'no-referrer',headers:{Accept:'text/html'}});
            status=res.status;
            if(res.type==='opaqueredirect')return done(1);
            if(!(res.headers.get('Content-Type')||'').toLowerCase().startsWith('text/html')){
              if(res.body)await res.body.cancel();return done(res.ok?3:2);
            }
            const reader=res.body.getReader(), decoder=new TextDecoder();
            let html='',size=0;
            while(true){
              const part=await reader.read();if(part.done)break;
              if((size+=part.value.length)>2097152){await reader.cancel();return done(6);}
              html+=decoder.decode(part.value,{stream:true});
            }
            const template=document.createElement('template');
            template.innerHTML=html+decoder.decode();root=template.content;
            verification=/captcha|challenge-platform|security check|just a moment|安全验证|人机验证|访问验证/i.test(html);
            if(verification||!res.ok||!DYNAMIC)return done(verification?5:res.ok?0:2);
            const sources=Array.from(root.querySelectorAll('script[src]'),n=>n.getAttribute('src')).slice(0,12);
            root.querySelectorAll('script,link,meta,base,object,embed,style').forEach(n=>n.remove());
            document.body.append(root);root=document;
            for(const src of sources){
              const script=document.createElement('script');script.async=false;script.crossOrigin='anonymous';
              script.referrerPolicy='no-referrer';script.src=src;document.head.append(script);
            }
            setTimeout(()=>done(0),4500);
          } catch(e){done(4);}
        })();void 0;
        """;
}
