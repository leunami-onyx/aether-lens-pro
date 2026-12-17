# Direct Log audit: every transfer curve and colour space

Audit date: 2026-12-17. Scope: `ColorPipeline.kt`,
`BayerPipelineMath.kt`, `BayerGpuProcessor.kt` (shader
curve/matrix), `ProPipeline.kt`, their unit tests, and the
log section of `docs/FEATURE_PARITY.md`. Preview/file
wiring in `BayerLogRecorder.kt`, `CameraEngine.kt` and
`MainActivity.kt` was traced read-only; fixes needed there
are listed at the end, not applied here.

Method: each of the 13 transfer choices and 13 colour
space choices was checked one by one against its published
definition from an open or vendor-public source (below).
Only published constants and equations were used; no
third-party code was copied. OpenColorIO and Colour
Science are BSD-licensed reference implementations of
those published definitions and were used as cross-checks,
not as code sources.

Scene-linear convention in this app: 0.18 is 18% grey,
0.9 a 90% white card, 1.0 nominal saturation / diffuse
white. Signal values below are normalised 0..1 (10-bit
full-range code = signal x 1023) unless stated.

## What was wrong before this audit

1. Four curves were invented generic logs (Apple Log,
   Canon Log 3, DaVinci Intermediate, Samsung Log). Three
   of them (Canon, DaVinci, Samsung) were not even
   monotonic: the linear toe ran downhill from the black
   anchor to below zero before the log segment rose.
2. S-Log3 was scaled by 0.9 in the file path, putting 18%
   grey at 0.399 instead of 420/1023 = 0.411, while the
   preview shader used the unscaled curve. Preview and
   file disagreed even for S-Log3.
3. Cineon was a rough log with a 0.9 scale and no black
   offset.
4. Preview always used an S-Log3-like shader curve
   whatever transfer was selected; only the file used the
   selected curve. Gamut matrix was shared, curve was not.
5. The GPU linear output (file path) was clamped to
   0..1, discarding highlight headroom above 1.0 from WB
   gains and negative values from wide-gamut matrices
   before the transfer curve ever saw them.
6. Gamut primaries were wrong for Panasonic Wide
   (green x 0.190, published 0.165), Sony S-Gamut3
   (Cinema) (used S-Gamut3 primaries, not .Cine), Canon
   Cinema (green y 0.830 / blue -0.050, published
   imaginary primaries 1.140 / -0.100), DaVinci Wide
   (rounded green/blue), ARRI Wide Gamut 3 (blue x
   0.086, published 0.0861), and Apple Log 2 (used
   Rec.2020; Apple Log 2 is Apple Wide Gamut).
7. ACES AP1 used a D65 white point; AP1 white is the
   ACES white (0.32168, 0.33767). No chromatic
   adaptation was applied.
8. HLG and PQ had no reference scaling: HLG put 18% grey
   at signal 0.672 (reference about 0.378) and PQ mapped
   x = 1 to 100 cd/m2 (signal 0.508), so tagged HDR files
   would display at the wrong brightness.
9. `exact` flags were inverted in places: Auto and
   Camera Native claimed exact, while several published
   gamuts were labelled approximations.
10. NaN input to `transfer()` produced NaN output.

## Transfer curves, one by one

Status is TESTING for all: formula verified against the
published definition and unit-tested, device proof still
pending. Nothing here is VERIFIED.

