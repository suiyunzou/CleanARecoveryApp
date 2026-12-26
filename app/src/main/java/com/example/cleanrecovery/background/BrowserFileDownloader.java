package com.example.cleanrecovery.background;

import android.webkit.CookieManager;
import com.example.cleanrecovery.download.DownloadProgressCallback;
import com.example.cleanrecovery.download.UniversalDownloadManager;
import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Map;

/** Downloads the selected browser resource as bytes, using its browser session and the platform network. */
public final class BrowserFileDownloader extends UniversalDownloadManager {
    private static final int MAX_REDIRECTS = 10;
    private volatile HttpURLConnection active;
    private String validator;
    interface Session {
        String getCookie(String url);
        void setCookie(String url, String value);
        void flush();
    }
    interface Connections { HttpURLConnection open(URL address) throws IOException; }
    private final Connections connections;
    private final Session cookies;

    public BrowserFileDownloader() {
        this(new Session() {
            @Override public String getCookie(String url) { return CookieManager.getInstance().getCookie(url); }
            @Override public void setCookie(String url, String value) { CookieManager.getInstance().setCookie(url, value); }
            @Override public void flush() { CookieManager.getInstance().flush(); }
        });
    }

    BrowserFileDownloader(Session session) {
        this(session, address -> (HttpURLConnection) address.openConnection());
    }
    BrowserFileDownloader(Session session, Connections connections) {
        this.cookies = session;
        this.connections = connections;
    }

    @Override public void download(String fileUrl, File outFile, Map<String, String> headers,
                                   DownloadProgressCallback callback) throws IOException {
        DownloadQueueManager.DownloadTask task = new DownloadQueueManager.DownloadTask(0, fileUrl, null,
                null, null, 0, headers, true);
        try {
            BrowserTransfer transfer = new BrowserTransfer(task, outFile, null);
            transfer.fetch(this, headers, callback);
            File saved = transfer.verifyAndPublish();
            if (callback != null) callback.onComplete(saved.getAbsolutePath());
        } catch (Exception failure) {
            if (callback != null) callback.onError("DOWNLOAD", failure.getMessage());
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("下载未完成", failure);
        }
    }

    HttpURLConnection connect(String url, Map<String, String> headers, long offset, String etag) throws IOException {
        validator = etag;
        return openConnection(url, headers, offset);
    }

    @Override public void cancel() {
        super.cancel();
        HttpURLConnection connection = active;
        if (connection != null) connection.disconnect();
    }

    @Override protected HttpURLConnection openConnection(String fileUrl, Map<String, String> headers, long resumeLen)
            throws IOException {
        URL current = new URL(fileUrl);
        boolean forwardAuthorization = true;
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            if (isCancelled()) throw new IOException("download cancelled");
            if (!"http".equals(current.getProtocol()) && !"https".equals(current.getProtocol()))
                throw new IOException("Only HTTP(S) browser downloads are supported");
            HttpURLConnection connection = connections.open(current);
            active = connection;
            boolean keep = false;
            try {
                connection.setConnectTimeout(connectTimeout);
                connection.setReadTimeout(readTimeout);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestMethod("GET");
                if (headers != null) for (Map.Entry<String, String> header : headers.entrySet()) {
                    String name = header.getKey(), value = header.getValue();
                    if (name == null || value == null || "Cookie".equalsIgnoreCase(name)
                            || "Cookie2".equalsIgnoreCase(name) || "Host".equalsIgnoreCase(name)
                            || "Range".equalsIgnoreCase(name) || "If-Range".equalsIgnoreCase(name) || "Content-Length".equalsIgnoreCase(name)
                            || (!forwardAuthorization && "Authorization".equalsIgnoreCase(name))) continue;
                    connection.setRequestProperty(name, value);
                }
                connection.setRequestProperty("Accept-Encoding", "identity");
                if (resumeLen > 0) {
                    connection.setRequestProperty("Range", "bytes=" + resumeLen + "-");
                    connection.setRequestProperty("If-Range", validator);
                }
                String cookie = cookies.getCookie(current.toString());
                if (cookie != null && !cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
                int status = connection.getResponseCode();
                boolean changedCookies = false;
                for (Map.Entry<String, List<String>> header : connection.getHeaderFields().entrySet()) {
                    if (!"Set-Cookie".equalsIgnoreCase(header.getKey())) continue;
                    for (String value : header.getValue()) cookies.setCookie(current.toString(), value);
                    changedCookies = true;
                }
                if (changedCookies) cookies.flush();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.isEmpty()) throw new IOException("Redirect has no Location");
                    if (redirects == MAX_REDIRECTS) throw new IOException("Too many redirects");
                    URL next = new URL(current, location);
                    if (!sameOrigin(current, next)) forwardAuthorization = false;
                    current = next;
                } else {
                    keep = true;
                    return connection;
                }
            } finally {
                if (!keep) connection.disconnect();
            }
        }
        throw new IOException("Too many redirects");
    }

    private boolean sameOrigin(URL first, URL second) {
        int firstPort = first.getPort() < 0 ? first.getDefaultPort() : first.getPort();
        int secondPort = second.getPort() < 0 ? second.getDefaultPort() : second.getPort();
        return first.getProtocol().equalsIgnoreCase(second.getProtocol())
                && first.getHost().equalsIgnoreCase(second.getHost()) && firstPort == secondPort;
    }
}
