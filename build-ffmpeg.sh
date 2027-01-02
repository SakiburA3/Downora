#!/bin/bash
# Builds a small FFmpeg (merge + MP3 only). Usage: build-ffmpeg.sh OUTPUT_DIR
set -e
OUT=$(realpath "$1"); W=$(mktemp -d); cd "$W"
LAME_FLAGS=(); FF_FLAGS=()
if [ -z "$HOST_BUILD" ]; then
  T=$(echo "$ANDROID_NDK_LATEST_HOME"/toolchains/llvm/prebuilt/linux-x86_64/bin)
  export CC="$T/aarch64-linux-android29-clang" AR="$T/llvm-ar" RANLIB="$T/llvm-ranlib" STRIP="$T/llvm-strip"
  LAME_FLAGS=(--host=aarch64-linux-android)
  FF_FLAGS=(--enable-cross-compile --target-os=android --arch=aarch64 --cc="$CC" --ar="$AR" --ranlib="$RANLIB" --nm="$T/llvm-nm" --strip="$STRIP"
            --extra-ldflags=-Wl,-z,max-page-size=16384)
else
  FF_FLAGS=(--disable-x86asm)
fi
curl -fsSL -o lame.tar.gz http://archive.ubuntu.com/ubuntu/pool/main/l/lame/lame_3.100.orig.tar.gz
echo "ddfe36cab873794038ae2c1210557ad34857a4b6bdc515785d1da9e175b1da1e  lame.tar.gz" | sha256sum -c
tar xf lame.tar.gz
(cd lame-3.100 && ./configure "${LAME_FLAGS[@]}" --prefix="$W/dep" --disable-shared --enable-static --disable-frontend >/dev/null && make -j"$(nproc)" >/dev/null && make install >/dev/null)
if [ -n "$FFMPEG_SRC" ]; then cp -r "$FFMPEG_SRC" ff; else git clone -q --depth 1 --branch n7.1 https://github.com/FFmpeg/FFmpeg ff; fi
cd ff
./configure "${FF_FLAGS[@]}" --enable-small --disable-debug --disable-doc --disable-autodetect --disable-network \
  --disable-everything --disable-avdevice --disable-swscale --disable-ffplay --enable-zlib \
  --enable-libmp3lame --extra-cflags=-I"$W/dep/include" --extra-ldflags=-L"$W/dep/lib" --extra-libs=-lm \
  --enable-protocol=file,pipe \
  --enable-demuxer=mov,matroska,mp3,aac,mpegts,ogg,flac,wav,concat,ffmetadata \
  --enable-muxer=mp4,mov,ipod,webm,matroska,mp3,ogg,opus,adts,wav,flac,ffmetadata,null \
  --enable-decoder=aac,mp3,mp3float,opus,vorbis,flac,ac3,eac3,pcm_s16le,h264 \
  --enable-encoder=libmp3lame,pcm_s16le \
  --enable-parser=aac,h264,hevc,vp8,vp9,av1,opus,vorbis,mpegaudio,ac3,flac \
  --enable-bsf=aac_adtstoasc,h264_mp4toannexb,hevc_mp4toannexb,vp9_superframe,extract_extradata \
  --enable-filter=aresample,aformat,anull,null,atrim >/dev/null
make -j"$(nproc)" ffmpeg ffprobe >/dev/null
mkdir -p "$OUT"
for p in ffmpeg ffprobe; do ${STRIP:-strip} "$p"; cp "$p" "$OUT/lib$p.so"; done
ls -l "$OUT"
