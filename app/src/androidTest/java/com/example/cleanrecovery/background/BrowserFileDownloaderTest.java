package com.example.cleanrecovery.background;

import static org.junit.Assert.*;

import android.app.Instrumentation;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.example.cleanrecovery.download.UniversalDownloadManager;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public class BrowserFileDownloaderTest {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private File directory;
    private final Map<String, String> sessions = new HashMap<>();
    private final BrowserFileDownloader.Session cookies = new BrowserFileDownloader.Session() {
        @Override public String getCookie(String url) { return sessions.get(URI.create(url).getAuthority()); }
        @Override public void setCookie(String url, String value) {
            sessions.put(URI.create(url).getAuthority(), value.split(";", 2)[0]);
        }
        @Override public void flush() {}
    };

    private BrowserFileDownloader fixtureClient() {
        return new BrowserFileDownloader(cookies, url -> {
            if (!"127.0.0.1".equals(url.getHost()) || !"http".equals(url.getProtocol()) || url.getPort() <= 0)
                throw new IOException("Local test server required");
            return (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        });
    }

    @Before public void setup() {
        directory = new File(instrumentation.getTargetContext().getCacheDir(), "download-" + UUID.randomUUID());
        assertTrue(directory.mkdir());
    }

    @After public void cleanup() {
        if (directory == null || !directory.isDirectory()) return;
        File[] files = directory.listFiles();
        assertNotNull(files);
        for (File file : files) assertTrue("Remove only this test's downloaded file", file.delete());
        assertTrue(directory.delete());
    }

    @Test public void redirectsUseTargetCookiesAndKeepTheHlsManifestAsRawBytes() throws Exception {
        byte[] manifest = "#EXTM3U\n#EXTINF:4,\nsegment-that-must-not-be-fetched.ts\n#EXT-X-ENDLIST\n".getBytes(StandardCharsets.UTF_8);
        Map<String, String> headers = requestHeaders();
        headers.put("Cookie", "browser_session=stale-captured-cookie");
        headers.put("Accept-Encoding", "gzip");
        try (HttpFixture other = new HttpFixture(request -> {
            assertEquals("/final.m3u8", request.target);
            return new Response(200, manifest).header("Content-Type", "application/vnd.apple.mpegurl");
        }); HttpFixture site = new HttpFixture(request -> {
            if (request.target.equals("/start.m3u8"))
                return new Response(302, new byte[0]).header("Location", "/next.m3u8")
                        .header("Set-Cookie", "browser_session=updated; Path=/");
            if (request.target.equals("/next.m3u8"))
                return new Response(307, new byte[0]).header("Location", other.url("/final.m3u8"));
            throw new AssertionError("Unexpected request: " + request.target);
        })) {
            cookies.setCookie(site.url("/"), "browser_session=source");
            cookies.setCookie(other.url("/"), "browser_session=target");
            File output = new File(directory, "selected.m3u8");
            fixtureClient().download(site.url("/start.m3u8"), output, headers, null);
            assertArrayEquals("The selected manifest must retain its original content", manifest, read(output));
            List<Request> all = new ArrayList<>(site.requests);
            all.addAll(other.requests);
            assertEquals(3, all.size());
            assertEquals("browser_session=source", all.get(0).header("Cookie"));
            assertEquals("browser_session=updated", all.get(1).header("Cookie"));
            assertEquals("browser_session=target", all.get(2).header("Cookie"));
            assertEquals("Bearer fixture-only", all.get(0).header("Authorization"));
            assertEquals("Bearer fixture-only", all.get(1).header("Authorization"));
            assertNull("Do not forward credentials to the redirect's other origin", all.get(2).header("Authorization"));
            for (Request request : all) {
                assertEquals("BrowserFixture/1.0", request.header("User-Agent"));
                assertEquals("https://page.example.test/watch", request.header("Referer"));
                assertEquals("identity", request.header("Accept-Encoding"));
            }
            assertEquals("Set-Cookie is returned to the browser's session", "browser_session=updated", cookies.getCookie(site.url("/")));
        }
    }

    @Test public void dashManifestLeavesUnverifiablePartIntactAndFetchesOnlyRawBytes() throws Exception {
        byte[] manifest = "<MPD><Period><SegmentURL media=\"do-not-fetch.m4s\"/></Period></MPD>".getBytes(StandardCharsets.UTF_8);
        int offset = 19;
        try (HttpFixture site = new HttpFixture(request -> {
            assertEquals("/movie.mpd", request.target);
            assertNull(request.header("Range"));
            assertEquals("browser_session=dash", request.header("Cookie"));
            return new Response(200, manifest)
                    .header("Content-Type", "application/dash+xml");
        })) {
            File output = new File(directory, "movie.mpd");
            File part = new File(output.getAbsolutePath() + UniversalDownloadManager.PART_SUFFIX);
            try (FileOutputStream stream = new FileOutputStream(part)) { stream.write(manifest, 0, offset); }
            cookies.setCookie(site.url("/"), "browser_session=dash");
            fixtureClient().download(site.url("/movie.mpd"), output, requestHeaders(), null);
            assertArrayEquals(manifest, read(output));
            assertArrayEquals(Arrays.copyOf(manifest, offset), read(part));
            assertEquals("Only the selected raw resource is requested", 1, site.requests.size());
        }
    }

    @Test public void dashManifestUsesVerifiedRangeWithoutFetchingItsSegments() throws Exception {
        byte[] bytes = "<MPD><Period><SegmentURL media=\"not-requested\"/></Period></MPD>".getBytes(StandardCharsets.UTF_8);
        int offset = 18;
        String etag = "\"strong-1\"";
        try (HttpFixture site = new HttpFixture(request -> {
            assertEquals("/movie.mpd", request.target);
            assertEquals("bytes=" + offset + "-", request.header("Range"));
            assertEquals(etag, request.header("If-Range"));
            return new Response(206, Arrays.copyOfRange(bytes, offset, bytes.length))
                    .header("ETag", etag)
                    .header("Content-Range", "bytes " + offset + "-" + (bytes.length - 1) + "/" + bytes.length);
        })) {
            String url = site.url("/movie.mpd");
            File output = new File(directory, "video.mpd");
            DownloadQueueManager.DownloadTask task = new DownloadQueueManager.DownloadTask(
                    8, url, null, null, null, 1, requestHeaders(), true);
            File part = new BrowserTransfer(task, output, null).fresh();
            try (FileOutputStream stream = new FileOutputStream(part)) { stream.write(bytes, 0, offset); stream.getFD().sync(); }
            task.checkpoint = new org.json.JSONObject(task.checkpoint).put("etag", etag).put("expected", bytes.length)
                    .put("synced", offset).put("prefixHash", IntegrityVerifier.computeSha256(part))
                    .put("resource", BrowserTransfer.resource(new java.net.URL(url))).toString();
            BrowserTransfer resumed = new BrowserTransfer(task, output, null);
            resumed.fetch(fixtureClient(), task.requestHeaders, null);
            assertArrayEquals(bytes, read(resumed.verifyAndPublish()));
            assertFalse(part.exists());
            assertEquals(1, site.requests.size());
        }
    }

    @Test public void equalLengthLocalEditCannotReuseAValidRemoteVersion() throws Exception {
        byte[] bytes = "abc+real".getBytes(StandardCharsets.UTF_8);
        try (HttpFixture site = new HttpFixture(request -> {
            assertNull(request.header("Range"));
            return new Response(200, bytes).header("ETag", "\"same-remote\"");
        })) {
            String url = site.url("/asset.bin");
            File output = new File(directory, "asset.bin");
            DownloadQueueManager.DownloadTask task = new DownloadQueueManager.DownloadTask(
                    12, url, null, null, null, 1, requestHeaders(), true);
            File part = new BrowserTransfer(task, output, null).fresh();
            try (FileOutputStream stream = new FileOutputStream(part)) { stream.write(bytes, 0, 3); stream.getFD().sync(); }
            task.checkpoint = new org.json.JSONObject(task.checkpoint).put("etag", "\"same-remote\"")
                    .put("expected", bytes.length).put("synced", 3).put("prefixHash", IntegrityVerifier.computeSha256(part))
                    .put("resource", BrowserTransfer.resource(new java.net.URL(url))).toString();
            byte[] altered = {9, 8, 7};
            try (FileOutputStream stream = new FileOutputStream(part)) { stream.write(altered); }
            BrowserTransfer resumed = new BrowserTransfer(task, output, null);
            resumed.fetch(fixtureClient(), task.requestHeaders, null);
            assertArrayEquals(bytes, read(resumed.verifyAndPublish()));
            assertArrayEquals(altered, read(part));
        }
    }

    @Test public void onlySameStrongVersionAndCompleteRangeCanAppend() {
        String old = "\"version-a\"", other = "\"version-b\"";
        String range = "bytes 10-19/20";
        assertTrue(BrowserTransfer.canAppend(10, 20, old, 206, old, range, 10));
        assertFalse(BrowserTransfer.canAppend(10, 20, old, 206, other, range, 10));
        assertFalse(BrowserTransfer.canAppend(10, 20, old, 200, old, range, 10));
        assertFalse(BrowserTransfer.canAppend(10, 20, old, 206, old, "bytes 11-19/20", 9));
        assertFalse(BrowserTransfer.canAppend(10, 20, "W/" + old, 206, "W/" + old, range, 10));
    }

    private Map<String, String> requestHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", "BrowserFixture/1.0");
        headers.put("Referer", "https://page.example.test/watch");
        headers.put("Authorization", "Bearer fixture-only");
        return headers;
    }

    private byte[] read(File file) throws IOException {
        try (InputStream input = new FileInputStream(file); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096]; int count;
            while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
            return output.toByteArray();
        }
    }

    private interface Handler { Response respond(Request request) throws Exception; }

    private static class Request {
        final String target;
        final Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Request(BufferedReader input) throws IOException {
            String first = input.readLine();
            if (first == null) throw new EOFException("Missing HTTP request line");
            assertTrue(first.startsWith("GET "));
            target = first.split(" ", 3)[1];
            String line;
            while ((line = input.readLine()) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                headers.put(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
            }
        }
        String header(String name) { return headers.get(name); }
    }

    private static class Response {
        final int status; final byte[] body;
        final Map<String, String> headers = new LinkedHashMap<>();
        Response(int status, byte[] body) { this.status = status; this.body = body; }
        Response header(String key, String value) { headers.put(key, value); return this; }
    }

    private static class HttpFixture implements AutoCloseable {
        final ServerSocket server;
        final List<Request> requests = new CopyOnWriteArrayList<>();
        final Thread thread;
        volatile Throwable failure;
        HttpFixture(Handler handler) throws IOException {
            server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> {
                while (!server.isClosed()) try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    Request request = new Request(new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)));
                    requests.add(request);
                    Response response = handler.respond(request);
                    StringBuilder head = new StringBuilder("HTTP/1.1 " + response.status + " Fixture\r\n");
                    head.append("Content-Length: ").append(response.body.length).append("\r\nConnection: close\r\n");
                    for (Map.Entry<String, String> entry : response.headers.entrySet())
                        head.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
                    socket.getOutputStream().write(head.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().write(response.body);
                    socket.getOutputStream().flush();
                } catch (Throwable error) { if (!server.isClosed()) { failure = error; return; } }
            }, "browser-file-download-fixture");
            thread.start();
        }
        String url(String path) { return "http://127.0.0.1:" + server.getLocalPort() + path; }
        @Override public void close() throws Exception {
            server.close(); thread.join(6000);
            assertFalse("HTTP fixture must finish", thread.isAlive());
            if (failure != null) throw new AssertionError("HTTP fixture failed", failure);
        }
    }
}
