#!/usr/bin/env bash
set -euo pipefail

# Build Termux-patched PRoot (v5.1.107.105) + unbundled loader with statically linked libtalloc (2.6.0)
# for Android arm64-v8a (API 26+, 16 KB page-aligned). Outputs unstripped executables into jniLibs so
# ART extracts them into nativeLibraryDir where execve() is permitted under Android 10+ W^X.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
OUT_DIR="$REPO_ROOT/app/ide-android/src/main/jniLibs/arm64-v8a"

NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$ANDROID_SDK_ROOT}/ndk/27.2.12479018}"
if [ ! -d "$NDK_HOME/toolchains/llvm/prebuilt" ]; then
  echo "ERROR: Android NDK not found at $NDK_HOME" >&2
  exit 1
fi
TOOLCHAIN="$(find "$NDK_HOME/toolchains/llvm/prebuilt" -maxdepth 1 -type d -name 'linux-*' | head -n 1)"
if [ -z "$TOOLCHAIN" ]; then
  echo "ERROR: NDK host toolchain not found under $NDK_HOME" >&2
  exit 1
fi

export CC="$TOOLCHAIN/bin/aarch64-linux-android26-clang"
export CXX="$TOOLCHAIN/bin/aarch64-linux-android26-clang++"
export AR="$TOOLCHAIN/bin/llvm-ar"
export RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
export STRIP="$TOOLCHAIN/bin/llvm-strip"
export OBJCOPY="$TOOLCHAIN/bin/llvm-objcopy"
export OBJDUMP="$TOOLCHAIN/bin/llvm-objdump"
export READELF="$TOOLCHAIN/bin/llvm-readelf"

TALLOC_VER="2.6.0"
TALLOC_URL="https://www.samba.org/ftp/talloc/talloc-${TALLOC_VER}.tar.gz"
TALLOC_SHA256="26e4cfaaf37ef924b453079fcc08ef5deb612caf6579b11fe29ebedd6f60d93d"

PROOT_VER="5.1.107.105"
PROOT_URL="https://github.com/termux/proot/archive/v${PROOT_VER}.zip"
PROOT_SHA256="d41ccba799f2998b19f13b89cf1bcc756cdd1f264f8d74f41fbf6bcf77990971"

WORK="${PROOT_BUILD_DIR:-/tmp/androm-proot-build}"
PREFIX_OUT="$WORK/prefix"
mkdir -p "$WORK" "$PREFIX_OUT/include" "$PREFIX_OUT/lib" "$OUT_DIR"

verify_sha256() {
  local file="$1" expected="$2"
  local actual
  actual="$(sha256sum "$file" | awk '{print $1}')"
  if [ "$actual" != "$expected" ]; then
    echo "SHA-256 mismatch for $file: expected $expected, got $actual" >&2
    exit 1
  fi
}

echo "=== [1/3] Fetching talloc ${TALLOC_VER} & termux/proot v${PROOT_VER} ==="
TALLOC_TAR="$WORK/talloc-${TALLOC_VER}.tar.gz"
PROOT_ZIP="$WORK/proot-${PROOT_VER}.zip"
if [ ! -f "$TALLOC_TAR" ]; then
  curl -fsSL -o "$TALLOC_TAR" "$TALLOC_URL"
fi
verify_sha256 "$TALLOC_TAR" "$TALLOC_SHA256"

if [ ! -f "$PROOT_ZIP" ]; then
  curl -fsSL -o "$PROOT_ZIP" "$PROOT_URL"
fi
verify_sha256 "$PROOT_ZIP" "$PROOT_SHA256"

echo "=== [2/3] Building static libtalloc.a (arm64-v8a) ==="
rm -rf "$WORK/talloc-${TALLOC_VER}"
tar -C "$WORK" -xzf "$TALLOC_TAR"
pushd "$WORK/talloc-${TALLOC_VER}" >/dev/null
cat <<'EOF' > cross-answers.txt
Checking uname sysname type: "Linux"
Checking uname machine type: "dontcare"
Checking uname release type: "dontcare"
Checking uname version type: "dontcare"
Checking simple C program: OK
building library support: OK
Checking for large file support: OK
Checking for -D_FILE_OFFSET_BITS=64: OK
Checking for WORDS_BIGENDIAN: OK
Checking for C99 vsnprintf: OK
Checking for HAVE_SECURE_MKSTEMP: OK
rpath library support: OK
-Wl,--version-script support: FAIL
Checking correct behavior of strtoll: OK
Checking correct behavior of strptime: OK
Checking for HAVE_IFACE_GETIFADDRS: OK
Checking for HAVE_IFACE_IFCONF: OK
Checking for HAVE_IFACE_IFREQ: OK
Checking getconf LFS_CFLAGS: OK
Checking for large file support without additional flags: OK
Checking for working strptime: OK
Checking for HAVE_SHARED_MMAP: OK
Checking for HAVE_MREMAP: OK
Checking for HAVE_INCOHERENT_MMAP: OK
Checking getconf large file support flags work: OK
EOF
CFLAGS="-O2 -fPIC" LDFLAGS="-Wl,-z,max-page-size=16384" \
  ./configure \
  --prefix="$PREFIX_OUT" \
  --disable-rpath \
  --disable-python \
  --cross-compile \
  --cross-answers=cross-answers.txt
