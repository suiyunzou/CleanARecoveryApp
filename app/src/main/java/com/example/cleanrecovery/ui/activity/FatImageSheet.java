package com.example.cleanrecovery.ui.activity;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.TextView;

import com.example.cleanrecovery.R;
import com.example.cleanrecovery.recovery.Fat32DeletedFiles;
import com.example.cleanrecovery.recovery.FatImageSource;
import com.example.cleanrecovery.storage.StorageAccessController;
import com.example.cleanrecovery.ui.widget.GlassToast;
import com.google.android.material.bottomsheet.BottomSheetDialog;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/** A short-lived document grant belongs only to this sheet, never to scan history. */
final class FatImageSheet {
    private final Activity owner;
    private final ExecutorService worker;
    private final Uri uri;
    private final Runnable askForStorage;
    private final BottomSheetDialog sheet;
    private final ListView list;
    private final TextView status;
    private final List<Fat32DeletedFiles.Entry> entries = new ArrayList<>();
    private final Map<Long, File> saved = new HashMap<>();
    private final Rows rows = new Rows();
    private Fat32DeletedFiles.Entry pending;
    private volatile boolean dismissed;
    private Future<?> scan;
    private boolean writing;

    FatImageSheet(Activity owner, ExecutorService worker, Uri uri, Runnable askForStorage) {
        this.owner = owner;
        this.worker = worker;
        this.uri = uri;
        this.askForStorage = askForStorage;
        sheet = new BottomSheetDialog(owner);
        View content = owner.getLayoutInflater().inflate(R.layout.sheet_fat_image, null);
        sheet.setContentView(content);
        content.findViewById(R.id.fat_image_close).setOnClickListener(v -> dismiss());
        status = content.findViewById(R.id.fat_image_status);
        list = content.findViewById(R.id.fat_image_items);
        list.setAdapter(rows);
        list.setOnItemClickListener((parent, view, index, id) -> {
            if (writing || pending != null || index < 0 || index >= entries.size()) return;
            Fat32DeletedFiles.Entry row = entries.get(index);
            File file = saved.get(row.offset);
            if (file != null && file.isFile()) {
                FileBrowserActivity.open(owner, file.getParentFile());
                return;
            }
            pending = row;
            if (StorageAccessController.canExport(owner)) onStorageResult();
            else askForStorage.run();
        });
        sheet.setOnDismissListener(dialog -> {
            dismissed = true;
            if (scan != null) scan.cancel(true);
            pending = null;
            entries.clear();
            saved.clear();
            // An explicitly requested export may finish through the regular recovery journal.
        });
    }

    void dismiss() { sheet.dismiss(); }

    void show() {
        sheet.show();
        Context app = owner.getApplicationContext();
        scan = worker.submit(() -> {
            List<Fat32DeletedFiles.Entry> result = new ArrayList<>();
            try {
                FatImageSource.scan(app, uri, new Fat32DeletedFiles.Callback() {
                    long last;
                    @Override public boolean cancelled() {
                        return dismissed || Thread.currentThread().isInterrupted();
                    }
                    @Override public void found(Fat32DeletedFiles.Entry entry) { result.add(entry); }
                    @Override public void progress(int dirs, int count) {
                        long now = SystemClock.elapsedRealtime();
                        if (now - last < 300) return;
                        last = now;
                        post(() -> status.setText(owner.getString(R.string.fat_image_progress, dirs, count)));
                    }
                });
                post(() -> {
                    entries.addAll(result);
                    if (entries.isEmpty()) {
                        status.setText(R.string.fat_image_empty);
                        return;
                    }
                    status.setText(owner.getString(R.string.fat_image_count, entries.size()));
                    int available = owner.getResources().getDisplayMetrics().heightPixels;
                    list.getLayoutParams().height = Math.min(Math.round(available * .43f), dp(74) * entries.size());
                    list.setVisibility(View.VISIBLE);
                    rows.notifyDataSetChanged();
                    sheet.getBehavior().setState(com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED);
                });
            } catch (IOException | RuntimeException unavailable) {
                post(() -> status.setText(R.string.fat_image_failed));
            }
        });
    }

    void onStorageResult() {
        Fat32DeletedFiles.Entry entry = pending;
        pending = null;
        if (entry == null || writing || dismissed || !sheet.isShowing()) return;
        if (!StorageAccessController.canExport(owner)) {
            status.setText(R.string.fat_image_save_error);
            return;
        }
        writing = true;
        status.setOnClickListener(null);
        status.setText(owner.getString(R.string.fat_image_saving, entry.name));
        Context app = owner.getApplicationContext();
        worker.execute(() -> {
            try {
                File file = FatImageSource.export(app, uri, entry);
                reportExport(app.getString(R.string.fat_image_saved_closed, file.getAbsolutePath()), () -> {
                    writing = false;
                    saved.put(entry.offset, file);
                    rows.notifyDataSetChanged();
                    status.setText(owner.getString(R.string.fat_image_saved, file.getAbsolutePath()));
                    status.setOnClickListener(v -> FileBrowserActivity.open(owner, file.getParentFile()));
                });
            } catch (IOException | RuntimeException failure) {
                reportExport(app.getString(R.string.fat_image_save_error), () -> {
                    writing = false;
                    status.setText(R.string.fat_image_save_error);
                });
            }
        });
    }

    private void reportExport(String message, Runnable update) {
        owner.runOnUiThread(() -> {
            if (!dismissed && !owner.isDestroyed() && !owner.isFinishing() && sheet.isShowing()) update.run();
            else GlassToast.makeText(owner.getApplicationContext(), message, GlassToast.LENGTH_LONG).show();
        });
    }

    private void post(Runnable update) {
        owner.runOnUiThread(() -> {
            if (!dismissed && !owner.isDestroyed() && !owner.isFinishing() && sheet.isShowing()) update.run();
        });
    }

    private int dp(int value) { return Math.round(value * owner.getResources().getDisplayMetrics().density); }

    private final class Rows extends BaseAdapter {
        @Override public int getCount() { return entries.size(); }
        @Override public Fat32DeletedFiles.Entry getItem(int position) { return entries.get(position); }
        @Override public long getItemId(int position) { return getItem(position).offset; }
        @Override public View getView(int position, View old, ViewGroup parent) {
            Fat32DeletedFiles.Entry entry = getItem(position);
            TextView row = old instanceof TextView ? (TextView) old : new TextView(owner);
            row.setMinHeight(dp(72));
            row.setTextSize(15);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setTextColor(owner.getColor(R.color.core_text));
            row.setCompoundDrawablePadding(dp(12));
            boolean written = saved.containsKey(entry.offset);
            int symbol = written ? R.drawable.ic_check_small : R.drawable.ic_download;
            android.graphics.drawable.Drawable icon = owner.getDrawable(symbol).mutate();
            icon.setTint(owner.getColor(R.color.core_accent));
            icon.setBounds(0, 0, dp(22), dp(22));
            row.setCompoundDrawablesRelative(null, null, icon, null);
            String detail = owner.getString(R.string.fat_image_location,
                    Formatter.formatFileSize(owner, entry.length), entry.offset);
            row.setText(entry.name + "  ·  " + owner.getString(written
                    ? R.string.fat_image_saved_label : entry.type.labelResId) + "\n" + detail);
            return row;
        }
    }
}
