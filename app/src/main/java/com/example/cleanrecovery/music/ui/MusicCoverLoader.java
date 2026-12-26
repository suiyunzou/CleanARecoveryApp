package com.example.cleanrecovery.music.ui;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** 音乐封面共用两条工作线程。缓存只存显示用图，按实际位图字节计费。 */
public final class MusicCoverLoader {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(MAX_BYTES) {
        @Override protected int sizeOf(String key, Bitmap bitmap) {
            return bitmap.getAllocationByteCount();
        }
    };
    private static final ThreadPoolExecutor WORKERS = new ThreadPoolExecutor(
            2, 2, 20, TimeUnit.SECONDS, new LinkedBlockingDeque<Runnable>(24) {
                @Override public boolean offer(Runnable task) {
                    // 列表预取为播放器、通知和用户主动保存留出队列空间。
                    if (((Request) task).row) return remainingCapacity() > 4 && offerLast(task);
                    return offerFirst(task);
                }
            }, task -> new Thread(task, "MusicCover"));
    static {
        WORKERS.allowCoreThreadTimeOut(true);
    }

    private MusicCoverLoader() {}

    public interface Callback {
        void onLoaded(Bitmap bitmap);
    }

    /** 回调在主线程执行。失败返回 null，共享的显示位图不可修改或回收。 */
    public static Request load(String url, int targetPx, Callback callback) {
        return new Request(url, Math.min(1024, Math.max(1, targetPx)), false, callback).start();
    }

    /** 保存不用缩略图缓存。成功时在工作线程回调，队列已满时直接回调 null。 */
    public static Request loadForSave(String url, Callback callback) {
        return new Request(url, 0, false, callback).start();
    }

    public static final class Request implements Runnable {
        private final String url;
        private final String key;
        private final int target;
        private final boolean row;
        private final AtomicReference<Callback> callback;

        private Request(String url, int target, boolean row, Callback callback) {
            this.url = url;
            this.target = target;
            this.key = target + ":" + url;
            this.row = row;
            this.callback = new AtomicReference<>(callback);
        }

        private Request start() {
            Bitmap hit = target == 0 ? null : CACHE.get(key);
            if (hit != null || url == null || url.isEmpty()) {
                finish(hit);
            } else {
                try {
                    WORKERS.execute(this);
                } catch (RejectedExecutionException full) {
                    finish(null);
                }
            }
            return this;
        }

        /** 立即解除 UI 引用；正在阻塞的读取在下一次读取或超时时结束。 */
        public void cancel() {
            callback.set(null);
            WORKERS.remove(this);
            MAIN.removeCallbacksAndMessages(this);
        }

        @Override public void run() {
            if (callback.get() == null) return;
            Bitmap bitmap = target == 0 ? null : CACHE.get(key);
            if (bitmap == null) {
                try {
                    bitmap = fetch();
                } catch (IOException | RuntimeException ignored) {
                    // 网络、格式异常均沿用各界面的占位样式。
                }
                if (bitmap != null && target != 0 && callback.get() != null) {
                    CACHE.put(key, bitmap);
                }
            }
            finish(bitmap);
        }

        private void finish(Bitmap bitmap) {
            if (callback.get() == null) return;
            if (target == 0) deliver(bitmap);
            else MAIN.postAtTime(() -> deliver(bitmap), this, SystemClock.uptimeMillis());
        }

        private void deliver(Bitmap bitmap) {
            Callback receiver = callback.getAndSet(null);
            if (receiver != null) receiver.onLoaded(bitmap);
        }

        private Bitmap fetch() throws IOException {
            HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
            EncodedImage data;
            try {
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(8000);
                long length = connection.getContentLengthLong();
                if (length > MAX_BYTES) return null;
                data = new EncodedImage();
                try (InputStream input = connection.getInputStream()) {
                    byte[] buffer = new byte[8192];
                    int n;
                    while (callback.get() != null && (n = input.read(buffer)) != -1) {
                        if (data.size() + n > MAX_BYTES) return null;
                        data.write(buffer, 0, n);
                    }
                }
            } finally {
                connection.disconnect();
            }
            return callback.get() == null ? null : data.decode(target);
        }
    }

    /** 同一份受限压缩数据先读尺寸再采样，避免重新联网和复制完整字节数组。 */
    private static final class EncodedImage extends ByteArrayOutputStream {
        EncodedImage() { super(16384); }

        Bitmap decode(int target) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(buf, 0, count, options);
            int longest = Math.max(options.outWidth, options.outHeight);
            int shortest = Math.min(options.outWidth, options.outHeight);
            if (shortest <= 0 || longest > 32768) return null;
            int sample = 1;
            if (target == 0) {
                // 保存保留普通原图，对超大图限制解码后的像素总量。
                while ((long) longest * shortest / sample / sample > 4096L * 1024) sample *= 2;
            } else {
                while (shortest / (sample * 2) >= target || longest > 2 * target * sample) {
                    sample *= 2;
                }
            }
            options.inSampleSize = sample;
            options.inJustDecodeBounds = false;
            return BitmapFactory.decodeByteArray(buf, 0, count, options);
        }
    }

    /** 每个控件独占一个绑定，保留原有的 URL tag，并区分相同封面的不同歌曲。 */
    static final class Target {
        private Request request;
        private Object owner;

        boolean matches(ImageView view, Object item, String url) {
            return owner == item && url != null && url.equals(view.getTag());
        }

        void clear(ImageView view) {
            if (request != null) request.cancel();
            request = null;
            owner = null;
            if (view != null) {
                view.setTag(null);
                view.setImageDrawable(null);
            }
        }

        void bind(ImageView view, Object item, String url, int fallbackDp, boolean row, Callback callback) {
            int side = Math.max(view.getWidth(), view.getHeight());
            if (side <= 0) side = Math.round(fallbackDp * view.getResources().getDisplayMetrics().density);
            owner = item;
            view.setTag(url);
            request = new Request(url, Math.min(1024, Math.max(1, side)), row, bitmap -> {
                if (!matches(view, item, url)) return;
                request = null;
                if (bitmap == null) {
                    owner = null;
                    view.setTag(null);
                } else {
                    callback.onLoaded(bitmap);
                }
            }).start();
        }
    }
}
