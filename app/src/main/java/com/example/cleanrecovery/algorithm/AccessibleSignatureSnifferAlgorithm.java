package com.example.cleanrecovery.algorithm;

import android.os.Environment;

import com.example.cleanrecovery.R;
import com.example.cleanrecovery.recovery.RecoveryType;

import java.io.File;

public final class AccessibleSignatureSnifferAlgorithm implements RecoveryAlgorithm {
    public static final String ID = "accessible_signature_sniffer";

    private final SignatureSnifferSupport support = new SignatureSnifferSupport();

    @Override
    public String id() {
        return ID;
    }

    @Override
    public int displayNameResId() {
        return R.string.alg_accessible_signature_sniffer;
    }

    @Override
    public RecoveryType[] supportedTypes() {
        return RecoveryType.scannableValues();
    }

    @Override
    public AlgorithmAvailability availability(AlgorithmContext context) {
        return AlgorithmAvailability.runnable();
    }

    @Override
    public void scan(AlgorithmContext context, AlgorithmCallback callback) {
        scanRoot(Environment.getExternalStorageDirectory(), context, callback);
    }

    /** A name without an extension is not evidence of a deletion. */
    public static boolean hasRecoveryEvidence(String path) {
        if (path == null || path.isEmpty()) return false;
        if (SignatureSnifferSupport.isLostDirPath(path)) return true;
        String normalized = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        if (normalized.contains("/.trash/files/")) return true;
        int begin = normalized.indexOf("/.trash-");
        if (begin < 0) return false;
        int uid = begin + "/.trash-".length();
        int slash = normalized.indexOf('/', uid);
        if (slash <= uid || !normalized.startsWith("/files/", slash)) return false;
        for (int i = uid; i < slash; i++) {
            char c = normalized.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return true;
    }

    void scanRoot(java.io.File root, AlgorithmContext context, AlgorithmCallback callback) {
        support.walkAndProbe(
                root,
                context,
                callback,
                new SignatureSnifferSupport.FileFilter() {
                    @Override
                    public boolean shouldProbe(File file) {
                        // Cache containers need range validation, not a match on the first bytes.
                        String path = file.getAbsolutePath();
                        return SignatureSnifferSupport.isExtensionless(file)
                                && !SignatureSnifferSupport.isLostDirPath(path)
                                && hasRecoveryEvidence(path);
                    }
                }
        );
    }
}