| Curve | Definition used now | Anchors 0 / 18% / 90% | Verdict |
|---|---|---|---|
| Cineon Log | Kodak Cineon printing density, OpenColorIO/Colour reference form: `(685 + 300*log10(x*(1-b)+b))/1023`, `b = 10^((95-685)/300)` | 0.093 / 0.457 / 0.656 | TESTING, fixed (was rough log) |
| REC.2020 HLG HDR | ITU-R BT.2100 / ARIB STD-B67 OETF, BT.2408 scaling: diffuse white x=1 at signal 0.75 | 0 / 0.378 / 0.729 | TESTING, scaling fixed |
| ST2084 PQ HDR | SMPTE ST 2084 inverse EOTF, x=1 mapped to 203 cd/m2 (BT.2408 SDR reference white) | 0 / 0.411 / 0.570 | TESTING, scaling fixed |
| BT.709 | ITU-R BT.709 OETF (1.099, 0.45, 4.5 toe) | 0 / 0.409 / 0.949 | TESTING, was correct |
| sRGB | IEC 61966-2-1 piecewise OETF | 0 / 0.461 / 0.955 | TESTING, was correct |
| Panasonic VLOG | Panasonic V-Log/V-Gamut Reference Manual 2014 | 0.125 / 0.423 / 0.588 | TESTING, was correct |
| Davinci Intermediate | Blackmagic DaVinci Wide Gamut/Intermediate spec v1.1: linear toe 10.44426855 below 0.00262409, `(log2(x+0.0075)+7)*0.07329248` above; x=100 at signal 1.0 | 0 / 0.336 / 0.503 | TESTING, fixed (was generic, non-monotonic) |
| ACES CCT | Academy ACEScct S-2016-001 piecewise log2 | 0.073 / 0.414 / 0.546 | TESTING, was correct |
| Canon Log 3 | Canon Log Gamma Curves white paper 2018, equation coordinate = reflectance/0.9, three segments incl. negative log branch | 0.125 / 0.343 / 0.564 | TESTING, fixed (was generic, non-monotonic) |
| Sony S-Log3 | Sony technical summary 2014: 95/420/598 codes at 0/18/90% | 0.093 / 0.411 / 0.584 | TESTING, 0.9 scale removed |
| Apple Log | Apple Log Profile white paper: quadratic toe below 0.01, `0.08550479*log2(x+0.00964052)+0.69336945` above; same curve in Apple Log 2 | 0.150 / 0.488 / 0.682 | TESTING, fixed (was generic) |
| ARRI LogC3 | ARRI Log C Curve document, EI 800 constants (label does not state EI yet) | 0.093 / 0.391 / 0.559 | TESTING, was correct |
| Samsung Log | Samsung Log white paper (Samsung Developer): two log segments joining at 1%, codes 128/540/725/1023 at 0/18/90/1200%, code 0 at -5% | 0.125 / 0.528 / 0.709 | TESTING, fixed (was generic, non-monotonic) |

Notes:

- Every curve is monotonic over -0.04..20, clamped to
  signal 0..1 only at encode time, and has an inverse
  (`ColorPipeline.inverseTransfer`) round-trip tested.
- Negative linear values follow each published toe
  (ACEScct, DaVinci, Canon, V-Log, LogC3, S-Log3, Apple,
  Samsung, Cineon) instead of clipping to black.
- Samsung lower-segment offset uses the continuity value
  at the 1% join; the printed rounded offset differs by
  about 0.004 of a 10-bit code.
- The GLSL shader in `BayerGpuProcessor` now mirrors
  `ColorPipeline.transfer` branch for branch for all 13
  curves, selected by a `uTransferCurve` uniform.

## Colour spaces, one by one

Matrices are computed from published CIE xy primaries
and white point (SMPTE RP 177 normalised primary matrix),
with Bradford chromatic adaptation when the target white
is not D65, so neutrals stay neutral on every gamut.

| Colour space | Primaries R / G / B, white | Verdict |
|---|---|---|
| Auto | resolves to Rec.2020, labelled not exact | TESTING |
| sRGB | 0.640,0.330 / 0.300,0.600 / 0.150,0.060, D65 | TESTING, was correct |
| BT.709 | same primaries as sRGB (transfer differs) | TESTING, was correct |
| Rec.2020 | 0.708,0.292 / 0.170,0.797 / 0.131,0.046, D65 | TESTING, was correct |
| Panasonic Wide Gamut | V-Gamut 0.730,0.280 / 0.165,0.840 / 0.100,-0.030, D65 | TESTING, green x fixed |
| ARRI Wide Gamut 3 | 0.684,0.313 / 0.221,0.848 / 0.0861,-0.102, D65 | TESTING, blue x fixed |
| Davinci Wide Gamut | 0.800,0.313 / 0.1682,0.9877 / 0.079,-0.1155, D65 | TESTING, precision fixed |
| ACES AP1 | 0.713,0.293 / 0.165,0.830 / 0.128,0.044, ACES white 0.32168,0.33767 + Bradford CAT | TESTING, white point fixed |
| Canon Cinema | Cinema Gamut 0.740,0.270 / 0.170,1.140 / 0.080,-0.100, D65 | TESTING, imaginary primaries fixed |
| Sony S-Gamut3 (Cinema) | S-Gamut3.Cine 0.766,0.275 / 0.225,0.800 / 0.089,-0.087, D65 | TESTING, was S-Gamut3, fixed |
| Camera Native | identity, sensor primaries unpublished, labelled not exact | BLOCKED for exact colour (no published primaries, no HAL CCM yet) |
| Apple Log 2 | Apple Wide Gamut 0.725,0.301 / 0.221,0.814 / 0.068,-0.076, D65 | TESTING, was Rec.2020, fixed |
| Display P3 | 0.680,0.320 / 0.265,0.690 / 0.150,0.060, D65 | TESTING, was correct |