make -j"$(nproc)"
REPLACE_OBJ="$(find bin/default/lib/replace -maxdepth 1 -name 'replace.c.*.o' | head -n 1)"
if [ -n "$REPLACE_OBJ" ]; then
  echo "Including libreplace object in libtalloc.a: $REPLACE_OBJ"
  "$TOOLCHAIN/bin/llvm-nm" --defined-only "$REPLACE_OBJ" | head -n 20 || true
  $AR rcu "$PREFIX_OUT/lib/libtalloc.a" bin/default/talloc.c.*.o "$REPLACE_OBJ"
else
  $AR rcu "$PREFIX_OUT/lib/libtalloc.a" bin/default/talloc.c.*.o
fi
$RANLIB "$PREFIX_OUT/lib/libtalloc.a"
cp -f talloc.h "$PREFIX_OUT/include/talloc.h"
popd >/dev/null

echo "=== [3/3] Building termux/proot + unbundled loader (arm64-v8a) ==="
rm -rf "$WORK/proot-${PROOT_VER}"
unzip -q -o "$PROOT_ZIP" -d "$WORK"
pushd "$WORK/proot-${PROOT_VER}" >/dev/null
# NDK r27 Clang 18 treats missing <string.h> declarations (strcmp/memset) as hard errors.
sed -i '1i #include <string.h>' src/extension/ashmem_memfd/ashmem_memfd.c
# Export flags via env (not make cmdline args) so GNUmakefile's `+=` preserves -I. and -DPROOT_UNBUNDLE_LOADER.
CPPFLAGS="-DARG_MAX=131072 -DVERSION=\\\"${PROOT_VER}\\\" -I$PREFIX_OUT/include" \
CFLAGS="-O2 -fPIE" \
LDFLAGS="-pie -L$PREFIX_OUT/lib -Wl,-z,max-page-size=16384" \
  make -C src -j"$(nproc)" \
    CC="$CC" LD="$CC" AR="$AR" STRIP="$STRIP" OBJCOPY="$OBJCOPY" OBJDUMP="$OBJDUMP" \
    PROOT_UNBUNDLE_LOADER="/system/bin" \
    proot
cp -f src/proot "$OUT_DIR/libproot.so"
cp -f src/loader/loader "$OUT_DIR/libproot_loader.so"
chmod 755 "$OUT_DIR/libproot.so" "$OUT_DIR/libproot_loader.so"
popd >/dev/null

echo "=== Verifying built PRoot binaries ==="
ls -lh "$OUT_DIR/libproot.so" "$OUT_DIR/libproot_loader.so"
file "$OUT_DIR/libproot.so" "$OUT_DIR/libproot_loader.so" || true
"$READELF" -d "$OUT_DIR/libproot.so" | grep NEEDED || true
"$READELF" -l "$OUT_DIR/libproot.so" | grep -A1 LOAD | head -n 10 || true
echo "--- libproot_loader.so ---"
"$READELF" -d "$OUT_DIR/libproot_loader.so" | grep NEEDED || true
"$READELF" -l "$OUT_DIR/libproot_loader.so" | grep -A1 LOAD | head -n 10 || true
if "$READELF" -d "$OUT_DIR/libproot.so" | grep -qE "com\.termux|libtalloc\.so"; then
  echo "ERROR: libproot.so has unexpected external dependency!" >&2
  exit 1
fi
if "$READELF" -d "$OUT_DIR/libproot_loader.so" | grep -qE "com\.termux|libtalloc\.so"; then
  echo "ERROR: libproot_loader.so has unexpected external dependency!" >&2
  exit 1
fi
echo "OK: Built self-contained libproot.so & libproot_loader.so for arm64-v8a."
