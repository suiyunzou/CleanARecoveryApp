package com.example.cleanrecovery.download;

import android.graphics.Bitmap;
import android.media.MediaDataSource;
import android.media.MediaMetadataRetriever;
import android.os.Bundle;
import android.util.Log;

import androidx.test.platform.app.InstrumentationRegistry;

import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.CookieHandler;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assume.assumeTrue;

/** Opt-in, one public page per invocation. Never invoke the full download or publication APIs. */
public final class PublicMediaSampleDeviceTest {
    private static final int MAX_SAMPLE = 2 * 1024 * 1024;
    private static final int MAX_PLAYLIST = 192 * 1024;
    private static final int MAX_INIT = 256 * 1024;
    private static final Pattern RANGE = Pattern.compile("bytes 0-([0-9]+)/([0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern MAP = Pattern.compile("#EXT-X-MAP:URI=\"([^\"]+)\"");
    private final byte[] sample = new byte[MAX_SAMPLE];
    private int count, width, height;
    private long mp4Length;
    private boolean decoded;
    private String host = "-", format = "-", status = "invalid_input";

    private static final class Stop extends Exception {
        final String reason;
        Stop(String reason) { this.reason = reason; }
    }

    /** Visible video element of one of the three approved non-music ocean clips, never a page resolver. */
    public static String probeOceanSource(String page, String url) {
        PublicMediaSampleDeviceTest probe = new PublicMediaSampleDeviceTest();
        String result = "invalid_input";
        try {
            URI origin = https(new URI(page));
            String host = origin.getHost().toLowerCase(Locale.ROOT);
            boolean douyin = host.matches("(?:(?:www|m)\\.)?douyin\\.com")
                    && ("/video/7716912545428600683".equals(origin.getRawPath())
                    || "/video/7674132534100481926".equals(origin.getRawPath()));
            boolean youtube = host.matches("(?:(?:www|m)\\.)?youtube\\.com")
                    && "/watch".equals(origin.getRawPath()) && "v=bnSk0YGPs1A".equals(origin.getRawQuery());
            if (!douyin && !youtube) throw new Stop("unsupported_page");
            if (url == null || url.length() > 16384) throw new Stop("unsupported_url");
            URI source = new URI(url);
            result = "transport";
            probe.readOcean(source, douyin, "https://" + host + "/");
            probe.rejectEncryptedContainer();
            result = "partial";
            probe.decode();
            if (probe.decoded) result = "decoded";
        } catch (Stop stopped) {
            result = stopped.reason;
        } catch (Exception | LinkageError ignored) {
            // The exception may contain the original source address. Return only the stage name.
        } finally {
            Arrays.fill(probe.sample, (byte) 0);
        }
        return probe.summary(result);
    }

    /** Only the public MP4 player in the specified episode. Do not read interleaved audio samples. */
    public static String probeCctvFrame(String page, String url) {
        PublicMediaSampleDeviceTest probe = new PublicMediaSampleDeviceTest();
        String result = "invalid_input";
        try {
            URI source = https(new URI(url));
            if (!"https://www.yangshipin.cn/video/home?vid=h000010yrlk&cid=s8br1d20bweqxte".equals(page)
                    || !inDomain(source.getHost().toLowerCase(Locale.ROOT), "cctv.cn")
                    || !source.getPath().toLowerCase(Locale.ROOT).endsWith(".mp4")
                    || source.getRawFragment() != null || CookieHandler.getDefault() != null
                    || !com.example.cleanrecovery.ui.browser.ViaSnifferStateMachine.publicVideoUrl(url, true))
                throw new Stop("unsupported_source");
            result = "transport";
            probe.firstVideoSample(source);
            result = "partial";
            probe.decode();
            if (probe.decoded) result = "decoded";
        } catch (Stop stopped) {
            result = stopped.reason;
        } catch (Exception | LinkageError ignored) {
            // Signed media addresses must not appear in logs or test reports.
        } finally {
            Arrays.fill(probe.sample, (byte) 0);
        }
        // A metadata query is a separate, optional request. The frame byte count excludes that query.
        boolean preview = "true".equals(InstrumentationRegistry.getArguments().getString("checkHandoff"))
                && probe.decoded && probe.count + 1024 <= Math.min(MAX_SAMPLE, probe.mp4Length / 2);
        return probe.summary(result) + " handoff=" + (preview ? checkMp4Choice(url) : "skipped");
    }

    /** Run the app's public request and selection parser. Never start a full download or log the URL. */
    private static String checkMp4Choice(String url) {
        String stage = "engine";
        try {
            YtDlpFixtureContext isolated = new YtDlpFixtureContext();
            YtDlpEngine.init(isolated);
            YoutubeDLRequest request = YtDlpEngine.publicRequest(url, isolated.getCacheDir());
            request.addOption("--add-headers", "Range:bytes=0-1023");
            request.addOption("--dump-single-json");
            request.addOption("--skip-download");
            request.addOption("--no-check-formats");
            request.addOption("--no-cache-dir");
            request.addOption("--no-warnings");
            request.addOption("--quiet");
            stage = "extract";
            String json = YoutubeDL.getInstance().execute(request, UUID.randomUUID().toString(), null).getOut();
            stage = "parser";
            JSONObject info = new JSONObject(json);
            if (!"generic".equals(info.optString("extractor")) || !"mp4".equals(info.optString("ext"))
                    || !url.equals(info.optString("url"))) return "changed";
            return YtDlpMedia.parse(json).videos.isEmpty() ? "no_choice" : "mp4_choice";
        } catch (Exception | LinkageError unavailable) {
            return stage;
        }
    }

    private String summary(String result) {
        return "media_status=" + result + " bytes=" + count + " width=" + Math.max(0, width)
                + " height=" + Math.max(0, height) + " decoded=" + decoded;
    }

    private long range(URI source, int start, int length, long total) throws Exception {
        if (start < 0 || length <= 0 || length > MAX_SAMPLE - start) throw new Stop("sample_limit");
        HttpURLConnection http = connect(source, "Mozilla/5.0", "https://www.yangshipin.cn/");
        try {
            String slice = start + "-" + (start + length - 1);
            http.setRequestProperty("Range", "bytes=" + slice);
            if (response(http) != 206 || !String.valueOf(http.getContentType()).startsWith("video/mp4"))
                throw new Stop("not_range_mp4");
            String returned = String.valueOf(http.getHeaderField("Content-Range"));
            String prefix = "bytes " + slice + "/";
            if (!returned.startsWith(prefix)) throw new Stop("invalid_range");
            long size = Long.parseLong(returned.substring(prefix.length()));
            if ((total != 0 && size != total) || start + length > size / 2) throw new Stop("invalid_size");
            try (InputStream stream = http.getInputStream()) {
                int end = start + length;
                while (start < end) {
                    int read = stream.read(sample, start, end - start);
                    if (read <= 0) throw new Stop("short_body");
                    start += read;
                    count += read;
                }
            }
            return size;
        } finally { http.disconnect(); }
    }

    /** Narrow fixture reader for an unfragmented fast-start MP4 with stco and an initial sync frame. */
    private void firstVideoSample(URI source) throws Exception {
        java.nio.ByteBuffer mp4 = java.nio.ByteBuffer.wrap(sample);
        int at = 0, moov = -1;
        long total = 0;
        for (int i = 0; i < 8; i++) {
            total = range(source, at, 8, total);
            int size = mp4.getInt(at), type = mp4.getInt(at + 4);
            if (type == tag("mdat")) break;
            if (size < 8 || size > MAX_SAMPLE - at || !(type == tag("ftyp") || type == tag("moov")
                    || type == tag("free") || type == tag("wide"))) throw new Stop("unsupported_layout");
            if (type == tag("moov")) moov = at;
            if (size > 8) range(source, at + 8, size - 8, total);
            at += size;
        }
        if (moov < 0 || count != at + 8) throw new Stop("no_index");
        rejectEncryptedContainer();
        int media = -1;
        for (int cursor = moov + 8; cursor < moov + mp4.getInt(moov); ) {
            int track = child(mp4, moov, "trak", cursor);
            if (track < 0) break;
            int candidate = child(mp4, track, "mdia", 0);
            int handler = child(mp4, candidate, "hdlr", 0);
            if (handler >= 0 && mp4.getInt(handler) >= 20 && mp4.getInt(handler + 16) == tag("vide")) {
                media = candidate;
                break;
            }
            cursor = track + mp4.getInt(track);
        }
        int table = child(mp4, child(mp4, media, "minf", 0), "stbl", 0);
        int offsets = child(mp4, table, "stco", 0), sizes = child(mp4, table, "stsz", 0);
        int sync = child(mp4, table, "stss", 0);
        if (offsets < 0 || sizes < 0 || sync < 0 || mp4.getInt(offsets) < 20 || mp4.getInt(sizes) < 24
                || mp4.getInt(sync) < 20 || mp4.getInt(sync + 16) != 1 || mp4.getInt(offsets + 12) < 1
                || mp4.getInt(sizes + 16) < 1) throw new Stop("no_first_keyframe");
        int offset = mp4.getInt(offsets + 16), size = mp4.getInt(sizes + 12);
        if (size == 0) size = mp4.getInt(sizes + 20);
        if (offset < count || offset > MAX_SAMPLE || size <= 0 || size > MAX_SAMPLE - offset)
            throw new Stop("frame_limit");
        int gap = offset - count;
        range(source, offset, size, total);
        // Preserve sample offsets in the in-memory file, without reading any bytes in the gap.
        virtualSize = count + gap;
        mp4Length = total;
    }

    private int virtualSize;
    private static int tag(String name) {
        return (name.charAt(0) << 24) | (name.charAt(1) << 16) | (name.charAt(2) << 8) | name.charAt(3);
    }

    private static int child(java.nio.ByteBuffer data, int parent, String name, int cursor) throws Stop {
        if (parent < 0) throw new Stop("missing_index");
        int limit = parent + data.getInt(parent);
        for (int pos = Math.max(cursor, parent + 8); pos <= limit - 8; ) {
            int length = data.getInt(pos);
            if (length < 8 || length > limit - pos) throw new Stop("invalid_index");
            if (data.getInt(pos + 4) == tag(name)) return pos;
            pos += length;
        }
        return -1;
    }

    private static boolean inDomain(String host, String domain) {
        return host.equals(domain) || host.endsWith("." + domain);
    }

    private static void requireOceanSource(URI uri, boolean douyin) throws Stop {
        String host = https(uri).getHost().toLowerCase(Locale.ROOT);
        boolean allowed = douyin ? inDomain(host, "douyin.com") || inDomain(host, "douyinvod.com")
                : inDomain(host, "googlevideo.com") || inDomain(host, "youtube.com");
        if (!allowed || uri.getRawFragment() != null || uri.getPath() == null || uri.getPath().isEmpty()
                || uri.getPath().contains("\\") || uri.toString().length() > 16384)
            throw new Stop("unsupported_url");
        String resource = (uri.getPath() + "?" + uri.getQuery()).toLowerCase(Locale.ROOT);
        if (Pattern.compile("(?:^|[/_.?&;=-])(?:auth|login|signin|session|oauth|cookie|bearer|token|password"
                + "|premium|private|paywall|paid|restricted|drm|license|encrypted|widevine|fairplay|playready)"
                + "(?:$|[/_.?&;=-])").matcher(resource).find()) throw new Stop("restricted");
        if (uri.getPath().toLowerCase(Locale.ROOT).matches(".*\\.(m3u8|mpd|m4s|ts|mp3|m4a|aac|opus)$"))
            throw new Stop("not_video");
        if (CookieHandler.getDefault() != null) throw new Stop("session_handler");
    }

    private void readOcean(URI source, boolean douyin, String referer) throws Exception {
        for (int hop = 0; hop <= 3; hop++) {
            requireOceanSource(source, douyin);
            HttpURLConnection http = connect(source, "Mozilla/5.0", referer);
            try {
                http.setRequestProperty("Range", "bytes=0-" + (MAX_SAMPLE - 1));
                int code = http.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = http.getHeaderField("Location");
                    if (hop == 3 || location == null || location.length() > 16384) throw new Stop("redirect");
                    source = source.resolve(new URI(location));
                    continue;
                }
                if (code != 200 && code != 206) {
                    if (code == 401 || code == 402 || code == 403 || code == 407 || code == 451)
                        throw new Stop("restricted");
                    throw new Stop("http_error");
                }
                String type = String.valueOf(http.getContentType()).toLowerCase(Locale.ROOT);
                if (!type.startsWith("video/") && !type.startsWith("application/octet-stream"))
                    throw new Stop("not_video");
                readBody(http, MAX_SAMPLE, false);
                return;
            } finally { http.disconnect(); }
        }
    }

