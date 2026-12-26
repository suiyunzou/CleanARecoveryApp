package com.example.cleanrecovery.ui.activity;

import android.app.Activity;
import android.content.Intent;
import android.os.SystemClock;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashMap;
import java.util.UUID;

/**
 * One explicit download attempt may visit a browser tab and return one candidate URL.
 * Intents only carry a one-use reference. No browser state, headers or login data cross
 * this boundary. Process death expires the handoff without changing any download job.
 */
public final class BrowserDownloadBridge {
    private static final String KEY = "com.example.cleanrecovery.media.handoff";
    private static final long MAX_AGE_MS = 30 * 60_000L;
    private static final int LIMIT = 20;
    private static final LinkedHashMap<String, Transfer> PENDING = new LinkedHashMap<>();

    private BrowserDownloadBridge() {}

    private abstract static class Transfer {
        final long started;
        Transfer(long started) { this.started = started; }
        final boolean expired() { return SystemClock.elapsedRealtime() - started >= MAX_AGE_MS; }
    }

    public static final class Request extends Transfer {
        public final String url;
        private final String operation, jobId;
        private boolean returned;
        private Request(String operation, String jobId, String url) {
            super(SystemClock.elapsedRealtime());
            this.operation = operation;
            this.jobId = jobId;
            this.url = url;
        }
    }

    public static final class Candidate extends Transfer {
        public final String operation, jobId, url;
        private Candidate(Request request, String url) {
            super(request.started);
            operation = request.operation;
            jobId = request.jobId;
            this.url = url;
        }
    }

    static boolean validAddress(String url) {
        if (url == null || url.length() > 8192 || url.indexOf('\\') >= 0) return false;
        try {
            URI parsed = new URI(url);
            String scheme = parsed.getScheme();
            return ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme))
                    && parsed.getHost() != null && parsed.getRawUserInfo() == null
                    && parsed.getPort() != 0 && parsed.getPort() <= 65535;
        } catch (URISyntaxException invalid) {
            return false;
        }
    }

    public static boolean openBrowser(Activity activity, String operation, String jobId, String url) {
        if (operation == null || operation.isEmpty() || jobId == null || jobId.isEmpty()
                || !validAddress(url)) return false;
        return send(activity, BrowserActivity.class, new Request(operation, jobId, url));
    }

    public static Request takeRequest(Intent intent) {
        return take(intent, Request.class);
    }

    public static boolean returnCandidate(Activity activity, Request request, String url, boolean incognito) {
        if (incognito || request == null || !validAddress(url)) return false;
        synchronized (request) {
            if (request.returned || request.expired()) return false;
            request.returned = send(activity, UniversalDownloadActivity.class, new Candidate(request, url));
            return request.returned;
        }
    }

    public static Candidate takeCandidate(Intent intent) {
        return take(intent, Candidate.class);
    }

    private static boolean send(Activity activity, Class<? extends Activity> destination, Transfer value) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return false;
        String id = UUID.randomUUID().toString();
        synchronized (PENDING) {
            PENDING.values().removeIf(Transfer::expired);
            while (PENDING.size() >= LIMIT) PENDING.remove(PENDING.keySet().iterator().next());
            PENDING.put(id, value);
        }
        try {
            activity.startActivity(new Intent(activity, destination).putExtra(KEY, id)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            return true;
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            synchronized (PENDING) { PENDING.remove(id); }
            return false;
        }
    }

    private static <T extends Transfer> T take(Intent intent, Class<T> type) {
        if (intent == null) return null;
        String id = intent.getStringExtra(KEY);
        if (id == null) return null;
        synchronized (PENDING) {
            Transfer transfer = PENDING.get(id);
            if (!type.isInstance(transfer)) return null;
            PENDING.remove(id);
            return transfer.expired() ? null : type.cast(transfer);
        }
    }
}
