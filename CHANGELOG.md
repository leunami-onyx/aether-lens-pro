## 1.3.29

- Render stride fix: the encoder's KEY_STRIDE is in
  bytes, but the 10-bit P010 pack treated it as samples,
  doubling the frame size and breaking the layout when
  the encoder reported a byte stride (e.g. 7680 for
  width 3840). The stride is now converted to samples
  for 10-bit; the 8-bit NV12 path is unchanged. Colour
  constants, range, and Cb/Cr order untouched.
- Render decoder fallback now resets the decoder before
  the second configure after P010 configure fails.
- Device-proven: zoom, Rust EIS, recording preview,
  recorded file, and 10-bit and 8-bit render. UI
  remains the 1.3.20 state.

## 1.3.28

- Render 10-bit neutral chroma constants corrected
  (the first render build would have produced a
  strong green cast); Preview LUT toggle during
  recording and RENDER button overlap fixed.

## 1.3.27 (zoom + Rust EIS in Bayer recording)

- Zoom and Rust EIS now apply during Bayer Direct Log
  recording. Root cause of the 1.3.26 audit finding: the
  HAL request forced the full-sensor crop region and the
  demosaic shader always mapped the output onto the whole
  RAW frame, so zoom/EIS silently did nothing in the file.
  The RAW readout stays full sensor (cropped RAW is
  rejected by many HALs); the crop window now lives in
  the Bayer GPU demosaic (BayerCropMath), read per frame,
  so zoom animation and gyro correction apply to the
  recorded file and the recording preview identically.
  Zoom 1x with EIS off is the exact previous mapping.
  S-Log/codec/log pipeline and the 1.3.20 UI untouched.
- Preview LUT: the bundled normalization LUT for the
  selected preset is applied to the recording preview
  only (PRESET menu toggle, default on). The recorded
  file stays clean LOG; the LUT is never baked in.
- RENDER menu (bottom dock, its own screen, not
  settings): pick a recorded LOG file, choose the
  preset it was recorded with, apply the bundled
  normalization LUT, and write a Rec.709 file to
  Movies/Aether. Default output HEVC Main10 10-bit
  Rec.709; 8-bit H.264 Rec.709 is the upload-ready
  option. Audio is copied through; the LOG source is
  never modified. Normalization LUTs are now bundled
  for preview/render; the separate .cube pack remains.
  Device proof followed in 1.3.29.

## 1.3.26

- Gallery button fix: 1.3.25 opened a video player
  ("Couldn't play this video") because ACTION_VIEW on the
  MediaStore video collection is treated as a playable
  item. openGallery() now tries CATEGORY_APP_GALLERY,
  then image-collection directory intents, then ACTION_PICK,
  with the media picker as last fallback, opening a
  browsable gallery grid instead of a player.
- No other change: UI remains the 1.3.20 state, container
  colour tag fix (COLOR_TRANSFER_SDR_VIDEO) retained,
  codec/log pipeline untouched.

## 1.3.25 (container tag + browsable gallery)

- UI reverted to the shipped 1.3.20 state (1.3.24 was
  an exact 1.3.20 repack): bottom dock PRESET/ADJUST/
  FOCUS/WB text buttons with dot indicators, grey
  selected background on top toggles, single-line
  readout, PRESET menu 300dp, FPS/resolution menus
  180dp, top menus full width under the dock, notch
  raise/radius and icon sizes back to 1.3.20 values,
  no dock glide animation, About text back to 1.3.20.
  Layout/drawables verified against the 1.3.20 APK.
- Container colour tag: log transfers now tagged SDR
  video transfer instead of LINEAR (which the
  encoder/muxer wrote as HLG), so galleries no longer
  read log files as HDR and ramp brightness. BT.2020
  standard and limited range kept; HLG/PQ presets keep
  their real tags. TenBitRecorder HLG10 fallback is a
  real HLG stream and keeps its HLG tag. Codec/log
  pipeline otherwise untouched. Tag fix unproven
  until a device recording is checked.
- Gallery button opens the browsable gallery
  (MediaStore collection) so earlier files can be
  reached, not only the latest item; media picker
  remains the fallback.
  Status TESTING, not VERIFIED.

