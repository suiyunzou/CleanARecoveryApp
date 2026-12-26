package com.example.cleanrecovery.ui.widget;

import com.example.cleanrecovery.recovery.RecoveryCache;
import com.example.cleanrecovery.recovery.RecoveryItem;
import com.example.cleanrecovery.recovery.RecoveryType;
import com.example.cleanrecovery.util.PathManager;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Size;
import android.widget.ImageView;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class ThumbnailLoader {
    private static final java.util.concurrent.ThreadPoolExecutor EXECUTOR = new java.util.concurrent.ThreadPoolExecutor(
            2, 2, 10L, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingDeque<>(48),
            new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int TARGET_PX = 256;

    /** 进程级单例缓存，避免每次 Activity 重建都重建缓存。 */
    private static volatile RecoveryCache sharedCache;

    private ThumbnailLoader() {
    }

    private static RecoveryCache cache() {
        RecoveryCache local = sharedCache;
        if (local == null) {
            synchronized (ThumbnailLoader.class) {
                local = sharedCache;
                if (local == null) {
                    local = new RecoveryCache(PathManager.thumbnailCacheDir());
                    local.trim();
                    sharedCache = local;
                }
            }
        }
        return local;
    }

    public static void loadInto(ImageView target, RecoveryItem item, int placeholderResId) {
        cancel(target);
        target.setImageResource(placeholderResId);
        target.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (!item.recoverable || (item.type != RecoveryType.IMAGE && item.type != RecoveryType.VIDEO)) return;
        Context context = target.getContext().getApplicationContext();
        java.lang.ref.WeakReference<ImageView> ref = new java.lang.ref.WeakReference<>(target);
        Request request = new Request();
        target.setTag(request);
        request.task = EXECUTOR.submit(() -> {
            if (Thread.currentThread().isInterrupted()) return;
            try {
                String key = RecoveryCache.buildKey(item.path, item.size, item.modifiedAt);
                Bitmap decoded = cache().get(key);
                if (decoded == null || decoded.isRecycled()) {
                    decoded = decodeThumbnail(context, item);
                    if (Thread.currentThread().isInterrupted() || decoded == null) return;
                    cache().put(key, decoded);
                }
                Bitmap bitmap = decoded;
                MAIN.post(() -> {
                    ImageView view = ref.get();
                    if (view != null && view.getTag() == request && !bitmap.isRecycled()) view.setImageBitmap(bitmap);
                });
            } catch (RuntimeException | OutOfMemoryError unavailable) {
                // The placeholder remains when the provider or thumbnail cache is unavailable.
            }
        });
    }

    private static final class Request {
        java.util.concurrent.Future<?> task;
    }

    public static void cancel(ImageView target) {
        Object tag = target.getTag();
        if (tag instanceof Request) {
            java.util.concurrent.Future<?> task = ((Request) tag).task;
            if (task != null) {
                task.cancel(true);
                if (task instanceof Runnable) EXECUTOR.remove((Runnable) task);
            }
            target.setTag(null);
        }
    }

    /** 主动清除指定项的缩略图缓存。 */
    public static void invalidate(String path, long size, long modifiedAt) {
        String key = RecoveryCache.buildKey(path, size, modifiedAt);
        EXECUTOR.execute(() -> cache().remove(key));
    }

    /** 清空全部缩略图缓存。 */
    public static void clearCache() {
        EXECUTOR.execute(() -> cache().clear());
    }

    private static Bitmap decodeThumbnail(Context context, RecoveryItem item) {
        if (item.path != null && item.path.startsWith("content://")) {
            return decodeContentThumbnail(context, Uri.parse(item.path), item.type);
        }
        if (item.type == RecoveryType.IMAGE) return decodeImageSample(context, item);
        File file = item.asFile();
        if (!file.exists() || !file.canRead()) {
            return null;
        }
        if (item.type == RecoveryType.VIDEO) {
            return decodeVideoFrame(file);
        }
        return null;
    }

    /**
     * Thumbnails for MediaStore-backed items (trash/pending rows included): the
     * system generates them from the still-existing backing file, so trashed
     * photos/videos preview correctly instead of showing a placeholder icon.
     */
    private static Bitmap decodeContentThumbnail(Context context, Uri uri, RecoveryType type) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q
                && (type == RecoveryType.IMAGE || type == RecoveryType.VIDEO)) {
            try {
                Bitmap thumbnail = context.getContentResolver()
                        .loadThumbnail(uri, new Size(TARGET_PX, TARGET_PX), null);
                if (thumbnail != null) {
                    return thumbnail;
                }
            } catch (Exception ignored) {
                // Fall through to stream decode.
            }
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (java.io.InputStream stream = context.getContentResolver().openInputStream(uri)) {
            if (stream != null) {
                BitmapFactory.decodeStream(stream, null, bounds);
            }
        } catch (Exception ignored) {
            return null;
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }
        BitmapFactory.Options sample = new BitmapFactory.Options();
        sample.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, TARGET_PX);
        sample.inPreferredConfig = Bitmap.Config.RGB_565;
        try (java.io.InputStream stream = context.getContentResolver().openInputStream(uri)) {
            if (stream == null) {
                return null;
            }
            return BitmapFactory.decodeStream(stream, null, sample);
        } catch (Exception error) {
            return null;
        }
    }

    private static Bitmap decodeImageSample(Context context, RecoveryItem item) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (java.io.InputStream input = com.example.cleanrecovery.recovery.RecoveryCopier.openReadable(context, item)) {
            BitmapFactory.decodeStream(input, null, bounds);
        } catch (java.io.IOException error) {
            return null;
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }
        BitmapFactory.Options sample = new BitmapFactory.Options();
        sample.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, TARGET_PX);
        sample.inPreferredConfig = Bitmap.Config.RGB_565;
        try (java.io.InputStream input = com.example.cleanrecovery.recovery.RecoveryCopier.openReadable(context, item)) {
            return BitmapFactory.decodeStream(input, null, sample);
        } catch (java.io.IOException | OutOfMemoryError error) {
            return null;
        }
    }

    private static Bitmap decodeVideoFrame(File file) {
        try {
            Bitmap thumbnail = ThumbnailUtils.createVideoThumbnail(
                    file.getAbsolutePath(),
                    MediaStore.Video.Thumbnails.MINI_KIND
            );
            if (thumbnail != null) {
                return thumbnail;
            }
        } catch (Exception ignored) {
            // Fall through to retriever.
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            if (android.os.Build.VERSION.SDK_INT >= 27) {
                return retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, TARGET_PX, TARGET_PX);
            }
            return null;
        } catch (RuntimeException exception) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // Ignore cleanup failures.
            }
        }
    }

    private static int computeSampleSize(int width, int height, int target) {
        int max = Math.max(width, height);
        int sample = 1;
        while (max / sample > target * 2) {
            sample *= 2;
        }
        return sample;
    }
}
