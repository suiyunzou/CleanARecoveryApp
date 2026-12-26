package com.example.cleanrecovery.download;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.File;

/** Test-only runtime. The native download libraries retain their initialization for the process. */
final class YtDlpFixtureContext extends ContextWrapper implements YtDlpStorage.Isolated {
    private final File runtime;
    private final File files;

    YtDlpFixtureContext() {
        this(InstrumentationRegistry.getInstrumentation().getTargetContext(), null);
    }

    YtDlpFixtureContext(Context app, File batch) {
        super(app.getApplicationContext());
        runtime = new File(app.getNoBackupFilesDir(), "download-fixture-runtime");
        files = batch != null ? batch : new File(runtime, "direct");
    }

    static File directory(File dir) {
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
            throw new IllegalStateException("Cannot create fixture directory " + dir.getName());
        return dir;
    }

    @Override public Context getApplicationContext() { return this; }
    @Override public File getFilesDir() { return directory(files); }
    @Override public File getCacheDir() { return directory(new File(runtime, "cache")); }
    @Override public File getNoBackupFilesDir() { return directory(runtime); }
    @Override public File getDir(String name, int mode) { return directory(new File(runtime, "app_" + name)); }
    @Override public SharedPreferences getSharedPreferences(String name, int mode) {
        return super.getSharedPreferences("download-fixture." + name, mode);
    }
    @Override public File getExternalFilesDir(String type) {
        File base = super.getExternalFilesDir(type);
        if (base == null) throw new IllegalStateException("No external directory for fixture evidence");
        return directory(new File(base, "download-fixtures"));
    }
}