## 1.3.23 (only PRESET content rotates)

## 1.3.24 (back to 1.3.20 UI)
- Exact 1.3.20 build repacked as versionCode 28 so it
  installs over 1.3.23 without uninstall. Codec and log
  untouched. Source UI still holds 1.3.21-1.3.23 changes;
  revert source before the next feature build.

  active raise reduced, notch radius matched with a
  precise gap around the white circle.
- Only PRESET inner content rotates in landscape;
  its background bounds stay fixed. ADJUST, FPS,
  resolution, FOCUS and WB stay upright, content
  anchored near the bottom dock.
  Status TESTING, not VERIFIED.

## 1.3.22 (round active icon)
- AUTO/LOCK/RESET active background is a smaller
  capsule. About: concise highlights, manual rules,
  short limitations, dash-list diagnostics.
- Bottom menus full width, fixed half-viewfinder
  height, attached to the dock, scrollable inside;
  in landscape the menu rotates, size unchanged.
- Stabilizer icon arcs inset so they no longer clip.
- Active dock icon sits in a perfect white circle,
  never a stretched oval. Text chips keep the capsule.
  Status TESTING, not VERIFIED.

## 1.3.21 (bold active icon, no background)
- Right readout wraps to two lines. Notice popup no
  longer shrinks away in Full ratio; it overlays the
  preview edge at readout size.
- Dock waterdrop animates smoothly: notch and raised
  item glide 260ms decelerate, no snap.
- Bottom dock PRESET/ADJUST/FOCUS/WB are icons now;
  resolution and FPS keep dynamic text chips.
- Active top-dock toggle is a bold icon only: no grey
  background block stacking against the waterdrop
  circle. Top menus smaller, aligned under the dock.
  Status TESTING, not VERIFIED.

## 1.3.20 (waterdrop dock background)
- Top dock waterdrop only for menu-opening items
  (monitor, ratio, stabilizer); tap focus and torch
  toggles never activate it.
- Bottom dock container transparent so the notch scoop
  reveals the preview and the raised white pill reads
  as a waterdrop, per device screenshot. Amber accent
  replaced with white: black and white theme. EV info
  text corrected. Status TESTING, not VERIFIED.

## 1.3.19 (slider follows touch)
- Slider drag follows the touch exactly again, no
  1-step clamp. Minus/plus buttons still step 4.
- PRESET menu smaller. WB panel header removed.
- Ruler tick slider style from Imanuel's reference:
  tick marks in a rounded track, tall needle thumb,
  adapted to the black skin.
- Notch dock style from Imanuel's reference: black
  rounded bar, raised white circle in a scooped notch
  at the active item, top dock flipped. Black and
  white only.
- FPS and resolution are menus listing the
  HAL-supported options; dock chips stay dynamic,
  always showing the selected value.
  EV fully manual and LANDSCAPE focus from 1.3.18
  unchanged. Status TESTING, not VERIFIED.

## 1.3.18 (EV works fully manual)
- EV now also works with manual/locked ISO and shutter:
  AE is off there, so EV offsets ISO gain (effective
  ISO = manual ISO x 2^EV, clamped to the sensor ISO
  range) and shutter is untouched, keeping motion blur
  as chosen. Auto paths unchanged: EV still shifts the
  software metering target or HAL AE compensation, never
  applied twice.
- Sliders move 1 step per slide movement, focus
  included; minus/plus buttons step 4.
- LANDSCAPE focus button beside LOCK, like Aether
  Lens: scenery focus held at infinity, AF OFF, until
  switched off, tapped, or the manual slider moves.
  S-Log pipeline untouched. Status TESTING, not
  VERIFIED; device proof pending.

## 1.3.17 (readout always visible)
- Camera-settings readout now stays on screen in
  portrait too: same vertical strip fixed at the right
  edge as in landscape (rotated 90 degrees in portrait,
  upright for the held side in landscape), centred
  between the docks and scaled to fit. It no longer
  disappears when the phone is portrait. The tap-focus
  popup mirrors it on the left: vertical strip fixed at
  the left edge, same strip length and same small text
  size (11sp at the readout fit scale) as the readout,
  and never inside the preview frame: its thickness is
  capped by the margin left of the frame. Sliders are
  now exactly like Aether Lens: 44dp rows, 62dp
  label/value stack, minus left and plus right of each
  slider (fine 5/1000 step, hold to repeat), 40dp
  slider, cream 3dp track, white 21dp thumb. Pipeline
  untouched. Status TESTING, not VERIFIED; device proof
  pending.

