package com.example.cleanrecovery.experiment.jpeg;

import com.example.cleanrecovery.experiment.CandidateLabel;
import com.example.cleanrecovery.experiment.CandidateSourceKind;
import com.example.cleanrecovery.experiment.RecoveryCandidate;

import java.io.File;
import java.io.RandomAccessFile;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class JpegBlobCarver {
    public interface Progress {
        void onCandidateFound(RecoveryCandidate candidate);
        boolean isCancelled();
        default void onLimitReached() {}
    }

    public List<RecoveryCandidate> carve(File containerFile, Progress progress) throws IOException {
        if (!containerFile.isFile()) throw new IOException("container_unavailable");
        long size = containerFile.length();
        long modified = containerFile.lastModified();
        if (size > JpegCarveLimits.MAX_CONTAINER_BYTES) throw new IOException("container_exceeds_limit");
        try (RandomAccessFile file = new RandomAccessFile(containerFile, "r")) {
            JpegStreamReader reader = new JpegStreamReader(file, null, size, progress);
            List<RecoveryCandidate> results = collect(containerFile.getAbsolutePath(), reader, progress);
            if (file.length() != size || containerFile.lastModified() != modified
                    || containerFile.length() != size) throw new IOException("container_changed");
            return deliver(results, progress);
        }
    }

    public List<RecoveryCandidate> carveBytes(String containerLabel, byte[] data, Progress progress) {
        if (data == null || data.length > JpegCarveLimits.MAX_CONTAINER_BYTES) return new ArrayList<>();
        try {
            JpegStreamReader reader = new JpegStreamReader(null, data, data.length, progress);
            return deliver(collect(containerLabel, reader, progress), progress);
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static List<RecoveryCandidate> collect(String label, JpegStreamReader reader, Progress progress)
            throws IOException {
        long started = System.nanoTime();
        ArrayList<RecoveryCandidate> found = new ArrayList<>();
        HashSet<String> digests = new HashSet<>();
        while (found.size() < JpegCarveLimits.MAX_CANDIDATES_PER_CONTAINER && reader.nextImage()) {
            if (progress != null && progress.isCancelled()) break;
            if (!digests.add(reader.sha256)) continue;
            long length = reader.position() - reader.start;
            found.add(new RecoveryCandidate.Builder()
                    .candidateId(UUID.randomUUID().toString())
                    .sourceKind(CandidateSourceKind.CARVED_FROM_KNOWN_BLOB)
                    .sourceUriOrPath(label + "#" + reader.start)
                    .extractionMethod("structured_jpeg_parser")
                    .originalContainer(label)
                    .byteLength(length)
                    .sha256(reader.sha256)
                    .width(reader.width)
                    .height(reader.height)
                    .mimeDetected("image/jpeg")
                    .decodeStatus("STRUCTURE_ONLY")
                    .extractionOffsetStart(reader.start)
                    .extractionOffsetEnd(reader.position())
                    .readBytes(length)
                    .elapsedMs((System.nanoTime() - started) / 1_000_000L)
                    .label(CandidateLabel.BLOB_EXTRACTED)
                    .build());
        }
        if (progress != null && !progress.isCancelled()
                && found.size() == JpegCarveLimits.MAX_CANDIDATES_PER_CONTAINER && reader.hasRemaining()) {
            progress.onLimitReached();
        }
        return found;
    }

    // Do not expose candidates before the file length and timestamp are rechecked.
    private static List<RecoveryCandidate> deliver(List<RecoveryCandidate> found, Progress progress) {
        if (progress == null) return found;
        int delivered = 0;
        for (RecoveryCandidate item : found) {
            if (Thread.currentThread().isInterrupted() || progress.isCancelled()) break;
            progress.onCandidateFound(item);
            delivered++;
        }
        if (delivered < found.size()) found.subList(delivered, found.size()).clear();
        return found;
    }

    public List<RecoveryCandidate> carveHeaderFooterBaseline(String containerLabel, byte[] data) {
        ArrayList<RecoveryCandidate> candidates = new ArrayList<>();
        for (int start = 0; start + 1 < data.length; start++) {
            if (((data[start] & 0xFF) == 0xFF) && ((data[start + 1] & 0xFF) == 0xD8)) {
                int end = findFooter(data, start + 2);
                if (end < 0) {
                    continue;
                }
                int length = end - start;
                if (length <= 0 || length > JpegCarveLimits.MAX_CANDIDATE_BYTES) {
                    continue;
                }
                candidates.add(new RecoveryCandidate.Builder()
                        .candidateId(UUID.randomUUID().toString())
                        .sourceKind(CandidateSourceKind.CARVED_FROM_KNOWN_BLOB)
                        .sourceUriOrPath(containerLabel + "#hf@" + start)
                        .extractionMethod("header_footer_baseline")
                        .originalContainer(containerLabel)
                        .byteLength(length)
                        .sha256(sha256(data, start, length))
                        .mimeDetected("image/jpeg")
                        .decodeStatus("BASELINE")
                        .extractionOffsetStart(start)
                        .extractionOffsetEnd(end)
                        .label(CandidateLabel.BLOB_EXTRACTED)
                        .build());
            }
        }
        return candidates;
    }

    private static int findFooter(byte[] data, int from) {
        for (int index = from; index + 1 < data.length; index++) {
            if (((data[index] & 0xFF) == 0xFF) && ((data[index + 1] & 0xFF) == 0xD9)) {
                return index + 2;
            }
        }
        return -1;
    }

    private static String sha256(byte[] data, int start, int length) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(data, start, length);
            byte[] hash = digest.digest();
            StringBuilder builder = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                builder.append(String.format(Locale.US, "%02x", value));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException exception) {
            return "";
        }
    }
}
