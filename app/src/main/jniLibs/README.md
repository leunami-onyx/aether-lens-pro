This folder holds `libaether_core.so`, the Rust core built per ABI
(arm64-v8a, armeabi-v7a, x86_64). The release APK ships the arm64
library. Build it with `rust/build-android.sh`; never copy a .so
built any other way. The script verifies DT_NEEDED entries for
libdl/liblog/libm/libc: without them bionic does not load libm
and dlopen fails on `log10` (the 1.3.0 native=false bug).
Without the library, the application still runs through the
equivalent Kotlin fallback in `RustCore.kt`, and diagnostics report
`eisNative=false`.
