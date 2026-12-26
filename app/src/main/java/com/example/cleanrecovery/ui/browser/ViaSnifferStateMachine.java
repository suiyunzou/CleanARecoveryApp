package com.example.cleanrecovery.ui.browser;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Pure-Java state machine for VIA-compatible resource sniffing.
 *
 * <p>Instances retain independent state for each page in a browser tab. Only the active page's
 * candidates are exposed, after that WebView commits; restoring a page preserves its captures.
 */
public final class ViaSnifferStateMachine {
    private static final String INJECTED_BLOCKER_CSS = "via_inject_blocker.css";
    private static final String[] UNSUPPORTED_SITES = {
            "v.qq.com",
            "youku.com",
            "iqiyi.com",
            "mgtv.com",
            "bilibili.com",
            "ximalaya.com",
            "film.qq.com"
    };

    /** One request retained by the sniffer. */
    public static final class Candidate {
        private final String url;
        private final String extension;
        private final long capturedAtMillis;
        private final boolean blockedResponse;
        private final boolean mediaLike;

        private Candidate(
                String url,
                String extension,
                long capturedAtMillis,
                boolean blockedResponse,
                boolean mediaLike) {
            this.url = url;
            this.extension = extension;
            this.capturedAtMillis = capturedAtMillis;
            this.blockedResponse = blockedResponse;
            this.mediaLike = mediaLike;
        }

        public String url() {
            return url;
        }

        public String extension() {
            return extension;
        }

        public long capturedAtMillis() {
            return capturedAtMillis;
        }

        public boolean blockedResponse() {
            return blockedResponse;
        }

        public boolean mediaLike() {
            return mediaLike;
        }
    }

    /** Result returned after processing a request. */
    public static final class CaptureResult {
        private final boolean recorded;
        private final boolean showSnifferButton;

        private CaptureResult(boolean recorded, boolean showSnifferButton) {
            this.recorded = recorded;
            this.showSnifferButton = showSnifferButton;
        }

        public boolean recorded() {
            return recorded;
        }

        public boolean showSnifferButton() {
            return showSnifferButton;
        }
    }

    static final int RESOURCE_WINDOW = 64;
    private static final int VIDEO_WINDOW = 12;
    private static final Pattern VIDEO_EXTENSION = Pattern.compile("m3u8|mpd|mp4|m4v|mov|webm|mkv|avi|flv|3gp|ogv");
    private static final Pattern DNS_NAME = Pattern.compile("[a-z0-9.-]+\\.[a-z]{2,63}");
    private static final Pattern LOCAL_NAME = Pattern.compile(
            "(?:^|\\.)(?:localhost|localdomain|local|lan|home|internal|intranet|corp|arpa|onion|invalid)$");
    private static final Pattern UNSAFE_MEDIA = Pattern.compile(
            "(?:^|[./_?&;=+#-])(?:ads?\\d*|advert(?:ising|isement)?s?|adserver|adservice|adbreak|videoads?"
                    + "|doubleclick|googlesyndication|googleads|googleadservices|adnxs|adroll|imasdk|(?:pre|mid|post)[_-]?roll|vast|vpaid|ima"
                    + "|drm|encrypted|protected|widevine|fairplay|playready|license|cenc|sample-aes|aes-?128"
                    + "|premium|paywall|paid|vip|private|login|signin|auth(?:orization)?|oauth|auth[_-]?key"
                    + "|cookie|session(?:[_-]?id)?|jsessionid|jwt|(?:access[_-]?|refresh[_-]?|id[_-]?|auth[_-]?)?token"
                    + "|api[_-]?key|password|passwd|username|bearer|credential|(?:user|pass|sid)(?==))(?:$|[./_?&;=+#-])");
    private static final Pattern PIECE = Pattern.compile(
            "(?:^|[./_?&;=+#-])(?:init(?:ialization)?|segments?|seg|chunks?|frag(?:ments?)?|part|slice|byterange|range)"
                    + "(?:[0-9]+)?(?:$|[./_?&;=+#-])");

    private static final class PageState {
        boolean committed;
        final List<Candidate> candidates = new ArrayList<>();
        final LinkedHashMap<String, Candidate> videos = new LinkedHashMap<>();
        int mediaCount;
        final boolean unsupportedSite;

