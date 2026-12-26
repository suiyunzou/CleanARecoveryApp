package com.example.cleanrecovery.ui.activity;

import com.example.cleanrecovery.R;
import com.example.cleanrecovery.recycle.RecycleBin;
import com.example.cleanrecovery.ui.widget.SystemUiHelper;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import com.example.cleanrecovery.ui.widget.GlassToast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 回收站浏览/恢复/彻底删除界面。
 *
 * - 未提交或索引损坏的条目只允许另存副本。
 * - 列表项展示原文件名、原路径、大小、删除时间、过期时间。
 * - 单项支持「恢复」「彻底删除」。
 * - 顶部支持「清空回收站」。
 */
public final class RecycleBinActivity extends Activity {
    private RecycleBin recycleBin;
    private RecycleBinAdapter adapter;
    private TextView summaryText;
    private View emptyPanel;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SystemUiHelper.apply(this);
        setContentView(R.layout.activity_recycle_bin);

        recycleBin = new RecycleBin();

        findViewById(R.id.recycle_bin_back).setOnClickListener(v -> finish());
        summaryText = findViewById(R.id.recycle_bin_summary);
        emptyPanel = findViewById(R.id.recycle_bin_empty_panel);
        RecyclerView list = findViewById(R.id.recycle_bin_list);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new RecycleBinAdapter();
        list.setAdapter(adapter);