    @Test public void probePublicVideo() {
        Bundle args = InstrumentationRegistry.getArguments();
        String site = args.getString("site"), page = args.getString("page");
        assumeTrue("Requires one explicit public page and site code", page != null && site != null);
        assumeTrue("Invalid site code", site.matches("[A-Za-z0-9_-]{1,24}"));
        File work = null;
        try {
            URI origin = https(new URI(page));
            if (!page.equals(YtDlpMedia.normalizeUrl(page)) || page.length() > 4096
                    || origin.getPath().toLowerCase(Locale.ROOT).matches(".*\\.(m3u8|mpd|mp4|webm|flv|m4s|ts|mp3|aac)$"))
                throw new Stop("not_page");
            host = origin.getHost();
            if (CookieHandler.getDefault() != null) throw new Stop("session_handler");
            boolean allowMuxed = "true".equals(args.getString("allowMuxed"));
            status = "engine";
            YtDlpFixtureContext isolated = new YtDlpFixtureContext();
            File folder = new File(isolated.getCacheDir().getCanonicalFile(), "public-" + UUID.randomUUID());
            if (!folder.mkdir()) throw new Stop("cache");
            work = folder;
            YtDlpEngine.init(isolated);
            YoutubeDLRequest request = YtDlpEngine.publicRequest(page, work);
            request.addOption("--dump-single-json");
            request.addOption("--skip-download");
            request.addOption("--no-cache-dir");
            request.addOption("--no-check-formats");
            request.addOption("--no-warnings");
            request.addOption("--quiet");
            request.addOption("-f", allowMuxed ? "bestvideo/best" : "bestvideo");
            status = "extract";
            String output = YoutubeDL.getInstance().execute(request, UUID.randomUUID().toString(), null).getOut();
            JSONObject info = new JSONObject(output);
            JSONObject track = choose(info, allowMuxed);
            width = track.optInt("width");
            height = track.optInt("height");
            URI media = https(new URI(track.getString("url")));
            String protocol = track.optString("protocol");
            boolean hls = protocol.startsWith("m3u8");
            format = (hls ? "hls" : track.optString("ext")) +
                    ("none".equals(track.optString("acodec")) ? "_video" : "_muxed");
            String agent = track.optJSONObject("http_headers") == null ? ""
                    : track.optJSONObject("http_headers").optString("User-Agent");
            if (!agent.matches("[ -~]{1,512}")) agent = "Mozilla/5.0";
            String referer = "https://" + host + "/";
            status = "transport";
            if (hls) sampleHls(media, agent, referer);
            else read(media, agent, referer, false, track.optLong("filesize"));
            if (count == 0) throw new Stop("empty");
            rejectEncryptedContainer();
            status = "partial";
            decode();
            if (decoded) status = "decoded";
        } catch (Stop stopped) {
            status = stopped.reason;
        } catch (Exception | LinkageError failure) {
            // The extractor and HTTP exceptions can contain signed URLs. Never log or rethrow them.
            if ("extract".equals(status)) {
                String text = String.valueOf(failure.getMessage()).toLowerCase(Locale.ROOT);
                if (text.contains("unsupported url") || text.contains("no suitable extractor")) status = "unsupported_page";
                else if (text.contains("403") || text.contains("401")) status = "denied";
                else if (text.contains("login") || text.contains("sign in") || text.contains("cookie")
                        || text.contains("captcha") || text.contains("not a bot")) status = "restricted";
                else if (text.contains("drm")) status = "protected";
                else if (text.contains("requested format") || text.contains("no video formats")) status = "no_video";
                else if (text.contains("timed out") || text.contains("timeout")) status = "timeout";
                else if (text.contains("certificate_verify_failed") || text.contains("ssl:")) status = "tls";
                else if (text.contains("network is unreachable") || text.contains("failed to resolve")
                        || text.contains("connection refused") || text.contains("connection reset")) status = "network";
                else if (text.contains("no module named") || text.contains("cannot import name")) status = "module";
                else if (text.contains("unavailable") || text.contains("not available")) status = "unavailable";
                else if (failure instanceof org.json.JSONException) status = "metadata";
            }
        } finally {
            Arrays.fill(sample, (byte) 0);
            if (work != null && !work.delete()) status = "cache_cleanup";
            Log.i("PublicMediaSample", "site=" + site + " host=" + host + " format=" + format
                    + " size=" + width + "x" + height + " bytes=" + count + " decoded=" + decoded + " status=" + status);
        }
    }

