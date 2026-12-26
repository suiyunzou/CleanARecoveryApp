package com.example.cleanrecovery.recovery;

import com.example.cleanrecovery.experiment.CandidateLabel;
import com.example.cleanrecovery.experiment.CandidateSourceKind;
import com.example.cleanrecovery.experiment.RecoveryCandidate;

import java.io.File;
import java.util.Locale;

/**
 * Maps experiment {@link RecoveryCandidate} records into production {@link RecoveryItem}s.
 */
public final class RecoveryCandidateMapper {
    private RecoveryCandidateMapper() {
    }

    public static RecoveryItem anyType(RecoveryCandidate candidate) {
        if (candidate == null) return null;
        RecoveryType type = typeFromMime(candidate.mimeDetected);
        if (type == null && isFilesCollectionCandidate(candidate)) type = RecoveryType.DOCUMENT;
        return type == null ? null : toRecoveryItem(candidate, type);
    }

    static boolean generatedPath(String path) {
        if (path == null) return false;
        String normalized = path.replace('\\', '/').toLowerCase(Locale.ROOT);
        return normalized.contains("/datarecovery/") || normalized.startsWith("datarecovery/");
    }

    public static RecoveryItem toRecoveryItem(RecoveryCandidate candidate, RecoveryType requestedType) {
        if (candidate == null || requestedType == null || generatedPath(candidate.sourceUriOrPath)
                || generatedPath(candidate.dataPath)) {
            return null;
        }
        RecoveryType type = recoveryTypeFor(candidate, requestedType);
        if (type == null) {
            return null;
        }
        String path = candidate.sourceUriOrPath == null ? "" : candidate.sourceUriOrPath;
        String name = displayNameFor(candidate, path);
        RecoverySourceKind sourceKind = mapSourceKind(candidate.sourceKind);
        // A profile can relabel an embedded JPEG as an OEM cache item. It still needs a range reader.
        if (candidate.label == CandidateLabel.BLOB_EXTRACTED
                && (sourceKind == RecoverySourceKind.OEM_GALLERY_CACHE
                    || sourceKind == RecoverySourceKind.KNOWN_CACHE_BLOB)
                && RecoveryCopier.parseCarvedPath(path) != null) {
            sourceKind = RecoverySourceKind.CARVED_FROM_KNOWN_BLOB;
        }
        // All non-visible sources indicate the file was found via recovery heuristics,
        // not as a normally accessible shared-storage file.
        boolean suspectedDeleted = candidate.sourceKind != CandidateSourceKind.VISIBLE_SHARED_FILE;
        // Index/evidence-only records have no backing bytes: never offer them for recovery.
        boolean recoverable = candidate.label != CandidateLabel.METADATA_ONLY
                && sourceKind != RecoverySourceKind.MEDIASTORE_STALE_RECORD
                && sourceKind != RecoverySourceKind.LOG_EVIDENCE_ONLY;
        return new RecoveryItem(
                type,
                name,
                path,
                candidate.byteLength,
                candidate.modifiedAt,
                candidate.width,
                candidate.height,
                suspectedDeleted,
                sourceKind,
                recoverable,
                candidate.expiresAt,
                candidate.dataPath,
                (sourceKind == RecoverySourceKind.CARVED_FROM_KNOWN_BLOB
                        || sourceKind == RecoverySourceKind.ACCESSIBLE_SIGNATURE_MATCH
                        || "cache_profile_file_reader".equals(candidate.extractionMethod)) ? candidate.sha256 : null
        );
    }

    static RecoveryType recoveryTypeFor(RecoveryCandidate candidate, RecoveryType requestedType) {
        RecoveryType detected = typeFromMime(candidate.mimeDetected);
        if (detected != null) {
            return detected == requestedType ? detected : null;
        }
        // MediaStore.Files rows with an unknown mime are documents/other files:
        // only surface them under the DOCUMENT scan, never as images.
        if (isFilesCollectionCandidate(candidate)) {
            return requestedType == RecoveryType.DOCUMENT ? RecoveryType.DOCUMENT : null;
        }
        return null;
    }

    private static boolean isFilesCollectionCandidate(RecoveryCandidate candidate) {
        String method = candidate == null ? null : candidate.extractionMethod;
        return method != null && method.startsWith("mediastore_query:") && method.endsWith("_files");
    }

    static RecoverySourceKind mapSourceKind(CandidateSourceKind candidateKind) {
        if (candidateKind == null) {
            return RecoverySourceKind.VISIBLE_SHARED_FILE;
        }
        switch (candidateKind) {
            case MEDIASTORE_TRASH:
                return RecoverySourceKind.MEDIASTORE_TRASH;
            case MEDIASTORE_PENDING:
                return RecoverySourceKind.MEDIASTORE_PENDING;
            case MEDIASTORE_STALE_RECORD:
                return RecoverySourceKind.MEDIASTORE_STALE_RECORD;
            case GENERIC_THUMBNAIL:
                return RecoverySourceKind.GENERIC_THUMBNAIL;
            case OEM_GALLERY_CACHE:
                return RecoverySourceKind.OEM_GALLERY_CACHE;
            case KNOWN_CACHE_BLOB:
                return RecoverySourceKind.KNOWN_CACHE_BLOB;
            case CARVED_FROM_KNOWN_BLOB:
                return RecoverySourceKind.CARVED_FROM_KNOWN_BLOB;
            case ACCESSIBLE_SIGNATURE_MATCH:
                return RecoverySourceKind.ACCESSIBLE_SIGNATURE_MATCH;
            case LOG_EVIDENCE_ONLY:
                return RecoverySourceKind.LOG_EVIDENCE_ONLY;
            case OFFLINE_F2FS_METADATA:
            case OFFLINE_EXT4_JOURNAL:
                return RecoverySourceKind.OFFLINE_CARVE;
            case VISIBLE_SHARED_FILE:
            default:
                return RecoverySourceKind.VISIBLE_SHARED_FILE;
        }
    }

