#!/usr/bin/env bash
# Build the two local media tools used by yt-dlp from an unmodified FFmpeg release.
# Use a Linux NDK prebuilt, or set SYSROOT and CLANG_RESOURCE_DIR for a system clang.
set -euo pipefail
SOURCE=$(realpath "$1")
OUT=$(realpath -m "$2")
ARCH=$3
case "$ARCH" in
    aarch64) TRIPLE=aarch64-linux-android ;;
    arm)     TRIPLE=armv7a-linux-androideabi ;;
    x86_64)  TRIPLE=x86_64-linux-android ;;
    x86)     TRIPLE=i686-linux-android ;;
    *) exit 2 ;;
esac
test "$(cat "$SOURCE/RELEASE")" = "7.1.6"
mkdir -p "$OUT"
cd "$OUT"
export LC_ALL=C
if [[ -n "${ANDROID_NDK_HOME:-}" ]]; then
    NDK_TOOLS="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
    export PATH="$NDK_TOOLS/bin:$PATH"
    SYSROOT="$NDK_TOOLS/sysroot"
    CLANG_RESOURCE_DIR=$(clang -print-resource-dir)
    AR=llvm-ar
    RANLIB=llvm-ranlib
    NM=llvm-nm
fi
CC="clang --target=${TRIPLE}24 --sysroot=$SYSROOT -resource-dir=$CLANG_RESOURCE_DIR"
"$SOURCE/configure" --enable-cross-compile --target-os=android --arch="$ARCH" \
    --cc="$CC" --ld="$CC -fuse-ld=lld --rtlib=compiler-rt" --ar="${AR:-ar}" --nm="${NM:-nm}" --ranlib="${RANLIB:-ranlib}" \
    --extra-cflags="-fPIC -ffunction-sections -fdata-sections" \
    --extra-ldflags="-Wl,-s,--gc-sections,-z,max-page-size=16384,-z,relro,-z,now" \
    --disable-debug --disable-doc --disable-autodetect --disable-network --disable-avdevice \
    --disable-everything --disable-stripping --disable-asm --disable-ffplay \
    --enable-small --disable-static --enable-shared --build-suffix=-shu --disable-swscale --enable-pic --enable-zlib \
    --enable-ffmpeg --enable-ffprobe --enable-avcodec --enable-swresample \
    --enable-protocol=file,fd,pipe,concat,concatf,data,subfile \
    --enable-demuxer=aac,ac3,aiff,ape,asf,ass,av1,avi,caf,concat,dts,eac3,flac,flv,h264,hevc,hls,image2,image2pipe,latm,matroska,mjpeg,mov,mp3,mpegps,mpegts,mpegtsraw,mpegvideo,ogg,srt,wav,webvtt \
    --enable-muxer=ac3,adts,aiff,asf,ass,avi,eac3,flac,flv,h264,hevc,image2,image2pipe,ipod,latm,matroska,matroska_audio,mov,mp3,mp4,mpegts,null,oga,ogg,opus,srt,wav,webm,webvtt \
    --enable-parser=aac,aac_latm,ac3,av1,dca,flac,h264,hevc,mjpeg,mpeg4video,mpegaudio,mpegvideo,opus,vorbis,vp8,vp9 \
    --enable-bsf=aac_adtstoasc,av1_frame_merge,av1_metadata,extract_extradata,h264_mp4toannexb,hevc_mp4toannexb,mjpeg2jpeg,vp9_superframe,vp9_superframe_split,filter_units \
    --enable-decoder=aac,aac_latm,ac3,alac,eac3,flac,mp3,mp3float,opus,vorbis,pcm_s16le,pcm_s24le,pcm_f32le,movtext,webvtt,srt \
    --enable-encoder=aac,alac,flac,pcm_s16le,movtext,srt,webvtt \
    --enable-filter=aresample,aformat,anull,atrim,asetpts,concat,volume
grep -F 'LGPL version 2.1 or later' config.h >/dev/null
# Keep every component beside its callers. Android's linker resolves $ORIGIN
# from the installed binary even when yt-dlp invokes it through a symlink.
cat >> ffbuild/config.mak <<'LINKER'
# FFmpeg expands the shared-library link rule through one extra make eval.
LDEXEFLAGS += -Wl,-rpath,'$$ORIGIN'
LDSOFLAGS += -Wl,-rpath,'$$$$ORIGIN'
LINKER
make -j"${JOBS:-4}" ffmpeg ffprobe
for lib in avcodec avfilter avformat avutil swresample; do
    input="lib$lib/lib$lib-shu.so"
    test -s "$input"
    install -m 755 "$input" "lib$lib-shu.so"
done
for exe in ffmpeg ffprobe; do
    test -s "$exe"
    readelf -h "$exe" | grep 'DYN ' >/dev/null
    readelf -lW "$exe" | grep 'LOAD ' | awk '$NF!="0x4000" && $NF!="0x10000" {exit 1}'
    install -m 755 "$exe" "lib$exe.so"
done
for elf in libffmpeg.so libffprobe.so lib*-shu.so; do
    readelf -lW "$elf" | grep 'LOAD ' | awk '$NF!="0x4000" && $NF!="0x10000" {exit 1}'
    readelf -dW "$elf" | grep -F '[$ORIGIN]' >/dev/null
done
