# Aether Lens Pro, phase 1 (1.1.0-pro, versionCode 61)

Clean-room build continuing the Aether Lens 1.0.2 source. Layout is
informed by observing pro camera apps (mode selector and
lens/resolution/frame-rate cluster bottom-left, spanner tools
top-left, histogram/peaking/false-color monitoring); no third-party
code, assets, or branding are used. Same package
(`com.leunami.aetherlens`) and same signing key as 1.0.2, so it
installs as an update. Aether skin refinement comes later.

## Working in this build

- **Photo mode**: JPEG still capture through a dedicated
  preview+JPEG session, largest aspect-matching JPEG size the HAL
  exposes (capped at 50 MP), saved to `Pictures/Aether`. The same
  manual decisions apply: no autofocus, manual/tap/LANDSCAPE focus,
  ISO/shutter/WB, crop/zoom, Rust EIS crop. Failure is reported and
  the preview session is restored; the video session is untouched.
- **Video mode**: the existing manual video pipeline unchanged.
- **Direct Log mode**: the existing flat LOG pipeline under a mode
  label, identical flat image in preview and file (S-Log3-like
  curve, 8-bit, not genuine S-Log3/S-Gamut).
- **Tools (spanner, top-left)**: histogram, zebra clipping, focus
  peaking, false color (all preview-only monitoring), OIS/stabilizer
  (OIS, Rust EIS, both, off), brightness EV (Manual panel),
  preview/record aspect ratio, codec H.264/H.265, bitrate, About.
- **Lens / Resolution / FPS cluster (bottom-left)**: main-lens chip
  cycling 1x/2x/3x/5x digital-crop zoom, resolution and frame-rate
  cycling from HAL capabilities, LOG indicator, Manual panel
  (focus/ISO/shutter/WB/EV), tap focus.
- **Rust native core**: unchanged, still called for EIS/focus and
  friends; About diagnostics report `eisNative`.

## Not in this build (shown honestly in the UI)

- **RAW video**: not implemented. The mode selector shows
  "RAW SOON" and tapping it says so. No DNG sequence is claimed.
- Physical multi-lens switching: main lens only, zoom is digital
  crop, and the UI says so.
- Photo RAW/DNG stills: Photo mode is JPEG only.

## Verification

Unit tests (`ProModeTest` plus the existing suite), release build
signed with the same key as 1.0.2 (certificate compared with
apksigner), JNI symbols checked in the APK. Device/emulator proof
of photo capture and layout is still required before claiming it
works on hardware.
