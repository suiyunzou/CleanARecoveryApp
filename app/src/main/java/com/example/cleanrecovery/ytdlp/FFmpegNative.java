package com.example.cleanrecovery.ytdlp;

import android.util.Log;

import java.io.File;

/**
 * FFmpeg/libav 后处理桥。
 *
 * <p>旧 JNI 接口没有可用实现，默认不打包其独立共享库。这里只保留兼容探测；
 * 本地合并使用 Android MediaMuxer，视频下载引擎另有自己的运行库。</p>
 */
public final class FFmpegNative {

    private static final String TAG = "FFmpegNative";

    private static volatile boolean librariesLoaded;
    private static volatile String loadError;

    private FFmpegNative() {}

    public static synchronized boolean ensureLibrariesLoaded() {
        if (librariesLoaded) {
            return true;
        }
        if (loadError != null) {
            return false;
        }
        try {
            System.loadLibrary("avutil");
            System.loadLibrary("avcodec");
            System.loadLibrary("avformat");
            librariesLoaded = true;
            return true;
        } catch (UnsatisfiedLinkError e) {
            loadError = e.getMessage();
            Log.w(TAG, "libav load failed: " + loadError);
            return false;
        }
    }

    public static boolean isBridgeAvailable() {
        return false;
    }

    public static String unavailableReason() {
        return "libav JNI bridge not available";
    }

    public static boolean merge(File video, File audio, File output) {
        return false;
    }

    public static boolean remux(File input, File output) {
        return false;
    }
}
