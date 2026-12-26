package com.example.cleanrecovery.update;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import com.example.cleanrecovery.music.ui.MusicHomeActivity;
import com.example.cleanrecovery.ui.activity.AppUpdateActivity;
import com.example.cleanrecovery.ui.activity.BrowserActivity;
import com.example.cleanrecovery.ui.activity.MainActivity;

import java.lang.ref.WeakReference;

/** Check only after a landing page has settled. Never carry an update dialog across navigation. */
public final class AutomaticUpdateChecks implements Application.ActivityLifecycleCallbacks {
    private static final long SETTLE_MS = 4_000L;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WeakReference<Activity> resumed = new WeakReference<>(null);
    private boolean running;
    private long visit;
    private AlertDialog prompt;
    private final Runnable attempt = this::checkIfDue;

    public static void initialize(Application app) {
        app.registerActivityLifecycleCallbacks(new AutomaticUpdateChecks());
    }

    private static boolean landing(Activity page) {
        if (!(page instanceof BrowserActivity || page instanceof MainActivity || page instanceof MusicHomeActivity))
            return false;
        Intent intent = page.getIntent();
        return intent == null || intent.getData() == null && !Intent.ACTION_SEND.equals(intent.getAction())
                && !Intent.ACTION_VIEW.equals(intent.getAction());
    }

    private boolean eligible(Activity page) {
        return page != null && landing(page) && !page.isFinishing() && !page.isDestroyed()
                && page.hasWindowFocus() && GitHubUpdates.prefs(page).getBoolean("automatic", true);
    }

    @Override public void onActivityResumed(Activity page) {
        main.removeCallbacks(attempt);
        visit++;
        resumed = new WeakReference<>(page);
        if (landing(page) && GitHubUpdates.prefs(page).getBoolean("automatic", true))
            main.postDelayed(attempt, SETTLE_MS);
    }

    private void checkIfDue() {
        Activity page = resumed.get();
        if (running || !eligible(page)) return;
        Context context = page.getApplicationContext();
        SharedPreferences prefs = GitHubUpdates.prefs(context);
        if (!UpdateSchedule.due(System.currentTimeMillis(), prefs.getLong("last_success", 0),
                prefs.getLong("last_failure", 0), prefs.getLong("last_check", 0))) return;
        running = true;
        long origin = visit;
        new Thread(() -> {
            GitHubUpdates.Release available = null;
            try {
                GitHubUpdates.Release release = GitHubUpdates.check();
                if (release.code > GitHubUpdates.installedCode(context)) available = release;
                long now = System.currentTimeMillis();
                prefs.edit().putLong("last_success", now).putLong("last_check", now).remove("last_failure").apply();
            } catch (Exception unavailable) {
                prefs.edit().putLong("last_failure", System.currentTimeMillis()).apply();
            } finally {
                GitHubUpdates.Release result = available;
                main.post(() -> completed(origin, result));
            }
        }, "github-update-check").start();
    }

    private void completed(long origin, GitHubUpdates.Release result) {
        running = false;
        Activity page = resumed.get();
        if (result == null || origin != visit || !eligible(page)) return;
        prompt = new AlertDialog.Builder(page).setTitle("发现新版本 " + result.name)
                .setMessage("是否查看更新说明？").setNegativeButton("稍后", null)
                .setPositiveButton("查看更新", (dialog, which) ->
                        page.startActivity(new Intent(page, AppUpdateActivity.class))).create();
        prompt.setOnDismissListener(dialog -> { if (prompt == dialog) prompt = null; });
        prompt.show();
    }

    @Override public void onActivityPaused(Activity page) {
        if (resumed.get() != page) return;
        main.removeCallbacks(attempt);
        resumed.clear();
        visit++;
        if (prompt != null) prompt.dismiss();
    }

    @Override public void onActivityCreated(Activity page, Bundle saved) {}
    @Override public void onActivityStarted(Activity page) {}
    @Override public void onActivityStopped(Activity page) {}
    @Override public void onActivitySaveInstanceState(Activity page, Bundle out) {}
    @Override public void onActivityDestroyed(Activity page) {}
}