    private static RecoveryType typeFromMime(String mimeDetected) {
        if (mimeDetected == null || mimeDetected.isEmpty()) {
            return null;
        }
        String mime = mimeDetected.toLowerCase(Locale.US);
        if (mime.startsWith("image/")) {
            return RecoveryType.IMAGE;
        }
        if (mime.startsWith("video/")) {
            return RecoveryType.VIDEO;
        }
        if (mime.startsWith("audio/")) {
            return RecoveryType.AUDIO;
        }
        if (mime.equals("application/pdf") || mime.equals("application/zip")
                || mime.startsWith("text/") || mime.equals("application/msword")
                || mime.startsWith("application/vnd.openxmlformats-officedocument.")
                || mime.equals("application/vnd.ms-excel") || mime.equals("application/vnd.ms-powerpoint")
                || mime.startsWith("application/vnd.oasis.opendocument.")) {
            return RecoveryType.DOCUMENT;
        }
        return null;
    }

    static String displayNameFor(RecoveryCandidate candidate, String path) {
        if (candidate != null
                && candidate.originalContainer != null
                && candidate.originalContainer.startsWith("dot_trashed:")) {
            String fromContainer = nameFromOriginalContainer(candidate.originalContainer);
            if (fromContainer != null) {
                return ensureExtension(fromContainer, candidate.mimeDetected);
            }
        }
        if (path != null && path.startsWith("content://")) {
            String fromContainer = nameFromOriginalContainer(candidate.originalContainer);
            if (fromContainer != null) {
                return ensureExtension(stripTrashPrefix(fromContainer), candidate.mimeDetected);
            }
            return ensureExtension("media_item", candidate.mimeDetected);
        }
        String filePath = path == null ? "" : path;
        if (candidate != null && (candidate.sourceKind == CandidateSourceKind.CARVED_FROM_KNOWN_BLOB
                || candidate.label == CandidateLabel.BLOB_EXTRACTED)) {
            RecoveryCopier.CarvedSource slice = RecoveryCopier.parseCarvedPath(filePath);
            if (slice != null) return ensureExtension("carved_" + slice.offset, candidate.mimeDetected);
        }
        if (filePath.isEmpty()) {
            return ensureExtension("recovered_file", candidate.mimeDetected);
        }
        String name = new File(filePath).getName();
        if (name.isEmpty()) {
            return ensureExtension("recovered_file", candidate.mimeDetected);
        }
        // Fix extension from magic bytes if missing or wrong
        return ensureExtension(name, candidate.mimeDetected);
    }

    static String ensureExtension(String name, String mimeDetected) {
        if (name == null) return "recovered_file";
        // Already has a plausible extension — keep it
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1) {
            return name;
        }
        String ext = extensionForMime(mimeDetected);
        return ext.isEmpty() ? name : name + "." + ext;
    }

    static String extensionForMime(String mimeDetected) {
        if (mimeDetected == null || mimeDetected.isEmpty()) return "";
        String m = mimeDetected.toLowerCase(Locale.US);
        if (m.equals("image/jpeg")) return "jpg";
        if (m.equals("image/png")) return "png";
        if (m.equals("image/gif")) return "gif";
        if (m.equals("image/webp")) return "webp";
        if (m.equals("image/bmp")) return "bmp";
        if (m.equals("image/heif")) return "heic";
        if (m.equals("video/mp4")) return "mp4";
        if (m.equals("video/x-matroska")) return "mkv";
        if (m.equals("application/pdf")) return "pdf";
        if (m.equals("application/zip")) return "zip";
        if (m.equals("audio/ogg")) return "ogg";
        if (m.equals("audio/flac")) return "flac";
        if (m.equals("audio/amr")) return "amr";
        return "";
    }

    private static String nameFromOriginalContainer(String originalContainer) {
        if (originalContainer == null || originalContainer.isEmpty()) {
            return null;
        }
        int colon = originalContainer.indexOf(':');
        String relative = colon >= 0 ? originalContainer.substring(colon + 1) : originalContainer;
        int slash = relative.lastIndexOf('/');
        if (slash >= 0 && slash < relative.length() - 1) {
            return relative.substring(slash + 1);
        }
        return relative.isEmpty() ? null : relative;
    }

    /**
     * MediaStore renames trashed rows to {@code .trashed-<epochMs>-<name>}; show
     * the user-facing original name instead of the internal trash name.
     */
    static String stripTrashPrefix(String name) {
        if (name != null && (name.startsWith(".trashed-") || name.startsWith(".TRASHED-"))) {
            String rest = name.substring(".trashed-".length());
            int dash = rest.indexOf('-');
            if (dash >= 0 && dash + 1 < rest.length()) {
                return rest.substring(dash + 1);
            }
        }
        return name;
    }
}
