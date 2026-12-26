package com.example.cleanrecovery.algorithm;

import android.content.Context;

import com.example.cleanrecovery.recovery.RecoveryType;

public final class AlgorithmContext {
    public final Context context;
    /** Null runs one pass across every supported type. */
    public final RecoveryType type;
    public final boolean allowOffline;

    public AlgorithmContext(Context context, RecoveryType type) {
        this(context, type, false);
    }

    public AlgorithmContext(Context context, RecoveryType type, boolean allowOffline) {
        this.allowOffline = allowOffline;
        this.context = context == null ? null : context.getApplicationContext();
        this.type = type;
    }
}