## 1.3.16 (idle preview follows the selected log)
- Audit answer: switching log preset looked unchanged
  because the idle HAL tonemap always encoded an
  S-Log3-like curve, whatever preset was selected. The
  Bayer recording path already applied the selected
  curve/gamut to recording preview and file, so the
  file did change; only the idle screen did not. Log
  curves are not identical either: 18% grey encodes to
  about 0.411 S-Log3, 0.488 Apple Log, 0.528 Samsung
  Log, 0.336 DaVinci Intermediate.
- Idle preview tonemap now encodes the selected preset
  curve (published ColorPipeline definition). S-Log
  keeps the exact legacy Rust S-Log3-like curve and the
  proven 1.3.7 recording pipeline is untouched. Gamut
  is still not applied idle (HAL preview AWB auto
  ignores a colour matrix); gamut applies while
  recording. Labels updated: histogram "Preview
  <preset> curve idle", preset note and About state
  curve-only idle preview.
- Software Auto ISO metering inverts the selected idle
  curve and targets the same scene level per curve;
  S-Log metering values are unchanged (target 0.398,
  highlight p98 limit 0.585). The S-Log-encoded
  fracAbove56 highlight bucket only applies to S-Log;
  other curves use their p98 limit.
- Fallbacks unchanged and labelled: HLG10 HAL file is
  HLG whatever preset is selected, 8-bit fallback now
  records the selected curve through the same tonemap.
- Status TESTING, not VERIFIED; device proof pending:
  switch S-Log to Apple Log idle, preview must visibly
  lift (grey 0.411 to 0.488); DaVinci Intermediate
  must visibly darken.

## 1.3.15 (ProRes removed, PRESET picks the log)
- ProRes removed cleanly: encoder, MOV writer, codec
  enum value, preset row, caps and tests deleted. It
  still did not run on the test device, so it is not
  forced or kept as a dead toggle. A stored ProRes
  choice migrates to HEVC 10-bit S-Log.
- PRESET now picks the log, never the codec: S-Log,
  Apple Log, Apple Log 2, V-Log, Canon Log 3, ARRI
  LogC3 (EI 800), F-Log, Samsung Log, DaVinci
  Intermediate, ACEScct and Cineon Log, each paired
  with its native gamut (S-Gamut3.Cine, Rec.2020,
  Apple Wide Gamut, V-Gamut, Cinema Gamut, Wide
  Gamut 3, Rec.2020, Rec.2020, DaVinci Wide Gamut,
  ACES AP1, Rec.2020) from the published definitions
  audited in docs/LOG_AUDIT.md. Codec is always HEVC
  10-bit; bitrate stays in the PRESET menu below the
  log list. The proven 1.3.7 S-Log pipeline is
  untouched; other presets share it with their own
  curve/gamut and are not yet device-proven.
- ADJUST panel rotation fixed upright like FOCUS/WB:
  it no longer rotates with the phone.
- Status TESTING, not VERIFIED; device proof pending.

## 1.3.14
- ProRes only; the S-Log pipeline is untouched from
  1.3.12/1.3.7. Root cause of "Bayer GPU demosaic
  unavailable" with ProRes at 4K60: in the RAW_INTEGER
  shader variant uRawScale is declared but unused (only
  the R16F fallback scales by it), so the driver
  optimizes it out, glGetUniformLocation returns -1,
  and requiring the location failed GPU create() before
  the first frame. S-Log hid the same failure behind
  its labelled HLG10/8-bit fallback; ProRes has no
  fallback, so it showed. The ProRes path now accepts
  the inactive uniform (glUniform on -1 is a GLES
  no-op); the S-Log path keeps the strict check.