    private static URI https(URI uri) throws Stop {
        String hostname = uri.getHost();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null
                || uri.getPort() != -1 && uri.getPort() != 443 || hostname == null
                || !hostname.matches("[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,63}")
                || hostname.toLowerCase(Locale.ROOT).matches(".*\\.(localhost|local|internal|lan|home|invalid)")
                || String.valueOf(uri.getQuery()).matches("(?i)(?:.*&)?(?:access_token|authorization|cookie|password|sessionid)=.*"))
            throw new Stop("unsupported_url");
        return uri;
    }

    private static boolean restricted(JSONObject item) {
        String access = item.optString("availability", "public");
        JSONObject headers = item.optJSONObject("http_headers");
        if (headers != null) {
            java.util.Iterator<String> names = headers.keys();
            while (names.hasNext()) {
                String key = names.next();
                if (key.equalsIgnoreCase("Authorization") || key.equalsIgnoreCase("Cookie")) return true;
            }
        }
        return !("public".equals(access) || item.isNull("availability"))
                || !item.isNull("has_drm") && !Boolean.FALSE.equals(item.opt("has_drm"))
                || !item.isNull("drm_families") || !item.isNull("license_url") || !item.isNull("hls_aes")
                || item.optBoolean("is_drm") || item.optBoolean("is_encrypted")
                || item.optBoolean("is_live") || item.optBoolean("is_upcoming");
    }

    private static JSONObject choose(JSONObject info, boolean allowMuxed) throws Stop {
        if (restricted(info) || info.has("entries")) throw new Stop("restricted");
        if (!info.isNull("track") || !info.isNull("artist") || !info.isNull("album")
                || info.optString("categories").toLowerCase(Locale.ROOT).matches(".*(music|音乐|歌曲).*"))
            throw new Stop("music");
        JSONArray formats = info.optJSONArray("formats");
        if (formats == null) formats = new JSONArray().put(info);
        JSONObject best = null;
        for (int i = 0; i < formats.length(); i++) {
            JSONObject f = formats.optJSONObject(i);
            if (f == null || restricted(f) || f.isNull("url") || f.isNull("vcodec") || f.isNull("acodec")
                    || !f.optString("vcodec").matches("(?i)(avc|h26|hvc|hev|vp0?[89]|av0?1|dvhe|dvh1).*")
                    || !f.optString("protocol").matches("https|m3u8(_native)?")
                    || !f.optString("ext").matches("mp4|webm|mov|mkv|ts|m4v")
                    || f.optInt("height") <= 0 || f.optInt("width") <= 0) continue;
            boolean silent = "none".equals(f.optString("acodec"));
            if (!silent && !(allowMuxed && f.optString("acodec").matches("(?i)(mp4a|aac|opus|vorbis|ac-3|ec-3).*"))) continue;
            try { https(URI.create(f.optString("url"))); }
            catch (IllegalArgumentException | Stop invalid) { continue; }
            if (best != null) {
                boolean previousSilent = "none".equals(best.optString("acodec"));
                if (previousSilent && !silent) continue;
                long pixels = (long) f.optInt("width") * f.optInt("height");
                long previous = (long) best.optInt("width") * best.optInt("height");
                if (silent == previousSilent && (pixels < previous || pixels == previous
                        && f.optDouble("tbr", 0) <= best.optDouble("tbr", 0))) continue;
            }
            best = f;
        }
        if (best == null) throw new Stop("no_video");
        return best;
    }

    private static HttpURLConnection connect(URI uri, String agent, String referer) throws Exception {
        HttpURLConnection http = (HttpURLConnection) https(uri).toURL().openConnection();
        http.setInstanceFollowRedirects(false);
        http.setUseCaches(false);
        http.setConnectTimeout(10000);
        http.setReadTimeout(12000);
        http.setRequestProperty("Accept-Encoding", "identity");
        http.setRequestProperty("Connection", "close");
        http.setRequestProperty("User-Agent", agent);
        http.setRequestProperty("Referer", referer);
        return http;
    }

    private static int response(HttpURLConnection http) throws Exception {
        int code = http.getResponseCode();
        if (code == 401 || code == 402 || code == 403 || code == 407 || code == 451) throw new Stop("restricted");
        if (code != 200 && code != 206) throw new Stop("http_" + code);
        String encoding = http.getContentEncoding();
        if (encoding != null && !"identity".equalsIgnoreCase(encoding)) throw new Stop("encoded_body");
        return code;
    }

    private void sampleHls(URI playlist, String agent, String referer) throws Exception {
        HttpURLConnection http = connect(playlist, agent, referer);
        String manifest;
        try {
            if (response(http) != 200 || http.getContentLengthLong() > MAX_PLAYLIST) throw new Stop("playlist");
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            try (InputStream input = http.getInputStream()) {
                byte[] buffer = new byte[4096];
                while (text.size() < MAX_PLAYLIST) {
                    int n = input.read(buffer, 0, Math.min(buffer.length, MAX_PLAYLIST - text.size()));
                    if (n < 0) break;
                    text.write(buffer, 0, n);
                }
            }
            if (text.size() >= MAX_PLAYLIST) throw new Stop("playlist_limit");
            manifest = text.toString("UTF-8");
        } finally { http.disconnect(); }
        if (!manifest.startsWith("#EXTM3U") || !manifest.contains("#EXT-X-ENDLIST")
                || manifest.contains("#EXT-X-STREAM-INF") || manifest.contains("#EXT-X-BYTERANGE"))
            throw new Stop("unsupported_playlist");
        if (manifest.contains("#EXT-X-KEY") || manifest.contains("#EXT-X-SESSION-KEY"))
            throw new Stop("encrypted");
        URI init = null, segment = null;
        boolean next = false;
        for (String raw : manifest.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-MAP:")) {
                Matcher map = MAP.matcher(line);
                if (!map.matches()) throw new Stop("unsupported_init");
                init = https(playlist.resolve(map.group(1)));
            } else if (line.startsWith("#EXTINF:")) next = true;
            else if (next && !line.isEmpty() && !line.startsWith("#")) {
                segment = https(playlist.resolve(line));
                break;
            }
        }
        if (segment == null || segment.equals(init)) throw new Stop("missing_segment");
        if (init != null) read(init, agent, referer, true, 0);
        read(segment, agent, referer, false, 0);
    }

    /** The only complete object allowed is an HLS initialization header. */
    private void read(URI uri, String agent, String referer, boolean init, long known) throws Exception {
        int limit = init ? MAX_INIT : MAX_SAMPLE - count;
        if (!init && known > 0) limit = (int) Math.min(limit, known / 2);
        if (limit < 1) throw new Stop("too_small");
        HttpURLConnection http = connect(uri, agent, referer);
        http.setRequestProperty("Range", "bytes=0-" + (limit - 1));
        readBody(http, limit, init);
    }

    private void readBody(HttpURLConnection http, int limit, boolean init) throws Exception {
        try {
            int code = response(http);
            String contentType = String.valueOf(http.getContentType()).toLowerCase(Locale.ROOT);
            if (contentType.startsWith("text/") || contentType.startsWith("audio/")
                    || contentType.contains("json") || contentType.contains("mpegurl")) throw new Stop("not_video");
            long total = http.getContentLengthLong();
            if (code == 206) {
                Matcher range = RANGE.matcher(String.valueOf(http.getHeaderField("Content-Range")));
                if (!range.matches()) throw new Stop("invalid_range");
                long end = Long.parseLong(range.group(1));
                total = Long.parseLong(range.group(2));
                if (end >= total || end >= limit) throw new Stop("invalid_range");
                limit = (int) end + 1;
            } else if (!init) limit = Math.min(limit, 64 * 1024);
            if (total < 2) throw new Stop("unknown_length");
            if (init && total > limit) throw new Stop("init_limit");
            int wanted = (int) Math.min(limit, init ? total : total / 2);
            int end = count + wanted;
            InputStream input = http.getInputStream();
            try {
                while (count < end) {
                    int n = input.read(sample, count, end - count);
                    if (n <= 0) throw new Stop("short_body");
                    count += n;
                }
            } finally {
                http.disconnect();
                input.close();
            }
        } finally { http.disconnect(); }
    }

    /** Reject CENC signaling even if the extractor omitted its DRM flag. Do not attempt decryption. */
    private void rejectEncryptedContainer() throws Stop {
        for (int i = 4; i + 4 <= count; i++) {
            int tag = (sample[i] & 255) << 24 | (sample[i + 1] & 255) << 16
                    | (sample[i + 2] & 255) << 8 | (sample[i + 3] & 255);
            // pssh, senc, encv, enca
            if (tag == 0x70737368 || tag == 0x73656e63 || tag == 0x656e6376 || tag == 0x656e6361)
                throw new Stop("encrypted");
        }
    }

    private void decode() throws IOException {
        int length = Math.max(virtualSize, count);
        MediaDataSource memory = new MediaDataSource() {
            @Override public long getSize() { return length; }
            @Override public int readAt(long position, byte[] buffer, int offset, int size) {
                if (position < 0 || position >= length) return -1;
                int n = Math.min(size, length - (int) position);
                System.arraycopy(sample, (int) position, buffer, offset, n);
                return n;
            }
            @Override public void close() { }
        };
        MediaMetadataRetriever reader = new MediaMetadataRetriever();
        try {
            reader.setDataSource(memory);
            String w = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String h = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            if (w != null && h != null) {
                width = Integer.parseInt(w);
                height = Integer.parseInt(h);
            }
            Bitmap frame = android.os.Build.VERSION.SDK_INT >= 27
                    ? reader.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 144)
                    : reader.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame != null) {
                try { decoded = frame.getWidth() > 0 && frame.getHeight() > 0; }
                finally { frame.recycle(); }
            }
        } finally { reader.release(); }
    }
}