## Preview = file, and remaining blockers

Traced path (10-bit Bayer): RAW_SENSOR -> GPU demosaic +
WB gains + gamut matrix. File: linear fp16 out (no longer
clamped), CPU `ColorPipeline.transfer`, BT.2020 YCbCr,
P010 limited range, HEVC Main10. Preview: same GPU shader
with `applyLog = true`.

- Fixed in scope: shader implements all 13 curves with
  the same constants as the CPU file path, and linear
  output keeps headroom/negatives.
- Still needed outside scope (1 line): `BayerLogRecorder`
  must pass its `transfer` to
  `gpu.renderToPreview(..., transferCurve = transfer)`.
  Until then preview defaults to S-Log3 whatever curve
  the file uses, so preview = file only for S-Log3.
- BLOCKED end-to-end colour: the recorder applies WB
  gains only. `gamutMatrix` assumes BT.709-primaries
  input, but sensor RGB is not BT.709 until the HAL
  `COLOR_CORRECTION_TRANSFORM` matrix is composed in
  front of it. Definitions are exact; absolute colour on
  device is not yet.
- BLOCKED container signalling: the file is always
  tagged BT.2020 primaries / BT.2020 matrix, transfer
  HLG or PQ or LINEAR. Non-BT.2020 gamuts and log curves
  are not signalled; the grading tool must reinterpret,
  as with camera log workflows generally. YCbCr is
  always BT.2020 coefficients, matching the tag.
- 8-bit fallback labelling: `TenBitChain` is the HLG10
  HAL fallback chain, not the Bayer pipeline gate; its
  summary now says so. The legacy 8-bit path maps most
  gamut/transfer choices to AUTO in `syncLegacyColor`
  (MainActivity, outside scope), so in 8-bit mode the
  selected log definition is not what the file contains;
  the status line says 8-bit but not that the curve/gamut
  choice is approximated there.
- `BayerPipelineMath.logCurve` is a generic 12-stop log,
  not a vendor curve and not used by the 13 choices; it
  is now documented as such so it is never labelled with
  a vendor name.

## Sources

- Apple Log / Apple Log 2 / Apple Wide Gamut: Apple Log
  Profile white paper and Apple Log 2 white paper,
  constants and primaries cross-checked in Colour
  Science documentation:
  https://colour.readthedocs.io/en/latest/generated/colour.models.log_encoding_AppleLogProfile.html
  and OpenColorIO built-in Apple cameras summary at
  https://www.ypresets.com/blogs/the-creator-lab/apple-log-vs-apple-log-2-luts-color-science
- Canon Log 3 / Cinema Gamut: Canon, Canon Log Gamma
  Curves white paper (2018), via
  https://antlerpost.com/colour-spaces/CinemaGamut.html
- DaVinci Intermediate / Wide Gamut: Blackmagic Design,
  DaVinci Resolve 17 Wide Gamut Intermediate spec v1.1:
  https://dn720703.ca.archive.org/0/items/front_202412/DaVinci_Resolve_17_Wide_Gamut_Intermediate.pdf
  and the ACES/OpenColorIO studio config LogCameraTransform
  constants at
  https://docs.rs/ocio/latest/ocio/builtins/configs/constant.STUDIO_CONFIG_V210_ACES_V13_OCIO_V23.html
- Sony S-Log3 / S-Gamut3.Cine: Sony, Technical Summary
  for S-Gamut3.Cine/S-Log3 and S-Gamut3/S-Log3 (2014):
  https://download.pro.sony/FNGP/protein/1237494271390/1237494271406.pdf
  primaries cross-checked at
  https://colour.readthedocs.io/en/v0.3.9/colour.models.rgb.dataset.sony.html