- Honest ProRes cap: software encode plus CPU
  conversion cannot sustain 4K60, so ProRes records at
  most a 1920 long side and 30 fps whatever is
  selected, labelled in the preset row, preset note,
  readout (effective size/fps), and recording status.
  A GPU failure now reports the specific reason and
  effective size/fps instead of a generic unavailable.
  Sustained fps at the cap is still measured, dropped
  frames counted, not promised. Status TESTING, not
  VERIFIED; device proof pending.

## 1.3.13
- ProRes only; the S-Log pipeline is untouched from
  1.3.12/1.3.7. Audit answer: ProRes is a codec, not a
  log curve, so ProRes S-Log3 is valid and is not
  required to be Apple Log. No nclc transfer code
  exists for S-Log3 or Apple Log, so the MOV and frame
  header keep BT.2020 primaries/matrix with transfer
  unspecified (2), and the file now names S-Log3 /
  S-Gamut3.Cine in a QuickTime comment for grading
  instead of being mistagged. Sample MOV decoded
  externally as ProRes HQ apch, yuv422p10le, BT.2020.
  Fixes: real capture timestamps in stts so dropped
  frames lengthen sample durations instead of speeding
  the file up, and slice/plane 16-bit size overflow
  retries with narrower slices then coarser quantiser
  instead of truncating. Many Android gallery players
  cannot decode ProRes at all; use an editor such as
  DaVinci Resolve. Sustained fps still not proven.

## 1.3.12
- S-Log/ProRes pipeline restored exactly to 1.3.7, the
  last version confirmed working on device, while the
  1.3.11 UI/layout is kept (camera-icon top dock,
  PRESET/ADJUST/FOCUS/WB, tap focus in the top dock,
  zoom right of record, gallery left of record, 3x3
  grid always on, modern record button, saved settings
  restore). Colour: WB gains from the timestamp-matched
  CaptureResult as reported, unity gains with no match
  or no gains, gamut matrix computed once; the 1.3.8
  to 1.3.11 seed/reuse gains layer is removed. Bayer
  GPU: exact 1.3.7 shader (RAW_INTEGER without
  uRawScale scaling), uRawScale location required,
  EXT_color_buffer_float/half_float fatal again, EGL
  config only the two alpha-8 steps, generic GPU create
  error message. Exposure: exact 1.3.7 applySettings
  (AE fps range always requested, AE OFF only for
  software Auto ISO or both manual, frame duration
  1e9/fps, AE ON branch sends the manual component as
  a hint plus EV and tap AE lock, old tap-lock
  signature), software metering is Auto ISO only, and
  the manual-not-honoured warning is removed.
- Trade-off, stated honestly: manual ISO with shutter
  Auto returns to 1.3.7 behaviour. The ISO value is a
  hint under HAL AE ON and may not be honoured exactly;
  the 1.3.8 software auto-shutter fix is removed with
  the rest of that layer. About no longer claims exact
  manual ISO in that combination.
- Camera-settings readout is landscape only and fixed
  at the right edge; it is gone by default and hidden
  in portrait. The portrait placement branch is
  removed; the landscape placement is unchanged.
- Status TESTING, not VERIFIED; ready to test, not yet
  proven on device. No emulator screenshot claim (no
  KVM on the build server).

## 1.3.11
- S-Log colour reverted to the proven 1.3.1-1.3.7
  behaviour: WB gains from the matched CaptureResult
  (else last usable preview/earlier gains, else unity
  gains) plus the S-Gamut3.Cine gamut matrix only. The
  1.3.8 absolute-colour layer (HAL CCM composition, DNG
  characteristics calibration, labelled
  uncalibrated/approximate fallback) is removed; on the
  developer's device it showed a "Colour uncalibrated"
  error on every recording because the HAL reports no
  usable WB gains on the RAW stream. No colour error or
  status is shown while recording; the gains source is
  logged only. Absolute colour is approximate (sensor
  RGB treated as BT.709, no HAL colour correction
  matrix composed) and exact colour is not claimed;
  stated in About/README, not as a recording error.
- Top dock icons redrawn as original camera-style
  glyphs (switch-camera lens arrows, field monitor with
  waveform, framing brackets, IS lens arcs, AF brackets,
  flash bolt); same order, ids and functions.
- Settings readout fixed at the right edge in portrait
  and landscape: anchored deterministically against the
  right edge and the bottom dock top, so it no longer
  shifts or vanishes when panels open or status changes.
