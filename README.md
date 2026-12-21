<p align="center">
  <img src="docs/assets/logo.png" alt="Aether Lens Pro logo" width="160">
</p>

<h1 align="center">Aether Lens Pro</h1>

<p align="center">
  Direct Log Video only: manual Camera2 control with a Bayer
  RAW pipeline into HEVC Main10 where the device allows it.
</p>

<p align="center">
  <strong>Version 1.3.29</strong> · Android 8.0+ · Camera2 · Kotlin + Rust · English interface
</p>

[Download v1.3.29](https://github.com/leunami-onyx/aether-lens-pro/releases/tag/v1.3.29) · [Changelog](CHANGELOG.md) · [Feature parity](docs/FEATURE_PARITY.md) · [License](LICENSE)

## What this build is

One capture mode: **Direct Log Video**. PRESET picks
the log, never the codec: **S-Log, Apple Log, Apple
Log 2, V-Log, Canon Log 3, ARRI LogC3, F-Log, Samsung
Log, DaVinci Intermediate, ACEScct and Cineon Log**,
each with its native gamut, always recorded HEVC
10-bit. ProRes was removed in 1.3.15 (it never ran on
the test device). There is no Photo mode, no normal
Video mode, and no RAW video mode in this build.

## Pipeline

- **Main pipeline (every log preset):** RAW_SENSOR
  Bayer stream, GPU demosaic in fp16, white-balance
  gains, preset gamut matrix, preset transfer curve,
  P010 into
  an HEVC Main10 hardware encoder, AAC audio, saved to
  Movies/Aether. Dropped frames are counted; the measured
  frame rate is whatever the pipeline sustains.
- **Labelled fallbacks:** if the Bayer pipeline cannot run
  (no RAW stream, unsupported CFA, no Main10 P010 encoder,
  configure rejection, frame errors, or no frame written),
  recording continues on the HLG10 HAL 10-bit path when that
  chain is proven, otherwise labelled 8-bit Direct Log. The
  status line always names the fallback and the reason; a
  fallback file is never labelled 10-bit.
- **Preset selection is exact and persistent:** the
  chosen log records with its published curve/gamut
  definition (docs/LOG_AUDIT.md); S-Log, Apple Log and Apple Log 2 are
  device-proven recording so far; the other eight
  presets are implemented from published definitions
  and not yet device-proven. A stored ProRes/H264/8-bit
  choice from an older build migrates to HEVC 10-bit
  S-Log. Bitrate stays in the PRESET menu.
- **Idle preview follows the selected log curve** via
  the HAL tonemap (since 1.3.16; before that it was
  always S-Log3-like, so switching preset looked like
  nothing changed). Gamut applies only in the Bayer
  file and its recording preview.
- **Manual control:** focus distance with lock (no autofocus;
  tap focus is one correction, then exact lock), ISO, shutter,
  white balance presets and Kelvin, EV for auto exposure.
  The recording pipeline is the exact 1.3.7 pipeline (the
  last device-confirmed version) under the current UI:
  with shutter Auto, a manual ISO value is sent to the HAL
  as a hint under AE ON and may not be honoured exactly;
  exact manual exposure needs shutter manual (software
  Auto ISO) or both ISO and shutter manual (AE OFF).
- **Readout:** the camera-settings row is fixed
  vertically at the right edge in portrait and
  landscape alike, never hidden in portrait. The
  tap-focus popup mirrors it on the left at the same
  strip length and text size, always outside the
  preview frame.
- **Sliders:** exactly like Aether Lens, minus left
  and plus right of every manual slider (fine step,
  hold to repeat), cream track, white thumb.
- **Stabilization:** Off, OIS Only, Rust EIS, or OIS + Rust
  EIS. HAL EIS is always requested OFF. Diagnostics report
  `eisNative` (a Rust EIS entry point really executed) and
  `eisNativeCalls` (gyro corrections) separately; opening
  About never resets a running correction.
- **Monitoring:** histogram with real shadow/highlight clip
  percentages, zebra, focus peaking, false color, audio meter,
  storage estimate. Preview only, never recorded.

## Device evidence so far

S-Log, Apple Log and Apple Log 2 have recorded on the
developer's device as HEVC Main10 10-bit log files. One
raw Apple Log 2 file measured 3840x2160, about 70.8 Mbps,
and about 58.3 fps average over a short 4K60 clip, so
sustained full 60 fps is not claimed. The other eight log
presets are not yet device-proven. The 1.3.25 container
colour-tag change (log transfers tagged SDR video instead
of being read by galleries as HLG HDR) and the 1.3.26
browsable-gallery button are not yet device-proven.
In 1.3.29, zoom and Rust EIS during Bayer recording,
the recording-preview normalization LUT (preview only;
the file stays clean LOG), and the RENDER menu
(Rec.709 HEVC Main10 10-bit by default, 8-bit H.264
for upload) are device-proven. Status for the rest
remains TESTING, not VERIFIED; see
docs/FEATURE_PARITY.md.

## Limitations

- Absolute colour is approximate: WB gains from the
  timestamp-matched CaptureResult are applied as
  reported in the Bayer pipeline (unity gains when there
  is no match or no gains, exactly as in 1.3.7) and
  sensor RGB is treated as BT.709 before the
  S-Gamut3.Cine matrix; no HAL colour correction matrix
  is composed. Exact colour is not claimed. The
  container is tagged BT.2020, and the log gamut/curve
  must be reinterpreted in grading.
- Status TESTING, not VERIFIED for features beyond
  the device-proven scope above. No emulator
  screenshot is claimed.
- Since 1.3.27 zoom and Rust EIS apply during Bayer
  recording as a crop window in the GPU demosaic (the
  RAW readout stays full sensor); device-proven in
  1.3.29.
  The recording preview can show the bundled
  normalization LUT (preview only, file stays clean
  LOG), and the RENDER menu applies that LUT to a
  recorded LOG file, writing Rec.709 HEVC Main10
  10-bit by default or 8-bit H.264 for upload.
  Known from the 1.3.26 audit: the permanent readout can
  still name the selected preset and LOG HEVC 10-bit
  even when a fallback pipeline is running.
  Auto exposure is not the strength of this app; manual
  control is.
- The Bayer pipeline needs a RAW_SENSOR stream with a Bayer
  CFA (RGGB/GRBG/GBRG/BGGR) and an HEVC Main10 encoder with
  P010 input. Without them only the labelled fallbacks run.
- Highlights already clipped by the sensor cannot be
  recovered. ISO, shutter, focus, stabilization, resolution,
  and frame rate are limited by the device HAL.
- OIS can only be disabled when the HAL exposes the official
  Camera2 OIS OFF mode.

## Building from source

Requirements: JDK 21 and Android SDK platform 36.

```bash
./gradlew assembleDebug
```

The logic core in `rust/aether-core` is written in Rust and
ships as a native arm64 library (`libaether_core.so`, built by
`rust/build-android.sh`). Without it, an equivalent Kotlin
fallback runs and diagnostics report `eisNative=false`
honestly.

## Credit

Conceived, designed, and directed by Imanuel. Developed with
AI assistance, tested on real hardware.

## License

MIT. Copyright (c) 2026 Imanuel · Aether Studio.
See [LICENSE](LICENSE).