- Panasonic V-Log / V-Gamut: Panasonic, V-Log/V-Gamut
  Reference Manual rev 1.0 (2014):
  https://pro-av.panasonic.net/en/cinema_camera_varicam_eva/support/pdf/VARICAM_V-Log_V-Gamut.pdf
- ARRI LogC3 / Wide Gamut 3: ARRI, ALEXA Log C Curve
  Usage in VFX, EI 800 row, via
  https://antlerpost.com/colour-spaces/LogC3.html
  and OpenColorIO ACES config generation notes:
  https://opencolorio.readthedocs.io/projects/config-aces/en/latest/_modules/opencolorio_config_aces/clf/transforms/arri/generate.html
- ACES AP1 / ACEScct: Academy S-2016-001 and AP1
  primaries/white:
  https://docs.acescentral.com/encodings/acescct/
  https://docs.acescentral.com/encodings/acescg/
- Cineon: Kodak Cineon printing density as defined in
  Colour Science (BSD) / OpenColorIO reference:
  https://colour.readthedocs.io/en/latest/_modules/colour/models/rgb/transfer_functions/cineon.html#log_encoding_Cineon
- Samsung Log: Samsung Developer, Samsung Log Video
  (white paper and LUT downloads):
  https://developer.samsung.com/mobile/samsung-log-video.html
  published anchors (grey code 540, 1200% at code 1023,
  toe below 1%) cross-checked at
  https://lutspeak.com/manual/convert.html
- HLG / PQ: ITU-R BT.2100 and SMPTE ST 2084 constants,
  BT.2408 reference scaling (HLG diffuse white 0.75,
  PQ reference white 203 cd/m2):
  https://www.w3.org/TR/2026/WD-css-color-hdr-1-20260728/
- BT.709 / sRGB / Rec.2020 / Display P3 primaries and
  D65 white: ITU-R BT.709, IEC 61966-2-1, ITU-R BT.2020,
  Display P3 (DCI-P3 primaries, D65 white), summarised at
  https://www.mpegflow.com/topics/color/color-spaces

## Verification (clone_app advance rules)

Clean-room: behaviour and definitions replicated from
published documents and screenshots, code written here,
no vendor code/assets/brand copied, no licence bypass.
Feature parity is per log above with status TESTING /
BLOCKED only; compile and unit tests are not VERIFIED,
and no emulator or device proof is claimed in this audit
(final APK build was out of scope for this task).

- Unit tests: ProPipelineTest + BayerPipelineMathTest,
  61 tests OK, including per-curve published anchors,
  monotonicity including shadow toes, inverse round
  trips, gamut neutral preservation, white points and
  matrix inverses. Run by direct kotlinc + JUnit because
  the Gradle journal cache was locked by another build;
  rerun `./gradlew testDebugUnitTest` when it frees up.
- BayerGpuProcessor + ColorPipeline compile clean
  against android.jar (API 36).
- Fragment shader (both R16UI and R16F variants) and
  vertex shader pass glslangValidator.
- Not proven: on-device preview/file equality, encoder
  acceptance, absolute colour (HAL CCM missing, above).

## Added after new-APK dissection (2026-12-17)
- F-Log: Fujifilm F-Log Data Sheet Ver.1.1 published formula
  (a=0.555556 b=0.009468 c=0.344676 d=0.790453 e=8.735631
  f=0.092864, cut1=0.00089 cut2=0.100537775223865).
  Anchors 0%->95/1023, 18%->470/1023, 90%->705/1023.
  Source: https://dl.fujifilm-x.com/support/lut/F-Log_DataSheet_E_Ver.1.1.pdf
  Status TESTING.
- Linear: identity transfer, status TESTING.
- Preview wiring fixed: BayerLogRecorder passes the selected
  transferCurve to renderToPreview, so preview=file curve.

## Re-audit in build 1.3.6 (2026-12-18)

Every choice checked one by one again in this build:
15 transfer curves (Cineon, HLG, PQ, BT.709, sRGB, V-Log,
DaVinci Intermediate, ACEScct, Canon Log 3, S-Log3,
Apple Log, ARRI LogC3 EI 800, Samsung Log, F-Log, Linear)
and 13 colour spaces (Auto, sRGB, BT.709, Rec.2020,
Panasonic Wide Gamut, ARRI Wide Gamut 3, DaVinci Wide
Gamut, ACES AP1, Canon Cinema, Sony S-Gamut3 (Cinema),
Camera Native, Apple Log 2, Display P3).