- Rest of UI/layout unchanged from 1.3.10. ProRes preset
  unchanged through the same Bayer pipeline. Manual ISO
  fix from 1.3.8 kept. Status TESTING, not VERIFIED;
  device proof pending, no emulator screenshot claim
  (no KVM on the build server).

## 1.3.10
- Top dock all icons (logo, refresh, monitor, ratio, stabilizer, tap focus, torch), no text chips.
- Camera readout fixed anchor right side in portrait and landscape, no placement animation; important status joins the fixed readout.
- Popup notice only for tap focus and lock/unlock style transient confirmations.

## 1.3.9
- WB gains: Bayer pipeline seeded with last usable preview AWB gains/transform (manual/locked WB honoured); latest usable CaptureResult pair kept even when RAW timestamps do not match, so no uncalibrated error when gains exist anywhere. Approximate label only when truly unavailable.
- Camera settings readout now shows in portrait too: one horizontal row, right-aligned above bottom dock; landscape unchanged.
- FOCUS and WB panels no longer rotate with device; always upright above bottom dock.

## Unreleased (absolute colour composition, no version bump)
- Manual ISO slider fixed: ISO manual/locked with shutter
  Auto used to stay in HAL AE ON, where SENSOR_SENSITIVITY
  is only a hint many HALs ignore, so the slider moved on
  screen and exposure never changed (the state Reset leaves
  behind). Any manual/locked component now forces AE OFF
  with the exact value requested; the remaining Auto
  component is driven by software metering, ISO-only as
  before and now shutter-only as its mirror (stock-AE
  deadband/slew/hold, even-denominator quantization, capped
  at one frame). Frame duration is never shorter than the
  exposure, so a slow manual shutter is not clamped back to
  the frame time, and the AE fps range is only requested
  when HAL AE owns exposure. EV biases both software loops
  and is inactive only when both are manual. WB manual
  chosen before AWB convergence is now applied when the
  first converged pair arrives, also in LOG. Unit tests in
  ManualExposure138Test; device proof pending, TESTING not
  VERIFIED.
- Dock: bottom LOG chip renamed PRESET; WB moved out of
  MANUAL into its own WB panel (Kelvin slider, presets,
  LOCK, same request path); TAP FOCUS moved to the top
  dock, right of STAB. MANUAL renamed ADJUST (ISO,
  shutter, EV only) and focus moved out of it into its
  own compact FOCUS panel right of ADJUST (same slider
  and LOCK ids and request path), sitting just above the
  bottom dock with rotation locked to the same upright
  steps as the other bottom panels. PRESET, ADJUST,
  FOCUS and WB panels are mutually exclusive. Bottom
  dock is now resolution, FPS, PRESET, ADJUST, FOCUS, WB.
- Bayer Direct Log now composes absolute colour before
  S-Gamut3.Cine/S-Log3: per-frame CaptureResult
  COLOR_CORRECTION_TRANSFORM + COLOR_CORRECTION_GAINS +
  COLOR_CORRECTION_MODE (gamut x CCM, FAST/HIGH_QUALITY
  labelled roughly correct per Android), else the
  characteristics calibration (SENSOR_REFERENCE_ILLUMINANT1/2,
  SENSOR_FORWARD_MATRIX1/2, SENSOR_CALIBRATION_TRANSFORM1/2,
  SENSOR_COLOR_TRANSFORM1/2; DNG dual-illuminant inverse-CCT
  interpolation, Bradford D50 to D65), else a labelled
  approximate/uncalibrated fallback in the status line and
  log with per-source frame counters. Unmatched frames reuse
  the last paired gains/matrix instead of silent unity gains.
  Preview and file share the composed matrix. Unit tests in
  HalColorCorrectionTest; device proof pending, TESTING not
  VERIFIED.
- Bayer GPU "demosaic unavailable on this device" root
  cause fixed: uRawScale was unused in the R16UI shader
  variant, so the driver optimised the uniform out
  (location -1) and cacheUniformLocations failed create()
  before any frame. The shader now uses uRawScale in both
  variants (scale 1.0 integer, 65535 R16F), the location
  is optional, the RGBA16F extension list no longer
  hard-fails ahead of the FBO completeness probe, EGL
  config selection falls back to looser ES3 configs, and
  a create failure now reports the processor's actual
  reason plus raw/output sizes instead of a generic
  unavailable message.

