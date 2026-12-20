#!/usr/bin/env bash
# Builds the FFmpeg program for 64-bit ARM Android, with:
#   SVT-AV1 (AV1 encoder), libopus (audio), dav1d (AV1 decoder), libvmaf (quality score, built-in models).
# LGPL build: no --enable-gpl, so GPL-only filters and encoders (x264, x265, vidstab, hqdn3d) are left out.
# Output: native/out/libffmpeg.so (the ffmpeg program; the .so name lets Android unpack it into the app's library folder).
set -euxo pipefail

OPUS=${OPUS:-1.5.2}
SVT=${SVT:-v2.3.0}
DAV1D=${DAV1D:-1.5.1}
VMAF=${VMAF:-v3.0.0}
FF=${FF:-n7.1.1}
API=29

ROOT=${ROOT:-$(pwd)/native}
SRC=$ROOT/src; P=$ROOT/prefix; OUT=$ROOT/out
mkdir -p "$SRC" "$P" "$OUT"
NDK=${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_HOME:-}}
[ -d "$NDK" ] || { echo "no NDK"; exit 1; }
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64
CC=$TC/bin/aarch64-linux-android$API-clang
CXX=$TC/bin/aarch64-linux-android$API-clang++
export PKG_CONFIG_LIBDIR=$P/lib/pkgconfig
export PKG_CONFIG_PATH=$P/lib/pkgconfig
J=$(nproc)
CM="-DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-$API
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=$P -DCMAKE_INSTALL_LIBDIR=lib -DBUILD_SHARED_LIBS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON"

get() { # url dir
  [ -d "$SRC/$2" ] && return 0
  curl -fsSL --retry 4 "$1" -o "$SRC/$2.tgz"
  mkdir -p "$SRC/$2" && tar -xzf "$SRC/$2.tgz" -C "$SRC/$2" --strip-components=1
}

cat > "$ROOT/android.cross" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$TC/bin/llvm-ar'
strip = '$TC/bin/llvm-strip'
pkg-config = 'pkg-config'
[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8-a'
endian = 'little'
[built-in options]
c_args = ['-fPIC', '-O3']
cpp_args = ['-fPIC', '-O3']
EOF

# --- Opus
get https://github.com/xiph/opus/archive/refs/tags/v$OPUS.tar.gz opus
cmake -S "$SRC/opus" -B "$SRC/opus/b" $CM -DOPUS_BUILD_TESTING=OFF -DOPUS_BUILD_PROGRAMS=OFF -DOPUS_INSTALL_PKG_CONFIG_MODULE=ON
cmake --build "$SRC/opus/b" -j$J && cmake --install "$SRC/opus/b"

# --- SVT-AV1
get https://gitlab.com/AOMediaCodec/SVT-AV1/-/archive/$SVT/SVT-AV1-$SVT.tar.gz svt
cmake -S "$SRC/svt" -B "$SRC/svt/b" $CM -DBUILD_APPS=OFF -DBUILD_DEC=OFF -DBUILD_TESTING=OFF -DENABLE_NASM=OFF
cmake --build "$SRC/svt/b" -j$J && cmake --install "$SRC/svt/b"

# --- dav1d
get https://code.videolan.org/videolan/dav1d/-/archive/$DAV1D/dav1d-$DAV1D.tar.gz dav1d
meson setup "$SRC/dav1d/b" "$SRC/dav1d" --cross-file "$ROOT/android.cross" --prefix="$P" --libdir=lib \
  --default-library=static --buildtype=release -Denable_tools=false -Denable_tests=false
ninja -C "$SRC/dav1d/b" -j$J && ninja -C "$SRC/dav1d/b" install

# --- libvmaf (the vmaf_v0.6.1 model is compiled in, so no model file is needed on the phone)
get https://github.com/Netflix/vmaf/archive/refs/tags/$VMAF.tar.gz vmaf
meson setup "$SRC/vmaf/b" "$SRC/vmaf/libvmaf" --cross-file "$ROOT/android.cross" --prefix="$P" --libdir=lib \
  --default-library=static --buildtype=release -Denable_tests=false -Denable_docs=false -Dbuilt_in_models=true -Denable_avx512=false -Denable_asm=false
ninja -C "$SRC/vmaf/b" -j$J && ninja -C "$SRC/vmaf/b" install
# libvmaf has C++ parts (libsvm): link the NDK's static C++ library instead of a desktop -lstdc++
sed -i 's/-lstdc++/-lc++_static -lc++abi/g' "$P/lib/pkgconfig/libvmaf.pc"
cat "$P/lib/pkgconfig/libvmaf.pc"

# --- FFmpeg
get https://github.com/FFmpeg/FFmpeg/archive/refs/tags/$FF.tar.gz ffmpeg
cd "$SRC/ffmpeg"
echo "$FF" > VERSION   # version label from the release tag, not from the app's own git checkout
./configure --prefix="$P" --target-os=android --arch=aarch64 --cpu=armv8-a --enable-cross-compile \
  --cc="$CC" --cxx="$CXX" --ar="$TC/bin/llvm-ar" --nm="$TC/bin/llvm-nm" --ranlib="$TC/bin/llvm-ranlib" --strip="$TC/bin/llvm-strip" \
  --sysroot="$TC/sysroot" --pkg-config=pkg-config --pkg-config-flags=--static \
  --extra-cflags="-I$P/include -O3 -fPIC" --extra-ldflags="-L$P/lib" --extra-libs="-lm -lc++_static -lc++abi" \
  --disable-shared --enable-static --enable-pic --disable-doc --disable-debug --disable-ffplay --disable-ffprobe \
  --disable-autodetect --enable-zlib --disable-network --disable-devices \
  --disable-protocols --enable-protocol=file,pipe \
  --disable-encoders --enable-encoder=libsvtav1,libopus,aac,wrapped_avframe,pcm_s16le,rawvideo \
  --disable-muxers --enable-muxer=mp4,mov,matroska,null,ivf \
  --enable-libsvtav1 --enable-libopus --enable-libdav1d --enable-libvmaf \
  || { tail -80 ffbuild/config.log; exit 1; }
make -j$J ffmpeg
"$TC/bin/llvm-strip" ffmpeg
cp ffmpeg "$OUT/libffmpeg.so"
{ echo "FFmpeg $FF · SVT-AV1 $SVT · Opus $OPUS · dav1d $DAV1D · libvmaf $VMAF · NDK $(basename "$NDK") · API $API"; } > "$OUT/versions.txt"
ls -la "$OUT"