- Formulae and primaries match the published definitions
  and sources above; no constants changed in 1.3.6 except
  the ARRI LogC3 UI label now states EI 800.
- Preview = file while recording: BayerLogRecorder passes
  the selected gamut matrix and transfer curve to both the
  GPU preview shader and the CPU file encode (HEVC Main10
  and ProRes share the same transfer/gamut selection).
  GLSL transferOne constants were compared branch by
  branch with ColorPipeline.transfer for all 15 curves and
  match.
- Honest labels: Auto (resolves to Rec.2020) and Camera
  Native (identity) are marked not exact in the dropdowns;
  idle preview is S-Log3-like and labelled as such;
  absolute colour remains approximate until the HAL
  COLOR_CORRECTION_TRANSFORM is composed in front of the
  gamut matrix (BLOCKED); container stays tagged BT.2020
  with HLG/PQ/Linear transfer, other gamuts/curves need
  reinterpretation in grading; the 8-bit fallback
  approximates the selected curve/gamut and the Output
  Format note now says all of this in the UI.
- Status remains TESTING for every curve/gamut, BLOCKED
  for exact Camera Native and absolute colour. Nothing
  VERIFIED without device proof.

## Absolute colour composition (1.3.7 tree, no version bump)

Supersedes the "BLOCKED end-to-end colour" and "absolute
colour remains approximate until the HAL
COLOR_CORRECTION_TRANSFORM is composed" notes above.
Status TESTING, device proof pending, nothing VERIFIED.

Order per frame, preview and file identical: Bayer taps x
WB gains in the GLES shader, demosaic, one composed 3x3
matrix, S-Gamut3.Cine linear, S-Log3 transfer (CPU file /
GLSL preview). The CPU P010/ProRes stage applies only the
transfer curve and BT.2020 YCbCr; the matrix is never
applied twice. Resolution lives in HalColorCorrection
(pure math), wired in BayerLogRecorder:

1. CaptureResult COLOR_CORRECTION_TRANSFORM +
   COLOR_CORRECTION_GAINS + COLOR_CORRECTION_MODE from the
   matched frame. Android defines the transform as
   white-balanced sensor RGB to linear sRGB, so the
   composed matrix is gamutMatrix(BT.709 to S-Gamut3.Cine)
   x CCM. TRANSFORM_MATRIX is an exact pairing by
   definition; FAST/HIGH_QUALITY are labelled "roughly
   correct per Android" in the status line, as Android
   only promises that much there.
2. Characteristics calibration when no usable CCM:
   SENSOR_REFERENCE_ILLUMINANT1/2,
   SENSOR_FORWARD_MATRIX1/2,
   SENSOR_CALIBRATION_TRANSFORM1/2 and
   SENSOR_COLOR_TRANSFORM1/2 (the last is required to
   derive the DNG dual-illuminant interpolation weight
   from the frame neutral; without it a dual set is not
   guessed). DNG CameraToXYZ_D50 =
   FM x diag(1/ReferenceNeutral) x inv(CC), matrices
   interpolated linearly in inverse CCT, nearest outside
   the calibrated range, scene CCT iterated from the
   neutral chromaticity, then Bradford D50 to D65 and
   XYZ to S-Gamut3.Cine. Missing calibration transform is
   the DNG default identity and is stated in the label.
   No forward matrix: DNG inverse colour-matrix path with
   Bradford scene-white to D50 adaptation, labelled.
3. Labelled fallbacks, never silent: gains but no CCM and
   no usable calibration runs the old identity-CCM
   approximation with an "absolute colour approximate"
   status line and reason; no usable gains runs unity
   gains labelled uncalibrated. Unmatched frames reuse
   the last paired gains/matrix (counted in the stop log
   with per-source frame counts) instead of the previous
   silent unity gains.

Sources: Android CaptureResult COLOR_CORRECTION_MODE /
CameraCharacteristics sensor calibration keys
(developer.android.com API reference); Adobe DNG
Specification, Camera to XYZ (D50) Transform and
dual-illuminant interpolation. Unit tests:
HalColorCorrectionTest (composition order, neutral
preservation for CCM and both DNG paths, dual-illuminant
weights at A and D65, refusal to guess without colour
transforms, fallback labels, inverse-CCT weight, CCT
helpers, matrix inverse).
