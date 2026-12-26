package com.example.cleanrecovery.ui.browser;

import android.app.Activity;
import android.net.Uri;

import com.example.cleanrecovery.ui.widget.GlassToast;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Both document pickers use the same worker. Preview owns the parsed data, so a changed
 * provider document cannot silently replace the data the user confirmed. */
public final class BrowserBackupFlow {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(
            task -> new Thread(task, "browser-backup"));

    private BrowserBackupFlow() {}

    public static void preview(Activity screen, Uri uri, boolean bookmarksOnly, Runnable refresh) {
        preview(screen, uri, bookmarksOnly, null, refresh);
    }

    private static void preview(Activity screen, Uri uri, boolean bookmarksOnly, String password, Runnable refresh) {
        WORKER.execute(() -> {
            try (InputStream input = screen.getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("无法读取备份文件");
                BrowserBackupManager.Preview data = BrowserBackupManager.preview(screen, input, bookmarksOnly, password);
                post(screen, () -> new ViaDialogBuilder(screen)
                        .setTitle(bookmarksOnly ? "仅导入书签" : "确认导入")
                        .setMessage(data.summary())
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton("导入", (dialog, which) -> apply(screen, data, refresh))
                        .show());
            } catch (BrowserBackupManager.PasswordRequired required) {
                post(screen, () -> ViaUi.passwordDialog(screen, "输入备份密码", "该备份包含保存的密码",
                        value -> preview(screen, uri, bookmarksOnly, value, refresh)));
            } catch (Exception error) {
                failure(screen, error);
            }
        });
    }

    private static void apply(Activity screen, BrowserBackupManager.Preview data, Runnable refresh) {
        WORKER.execute(() -> {
            try {
                int count = data.apply();
                post(screen, () -> {
                    refresh.run();
                    GlassToast.makeText(screen, "已导入 " + count + " 项", GlassToast.LENGTH_SHORT).show();
                });
            } catch (Exception error) {
                failure(screen, error);
            }
        });
    }

    public static void export(Activity screen, Uri uri, boolean bookmarksOnly, int mask, String password) {
        WORKER.execute(() -> {
            try (BrowserBackupManager.StagedExport staged =
                         BrowserBackupManager.stage(screen, bookmarksOnly, mask, password)) {
                try (OutputStream output = screen.getContentResolver().openOutputStream(uri, "wt")) {
                    if (output == null) throw new IOException("无法写入文件");
                    staged.copyTo(output);
                }
                post(screen, () -> GlassToast.makeText(screen, bookmarksOnly ? "书签已备份" : "数据已导出",
                        GlassToast.LENGTH_SHORT).show());
            } catch (Exception error) {
                failure(screen, error);
            }
        });
    }

    private static void post(Activity screen, Runnable task) {
        screen.runOnUiThread(() -> {
            if (!screen.isDestroyed() && !screen.isFinishing()) task.run();
        });
    }

    private static void failure(Activity screen, Exception error) {
        String reason = error instanceof IOException || error instanceof IllegalArgumentException
                ? error.getMessage() : "文件格式、口令或存储状态异常";
        post(screen, () -> GlassToast.makeText(screen, "操作失败，" + reason, GlassToast.LENGTH_LONG).show());
    }
}
