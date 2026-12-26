package com.example.cleanrecovery.algorithm;

import com.example.cleanrecovery.experiment.jpeg.JpegBlobCarver;

import com.example.cleanrecovery.recovery.RecoveryScanner;
import com.example.cleanrecovery.scan.ScanLimits;
import com.example.cleanrecovery.experiment.CandidateSourceKind;
import com.example.cleanrecovery.experiment.RecoveryCandidate;

import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Walks accessible shared storage and probes unknown or extensionless files.
 */
final class SignatureSnifferSupport {
    private final Set<String> visitedDirectories = new HashSet<>();

    int walkAndProbe(
            File root,
            AlgorithmContext context,
            AlgorithmCallback callback,
            FileFilter filter
    ) {
        visitedDirectories.clear();
        final int[] processed = {0};
        final int[] probed = {0};
        walkDirectory(root, context, callback, filter, processed, probed);
        return processed[0];
    }

    private void walkDirectory(
            File directory,
            AlgorithmContext context,
            AlgorithmCallback callback,
            FileFilter filter,
            int[] processed,
            int[] probed
    ) {
        if (callback.isCancelled() || directory == null || !directory.exists() || !directory.canRead()) {
            return;
        }
        String canonicalPath = canonicalPathOf(directory);
        if (!visitedDirectories.add(canonicalPath)) {
            return;
        }
        if (RecoveryScanner.isOutputDirectoryName(directory.getName())) {
            return;
        }

        File[] children = listChildren(directory);
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (callback.isCancelled()) {
                return;
            }
            if (child.isDirectory()) {
                walkDirectory(child, context, callback, filter, processed, probed);
            } else {
                processed[0]++;
                if (processed[0] % 25 == 0) {
                    callback.onProgress(processed[0], child.getAbsolutePath());
                }
                if (!filter.shouldProbe(child)) {
                    continue;
                }
                if (probed[0] >= ScanLimits.SIGNATURE_MAX_UNKNOWN_FILES) {
                    return;
                }
                probed[0]++;
                probeAndEmit(child, context, callback);
            }
        }
    }

    private void probeAndEmit(File file, AlgorithmContext context, AlgorithmCallback callback) {
        try {
            String path = file.getAbsolutePath();
            if (!AccessibleSignatureSnifferAlgorithm.hasRecoveryEvidence(path)
                    || !file.getAbsoluteFile().equals(file.getCanonicalFile())) return;
            FileSignatureProbe.ProbeResult result = FileSignatureProbe.probe(file);
            if (result == null || (context.type != null && result.type != context.type)) {
                return;
            }
            boolean lost = isLostDirPath(path);
            String id = lost ? LostDirOrphanSnifferAlgorithm.ID : AccessibleSignatureSnifferAlgorithm.ID;
            RecoveryCandidate.Builder candidate = new RecoveryCandidate.Builder()
                    .candidateId(file.getAbsolutePath())
                    .sourceKind(CandidateSourceKind.ACCESSIBLE_SIGNATURE_MATCH)
                    .sourceUriOrPath(file.getAbsolutePath())
                    .extractionMethod(id)
                    .byteLength(file.length())
                    .mimeDetected(result.mimeDetected);
            if ("image/jpeg".equals(result.mimeDetected)) {
                // A leading FF D8 FF alone tells us nothing about the usable extent.
                java.util.List<RecoveryCandidate> hits = new JpegBlobCarver().carve(file, new JpegBlobCarver.Progress() {
                    @Override public void onCandidateFound(RecoveryCandidate hit) {
                        // Only the complete file range is eligible for this source kind.
                    }
                    @Override public boolean isCancelled() { return callback.isCancelled(); }
                    @Override public void onLimitReached() { callback.onAlgorithmEvent(AlgorithmEvent.partial(id)); }
                });
                if (hits.size() != 1) return;
                RecoveryCandidate image = hits.get(0);
                if (image.extractionOffsetStart != 0 || image.byteLength != file.length()) return;
                candidate.sha256(image.sha256).decodeStatus(image.decodeStatus)
                        .width(image.width).height(image.height);
            }
            if (!callback.isCancelled()) callback.onCandidate(candidate.build());
        } catch (IOException | SecurityException ignored) {
            // Skip unreadable files.
        }
    }

    static boolean isExtensionless(File file) {
        String name = file.getName();
        int index = name.lastIndexOf('.');
        return index < 0 || index == name.length() - 1;
    }

    static boolean isLostDirPath(String path) {
        return path.replace('\\', '/').toUpperCase(Locale.US).contains("/LOST.DIR/");
    }

    private static String canonicalPathOf(File directory) {
        try {
            return directory.getCanonicalPath();
        } catch (IOException exception) {
            return directory.getAbsolutePath();
        }
    }

    private static File[] listChildren(File directory) {
        try {
            return directory.listFiles();
        } catch (SecurityException ignored) {
            return null;
        }
    }

    interface FileFilter {
        boolean shouldProbe(File file);
    }
}
