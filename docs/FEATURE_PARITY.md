# Aether Lens Pro feature parity vs MotionCam Pro (clean-room)

Status: NOT ANALYZED / ANALYZED / IMPLEMENTED / TESTING / VERIFIED / BLOCKED.
VERIFIED only after real device test. Analysis: MOTIONCAM_CLONE_ANALYSIS.md.
Current build: 1.3.17 (versionCode 21), Direct Log Video only. Pipeline exact 1.3.7, PRESET picks the log, idle preview follows the selected curve, readout fixed vertically at the right edge in portrait and landscape.

| Feature | Status | Note |
|---|---|---|
| Direct Log Video, only mode | TESTING | One mode in UI and settings restore. No Photo, normal Video, or RAW mode reachable in this build |
| Direct Log 10-bit Bayer pipeline (main) | TESTING | RAW_SENSOR Bayer -> GLES3 demosaic fp16 -> preset gamut matrix -> preset log curve (S-Log3 default; 11 log presets since 1.3.15) -> P010 -> HEVC Main10. Device file evidence 1.3.x: HEVC Main10 yuv420p10le BT.2020 HLG 1080p, measured about 1.8 Mbps against a far higher request, so achieved bitrate/fps NOT proven. Absolute colour approximate, not claimed exact: 1.3.13 restored the exact 1.3.7 colour path (matched CaptureResult gains as reported, unity otherwise, gamut matrix once, no seed/reuse, no colour error status); device proof pending. Container tagged BT.2020, log gamut/curve reinterpreted in grading |
| Bayer failure fallback | TESTING | Unsupported/missing CFA fails at prepare; consecutive frame errors before first written frame and an 8 s no-frame-written watchdog abort to HLG10 HAL, then labelled 8-bit, reason shown. No empty-file recording. Device proof pending |
| HLG10 HAL 10-bit fallback | TESTING | Only when HLG10 profile + Main10 + P010 chain proven; labelled fallback, not the main pipeline |
| Direct Log 8-bit fallback | TESTING | Labelled fallback only when the 10-bit chain cannot run; HEVC 8-bit/H264 choices removed from UI in 1.3.7, stored choices migrate to the S-Log preset. Status says 8-bit |
| Idle preview curve | TESTING | Since 1.3.16 idle preview HAL tonemap encodes the selected preset curve (was always S-Log3-like, so preset switches looked unchanged on screen; Bayer file/recording preview already followed the preset). Gamut not applied idle; label "Preview <preset> curve idle". Not preview=file while idle; device proof pending |
| Direct Log menus | TESTING | PRESET panel holds 11 log preset rows (curve + native gamut) plus bitrate (1.3.15); preset never picks a codec, codec always HEVC 10-bit. LUT, Tone Curve and other codec entries removed |
| Tone Curve editor | BLOCKED | Not available; entry removed from UI in 1.3.7 |
| LUT .cube import | BLOCKED | Not available; entry removed from UI in 1.3.7 |
| ProRes | BLOCKED | Removed cleanly in 1.3.15: never ran on the test device, not forced. Stored choice migrates to HEVC 10-bit S-Log |
| Photo JPEG / DNG RAW stills | BLOCKED | Code exists in tree but unreachable: no Photo mode in UI, settings force Direct Log. Downgraded from TESTING in 1.3.3 audit |
| RAW video DNG sequence | BLOCKED | Code exists in tree but unreachable in this build. Downgraded from TESTING in 1.3.3 audit |
| Burst photo / timelapse | ANALYZED | Possible universal, not present |
| Manual focus/tap lock/no autofocus | TESTING | Rust verdict, device proof pending |
| Manual ISO/shutter/WB Kelvin/EV | TESTING | Exact 1.3.7 exposure: AE OFF only software Auto ISO or both manual; manual ISO + shutter Auto is an AE ON hint and may not be honoured exactly (trade-off of the 1.3.7 revert). Device proof pending |
| Histogram clip percentages | TESTING | Real shadow (lum<=2) / highlight (channel>=250) percentages from preview sample since 1.3.3; were static 0.0% labels before. Zebra/peaking/false color from displayed preview |
| Bitrate/codec/resolution/fps | TESTING | HAL-dependent. 1.3.3 bitrate clamp uses hardware encoder range, not first-listed encoder; achieved file bitrate still unproven (see 1.8 Mbps evidence) |
| Stabilizer OIS + Rust EIS | TESTING | eisNative=true only after a Rust EIS entry point executes; eisNativeCalls counts gyro corrections. About no longer calls eisReset. 1.3.2 device: eisNative=true, eisNativeCalls=0, stabilizer OFF, gyro uncalibrated. Gyro correction proof pending: OIS+RUST EIS, move phone, calls must rise |
| Recording lifecycle | TESTING | 1.3.3: start() resets stale flags when no pipeline active; stop/pause during starting cancels, during finalizing completion cannot be lost to a quit handler (post-or-run). Device proof pending |
| Audio AAC + meter | TESTING | Input/preset selection ANALYZED |
| Multi physical lens | ANALYZED | Only lenses HAL exposes |
| Pause recording, aspect guides, level | ANALYZED | Possible |
| Settings/storage SAF/scene | ANALYZED | Possible |
| Force hidden RAW/lens | BLOCKED | Needs root/vendor, not universal |

Similarity honest estimate: layout about 55-60%, overall function about
35-40%; nothing VERIFIED until device retest. Readout
always visible, fixed vertically at the right edge in
portrait and landscape, never hidden in portrait.
No emulator screenshot claim (no KVM on the build server).

## Direct Log curves and gamuts (audit 2026-12-17)

Full audit, formulas, anchors and sources: LOG_AUDIT.md.
Since 1.3.7 only S-Log3 / S-Gamut3.Cine is offered, in
the S-Log and ProRes presets; the other audited curves
and gamuts were removed from the UI and presets.
S-Log3/S-Gamut3.Cine: TESTING, published definition,
device proof pending. Absolute colour approximate and
not claimed exact since the 1.3.13 revert to the exact
1.3.7 WB gains + gamut matrix only (see LOG_AUDIT.md).
Nothing VERIFIED.