## 1.3.7 (S-Log and ProRes presets only)
- Only two presets remain: S-Log (HEVC 10-bit) and ProRes
  (software 10-bit 4:2:2), both S-Log3 / S-Gamut3.Cine.
  All other log curves, colour spaces, codecs (HEVC
  8-bit, H264, DNG frames), LUT and Tone Curve entries
  were removed from the UI. Stored gamut/curve/codec
  choices from older builds migrate to S-Log3 /
  S-Gamut3.Cine and the S-Log preset (a stored ProRes
  choice stays ProRes).
- Layout unchanged from 1.3.6: clean preview with the
  small right-side readout rotating with the device,
  Lens-style dock and skin; the LOG panel now holds only
  the two preset rows and bitrate.

## 1.3.6 (duplicate toggles removed, clean preview, Lens dock, colour re-audit)
- Duplicate-function controls removed: histogram, storage,
  codec, transfer, EV, tools/monitor, tap focus, ratio,
  stabilizer and torch each have exactly one control now.
  Codec/bitrate/color space/transfer/LUT/presets live only
  in LOG (Output Format); monitor tools only in MONITOR;
  ratio/stabilizer/torch/refresh only in the top dock.
- Preview is clean: only the small camera-settings readout
  on the right, plain text, no box, rotating with the
  device. Format bar, side panels, storage/audio bars and
  the Direct Preview label are gone.
- Dock follows Aether Lens: slim black top dock, segmented
  mode bar (resolution, FPS, LOG, MANUAL, TAP FOCUS), zoom
  chip left, record centre, notice right.
- Colour re-audit, one by one: all 15 transfer curves and
  13 colour spaces checked against published definitions
  (docs/LOG_AUDIT.md). GLSL preview constants match the
  CPU file path curve for curve; recording preview and
  file share gamut matrix and transfer. ARRI LogC3 label
  now states EI 800. Honest limits kept in the UI note:
  idle preview is S-Log3-like, absolute colour approximate
  until the HAL colour correction matrix is composed,
  container tagged BT.2020 HLG/PQ/Linear, 8-bit fallback
  approximates the selected curve/gamut, Auto and Camera
  Native are not exact definitions.

## 1.3.5 (clean Lens skin, ProRes save fix, device proof pending)
- Clean Aether Lens skin: black panels, cream text, yellow
  active state. Active function readouts are plain text on
  the right side with no box.
- ProRes Compatible fix: a finished MOV was written and
  then reported as failed, so the pending file was deleted.
  Stop now returns the real finish result. Frames stream to
  the MOV as they encode instead of accumulating in RAM.
- ProRes encoder audit: separable DCT and primitive bit
  writer; a generated 320x180 MOV decoded externally as
  ProRes HQ, yuv422p10le, 10-bit. Transfer tagging is HLG
  18 / PQ 16 / BT.709 1 / sRGB 13 / Linear 8, unspecified
  for log curves. Software encoding is video-only and the
  sustained frame rate is measured with drops counted; it
  is not proven real-time at high resolution on device.
- If the Bayer pipeline cannot run for a ProRes selection,
  recording stops with the reason; no HEVC/H264 file is
  silently substituted.

## 1.3.4
- Clean minimal UI like Aether Lens: no boxes/bars, active readouts plain text on the right, menus unchanged.
- ProRes Compatible software encoder clean-room from SMPTE RDD 36: 10-bit 4:2:2 MOV, video-only, no audio track.

# Changelog

## 1.3.3 (audit fixes, device proof pending)
- Lifecycle: start() resets proFinalizing/recordStarting/
  isRecording when no pipeline is active; stop/pause during
  starting cancels the pending pipeline and file, during
  finalizing the completion runs inline if the camera
  handler has quit instead of being dropped and locking the
  record button. Session callbacks likewise survive a quit
  handler. Record press during starting cancels.
- Bayer watchdog: unsupported or missing CFA fails at
  prepare; 10 consecutive frame errors before the first
  written frame, or 8 s with no frame written, abort to the
  labelled fallback chain instead of recording an empty
  file. Encoder errors notify once.
