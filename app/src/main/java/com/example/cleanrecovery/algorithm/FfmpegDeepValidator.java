package com.example.cleanrecovery.algorithm;

/** Legacy API name. This probe reads Android container metadata only. */
public final class FfmpegDeepValidator {
    private FfmpegDeepValidator() {}

    /** No native decoder is bundled by this module. */
    @Deprecated public static boolean ensureLibrariesLoaded() {
        return false;
    }

    public static ProbeResult probe(String filePath) {
        if (filePath == null || filePath.isEmpty()) {
            return new ProbeResult(false, 0, 0, 0, "empty_path");
        }
        java.io.File file = new java.io.File(filePath);
        if (!file.isFile() || !file.canRead()) {
            return new ProbeResult(false, 0, 0, 0, "not_readable");
        }
        long len = file.length();
        // Reject anything under 512 bytes — too small to be a valid
        // video/audio container with codec data.
        if (len < 512L) {
            return new ProbeResult(false, 0, 0, 0, "too_small");
        }
        android.media.MediaMetadataRetriever retriever = new android.media.MediaMetadataRetriever();
        try {
            retriever.setDataSource(filePath);
            String hasVideo = retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO);
            String hasAudio = retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO);
            long durationMs = parseLong(retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_DURATION));
            int width = parseInt(retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int height = parseInt(retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            boolean isVideo = "yes".equalsIgnoreCase(hasVideo);
            if (durationMs > 0 && isVideo && width > 0 && height > 0) {
                return new ProbeResult(true, 1, width, height, "ANDROID_VIDEO_METADATA");
            }
            if (durationMs > 0 && "yes".equalsIgnoreCase(hasAudio) && !isVideo) {
                return new ProbeResult(true, 1, 0, 0, "ANDROID_AUDIO_METADATA");
            }
            return new ProbeResult(false, 0, 0, 0, "missing_media_track");
        } catch (RuntimeException e) {
            return new ProbeResult(false, 0, 0, 0, "fallback_undecodable");
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static long parseLong(String value) {
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static int parseInt(String value) {
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ── result type ──────────────────────────────────────────────────

    public static final class ProbeResult {
        public final boolean valid;
        public final int streamCount;
        public final int width;
        public final int height;
        public final String detail;

        public ProbeResult(boolean valid, int streamCount, int width, int height, String detail) {
            this.valid = valid;
            this.streamCount = streamCount;
            this.width = width;
            this.height = height;
            this.detail = detail;
        }
    }
}
