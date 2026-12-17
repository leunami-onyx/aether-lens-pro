#!/bin/sh
# Build libaether_core.so for arm64 Android without the NDK and
# install it into jniLibs. Stubs in ~/android-dev/android-stubs
# only carry SONAMEs; the real libc/libm/libdl/liblog come from
# the device at load time, which is why DT_NEEDED entries are
# mandatory.
#
# Root cause of the 1.3.0 native=false failure: rustc passes
# -Wl,--as-needed before -ldl -llog -lm -lc, and the empty stubs
# resolve no symbols, so lld dropped every DT_NEEDED. Bionic
# then never loaded libm and dlopen failed with
# "cannot locate symbol log10". The fix is --no-as-needed AFTER
# rustc's own arguments, immediately before the libraries.
set -eu
cd "$(dirname "$0")/aether-core"
export PATH="$HOME/.cargo/bin:$PATH"
WRAP="$(mktemp)"
trap 'rm -f "$WRAP"' EXIT
cat > "$WRAP" <<'EOF'
#!/bin/sh
exec clang --target=aarch64-linux-android21 -fuse-ld=lld \
  -nostdlib -L"$HOME/android-dev/android-stubs" \
  -Wl,-z,max-page-size=16384 "$@" \
  -Wl,--no-as-needed -ldl -llog -lm -lc
EOF
chmod +x "$WRAP"
rm -rf target/aarch64-linux-android/release/build
RUSTFLAGS="-C linker=$WRAP" cargo build --release \
  --target aarch64-linux-android
SO=target/aarch64-linux-android/release/libaether_core.so
for lib in libdl.so liblog.so libm.so libc.so; do
  readelf -d "$SO" | grep -q "NEEDED.*\[$lib\]" || {
    echo "FAIL: DT_NEEDED $lib missing in $SO" >&2; exit 1; }
done
# Every undefined symbol must come from bionic libc/libm/libdl/
# liblog. log/log10/log2/exp/exp2/expf are libm; the rest,
# including _Unwind_* and dl_iterate_phdr, are bionic libc.
echo "DT_NEEDED ok:"
readelf -d "$SO" | grep NEEDED
cp "$SO" ../../app/src/main/jniLibs/arm64-v8a/libaether_core.so
echo "Installed to app/src/main/jniLibs/arm64-v8a/libaether_core.so"