        findViewById(R.id.recycle_bin_clear).setOnClickListener(v -> confirmClearAll());
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        recycleBin.shutdown();
        super.onDestroy();
    }

    private void reload() {
        recycleBin.list(new RecycleBin.ListCallback() {
            @Override
            public void onResult(final List<RecycleBin.RecycleEntry> entries) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        adapter.submit(entries);
                        updateSummary(entries);
                    }
                });
            }
        });
    }

    private void updateSummary(List<RecycleBin.RecycleEntry> entries) {
        if (entries.isEmpty()) {
            summaryText.setText("");
            emptyPanel.setVisibility(View.VISIBLE);
            findViewById(R.id.recycle_bin_list).setVisibility(View.GONE);
            return;
        }
        emptyPanel.setVisibility(View.GONE);
        findViewById(R.id.recycle_bin_list).setVisibility(View.VISIBLE);
        long totalBytes = 0L;
        for (RecycleBin.RecycleEntry e : entries) totalBytes += e.size;
        summaryText.setText(String.format(Locale.US,
                getString(R.string.file_browser_recycle_bin_count) + " · %s",
                entries.size(), formatSize(totalBytes)));
    }

    private void confirmClearAll() {
        List<RecycleBin.RecycleEntry> confirmed = new ArrayList<>();
        for (RecycleBin.RecycleEntry entry : adapter.items) {
            if (!entry.quarantined) confirmed.add(entry);
        }
        if (confirmed.isEmpty()) {
            GlassToast.makeText(this, R.string.recycle_nothing_to_clear, GlassToast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.file_browser_recycle_bin_clear)
                .setMessage(getString(R.string.recycle_confirm_count, confirmed.size()))
                .setPositiveButton(R.string.file_browser_recycle_bin_clear, (dialog, which) ->
                        recycleBin.emptyConfirmed(confirmed, this::onDeleteFinished))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void onDeleteFinished(boolean success, String ignored) {
        mainHandler.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (!success) {
                GlassToast.makeText(this, R.string.recycle_clear_skipped, GlassToast.LENGTH_LONG).show();
            }
            reload();
        });
    }

    private int browseRequest;

    private void openFolder(RecycleBin.RecycleEntry entry, RecycleBin.FolderFile parent) {
        int request = ++browseRequest;
        recycleBin.browseFolder(entry, parent, files -> mainHandler.post(() -> {
            if (isDestroyed() || isFinishing() || request != browseRequest) return;
            if (files.isEmpty()) {
                GlassToast.makeText(this, R.string.core_recovery_folderNoFiles, GlassToast.LENGTH_LONG).show();
                return;
            }
            String[] labels = new String[files.size()];
            for (int i = 0; i < labels.length; i++) {
                RecycleBin.FolderFile file = files.get(i);
                labels[i] = file.name + (file.directory ? "  ›" : " · " + formatSize(file.size));
            }
            new AlertDialog.Builder(this).setTitle(parent == null ? entry.originalName : parent.name)
                    .setItems(labels, (dialog, index) -> {
                        RecycleBin.FolderFile chosen = files.get(index);
                        if (chosen.directory) openFolder(entry, chosen);
                        else reviewFile(entry, chosen);
                    }).setNegativeButton(android.R.string.cancel, null).show();
        }));
    }

    private void reviewFile(RecycleBin.RecycleEntry entry, RecycleBin.FolderFile chosen) {
        int request = ++browseRequest;
        GlassToast.makeText(this, R.string.core_recovery_folderChecking, GlassToast.LENGTH_SHORT).show();
        recycleBin.reviewFolderFile(entry, chosen, files -> mainHandler.post(() -> {
            if (isDestroyed() || isFinishing() || request != browseRequest) return;
            if (files.isEmpty()) {
                GlassToast.makeText(this, R.string.core_recovery_vault_changed, GlassToast.LENGTH_LONG).show();
                reload();
                return;
            }
            RecycleBin.FolderFile reviewed = files.get(0);
            new AlertDialog.Builder(this).setTitle(R.string.recycle_export)
                    .setMessage(getString(R.string.core_recovery_folderConfirm, reviewed.name, formatSize(reviewed.size)))
                    .setPositiveButton(R.string.recycle_export, (dialog, which) ->
                            recycleBin.exportFolderFile(entry, reviewed, this::onExportFinished))
                    .setNegativeButton(android.R.string.cancel, null).show();
        }));
    }

    private void restoreEntry(RecycleBin.RecycleEntry entry) {
        if (entry.canBrowseFolder()) {
            openFolder(entry, null);
            return;
        }
        if (entry.canExportUnverified()) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.recycle_unverified)
                    .setMessage(getString(R.string.recycle_confirm_unverified, formatSize(entry.size)))
                    .setPositiveButton(R.string.recycle_export, (dialog, which) ->
                            recycleBin.exportUnverified(entry, (success, path) ->
                                    showExportResult(success, path, R.string.recycle_unverified_exported)))
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        if (!entry.canExport()) return;
        if (entry.quarantined) {
            recycleBin.export(entry, this::onExportFinished);
            return;
        }
        recycleBin.restore(entry, (success, message) -> mainHandler.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (success) {
                GlassToast.makeText(this, getString(R.string.file_browser_recycle_bin_restore_ok, message),
                        GlassToast.LENGTH_LONG).show();
            } else {
                new AlertDialog.Builder(this)
                        .setTitle(R.string.file_browser_recycle_bin_restore_failed)
                        .setMessage(R.string.recycle_offer_export)
                        .setPositiveButton(R.string.recycle_export, (dialog, which) ->
                                recycleBin.export(entry, this::onExportFinished))
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            }
            reload();
        }));
    }

    private void onExportFinished(boolean success, String path) {
        showExportResult(success, path, R.string.recycle_exported);
    }

    private void showExportResult(boolean success, String path, int successMessage) {
        mainHandler.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            String result = success ? getString(successMessage, path)
                    : getString(R.string.file_browser_recycle_bin_restore_failed);
            GlassToast.makeText(this, result, GlassToast.LENGTH_LONG).show();
            reload();
        });
    }

    private void permanentDeleteEntry(RecycleBin.RecycleEntry entry) {
        if (entry.quarantined) return;
        new AlertDialog.Builder(this)
                .setTitle(R.string.file_browser_recycle_bin_delete_permanent)
                .setMessage(getString(R.string.file_browser_delete_confirm, entry.originalName))
                .setPositiveButton(R.string.file_browser_recycle_bin_delete_permanent, (dialog, which) ->
                        recycleBin.permanentDelete(entry, this::onDeleteFinished))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        double value = bytes;
        String[] units = {"KB", "MB", "GB", "TB"};
        int index = -1;
        do {
            value /= 1024.0d;
            index++;
        } while (value >= 1024.0d && index < units.length - 1);
        return String.format(Locale.US, "%.1f %s", value, units[index]);
    }

    private final class RecycleBinAdapter extends RecyclerView.Adapter<RecycleBinAdapter.VH> {
        private final List<RecycleBin.RecycleEntry> items = new ArrayList<>();

        void submit(List<RecycleBin.RecycleEntry> newItems) {
            items.clear();
            items.addAll(newItems);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_recycle_bin, parent, false);
            return new VH(view);
        }

        @Override
        public void onBindViewHolder(@NonNull VH holder, int position) {
            RecycleBin.RecycleEntry entry = items.get(position);
            holder.name.setText(entry.originalName);
            holder.path.setText(entry.quarantined ? getString(R.string.recycle_pending) : entry.originalPath);
            holder.path.setVisibility(entry.canExport() ? View.VISIBLE : View.GONE);
            holder.restore.setVisibility(entry.canExport() || entry.canExportUnverified()
                    || entry.canBrowseFolder() ? View.VISIBLE : View.GONE);
            String meta = formatSize(entry.size);
            if (!entry.quarantined) {
                meta += " | " + DateFormat.getDateTimeInstance().format(new Date(entry.deletedAt));
                if (entry.hasAutomaticExpiry()) {
                    meta += " | " + getString(R.string.recycle_expiry,
                            DateFormat.getDateTimeInstance().format(new Date(entry.expiresAt)));
                }
            }
            if (entry.canBrowseFolder()) {
                holder.meta.setText(R.string.core_recovery_folderNotice);
            } else if (entry.canExportUnverified()) {
                holder.meta.setText(meta + " | " + getString(R.string.recycle_unverified));
            } else {
                holder.meta.setText(entry.canExport() ? meta : getString(R.string.recycle_incomplete_entry));
            }
            holder.restore.setText(entry.canBrowseFolder() ? R.string.core_recovery_folderBrowse
                    : entry.quarantined ? R.string.recycle_export
                    : R.string.file_browser_recycle_bin_restore);
            holder.delete.setVisibility(entry.quarantined ? View.GONE : View.VISIBLE);
            holder.restore.setOnClickListener(v -> restoreEntry(entry));
            holder.delete.setOnClickListener(v -> permanentDeleteEntry(entry));
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        final class VH extends RecyclerView.ViewHolder {
            final TextView name;
            final TextView path;
            final TextView meta;
            final TextView restore;
            final TextView delete;

            VH(View itemView) {
                super(itemView);
                name = itemView.findViewById(R.id.recycle_item_name);
                path = itemView.findViewById(R.id.recycle_item_path);
                meta = itemView.findViewById(R.id.recycle_item_meta);
                restore = itemView.findViewById(R.id.recycle_item_restore);
                delete = itemView.findViewById(R.id.recycle_item_delete);
            }
        }
    }
}