        PageState(boolean unsupported) {
            unsupportedSite = unsupported;
        }

        boolean hasCurrentRequests() {
            return committed && !candidates.isEmpty();
        }

        boolean shouldShowButton() {
            return hasCurrentRequests() && !unsupportedSite && mediaCount > 0;
        }
    }

    private static final class TabState {
        int activeWebViewId = -1;
        final Map<Integer, PageState> pages = new HashMap<>();

        PageState activePage() {
            return pages.get(activeWebViewId);
        }

        boolean shouldShowButton() {
            PageState page = activePage();
            return page != null && page.shouldShowButton();
        }
    }

    private final Map<Integer, TabState> tabs = new HashMap<>();

    /** A new document resets only its WebView's captures and makes that page active. */
    public synchronized void onPageStarted(int tabId, int webViewId, String pageUrl) {
        TabState state = state(tabId);
        state.pages.put(webViewId, new PageState(isUnsupportedSite(pageUrl)));
        state.activeWebViewId = webViewId;
    }

    /** Restores a retained page without clearing its captured requests or commit state. */
    public synchronized void activatePage(int tabId, int webViewId) {
        state(tabId).activeWebViewId = webViewId;
    }

    /** A discarded page must release its captured URLs; late requests cannot recreate it. */
    public synchronized void removePage(int tabId, int webViewId) {
        TabState state = tabs.get(tabId);
        if (state == null) return;
        state.pages.remove(webViewId);
        if (state.activeWebViewId == webViewId) state.activeWebViewId = -1;
        if (state.pages.isEmpty()) tabs.remove(tabId);
    }

    /**
     * Mirrors the current-WebView commit callback.
     *
     * @return whether the sniffer button should be visible after this commit
     */
    public synchronized boolean onPageCommitVisible(int tabId, int webViewId) {
        TabState state = tabs.get(tabId);
        if (state == null) return false;
        PageState page = state.pages.get(webViewId);
        if (page != null) page.committed = true;
        return state.shouldShowButton();
    }

    /**
     * Records a request after the content-blocking callback has produced its response.
     *
     * @param blockedResponse true when interception returned a non-null blocked response
     * @param requestHeaders request headers, or null; VIA recognizes an exact {@code Range} key
     */
    public synchronized CaptureResult onRequest(
            int tabId,
            int webViewId,
            String url,
            boolean blockedResponse,
            Map<String, String> requestHeaders) {
        TabState state = tabs.get(tabId);
        PageState page = state == null ? null : state.activePage();
        if (page == null || url == null
                || isUnsupportedSite(url)
                || url.split("[?#]", 2)[0].endsWith("/" + INJECTED_BLOCKER_CSS)
                || webViewId != state.activeWebViewId) {
            return result(false, state);
        }

        String range = requestHeaders == null ? null : requestHeaders.get("Range");
        boolean initialRange = range != null && range.startsWith("bytes=0-");
        String extension = extractExtension(url);
        boolean mediaLike = initialRange || ViaMediaHashMembership.contains(extension);

        // VIA does not retain media candidates while the active page is unsupported.
        if (mediaLike && page.unsupportedSite) {
            return result(false, state);
        }

        mediaLike &= url.startsWith("https://") || url.startsWith("http://");
        if (page.candidates.size() == RESOURCE_WINDOW && page.candidates.remove(0).mediaLike()) page.mediaCount--;
        Candidate candidate = new Candidate(url, extension, System.currentTimeMillis(), blockedResponse, mediaLike);
        page.candidates.add(candidate);
        // A Range request alone identifies neither a complete video nor a playlist.
        if (!page.unsupportedSite && VIDEO_EXTENSION.matcher(extension).matches() && publicVideoUrl(url, false)) {
            int fragment = url.indexOf('#');
            String key = fragment < 0 ? url : url.substring(0, fragment);
            page.videos.remove(key);
            if (!blockedResponse && !hasSessionHeaders(requestHeaders)) {
                if (page.videos.size() >= VIDEO_WINDOW) page.videos.remove(page.videos.keySet().iterator().next());
                page.videos.put(key, candidate);
            }
        }
        if (mediaLike) {
            page.mediaCount++;
        }
        return result(true, state);
    }

