package com.example.cleanrecovery.algorithm;

import android.os.Build;

import com.example.cleanrecovery.R;
import com.example.cleanrecovery.recovery.RecoveryType;
import com.example.cleanrecovery.scan.ScanDiagnostics;
import com.example.cleanrecovery.experiment.CandidateSourceKind;
import com.example.cleanrecovery.experiment.RecoveryCandidate;

import java.io.File;
import java.util.Locale;

/** Android metadata inspection. The ID is retained for persisted algorithm histories. */
public final class DeepValidationAlgorithm implements RecoveryAlgorithm {
    public static final String ID = "ffmpeg_deep_validation";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public int displayNameResId() {
        return R.string.core_recovery_mediaMetadata;
    }

    @Override
    public RecoveryType[] supportedTypes() {
        return new RecoveryType[] {RecoveryType.VIDEO, RecoveryType.AUDIO};
    }

    @Override
    public AlgorithmAvailability availability(AlgorithmContext context) {
        return AlgorithmAvailability.runnable();
    }

    @Override
    public void scan(AlgorithmContext context, AlgorithmCallback callback) {
        java.io.File root = android.os.Environment.getExternalStorageDirectory();
        final int[] processed = {0};
        final java.util.Set<String> seen = new java.util.HashSet<>();
        walkAndValidate(root, context, callback, processed, seen);
        callback.onProgress(processed[0], "");
    }

    private void walkAndValidate(
            java.io.File dir, AlgorithmContext context,
            AlgorithmCallback callback, int[] processed,
            java.util.Set<String> seen) {
        if (callback.isCancelled() || dir == null || !dir.exists() || !dir.canRead()) return;
        String canon = canonical(dir);
        if (com.example.cleanrecovery.recovery.RecoveryScanner.isOutputDirectoryName(dir.getName())
                || !seen.add(canon)) return;
        java.io.File[] children = dir.listFiles();
        if (children == null) return;
        for (java.io.File child : children) {
            if (callback.isCancelled()) return;
            if (child.isDirectory()) {
                walkAndValidate(child, context, callback, processed, seen);
            } else {
                if (!isMediaFile(child.getName())) continue;
                processed[0]++;
                if (processed[0] % 10 == 0) {
                    callback.onProgress(processed[0], child.getAbsolutePath());
                }
                FfmpegDeepValidator.ProbeResult r = FfmpegDeepValidator.probe(
                        child.getAbsolutePath());
                if (!r.valid) continue;
                RecoveryType actual = r.width > 0 ? RecoveryType.VIDEO : RecoveryType.AUDIO;
                if (context.type != null && context.type != actual) continue;
                RecoveryCandidate c = new RecoveryCandidate.Builder()
                        .candidateId(child.getAbsolutePath())
                        .sourceKind(CandidateSourceKind.VISIBLE_SHARED_FILE)
                        .sourceUriOrPath(child.getAbsolutePath())
                        .extractionMethod("android_media_metadata")
                        .byteLength(child.length())
                        .mimeDetected(actual == RecoveryType.VIDEO ? "video/*" : "audio/*")
                        .decodeStatus(r.detail)
                        .width(r.width)
                        .height(r.height)
                        .build();
                callback.onCandidate(c);
            }
        }
    }

    private static boolean isMediaFile(String name) {
        String n = name.toLowerCase(java.util.Locale.US);
        return n.endsWith(".mp4") || n.endsWith(".mkv") || n.endsWith(".ts")
                || n.endsWith(".3gp") || n.endsWith(".mov") || n.endsWith(".avi")
                || n.endsWith(".mp3") || n.endsWith(".flac") || n.endsWith(".wav")
                || n.endsWith(".ogg") || n.endsWith(".m4a") || n.endsWith(".aac")
                || n.endsWith(".amr");
    }

    private static String canonical(java.io.File f) {
        try { return f.getCanonicalPath(); } catch (Exception e) { return f.getAbsolutePath(); }
    }

    /** Validate metadata against the requested track type without claiming a full decode. */
    public static RecoveryCandidate validate(RecoveryCandidate candidate) {
        if (candidate == null) return null;
        String path = candidate.sourceUriOrPath;
        if (path == null || path.isEmpty()) return candidate;

        String mime = candidate.mimeDetected;
        if (mime == null) mime = "";
        String ml = mime.toLowerCase(Locale.US);

        // Only deep-validate video and audio — images already get
        // BitmapFactory bounds-check in the file-tree scan.
        if (!ml.startsWith("video/") && !ml.startsWith("audio/")) {
            return candidate;
        }

        if (path.startsWith("content://")) {
            return candidate;
        }

        File file = new File(path);
        if (!file.isFile() || !file.canRead()) return candidate;

        FfmpegDeepValidator.ProbeResult result = FfmpegDeepValidator.probe(path);
        if (!result.valid || ml.startsWith("video/") != (result.width > 0)) return null;

        // Enrich with real dimensions when available
        if (result.width > 0 && result.height > 0
                && candidate.width <= 0 && candidate.height <= 0) {
            return new RecoveryCandidate.Builder()
                    .candidateId(candidate.candidateId)
                    .sourceKind(candidate.sourceKind)
                    .sourceUriOrPath(candidate.sourceUriOrPath)
                    .extractionMethod(candidate.extractionMethod + "+android_media_metadata")
                    .originalContainer(candidate.originalContainer)
                    .byteLength(candidate.byteLength)
                    .sha256(candidate.sha256)
                    .mimeDetected(candidate.mimeDetected)
                    .decodeStatus(result.detail)
                    .width(result.width)
                    .height(result.height)
                    .label(candidate.label)
                    .build();
        }

        return candidate;
    }
}