- Codec/depth persistent and exact: load() no longer forces
  log10Bit=true; a stored H264/8-bit selection records
  exactly that and never HEVC Main10 silently. Bitrate
  clamp now uses the hardware encoder range, not the
  first-listed encoder (device file evidence: HEVC Main10
  yuv420p10le BT.2020 HLG 1080p at about 1.8 Mbps measured;
  achieved bitrate still unproven).
- Honest surfaces: About/README/parity say Direct Log Video
  only, Bayer pipeline main, 15 transfer curves; Photo/RAW
  unreachable and downgraded; Tone Curve/LUT/ProRes/DNG
  labelled not available; idle preview labelled S-Log3-like,
  not the selected curve.
- Histogram shadow/highlight clip percentages are computed
  from the preview sample; they were static 0.0% labels.
- About no longer resets EIS; eisNative/eisNativeCalls
  reported as the engine left them.

## 1.3.2 (eisNative proof fix)
- Device test of 1.3.1: native=true and Direct Log record
  worked, but eisNative stayed false. Root cause: eisNative
  only turned true after a Rust EIS call, and in the default
  stabilizer OFF mode nothing ever called Rust EIS (gyro
  listener returns early), so the flag stayed false even
  though the library loaded. Fix: engine start now actually
  calls RustCore.eisReset() (nativeEisReset in Rust) before
  the mode check, and About calls it when nothing has yet
  this process. eisNative turns true only after that native
  call returns, never from loading alone. About diagnostics
  now also show eisNativeCalls (gyro corrections only) and
  the stabilizer mode, so a proven entry point with zero
  corrections in OFF mode is distinguishable from EIS
  actively correcting. Device proof pending.

## 1.3.1 (native load fix, record fallback)
- Fixed native=false on device: libaether_core.so shipped
  with no DT_NEEDED entries (rustc --as-needed dropped the
  empty stub libs), so bionic never loaded libm and dlopen
  failed on log10. Rebuilt with --no-as-needed after rustc's
  arguments; DT_NEEDED libdl/liblog/libm/libc verified in
  the APK. Build via rust/build-android.sh, which fails if
  any DT_NEEDED entry is missing.
- Record no longer ends with nothing saved when the first
  Direct Log pipeline is rejected: Bayer RAW-only session
  (preview rendered by our GPU, no preview+RAW stream
  combination, no LOG tonemap/crop on the RAW request),
  then HLG10 HEVC Main10, then labelled 8-bit Direct Log.
  Async configure failure, zero-frame watchdog, and
  pre-frame encoder/GPU errors all continue down the chain
  with the reason shown. Fallback files are never labelled
  10-bit. Device proof pending.

## 1.3.0 (MotionCam layout only, log audit)
- Inherited Aether Lens layout purged: no grid, gallery thumb,
  zoom pill, LANDSCAPE, monitor chip grid, or Lens manual panel.
  UI is MotionCam Direct Log layout only, dark-blue lists,
  black Quick Adjust/Output Format bottom panel.
- Every log/color space audited one by one against published
  open sources (docs/LOG_AUDIT.md); wrong formulas/matrices
  fixed, preview curve now equals file curve.
- Added F-Log (Fujifilm published formula) and Linear found
  in the dissected MotionCam base split. Device proof pending.

## 1.2.0 (Bayer Direct Log pipeline, Direct Log only)

- One mode: DIRECT LOG VIDEO. Photo/Video/RAW modes removed
  from the UI in this phase.
- MotionCam-class pipeline, clean-room: RAW_SENSOR Bayer
  stream, GLES3 demosaic fp16 with WB gains, gamut matrix
  (13 gamuts), transfer curve (13 curves, approximations
  labelled), P010 into HEVC Main10, AAC audio, preview from
  the same GPU shader. Bounded queue, Rust frame verdict,
  metadata paired by sensor timestamp, dropped frames and
  measured fps reported honestly.
- Complete Direct Log menus: codec, bitrate incl. 75 Mbps,
  color space and transfer function full lists, LUT (NO LUT;
  LUT loading not available, labelled), Quick Adjust,
  Output Format, Presets, Tone Curve, histogram, storage,
  EV/exposure/ISO/focus/temp, resolution, FPS.