    private static boolean hasSessionHeaders(Map<String, String> headers) {
        if (headers == null) return false;
        for (String key : headers.keySet()) {
            if ("Authorization".equalsIgnoreCase(key) || "Proxy-Authorization".equalsIgnoreCase(key)
                    || "Cookie".equalsIgnoreCase(key) || "X-Api-Key".equalsIgnoreCase(key)) return true;
        }
        return false;
    }

    public static boolean publicPageUrl(String url) {
        return eligible(url, true, false);
    }

    /** URL eligibility only. The caller must still verify the current document and media protection. */
    public static boolean publicVideoUrl(String url, boolean fromVideoElement) {
        return eligible(url, false, fromVideoElement);
    }

    private static boolean eligible(String url, boolean page, boolean fromVideoElement) {
        if (url == null || url.length() > 8192) return false;
        try {
            URI uri = new URI(url);
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getPort() == 0
                    || uri.getPort() > 65535) return false;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (!DNS_NAME.matcher(host).matches() || LOCAL_NAME.matcher(host).find()) return false;
            String path = uri.getPath();
            if (path == null || path.indexOf('\\') >= 0) return false;
            String value = (host + path + "?" + (uri.getQuery() == null ? "" : uri.getQuery())
                    + "#" + (uri.getFragment() == null ? "" : uri.getFragment())).toLowerCase(Locale.ROOT);
            if (UNSAFE_MEDIA.matcher(value).find()) return false;
            if (page) return true;
            String name = path.substring(path.lastIndexOf('/') + 1);
            int dot = name.lastIndexOf('.');
            String extension = name.substring(dot + 1).toLowerCase(Locale.ROOT);
            if (dot > 0 && ("mpd".equals(extension) || "m3u8".equals(extension))) return true;
            if (PIECE.matcher(value).find()) return false;
            if (dot < 0) return fromVideoElement;
            return dot > 0 && VIDEO_EXTENSION.matcher(extension).matches();
        } catch (URISyntaxException malformed) {
            return false;
        }
    }

    /** Most recent distinct video requests in encounter order, independent of the VIA log. */
    public synchronized List<Candidate> videoCandidates(int tabId) {
        TabState state = tabs.get(tabId);
        PageState page = state == null ? null : state.activePage();
        if (page == null || !page.committed || page.videos.isEmpty()) return Collections.emptyList();
        return Collections.unmodifiableList(new ArrayList<>(page.videos.values()));
    }

    public synchronized void clearVideoCandidates(int tabId) {
        TabState state = tabs.get(tabId);
        PageState page = state == null ? null : state.activePage();
        if (page != null) page.videos.clear();
    }

    /** Returns a defensive snapshot of all current requests for a tab. */
    public synchronized List<Candidate> candidates(int tabId) {
        TabState state = tabs.get(tabId);
        PageState page = state == null ? null : state.activePage();
        if (page == null || !page.hasCurrentRequests()) {
            return Collections.emptyList();
        }
        return Collections.unmodifiableList(new ArrayList<>(page.candidates));
    }

    /** Returns the VIA sniffer UI export: current candidates classified as media only. */
    public synchronized List<String> mediaUrls(int tabId) {
        List<Candidate> candidates = candidates(tabId);
        List<String> urls = new ArrayList<>();
        for (Candidate candidate : candidates) {
            if (candidate.mediaLike()) {
                urls.add(candidate.url());
            }
        }
        return Collections.unmodifiableList(urls);
    }

    public synchronized boolean shouldShowButton(int tabId) {
        TabState state = tabs.get(tabId);
        return state != null && state.shouldShowButton();
    }

    /** A destroyed tab must not retain captured private URLs. */
    public synchronized void removeTab(int tabId) {
        tabs.remove(tabId);
    }

    /** Clears the active page's captures without changing its identity or commit state. */
    public synchronized void clear(int tabId) {
        TabState state = tabs.get(tabId);
        PageState page = state == null ? null : state.activePage();
        if (page == null) return;
        page.candidates.clear();
        page.videos.clear();
        page.mediaCount = 0;
    }

    public static String extractExtension(String url) {
        if (url == null || url.isEmpty()) {
            return "";
        }

        int end = url.length();
        int extensionStart = -1;
        for (int index = url.length() - 1; index >= 0; index--) {
            char next = url.charAt(index);
            if (next == '#' || next == '?') {
                end = index;
            } else if (next == '.') {
                if (extensionStart < 0 || extensionStart > end) {
                    extensionStart = index + 1;
                }
            } else if (next == '/') {
                if (extensionStart < 0 || extensionStart > end) {
                    return "";
                }
                if (index >= 2
                        && url.charAt(index - 1) == '/'
                        && url.charAt(index - 2) == ':') {
                    return "";
                }
                break;
            }
        }

        if (extensionStart < 0 || extensionStart >= end) {
            return "";
        }
        return url.substring(extensionStart, end).toLowerCase(Locale.ROOT);
    }

    public static boolean isUnsupportedSite(String urlOrHost) {
        String host = extractHostLikeVia(urlOrHost);
        if (host == null || host.isEmpty()) {
            return false;
        }
        for (String unsupported : UNSUPPORTED_SITES) {
            int match = host.indexOf(unsupported);
            if (match < 0) {
                continue;
            }
            boolean leftBoundary = match == 0 || host.charAt(match - 1) == '.';
            int right = match + unsupported.length();
            boolean rightBoundary = right >= host.length() || host.charAt(right) == '.';
            if (leftBoundary && rightBoundary) {
                return true;
            }
        }
        return false;
    }

    private static String extractHostLikeVia(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        if (value.indexOf('/') < 0) {
            return value.toLowerCase(Locale.ROOT);
        }
        int scheme = value.indexOf("://");
        if (scheme < 0) {
            return null;
        }
        String remainder = value.substring(scheme + 3);
        int slash = remainder.indexOf('/');
        String host = slash < 0 ? remainder : remainder.substring(0, slash);
        return host.isEmpty() ? null : host.toLowerCase(Locale.ROOT);
    }

    private CaptureResult result(boolean recorded, TabState state) {
        return new CaptureResult(recorded, state != null && state.shouldShowButton());
    }

    private TabState state(int tabId) {
        TabState state = tabs.get(tabId);
        if (state == null) {
            state = new TabState();
            tabs.put(tabId, state);
        }
        return state;
    }

    /**
     * Exact j6.i0 media-extension membership. Kept nested to avoid colliding with the address
     * resolver's independently generated hash helper.
     */
    private static final class ViaMediaHashMembership {
        private static final int MULTIPLIER = 1540483477;
        private static final int[] HASHES = {
                3847354, 9568862, 81264632, 81930561, 107123353, 126179678, 140994747,
                172819050, 190100404, 313906034, 324664358, 349563905, 394057630,
                401942050, 414455207, 415430052, 428139183, 479113676, 512218191,
                521295666, 560628411, 608526472, 622106444, 687482999, 718140131,
                733429268, 807282548, 831243175, 838714884, 843086363, 846958475,
                851561760, 855761738, 912646323, 917017690, 930611925, 937672157,
                957034884, 985168431, 994678331, 1000779705, 1014739318, 1103121146,
                1108586424, 1123614135, 1155674324, 1161994020, 1215239210, 1234200878,
                1319876930, 1321096783, 1387028997, 1413036331, 1458270773, 1558932844,
                1583569252, 1625637477, 1734170793, 1739555145, 1740189627, 1768878331,
                1778226052, 1792002250, 1809528708, 1810343100, 1876522621, 1944662444,
                1990761014, 1999275047, 2015764437, 2022745637, 2061805411, 2072937858,
                2075848807, 2093577775
        };

        static boolean contains(String value) {
            if (value == null || value.length() < 2 || value.length() > 5) {
                return false;
            }
            return Arrays.binarySearch(HASHES, viaHash(value.toLowerCase(Locale.ROOT))) >= 0;
        }

        private static int viaHash(String value) {
            int state = 0;
            for (byte next : value.getBytes(StandardCharsets.UTF_8)) {
                int product = (state ^ (next & 0xff)) * MULTIPLIER;
                int positive = product & Integer.MAX_VALUE;
                state = positive ^ (positive >>> 15);
            }
            return state;
        }
    }
}
