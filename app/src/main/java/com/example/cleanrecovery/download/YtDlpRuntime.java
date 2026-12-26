package com.example.cleanrecovery.download;

import android.content.Context;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipFile;

/** Common pure Python modules use zipimport. The executables stay in Android's native library directory. */
final class YtDlpRuntime {
    private YtDlpRuntime() {}

    // An APK upgrade changes nativeLibraryDir. Only replace links created in the managed
    // Python runtime. Never replace a regular file or put executable copies in writable storage.
    private static void linkInstalled(File library, File link) throws IOException {
        if (!library.isFile()) throw new IOException("安装包缺少下载组件");
        String location = library.getAbsolutePath();
        try {
            try {
                String previous = android.system.Os.readlink(link.getPath());
                if (location.equals(previous)) return;
                if (!new File(previous).getName().equals(library.getName()))
                    throw new IOException("下载组件位置异常");
            } catch (android.system.ErrnoException absent) {
                if (absent.errno != android.system.OsConstants.ENOENT) throw absent;
            }
            File staged = new File(link.getParentFile(), ".link-" + java.util.UUID.randomUUID());
            android.system.Os.symlink(location, staged.getPath());
            try {
                android.system.Os.rename(staged.getPath(), link.getPath());
            } catch (android.system.ErrnoException failure) {
                staged.delete();
                throw failure;
            }
        } catch (android.system.ErrnoException invalid) {
            throw new IOException("无法准备下载组件", invalid);
        }
    }

    private static boolean matches(File installed, java.util.zip.ZipEntry source) {
        if (installed.length() != source.getSize()) return false;
        try (java.io.FileInputStream input = new java.io.FileInputStream(installed)) {
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) crc.update(buffer, 0, count);
            return crc.getValue() == source.getCrc();
        } catch (IOException unreadable) {
            return false;
        }
    }

    static void prepare(Context context) throws IOException {
        File bin = new File(context.getApplicationInfo().nativeLibraryDir);
        for (String name : new String[] {"libffmpeg.so", "libffprobe.so", "libpython.so", "libqjs.so"}) {
            File executable = new File(bin, name);
            if (!executable.isFile() || !executable.canExecute()) {
                throw new IOException("下载组件不完整，请检查安装包");
            }
        }
        for (String module : new String[] {"avcodec", "avformat", "avfilter", "swresample", "avutil"}) {
            File library = new File(bin, "lib" + module + "-shu.so");
            if (!library.isFile() || !library.canRead()) throw new IOException("媒体组件缺失，请检查安装包");
        }
        File home = new File(context.getNoBackupFilesDir(), "youtubedl-android/packages/python/usr/lib");
        if (!home.isDirectory()) throw new IOException("下载运行目录不可用");
        for (String library : new String[] {"libpython3.12.so.1.0", "libcrypto.so.3", "libssl.so.3",
                "libsqlite3.so.3.50.4", "libc++_shared.so"}) {
            String packaged = "libshu_" + library.replaceAll("[^A-Za-z0-9_]", "_") + ".so";
            linkInstalled(new File(bin, packaged), new File(home, library));
        }
        // CPython looks for this path automatically under PYTHONHOME.
        AtomicFile archive = new AtomicFile(new File(home, "python312.zip"));
        File apk = new File(context.getApplicationInfo().sourceDir);
        try (ZipFile source = new ZipFile(apk)) {
            java.util.zip.ZipEntry entry = source.getEntry("assets/engine/python312.zip");
            if (entry == null || entry.getSize() <= 0) throw new IOException("缺少下载运行库");
            File installed = archive.getBaseFile();
            if (matches(installed, entry)) return;
            FileOutputStream stream = null;
            try (InputStream input = source.getInputStream(entry)) {
                stream = archive.startWrite();
                java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                byte[] buffer = new byte[64 * 1024];
                long total = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    crc.update(buffer, 0, count);
                    stream.write(buffer, 0, count);
                    total += count;
                }
                if (total != entry.getSize() || crc.getValue() != entry.getCrc()) {
                    throw new IOException("下载运行库校验失败");
                }
                archive.finishWrite(stream);
                stream = null;
                if (!matches(installed, entry)) throw new IOException("下载运行库写入失败");
            } catch (IOException | RuntimeException failure) {
                if (stream != null) archive.failWrite(stream);
                throw failure;
            }
        }
    }
}