- Rust native Bayer verdict/log/metadata symbols verified
  in the APK. Device proof pending.

## 1.1.0 (RAW video + LOG 10-bit chain)

- RAW VIDEO mode: real RAW_SENSOR stream written as a DNG
  sequence (frame_000001.dng ...) with manifest to
  Movies/Aether/RAW_<timestamp>, full sensor readout, manual
  settings apply, no audio. Bounded writer queue with Rust
  verdict; dropped frames counted, measured fps reported.
  Disabled honestly where the HAL exposes no RAW.
- Direct Log depth choice 8-BIT / 10-BIT HLG. 10-bit runs
  only where every link is probed on the device: HLG10
  dynamic range profile, HEVC Main10 encoder chosen by name,
  P010 input format. Own MediaCodec + MediaMuxer pipeline
  (BT.2020 HLG), output profile verified, AAC audio.
  Missing link: labelled 8-bit fallback with the reason.
- Rust native raw queue verdict and P010 quantization,
  symbols verified in the APK. Device proof pending.

## 1.0.0 (Aether Lens Pro, separate project)

- Pro layout: mode selector (Photo / Video / Direct Log) and
  Lens/Resolution/FPS cluster bottom-left, spanner tools top-left
  with histogram, zebra clipping, focus peaking, false color, OIS,
  brightness EV, and preview ratio.
- Photo mode captures JPEG stills to Pictures/Aether with the same
  manual focus/ISO/shutter/WB decisions. Direct Log mode is the
  existing flat LOG pipeline under a mode label.
- Photo format choice (JPEG / DNG RAW) in the tools panel, Photo
  mode only, remembered across launches. DNG is a real RAW_SENSOR
  capture at the largest size the HAL exposes, written with
  DngCreator to Pictures/Aether with the same manual decisions;
  where the HAL exposes no RAW, the DNG option is disabled and
  capture refuses instead of substituting JPEG. Device proof
  pending.
- RAW video is not implemented yet and is shown as unavailable.
  Separate applicationId com.leunami.aetherlenspro and its own
  signing key; installs alongside Aether Lens. Manual video, no-autofocus
  focus model, LOG preview=file, and Rust EIS are unchanged.

## 1.0.2

- Rust EIS now runs in the native Rust core. Gyro integration,
  intended-motion estimation, still detection, correction, and
  robust gyroscope calibration are computed in Rust; Kotlin only
  forwards gyro samples and applies the correction. Diagnostics
  report `eisNative=true` on the native path and fall back to an
  equivalent Kotlin controller only if the native library cannot
  load. Behaviour is unchanged: no panning while still at any
  strength, and still-phone calibration passes on a table.

## 1.0.1

- Gyroscope calibration now accepts normal still-phone sensor noise
  on a table. Movement is judged from sustained deviation with robust
  statistics, so single spikes no longer reject calibration, while
  real movement still does. A rejected calibration never overwrites
  the previous valid one.

## 1.0

- Manual focus distance, ISO, shutter, and white balance, with
  independent Auto/Lock where applicable. Shutter denominator is always
  a multiple of 2.
- No autofocus. Tap focus corrects to the subject distance, then
  locks exactly with no jitter until the next tap. LANDSCAPE toggle
  beside the focus lock holds distant focus for scenery. ISO Auto follows the tapped area to
  optimal and locks; locked or manual ISO is never changed by a tap.
- Locked shutter with stable Auto ISO that never hunts.
- 8-bit flat LOG with an S-Log3-like curve, identical in preview
  and file. Not genuine S-Log3, not S-Gamut, not 10-bit.
- Stabilization: Off, OIS Only, Rust EIS, OIS + Rust EIS. HAL EIS
  always OFF; calibrated gyro Rust EIS, adjustable strength, fixed
  crop, correction frozen when still. Gyroscope calibration in
  About.
- Smooth 1x / 2x / 3x / 5x center-crop zoom, Full sensor and 16:9,
  minimum 1080p, H.264 / H.265, recordings saved to Movies/Aether.
- English interface, uppercase dock and menu labels.
