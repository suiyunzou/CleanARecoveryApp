package com.example.cleanrecovery.algorithm;

import com.example.cleanrecovery.scan.CacheProfilePathWalker;
import com.example.cleanrecovery.R;
import com.example.cleanrecovery.recovery.RecoveryType;
import com.example.cleanrecovery.experiment.RecoveryCandidate;
import com.example.cleanrecovery.experiment.cache.CacheProfileScanner;

import com.example.cleanrecovery.experiment.cache.CacheProfile;
import com.example.cleanrecovery.experiment.cache.CacheProfileRegistry;
import com.example.cleanrecovery.experiment.jpeg.JpegBlobCarver;
import com.example.cleanrecovery.experiment.jpeg.JpegCarveLimits;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Locale;

public final class CacheProfileAlgorithm implements RecoveryAlgorithm {
    public static final String ID = "oem_cache_profiles";

    private final CacheProfileScanner cacheScanner = new CacheProfileScanner();
    private final JpegBlobCarver carver = new JpegBlobCarver();

    @Override
    public String id() {
        return ID;
    }

    @Override
    public int displayNameResId() {
        return R.string.alg_oem_cache_profiles;
    }

    @Override
    public RecoveryType[] supportedTypes() {
        return new RecoveryType[] {RecoveryType.IMAGE};
    }

    @Override
    public AlgorithmAvailability availability(AlgorithmContext context) {
        return AlgorithmAvailability.runnable();
    }

    @Override
    public void scan(AlgorithmContext context, AlgorithmCallback callback) {
        final CacheProfilePathWalker walker = new CacheProfilePathWalker();
        walker.walk(new CacheProfilePathWalker.Callback() {
            @Override
            public boolean isCancelled() {
                return callback.isCancelled();
            }

            @Override
            public void onProfileFile(File file, int scannedSoFar) {
                scanFile(file, callback);
                callback.onProgress(scannedSoFar, file.getAbsolutePath());
            }
        });
    }

    /** The regular walk is already restricted to recognised profiles. Do not start a second tree walk. */
    void scanFile(File file, AlgorithmCallback callback) {
        try {
            if (callback.isCancelled() || !file.isFile() || !file.canRead()
                    || file.length() < 4 || file.length() > JpegCarveLimits.MAX_CONTAINER_BYTES
                    || !file.getCanonicalFile().equals(file.getAbsoluteFile())) return;
            CacheProfile profile = CacheProfileRegistry.matchPath(file.getAbsolutePath());
            if (profile == null || !hasCacheEvidence(profile, file)) return;
            boolean blob = "jpeg_blob_carver".equals(profile.parserId);
            List<RecoveryCandidate> direct = blob ? java.util.Collections.emptyList() : cacheScanner.scanFile(file, null);
            if (callback.isCancelled()) return;
            RecoveryCandidate whole = direct.isEmpty() ? null : direct.get(0);
            if (whole != null && !"image/jpeg".equals(whole.mimeDetected)) {
                callback.onCandidate(whole);
                return;
            }
            // A .thumbdata store can contain multiple frames, including one at offset zero.
            // Never return the entire opaque store merely because a signature matched its prefix.
            if (!blob && whole == null && !mayContainImages(file.getName())) return;
            carver.carve(file, new JpegBlobCarver.Progress() {
                @Override public boolean isCancelled() { return callback.isCancelled(); }
                @Override public void onLimitReached() {
                    callback.onAlgorithmEvent(AlgorithmEvent.partial(ID));
                }
                @Override public void onCandidateFound(RecoveryCandidate candidate) {
                    if (whole != null && candidate.extractionOffsetStart == 0
                            && candidate.byteLength == whole.byteLength && candidate.sha256.equals(whole.sha256)) {
                        callback.onCandidate(whole);
                    } else {
                        callback.onCandidate(candidate);
                    }
                }
            });
        } catch (IOException | SecurityException unavailable) {
            // A concurrent cache update or permission change affects only this file.
        }
    }

    private static boolean hasCacheEvidence(CacheProfile profile, File file) {
        String path = file.getAbsolutePath().replace('\\', '/').toLowerCase(Locale.ROOT);
        // Android/media and lock-screen wallpaper directories also hold ordinary public files.
        if (path.contains("/magazineunlock/")) return false;
        if ("android_media_public".equals(profile.profileId)) {
            return path.contains("/.cache/") || path.contains("/.thumbnails/");
        }
        // Prefix-based blob profiles also match names such as imgcache_vacation.jpg.
        return !"jpeg_blob_carver".equals(profile.parserId)
                || !JpegKnownBlobCarverAlgorithm.isStandaloneName(file.getName());
    }

    private static boolean mayContainImages(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return !JpegKnownBlobCarverAlgorithm.isStandaloneName(name)
                || lower.endsWith(".jpg") || lower.endsWith(".jpeg");
    }
}
