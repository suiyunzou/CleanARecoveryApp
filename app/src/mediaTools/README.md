# 下载运行库

日常构建直接从 `jniLibs` 打包四种架构的本地命令行程序。编译应用不需要运行下面的工具链。所有依赖都随安装包交付，首次使用只解包本机所需文件。

## 运行方式

- yt-dlp 负责 HTTP(S) 请求、普通点播 HLS 分片与 DASH 轨道下载。浏览器只交接用户选定的地址，不导出浏览器登录状态。
- `libffmpeg.so` 和 `libffprobe.so` 是两个 Android PIE 命令行程序。两者共用同目录下的 `libavcodec-shu.so`、`libavformat-shu.so`、`libavfilter-shu.so`、`libavutil-shu.so` 和 `libswresample-shu.so`，用 `$ORIGIN` 查找随包安装的库。用于识别格式、合并音视频、提取音轨和本地封装。优先复制已有编码。没有启用直接联网、通用视频转码或第三方编码器。需要 FFmpeg 自己连接远程源的协议不在此范围内。
- Gradle 仍使用 youtubedl-android 0.18.1。打包任务比对四种架构的纯 Python 模块，完全一致才允许合并为一个 `python312.zip`。移除 QuickJS 静态链接存档与 CPython 自测扩展，不影响单独的 QuickJS 可执行文件。五个大动态库由安装器展开一次。第一次使用时在应用的运行库目录链接到当前安装路径，应用升级后重新核对。含二进制扩展的 Python 包保留原目录。
- `runtime.gradle`、`YtDlpRuntime.java` 和 `.github/scripts/release-assets.py` 一起约束文件名。升级包装库、Python 版本或 AGP 时核对三处及最终 APK 内容，避免误打包旧运行库。不要用空文件或联网下载代替缺失的本地组件。

## FFmpeg 来源和构建

使用未经修改的 [FFmpeg 7.1.6 源码包](https://ffmpeg.org/releases/ffmpeg-7.1.6.tar.xz)，按 [FFmpeg 的授权说明](https://ffmpeg.org/legal.html) 选用 LGPL 2.1 或更高版本配置。许可证见 [LICENSE.ffmpeg](../main/assets/ytdlp/LICENSE.ffmpeg)。配置脚本禁止在非预期的许可证模式下生成交付文件。公开分发时须同时提供与二进制对应的完整源码和重建说明。

本次产物由 Linux x86_64 环境的 Ubuntu Clang/LLD 17.0.6、GNU ar/ranlib 和 Android NDK 28.2.13676358 的 sysroot 与 Clang 19 资源编译。目标 Android API 24，ELF 负载段按 16 KiB 对齐。脚本也支持 [Linux NDK 自带的工具链](https://developer.android.com/ndk/guides/other_build_systems)，使用不同工具链的输出摘要可能不同。

从本目录运行。下面的命令在空白构建目录中为每种架构生成两个程序与五个动态库，保留正在使用的版本。

```bash
curl -fLO https://ffmpeg.org/releases/ffmpeg-7.1.6.tar.xz
echo 'd1406dea139dba8b99409d78222272fe25fe30cc5dad7e11c70874f45e4ed17f  ffmpeg-7.1.6.tar.xz' | sha256sum --check
tar -xJf ffmpeg-7.1.6.tar.xz
export ANDROID_NDK_HOME="$ANDROID_SDK_ROOT/ndk/28.2.13676358"
for arch in aarch64 arm x86_64 x86; do
    bash build-ffmpeg.sh ffmpeg-7.1.6 "build/$arch" "$arch"
done
sha256sum --check SHA256SUMS
```

使用系统版 Clang 时不设 `ANDROID_NDK_HOME`，改用 `SYSROOT` 指向工具链的 `sysroot`，`CLANG_RESOURCE_DIR` 指向 `lib/clang/19`。令 `clang`、`ld.lld`、`ar`、`ranlib`、`nm`、`readelf` 在 PATH 中可用。最后一行只核验仓库中的现有二进制。待替换程序按架构对应 ARM64、ARMv7、x86_64 和 x86，分别归入对应的 `jniLibs` 目录并更新 `SHA256SUMS`。

升级后使用 Release 的 `YtDlpFixtureTest` 核对原始 AAC、MP3、MP4、HLS、DASH、WebM 样本和运行库修复，检查每种 CPU 架构的 APK。安装空间应分别记录各架构 APK、安装器展开的库、首次解析后运行库以及应用数据。
