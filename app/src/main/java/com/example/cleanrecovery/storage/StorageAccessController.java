package com.example.cleanrecovery.storage;

import com.example.cleanrecovery.R;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;

public final class StorageAccessController {
    public static final int REQUEST_STORAGE = 4100;

    private final Activity activity;

    public StorageAccessController(Activity activity) {
        this.activity = activity;
    }

    public boolean hasStorageAccess() {
        return hasStorageAccess(activity);
    }

    public static boolean hasStorageAccess(android.content.Context context) {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? Environment.isExternalStorageManager()
                : context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean canExport(android.content.Context context) {
        return hasStorageAccess(context) && (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                || context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED);
    }

    /** Both permission paths return through REQUEST_STORAGE. The caller rechecks the grant. */
    public boolean requestStorageAccess() {
        try {
            launch();
            return true;
        } catch (android.content.ActivityNotFoundException | SecurityException failure) {
            return false;
        }
    }

    private void launch() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + activity.getPackageName()));
                activity.startActivityForResult(intent, REQUEST_STORAGE);
            } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
                activity.startActivityForResult(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                        REQUEST_STORAGE);
            }
        } else {
            activity.requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQUEST_STORAGE);
        }
    }
}
