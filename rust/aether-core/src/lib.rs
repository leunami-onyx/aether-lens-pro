//! Logika inti Aether Lens.
//!
//! Kotlin tetap memegang UI dan Camera2. Rust menghitung hal yang
//! murni angka: shutter angle 180 derajat, pemetaan slider manual, matriks
//! LOG flat terbatas, dan ringkasan kemampuan perangkat. Semua
//! fungsi di sini punya fallback Kotlin identik di RustCore.kt,
//! jadi aplikasi tetap jalan universal bila .so belum ada.

/// Shutter angle 180 derajat: 1/(2*fps) detik, dalam nanodetik.
/// 24 fps menghasilkan 1/48 persis, default pilihan user.
pub fn shutter_180_ns(fps: i32) -> i64 {
    let fps = fps.clamp(1, 240) as i64;
    1_000_000_000 / (fps * 2)
}

/// fps didukung terdekat ke target. `mask` bit n berarti fps n didukung.
pub fn nearest_fps(mask: i64, target: i32) -> i32 {
    let mut best: Option<i32> = None;
    for fps in 1..=63 {
        if mask & (1i64 << fps) != 0 {
            let better = match best {
                None => true,
                Some(b) => (fps - target).abs() < (b - target).abs(),
            };
            if better {
                best = Some(fps);
            }
        }
    }
    best.unwrap_or(target)
}

/// Slider 0..1000 ke nilai skala log antara min dan max (ISO, shutter).
pub fn log_scale(progress: i32, min: f64, max: f64) -> f64 {
    let p = progress.clamp(0, 1000) as f64 / 1000.0;
    let (min, max) = sanitize_range(min, max);
    (min.ln() + (max.ln() - min.ln()) * p).exp()
}

/// Kebalikan log_scale: nilai ke posisi slider 0..1000.
pub fn log_progress(value: f64, min: f64, max: f64) -> i32 {
    let (min, max) = sanitize_range(min, max);
    let v = value.clamp(min, max);
    (((v.ln() - min.ln()) / (max.ln() - min.ln())) * 1000.0).round() as i32
}

fn sanitize_range(min: f64, max: f64) -> (f64, f64) {
    let min = if min.is_finite() && min > 0.0 { min } else { 1.0 };
    let max = if max.is_finite() && max > min { max } else { min * 2.0 };
    (min, max)
}

/// Slider fokus 0..1000 ke dioptri, di-clamp ke batas sensor.
pub fn focus_diopters(progress: i32, max_diopters: f32) -> f32 {
    let max = if max_diopters.is_finite() && max_diopters > 0.0 {
        max_diopters
    } else {
        0.0
    };
    max * progress.clamp(0, 1000) as f32 / 1000.0
}

/// Slider WB 0..1000 ke Kelvin 2500..8000.
pub fn wb_kelvin(progress: i32) -> i32 {
    2500 + 5500 * progress.clamp(0, 1000) / 1000
}

/// Elemen matriks desaturasi LOG flat terbatas, indeks 0..8 baris mayor.
/// Bobot luma Rec.709, sama dengan fallback Kotlin.
pub fn flat_matrix_element(saturation: f32, index: i32) -> f32 {
    let s = saturation.clamp(0.0, 1.0);
    let inv = 1.0 - s;
    let (r, g, b) = (0.2126 * inv, 0.7152 * inv, 0.0722 * inv);
    let m = [
        r + s, g, b,
        r, g + s, b,
        r, g, b + s,
    ];
    m.get(index.clamp(0, 8) as usize).copied().unwrap_or(0.0)
}

/// Kurva LOG flat aproksimasi untuk nilai ternormalisasi 0..1.
/// Mengangkat bayangan dan menahan highlight, bukan LOG asli.
/// strength 0 berarti identitas, 1 berarti paling flat.
pub fn log_curve(x: f64, strength: f64) -> f64 {
    let x = x.clamp(0.0, 1.0);
    let s = strength.clamp(0.0, 1.0);
    if s == 0.0 {
        return x;
    }
    // Kurva log murni ternormalisasi, tanpa campuran identitas.
    // Campuran identitas membuat slope shadow di atas 1 dan midtone
    // jatuh di bawah kurva gamma normal, sehingga LOG terasa
    // kontras: gelap makin gelap, terang makin terang. Pada
    // strength 0,65, k = 10: ln(1 + 9x) / ln(10), slope selalu
    // menurun, shadow terangkat dan highlight tertekan.
    let k = 1.0 + (9.0 / 0.65) * s;
    (1.0 + (k - 1.0) * x).ln() / k.ln()
}

/// Kurva mendekati S-Log3 dari formula publik Sony Technical
/// Summary for S-Gamut3.Cine/S-Log3 and S-Gamut3/S-Log3.
/// Input adalah reflektansi linear ternormalisasi. Ini hanya
/// transfer curve: bukan S-Log3 asli, bukan S-Gamut, dan tidak
/// mengubah gamut atau bit depth pipeline perangkat.
pub fn slog3_like_curve(x: f64) -> f64 {
    let x = x.clamp(0.0, 1.0);
    if x < 0.01125 {
        (x * (171.2102946929 - 95.0) / 0.01125 + 95.0) / 1023.0
    } else {
        (420.0 + ((x + 0.01) / 0.19).log10() * 261.5) / 1023.0
    }
}

/// Kurva Direct Log dari nilai linear ternormalisasi 0..1.
/// Dihitung dari data RAW sebelum tonemap pipeline biasa:
/// log2(1 + x * (2^stops - 1)) / stops, dengan lantai kecil supaya
/// hitam sensor tidak menempel mutlak. Bukan klaim profil vendor.
pub fn direct_log_curve(x: f64, stops: f64) -> f64 {
    let x = x.clamp(0.0, 1.0);
    let stops = stops.clamp(1.0, 16.0);
    let scale = (2f64).powf(stops) - 1.0;
    (1.0 + x * scale).log2() / stops
}

/// Ringkasan kemampuan: bitmask flag ke tingkat 0..3.
/// bit0 manual sensor, bit1 fokus manual, bit2 WB manual,
/// bit3 manual post, bit4 EIS, bit5 RAW.
pub fn capability_tier(flags: i32) -> i32 {
    let manual = flags & 0b111;
    if manual == 0b111 && flags & 0b1000 != 0 {
        3
    } else if manual != 0 {
        2
    } else if flags != 0 {
        1
    } else {
        0
    }
}

// ---------------------------------------------------------------- JNI
// Tanda tangan primitif saja, tanpa dependensi jni crate, supaya
// crate tetap bisa dites di host dan di-build cargo-ndk apa adanya.

use std::os::raw::c_void;

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeShutter180Ns(
    _env: *mut c_void,
    _this: *mut c_void,
    fps: i32,
) -> i64 {
    shutter_180_ns(fps)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeNearestFps(
    _env: *mut c_void,
    _this: *mut c_void,
    mask: i64,
    target: i32,
) -> i32 {
    nearest_fps(mask, target)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeLogScale(
    _env: *mut c_void,
    _this: *mut c_void,
    progress: i32,
    min: f64,
    max: f64,
) -> f64 {
    log_scale(progress, min, max)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeLogProgress(
    _env: *mut c_void,
    _this: *mut c_void,
    value: f64,
    min: f64,
    max: f64,
) -> i32 {
    log_progress(value, min, max)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeFocusDiopters(
    _env: *mut c_void,
    _this: *mut c_void,
    progress: i32,
    max_diopters: f32,
) -> f32 {
    focus_diopters(progress, max_diopters)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeWbKelvin(
    _env: *mut c_void,
    _this: *mut c_void,
    progress: i32,
) -> i32 {
    wb_kelvin(progress)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeFlatMatrixElement(
    _env: *mut c_void,
    _this: *mut c_void,
    saturation: f32,
    index: i32,
) -> f32 {
    flat_matrix_element(saturation, index)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeLogCurve(
    _env: *mut c_void,
    _this: *mut c_void,
    x: f64,
    strength: f64,
) -> f64 {
    log_curve(x, strength)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeSlog3LikeCurve(
    _env: *mut c_void,
    _this: *mut c_void,
    x: f64,
) -> f64 {
    slog3_like_curve(x)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeDirectLogCurve(
    _env: *mut c_void,
    _this: *mut c_void,
    x: f64,
    stops: f64,
) -> f64 {
    direct_log_curve(x, stops)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeCapabilityTier(
    _env: *mut c_void,
    _this: *mut c_void,
    flags: i32,
) -> i32 {
    capability_tier(flags)
}


/// Rust EIS fixed crop scale for a strength (mirror of Kotlin).
pub fn eis_crop_scale(strength: i32) -> f32 {
    1.0 - strength.clamp(0, 100) as f32 / 100.0 * 0.18
}

/// Still hysteresis (mirror of Kotlin): enter still below
/// 0.12 rad/s smoothed, leave only above 0.26 rad/s, at every
/// strength. Below still the correction is frozen exactly.
pub const EIS_STILL_ENTER: f32 = 0.12;
pub const EIS_STILL_EXIT: f32 = 0.26;
pub const EIS_CORRECTION_QUANTUM: f32 = 0.0015;

/// Rust EIS correction target: deadband, gain, cap at 55% margin.
pub fn eis_correction_target(shake_rad: f32, strength: i32) -> f32 {
    let cap = (1.0 - eis_crop_scale(strength)) / 2.0 * 0.55;
    let dead = if shake_rad.abs() < 0.008 {
        0.0
    } else {
        shake_rad - 0.008 * shake_rad.signum()
    };
    (-dead * 0.22).clamp(-cap, cap)
}

/// Slew limit so the crop window can never read as panning.
pub fn eis_slew(current: f32, goal: f32, dt_sec: f32) -> f32 {
    let max_step = 0.025 * dt_sec.max(0.0);
    current + (goal - current).clamp(-max_step, max_step)
}

/// Correction only in whole quanta: subpixel noise never moves
/// the crop origin, at any strength.
pub fn eis_quantize_correction(value: f32) -> f32 {
    (value / EIS_CORRECTION_QUANTUM).round() * EIS_CORRECTION_QUANTUM
}

#[cfg(test)]
mod tests {
    #[test]
    fn eis_crop_scale_fixed_by_strength() {
        assert!((eis_crop_scale(0) - 1.0).abs() < 1e-6);
        assert!((eis_crop_scale(50) - 0.91).abs() < 1e-6);
        assert!((eis_crop_scale(100) - 0.82).abs() < 1e-6);
    }

    #[test]
    fn eis_target_deadband_and_cap() {
        assert_eq!(eis_correction_target(0.007, 50), 0.0);
        for strength in [1, 25, 50, 75, 100] {
            assert_eq!(eis_quantize_correction(0.0004), 0.0);
            assert!(eis_correction_target(10.0, strength).abs() <= 0.05);
        }
        let cap = (1.0 - eis_crop_scale(50)) / 2.0 * 0.55;
        assert!((eis_correction_target(10.0, 50) + cap).abs() < 1e-6);
        assert!((eis_correction_target(-10.0, 50) - cap).abs() < 1e-6);
    }

    #[test]
    fn eis_slew_limits_window_travel() {
        assert!((eis_slew(0.0, 1.0, 1.0) - 0.025).abs() < 1e-6);
        assert!((eis_slew(0.0, 0.01, 1.0) - 0.01).abs() < 1e-6);
    }

    use super::*;

    #[test]
    fn shutter_180_24fps_is_1_48() {
        assert_eq!(shutter_180_ns(24), 20_833_333);
        assert_eq!(shutter_180_ns(30), 1_000_000_000 / 60);
        assert_eq!(shutter_180_ns(0), 500_000_000);
    }

    #[test]
    fn nearest_fps_picks_closest_supported() {
        let mask = (1i64 << 30) | (1i64 << 60);
        assert_eq!(nearest_fps(mask, 24), 30);
        assert_eq!(nearest_fps(0, 24), 24);
        let mask = (1i64 << 24) | (1i64 << 30);
        assert_eq!(nearest_fps(mask, 24), 24);
    }

    #[test]
    fn log_scale_round_trips() {
        assert!((log_scale(0, 100.0, 3200.0) - 100.0).abs() < 0.01);
        assert!((log_scale(1000, 100.0, 3200.0) - 3200.0).abs() < 0.1);
        let mid = log_scale(500, 100.0, 3200.0);
        assert_eq!(log_progress(mid, 100.0, 3200.0), 500);
        // Rentang rusak tidak menghasilkan NaN.
        assert!(log_scale(500, 0.0, -1.0).is_finite());
    }

    #[test]
    fn slider_mappings_clamp() {
        assert_eq!(focus_diopters(1000, 10.0), 10.0);
        assert_eq!(focus_diopters(5000, 10.0), 10.0);
        assert_eq!(focus_diopters(500, 0.0), 0.0);
        assert_eq!(wb_kelvin(0), 2500);
        assert_eq!(wb_kelvin(1000), 8000);
    }

    #[test]
    fn flat_matrix_rows_sum_to_one() {
        for row in 0..3 {
            let sum: f32 = (0..3).map(|c| flat_matrix_element(0.35, row * 3 + c)).sum();
            assert!((sum - 1.0).abs() < 0.001, "row {row} sum {sum}");
        }
        assert_eq!(flat_matrix_element(1.0, 0), 1.0);
        assert_eq!(flat_matrix_element(1.0, 1), 0.0);
    }

    #[test]
    fn log_curve_endpoints_and_lift() {
        assert_eq!(log_curve(0.0, 0.8), 0.0);
        assert!((log_curve(1.0, 0.8) - 1.0).abs() < 1e-9);
        assert_eq!(log_curve(0.25, 0.0), 0.25);
        // Flat mengangkat bayangan di atas identitas.
        assert!(log_curve(0.1, 0.8) > 0.1);
        // Karakter seimbang pada strength yang dipakai aplikasi:
        // abu tengah 18% di sekitar 0,42 sesudah pemetaan
        // 0,05 + 0,81 * kurva, bukan abu total dan tidak gelap.
        let mid = 0.05 + 0.81 * log_curve(0.18, 0.65);
        assert!((0.38..0.44).contains(&mid));
        let high = 0.05 + 0.81 * log_curve(0.5, 0.65);
        assert!((0.60..0.68).contains(&high));
    }

    #[test]
    fn slog3_like_curve_matches_published_anchors() {
        // Jangkar formula publik: hitam kode 95, sambungan linear
        // 171,21, abu tengah 18% kode 420, putih 90% sekitar 598.
        assert!((slog3_like_curve(0.0) - 95.0 / 1023.0).abs() < 1e-12);
        assert!((slog3_like_curve(0.01125) - 171.2102946929 / 1023.0).abs() < 1e-12);
        assert!((slog3_like_curve(0.18) - 420.0 / 1023.0).abs() < 1e-12);
        assert!((slog3_like_curve(0.9) * 1023.0 - 597.9).abs() < 0.2);
        // Domain Camera2 berhenti di saturasi ternormalisasi 1,0,
        // jadi highlight terpotong di sekitar 0,596, bukan 1,0.
        assert!((slog3_like_curve(1.0) - 0.596027).abs() < 1e-6);
        let mut prev = slog3_like_curve(0.0);
        for i in 1..=100 {
            let y = slog3_like_curve(i as f64 / 100.0);
            assert!(y > prev);
            prev = y;
        }
    }

    #[test]
    fn capability_tiers() {
        assert_eq!(capability_tier(0), 0);
        assert_eq!(capability_tier(0b10000), 1);
        assert_eq!(capability_tier(0b001), 2);
        assert_eq!(capability_tier(0b1111), 3);
    }

    #[test]
    fn direct_log_curve_endpoints_and_monotonic() {
        assert!(direct_log_curve(0.0, 12.0).abs() < 1e-9);
        assert!((direct_log_curve(1.0, 12.0) - 1.0).abs() < 1e-9);
        assert!(direct_log_curve(0.18, 12.0) > 0.5);
        assert!(direct_log_curve(0.5, 12.0) > direct_log_curve(0.18, 12.0));
        assert!(direct_log_curve(-1.0, 99.0).is_finite());
    }
}

// ---------------------------------------------------------------- Tap focus decisions
// Mirror of FocusSettleLogic/FocusLockLogic drift in Kotlin.
// Kotlin executes the HAL AF scan; Rust decides when the distance
// has settled, what exact distance to lock, and whether a failure
// notice may be shown. Far subjects sit near 0 diopters (infinity):
// 0.0 is a valid locked distance, never a missing value. But a
// 0.00 report is only trusted as infinity when it is stable across
// the settle window with AF FOCUSED_LOCKED. A jump straight from a
// near scan distance to exactly 0.00 is a reporting dropout, not
// infinity: those samples are rejected, valid near samples in the
// same scan window still lock, and if none ever arrive the verdict
// is failure with no distance, never a fake 0.00 lock.

pub fn focus_snap_infinity(distance: f32) -> f32 {
    if distance.is_finite() && distance >= 0.0 && distance < 0.03 {
        0.0
    } else {
        distance
    }
}

fn focus_median_tail(samples: &[f32]) -> Option<f32> {
    let valid: Vec<f32> = samples
        .iter()
        .copied()
        .filter(|v| v.is_finite() && *v >= 0.0)
        .collect();
    if valid.is_empty() {
        return None;
    }
    let tail = &valid[valid.len().saturating_sub(4)..];
    let mut sorted = tail.to_vec();
    sorted.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    let n = sorted.len();
    Some(if n % 2 == 1 {
        sorted[n / 2]
    } else {
        (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0
    })
}

/// Settled when the last four samples agree within a tolerance
/// relative to the distance itself. Near infinity the absolute
/// floor is tight (0.012 diopters) so a lens still creeping
/// toward infinity is not locked early at a nearer distance,
/// which is what made far subjects focus, then drift soft.
pub fn focus_settled(samples: &[f32]) -> bool {
    let valid: Vec<f32> = samples
        .iter()
        .copied()
        .filter(|v| v.is_finite() && *v >= 0.0)
        .collect();
    if valid.len() >= 12 {
        return true;
    }
    if valid.len() < 4 {
        return false;
    }
    let tail = &valid[valid.len() - 4..];
    let median = focus_median_tail(&valid).unwrap_or(0.0);
    let range = tail.iter().copied().fold(f32::MIN, f32::max)
        - tail.iter().copied().fold(f32::MAX, f32::min);
    range <= (0.10 * median).max(0.012)
}

/// Near evidence threshold: above this the subject is nearer
/// than about 2.9 m, so an exact 0.00 beside it cannot be the
/// same subject at infinity.
const FOCUS_NEAR_EVIDENCE_DIOPTERS: f32 = 0.35;

fn focus_valid_samples(samples: &[f32]) -> Vec<f32> {
    samples
        .iter()
        .copied()
        .filter(|v| v.is_finite() && *v >= 0.0)
        .collect()
}

/// True when the scan was at a near distance and the settle
/// window opens at exactly infinity: a discontinuity the lens
/// cannot make, so the 0.00 reports are dropouts.
pub fn focus_jumped_to_zero(samples: &[f32], prev_distance: Option<f32>) -> bool {
    let prev = match prev_distance {
        Some(v) if v.is_finite() => v,
        _ => return false,
    };
    if prev <= FOCUS_NEAR_EVIDENCE_DIOPTERS {
        return false;
    }
    match focus_valid_samples(samples).first() {
        Some(first) => *first < 0.03,
        None => false,
    }
}

/// Samples that may decide the lock. Exact-zero dropouts beside
/// near evidence are removed; if every sample was a rejected
/// zero the result is empty and no distance may be locked.
fn focus_deciding_samples(samples: &[f32], prev_distance: Option<f32>) -> Vec<f32> {
    let valid = focus_valid_samples(samples);
    let near_evidence = focus_jumped_to_zero(samples, prev_distance)
        || valid.iter().any(|v| *v > FOCUS_NEAR_EVIDENCE_DIOPTERS);
    let kept: Vec<f32> = if near_evidence {
        valid.into_iter().filter(|v| *v >= 0.03).collect()
    } else {
        valid
    };
    // Outlier rejection: with enough samples, drop reports far
    // from the window median (a stray 0.4 among steady 2.8s is
    // HAL noise, not the subject). The median of what remains
    // is the actual sharp distance that locks.
    if kept.len() < 5 {
        return kept;
    }
    let mut sorted = kept.clone();
    sorted.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    let median = sorted[sorted.len() / 2];
    let tolerance = (0.5 * median).max(0.35);
    let filtered: Vec<f32> = kept
        .into_iter()
        .filter(|v| (*v - median).abs() <= tolerance)
        .collect();
    if filtered.is_empty() {
        sorted
    } else {
        filtered
    }
}

pub fn focus_final_distance(samples: &[f32], prev_distance: Option<f32>) -> Option<f32> {
    // Lock at the subject's actual sharp distance, near or far.
    // Infinity is never a mandatory target: no snapping to 0.00.
    let deciding = focus_deciding_samples(samples, prev_distance);
    focus_median_tail(&deciding)
}

/// Verdict codes: 0 keep waiting, 1 lock (success, no failure
/// notice), 2 lock held after failure (notice allowed).
/// Infinity (candidate exactly 0.0) needs focused-locked plus a
/// stable run of near-zero samples, never one frame; a jumped
/// 0.00 never locks, and on timeout it fails with no distance.
pub fn focus_settle_verdict(
    samples: &[f32],
    focused: bool,
    timed_out: bool,
    prev_distance: Option<f32>,
) -> i32 {
    let valid = focus_valid_samples(samples);
    let deciding = focus_deciding_samples(samples, prev_distance);
    let candidate = focus_median_tail(&deciding);
    let candidate = match candidate {
        Some(c) => c,
        // Only rejected zero dropouts so far: keep waiting for a
        // valid distance in this same scan window, then fail
        // honestly instead of locking a fake 0.00.
        None => return if timed_out { 2 } else { 0 },
    };
    if candidate < 0.05 {
        // Near-infinity candidate: still needs a stable run
        // with AF focused-locked before it may lock, and it
        // locks at its actual value, not forced to 0.00.
        let stable_zero = valid.iter().all(|v| *v < 0.05);
        if timed_out {
            return if focused && valid.len() >= 4 && stable_zero {
                1
            } else {
                2
            };
        }
        return if focused && valid.len() >= 8 && stable_zero && focus_settled(&valid) {
            1
        } else {
            0
        };
    }
    if !timed_out && !focus_settled(&deciding) {
        return 0;
    }
    if focused {
        1
    } else {
        2
    }
}

/// Drift guard with a far-distance allowance: HAL distance
/// reporting near infinity is noisy in absolute diopters, and
/// that noise must not be treated as the lens moving.
pub fn focus_drifted(locked: f32, result: f32) -> bool {
    if !locked.is_finite() || !result.is_finite() {
        return false;
    }
    let threshold = if locked < 0.25 {
        0.20
    } else {
        (locked * 0.15).max(0.08)
    };
    (result - locked).abs() > threshold
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeFocusSnapInfinity(
    _env: *mut c_void,
    _this: *mut c_void,
    distance: f32,
) -> f32 {
    focus_snap_infinity(distance)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeFocusDrifted(
    _env: *mut c_void,
    _this: *mut c_void,
    locked: f32,
    result: f32,
) -> bool {
    focus_drifted(locked, result)
}

/// Packed verdict: high 32 bits verdict code, low 32 bits final
/// distance f32 bits (-1.0 when no sample exists). Up to eight
/// settle samples are passed as primitives; no JNI array needed.
#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeFocusSettleVerdict(
    _env: *mut c_void,
    _this: *mut c_void,
    s0: f32,
    s1: f32,
    s2: f32,
    s3: f32,
    s4: f32,
    s5: f32,
    s6: f32,
    s7: f32,
    count: i32,
    focused: bool,
    timed_out: bool,
    prev_distance: f32,
) -> i64 {
    let all = [s0, s1, s2, s3, s4, s5, s6, s7];
    let n = count.clamp(0, 8) as usize;
    let samples = &all[..n];
    // Negative prev_distance means the scan distance before the
    // terminal frame is unknown.
    let prev = if prev_distance >= 0.0 {
        Some(prev_distance)
    } else {
        None
    };
    let verdict = focus_settle_verdict(samples, focused, timed_out, prev) as i64;
    let distance = focus_final_distance(samples, prev).unwrap_or(-1.0);
    (verdict << 32) | (distance.to_bits() as i64 & 0xffff_ffff)
}

#[cfg(test)]
mod focus_tests {
    use super::*;

    #[test]
    fn infinity_is_a_valid_locked_distance() {
        assert_eq!(focus_snap_infinity(0.0), 0.0);
        assert_eq!(focus_snap_infinity(0.02), 0.0);
        assert_eq!(focus_snap_infinity(0.05), 0.05);
        assert_eq!(focus_final_distance(&[0.0, 0.0, 0.01, 0.0], None), Some(0.0));
        assert_eq!(focus_final_distance(&[0.05, 0.05, 0.04, 0.05], None), Some(0.05));
    }

    #[test]
    fn far_lens_still_creeping_is_not_settled() {
        // Descending toward infinity: not settled yet, locking now
        // would hold a nearer distance and the subject goes soft.
        assert!(!focus_settled(&[0.30, 0.22, 0.15, 0.09]));
        assert!(!focus_settled(&[0.09, 0.06, 0.04, 0.02]));
        // Arrived and stable at infinity: settled.
        assert!(focus_settled(&[0.01, 0.0, 0.01, 0.0]));
        assert!(focus_settled(&[0.05, 0.05, 0.045, 0.05]));
    }

    #[test]
    fn near_subject_settles_with_relative_tolerance() {
        assert!(focus_settled(&[5.0, 5.2, 4.9, 5.1]));
        assert!(!focus_settled(&[5.0, 4.0, 3.0, 2.0]));
        assert!(!focus_settled(&[5.0, 5.0]));
    }

    #[test]
    fn verdict_never_notifies_failure_after_success() {
        // Stable infinity across the settle window locks.
        assert_eq!(
            focus_settle_verdict(&[0.0, 0.0, 0.01, 0.0, 0.0, 0.01, 0.0, 0.0], true, false, Some(0.09)),
            1
        );
        // Four zero frames are not yet proof of infinity.
        assert_eq!(focus_settle_verdict(&[0.0, 0.0, 0.0, 0.0], true, false, None), 0);
        assert_eq!(focus_settle_verdict(&[0.05, 0.05, 0.05, 0.05], true, true, None), 1);
        assert_eq!(focus_settle_verdict(&[0.3, 0.2, 0.1, 0.05], true, false, None), 0);
        assert_eq!(focus_settle_verdict(&[0.3, 0.2, 0.1, 0.05], false, true, None), 2);
    }

    #[test]
    fn near_subject_zero_dropout_never_locks_infinity() {
        // Cardboard up close: scan at 2.8 diopters, terminal and
        // settle report exactly 0.00. Rejected, never a lock.
        let zeros = [0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0];
        assert!(focus_jumped_to_zero(&zeros, Some(2.8)));
        assert_eq!(focus_settle_verdict(&zeros, true, false, Some(2.8)), 0);
        assert_eq!(focus_settle_verdict(&zeros, true, true, Some(2.8)), 2);
        assert_eq!(focus_final_distance(&zeros, Some(2.8)), None);
        // Valid near samples arriving in the same window lock
        // exact, once sharp, with no second correction.
        let recovered = [0.0, 0.0, 2.8, 2.9, 2.85, 2.9];
        assert_eq!(focus_settle_verdict(&recovered, true, false, Some(2.8)), 1);
        let d = focus_final_distance(&recovered, Some(2.8)).unwrap();
        assert!((2.8..=2.9).contains(&d));
        // Zero dropouts interleaved with near samples are dropped.
        let interleaved = [2.8, 2.9, 0.0, 0.0, 2.85, 2.9, 2.88, 2.9];
        assert_eq!(focus_settle_verdict(&interleaved, true, false, None), 1);
    }

    #[test]
    fn outlier_samples_do_not_pull_the_lock() {
        let samples = [2.8, 2.9, 0.4, 2.85, 2.9, 2.88];
        assert_eq!(focus_settle_verdict(&samples, true, false, Some(2.8)), 1);
        let d = focus_final_distance(&samples, Some(2.8)).unwrap();
        assert!((2.8..=2.9).contains(&d));
    }

    #[test]
    fn far_subject_stable_zero_still_locks() {
        // Gradual approach, no jump: stable 0.00 is infinity.
        let far = [0.02, 0.01, 0.0, 0.0, 0.0, 0.01, 0.0, 0.0];
        assert!(!focus_jumped_to_zero(&far, Some(0.09)));
        assert_eq!(focus_settle_verdict(&far, true, false, Some(0.09)), 1);
        assert_eq!(focus_final_distance(&far, Some(0.09)), Some(0.0));
        // Actual sharp distance is kept, never snapped to 0.00.
        assert_eq!(focus_final_distance(&[0.02, 0.02, 0.02, 0.02], Some(0.09)), Some(0.02));
        // Sparse but stable zero for the whole window at timeout.
        assert_eq!(focus_settle_verdict(&[0.0, 0.01, 0.0, 0.0], true, true, None), 1);
        // One zero frame at timeout is not proof.
        assert_eq!(focus_settle_verdict(&[0.0], true, true, None), 2);
        assert_eq!(focus_final_distance(&[0.0], None), Some(0.0));
    }

    #[test]
    fn far_drift_noise_is_not_lens_movement() {
        assert!(!focus_drifted(0.0, 0.12));
        assert!(!focus_drifted(0.05, 0.18));
        assert!(focus_drifted(0.0, 0.45));
        assert!(focus_drifted(5.0, 3.0));
        assert!(!focus_drifted(5.0, 5.4));
    }
}

// ---------------------------------------------------------------- EIS controller (native)
// Full gyro EIS controller, identical behaviour to the Kotlin
// fallback in RustEis.kt: intended-pan follow, still hysteresis
// (enter 0.12 rad/s smoothed, exit 0.26), correction frozen
// exactly while still at every strength, deadband, gain, cap,
// slew, quantized correction. Kotlin only sends gyro samples
// and receives the correction; this state machine is the one
// that runs when the native library loads.

pub struct EisController {
    raw_x: f32,
    raw_y: f32,
    angle_x: f32,
    angle_y: f32,
    intended_x: f32,
    intended_y: f32,
    last_ns: i64,
    speed_ema: f32,
    still_seconds: f32,
    still: bool,
}

impl EisController {
    pub const fn new() -> Self {
        EisController {
            raw_x: 0.0, raw_y: 0.0, angle_x: 0.0, angle_y: 0.0,
            intended_x: 0.0, intended_y: 0.0, last_ns: 0,
            speed_ema: 0.0, still_seconds: 0.0, still: true,
        }
    }
    pub fn reset(&mut self) { *self = EisController::new(); }
    pub fn correction_x(&self) -> f32 { eis_quantize_correction(self.raw_x) }
    pub fn correction_y(&self) -> f32 { eis_quantize_correction(self.raw_y) }

    /// Returns true when the quantized correction changed.
    pub fn on_gyro(&mut self, wx: f32, wy: f32, timestamp_ns: i64,
                   strength: i32, frozen: bool) -> bool {
        if self.last_ns == 0 { self.last_ns = timestamp_ns; return false; }
        let dt = ((timestamp_ns - self.last_ns) as f32 / 1e9).clamp(0.0, 0.05);
        self.last_ns = timestamp_ns;
        if frozen || dt <= 0.0 { return false; }
        let speed = wx.abs().max(wy.abs());
        let ema_k = 1.0 - (-dt / 0.06f32).exp();
        self.speed_ema += (speed - self.speed_ema) * ema_k;
        self.angle_y += wx * dt;
        self.angle_x += wy * dt;
        if self.still {
            self.intended_x = self.angle_x;
            self.intended_y = self.angle_y;
            if self.speed_ema > EIS_STILL_EXIT {
                self.still = false;
                self.still_seconds = 0.0;
            }
            return false;
        }
        if self.speed_ema < EIS_STILL_ENTER {
            self.still_seconds += dt;
            if self.still_seconds >= 0.08 {
                self.still = true;
                self.intended_x = self.angle_x;
                self.intended_y = self.angle_y;
                return false;
            }
        } else {
            self.still_seconds = 0.0;
        }
        let follow = 1.0 - (-dt / 0.35f32).exp();
        self.intended_x += (self.angle_x - self.intended_x) * follow;
        self.intended_y += (self.angle_y - self.intended_y) * follow;
        let before_x = self.correction_x();
        let before_y = self.correction_y();
        self.raw_x = eis_slew(self.raw_x,
            eis_correction_target(self.angle_x - self.intended_x, strength), dt);
        self.raw_y = eis_slew(self.raw_y,
            eis_correction_target(self.angle_y - self.intended_y, strength), dt);
        self.correction_x() != before_x || self.correction_y() != before_y
    }
}

// ---------------------------------------------------------------- Gyro calibration (native)
// Robust still-phone bias estimation, identical thresholds to
// the Kotlin fallback in GyroCalibration.kt: table noise and a
// single spike pass, sustained movement is rejected, bias is a
// trimmed mean around the per-axis median.

pub const CALIB_OK: i32 = 0;
pub const CALIB_MOVED: i32 = 1;
pub const CALIB_TOO_FEW: i32 = 2;

fn calib_median(values: &[f32]) -> f32 {
    let mut sorted = values.to_vec();
    sorted.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    let mid = sorted.len() / 2;
    if sorted.len() % 2 == 1 { sorted[mid] }
    else { (sorted[mid - 1] + sorted[mid]) / 2.0 }
}

pub fn gyro_calibrate(samples: &[[f32; 3]]) -> (i32, [f32; 3]) {
    const LARGE_DEV: f32 = 0.10;
    const WINDOW_SHIFT: f32 = 0.04;
    const P95_DEV: f32 = 0.06;
    const MAX_LARGE_FRACTION: f32 = 0.02;
    const WINDOWS: usize = 6;
    if samples.len() < 30 { return (CALIB_TOO_FEW, [0.0; 3]); }
    let median = [
        calib_median(&samples.iter().map(|s| s[0]).collect::<Vec<_>>()),
        calib_median(&samples.iter().map(|s| s[1]).collect::<Vec<_>>()),
        calib_median(&samples.iter().map(|s| s[2]).collect::<Vec<_>>()),
    ];
    let deviations: Vec<f32> = samples.iter().map(|s| {
        (0..3).map(|a| (s[a] - median[a]).abs())
            .fold(0.0f32, f32::max)
    }).collect();
    let mut sorted_dev = deviations.clone();
    sorted_dev.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    let p95 = sorted_dev[((sorted_dev.len() - 1) as f32 * 0.95) as usize];
    let large_fraction = deviations.iter().filter(|d| **d > LARGE_DEV).count() as f32
        / deviations.len() as f32;
    let window_size = samples.len() / WINDOWS;
    let mut max_window_shift = 0.0f32;
    for w in 0..WINDOWS {
        let from = w * window_size;
        let to = if w == WINDOWS - 1 { samples.len() } else { from + window_size };
        let window = &samples[from..to];
        for axis in 0..3 {
            let wm = calib_median(&window.iter().map(|s| s[axis]).collect::<Vec<_>>());
            max_window_shift = max_window_shift.max((wm - median[axis]).abs());
        }
    }
    if max_window_shift > WINDOW_SHIFT || p95 > P95_DEV
        || large_fraction > MAX_LARGE_FRACTION {
        return (CALIB_MOVED, [0.0; 3]);
    }
    let mut bias = [0.0f32; 3];
    for axis in 0..3 {
        let kept: Vec<f32> = samples.iter().enumerate()
            .filter(|(i, _)| deviations[*i] <= P95_DEV)
            .map(|(_, s)| s[axis]).collect();
        bias[axis] = if kept.is_empty() { median[axis] }
            else { kept.iter().sum::<f32>() / kept.len() as f32 };
    }
    (CALIB_OK, bias)
}

// ---------------------------------------------------------------- EIS JNI state
use std::sync::Mutex;

static EIS_STATE: Mutex<EisController> = Mutex::new(EisController::new());
static CALIB_SAMPLES: Mutex<Vec<[f32; 3]>> = Mutex::new(Vec::new());
static CALIB_BIAS: Mutex<[f32; 3]> = Mutex::new([0.0; 3]);

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeEisReset(
    _env: *mut c_void, _this: *mut c_void,
) {
    if let Ok(mut s) = EIS_STATE.lock() { s.reset(); }
}

/// Packed correction: high 32 bits correctionX f32 bits, low 32
/// bits correctionY f32 bits. Kotlin compares with the previous
/// value to know whether the crop origin changed.
#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeEisOnGyro(
    _env: *mut c_void, _this: *mut c_void,
    wx: f32, wy: f32, timestamp_ns: i64, strength: i32, frozen: bool,
) -> i64 {
    let (x, y) = match EIS_STATE.lock() {
        Ok(mut s) => {
            s.on_gyro(wx, wy, timestamp_ns, strength, frozen);
            (s.correction_x(), s.correction_y())
        }
        Err(_) => (0.0, 0.0),
    };
    ((x.to_bits() as i64) << 32) | (y.to_bits() as i64 & 0xffff_ffff)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeEisCalibReset(
    _env: *mut c_void, _this: *mut c_void,
) {
    if let Ok(mut s) = CALIB_SAMPLES.lock() { s.clear(); }
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeEisCalibAdd(
    _env: *mut c_void, _this: *mut c_void, x: f32, y: f32, z: f32,
) {
    if let Ok(mut s) = CALIB_SAMPLES.lock() {
        if s.len() < 4096 { s.push([x, y, z]); }
    }
}

/// Returns CALIB_OK / CALIB_MOVED / CALIB_TOO_FEW; bias is read
/// back per axis with nativeEisCalibBias.
#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeEisCalibEvaluate(
    _env: *mut c_void, _this: *mut c_void,
) -> i32 {
    let samples = match CALIB_SAMPLES.lock() {
        Ok(s) => s.clone(),
        Err(_) => return CALIB_TOO_FEW,
    };
    let (code, bias) = gyro_calibrate(&samples);
    if code == CALIB_OK {
        if let Ok(mut b) = CALIB_BIAS.lock() { *b = bias; }
    }
    code
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeEisCalibBias(
    _env: *mut c_void, _this: *mut c_void, axis: i32,
) -> f32 {
    match CALIB_BIAS.lock() {
        Ok(b) => b.get(axis.clamp(0, 2) as usize).copied().unwrap_or(0.0),
        Err(_) => 0.0,
    }
}

#[cfg(test)]
mod eis_native_tests {
    use super::*;

    fn run(controller: &mut EisController, wx: f32, wy: f32,
           frames: i32, start_ns: i64, strength: i32) -> i64 {
        let mut t = start_ns;
        for _ in 0..frames {
            t += 5_000_000; // 200 Hz gyro
            controller.on_gyro(wx, wy, t, strength, false);
        }
        t
    }

    #[test]
    fn still_noise_never_pans_any_strength() {
        for strength in [1, 25, 50, 75, 100] {
            let mut c = EisController::new();
            // Walk first so a correction exists.
            let mut t = run(&mut c, 0.8, -0.6, 200, 1_000_000_000, strength);
            // Stop: handheld tremor below still-enter.
            t = run(&mut c, 0.05, -0.04, 100, t, strength);
            let (x, y) = (c.correction_x(), c.correction_y());
            // 1000 frames of tremor: origin identical, zero panning.
            for i in 0..1000 {
                t += 5_000_000;
                let n = if i % 2 == 0 { 0.06 } else { -0.05 };
                c.on_gyro(n, -n, t, strength, false);
                assert_eq!(c.correction_x(), x, "strength {strength} frame {i}");
                assert_eq!(c.correction_y(), y, "strength {strength} frame {i}");
            }
        }
    }

    #[test]
    fn deliberate_move_wakes_and_corrects() {
        let mut c = EisController::new();
        let mut t = run(&mut c, 0.0, 0.0, 50, 1_000_000_000, 100);
        // Shake above still-exit: correction must engage.
        let mut max_corr = 0.0f32;
        for i in 0..400 {
            t += 5_000_000;
            let w = if (i / 10) % 2 == 0 { 1.2 } else { -1.2 };
            c.on_gyro(w, 0.0, t, 100, false);
            max_corr = max_corr.max(c.correction_y().abs());
        }
        assert!(max_corr > 0.0);
    }

    #[test]
    fn frozen_never_moves_correction() {
        let mut c = EisController::new();
        let mut t = 1_000_000_000i64;
        for _ in 0..500 {
            t += 5_000_000;
            assert!(!c.on_gyro(2.0, 2.0, t, 100, true));
        }
        assert_eq!(c.correction_x(), 0.0);
        assert_eq!(c.correction_y(), 0.0);
    }

    #[test]
    fn calibration_table_noise_and_spike_pass() {
        // Still on a table: bias plus normal gyro noise.
        let mut samples = Vec::new();
        for i in 0..600 {
            let n = ((i * 37 % 11) as f32 - 5.0) * 0.004;
            samples.push([0.012 + n, -0.008 - n, 0.004 + n * 0.5]);
        }
        samples[300] = [0.5, -0.4, 0.3]; // single spike
        let (code, bias) = gyro_calibrate(&samples);
        assert_eq!(code, CALIB_OK);
        assert!((bias[0] - 0.012).abs() < 0.01);
        assert!((bias[1] + 0.008).abs() < 0.01);
    }

    #[test]
    fn calibration_sustained_movement_rejected() {
        let mut samples = Vec::new();
        for i in 0..600 {
            let drift = i as f32 / 600.0 * 0.3;
            samples.push([drift, 0.0, 0.0]);
        }
        assert_eq!(gyro_calibrate(&samples).0, CALIB_MOVED);
        assert_eq!(gyro_calibrate(&samples[..10]).0, CALIB_TOO_FEW);
    }
}

// ---------------------------------------------------------------- Pro pipelines (native)
// RAW video writer queue verdict and P010 quantization run in
// Rust so the Pro pipelines are native-decided, not labelled.
// Mirrors: RawVideoMath.queueVerdict and P010Math.code.

pub fn raw_queue_verdict(queue_depth: i32, max_queue: i32, free_mb: i64) -> i32 {
    if free_mb < 512 { return 1; }
    if queue_depth >= max_queue { return 1; }
    0
}

pub fn p010_code(normalized: f64) -> i32 {
    let v = normalized.clamp(0.0, 1.0);
    ((64.0 + v * (940.0 - 64.0)) as i32).clamp(64, 940)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeRawQueueVerdict(
    _env: *mut std::ffi::c_void, _class: *mut std::ffi::c_void,
    queue_depth: i32, max_queue: i32, free_mb: i64,
) -> i32 { raw_queue_verdict(queue_depth, max_queue, free_mb) }

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeP010Code(
    _env: *mut std::ffi::c_void, _class: *mut std::ffi::c_void,
    normalized: f64,
) -> i32 { p010_code(normalized) }

#[cfg(test)]
mod pro_pipeline_tests {
    use super::*;
    #[test]
    fn raw_queue_drops_when_full_or_low_storage() {
        assert_eq!(raw_queue_verdict(0, 4, 4096), 0);
        assert_eq!(raw_queue_verdict(3, 4, 4096), 0);
        assert_eq!(raw_queue_verdict(4, 4, 4096), 1);
        assert_eq!(raw_queue_verdict(0, 4, 511), 1);
        assert_eq!(raw_queue_verdict(0, 4, 512), 0);
    }
    #[test]
    fn p010_limited_range_codes() {
        assert_eq!(p010_code(0.0), 64);
        assert_eq!(p010_code(1.0), 940);
        assert_eq!(p010_code(0.5), 502);
        assert_eq!(p010_code(-1.0), 64);
        assert_eq!(p010_code(2.0), 940);
    }
}

// ---------------------------------------------------------------- Bayer pipeline (native)
// Clean-room verdicts for the Bayer (RAW sensor) pipeline: frame
// admission under queue/byte/storage pressure, linear-to-LOG
// 10-bit code conversion, and frame/result timestamp matching.
// Kotlin owns Camera2 and file I/O; these decisions run here so
// the pipeline is native-decided, not merely native-labelled.

/// Bayer frame verdict codes.
pub const BAYER_ACCEPT: i32 = 0;
pub const BAYER_DROP_QUEUE_FULL: i32 = 1;
pub const BAYER_DROP_BUDGET_EXCEEDED: i32 = 2;
pub const BAYER_DROP_LOW_STORAGE: i32 = 3;
pub const BAYER_DROP_INVALID: i32 = 4;

/// Free-storage floor for accepting Bayer frames, in MiB. Same
/// floor as `raw_queue_verdict` so both RAW paths stop together
/// instead of one filling the disk the other was protecting.
pub const BAYER_MIN_FREE_STORAGE_MB: i64 = 512;

/// Decide whether one Bayer frame may enter the writer queue.
///
/// - `queue_depth`: frames already queued (negative reads as 0).
/// - `max_queue`: queue capacity; `<= 0` means no depth limit.
/// - `frame_bytes`: size of the incoming frame; must be > 0.
/// - `budget_bytes`: total queued-bytes budget, estimated as
///   `(queue_depth + 1) * frame_bytes`; `<= 0` means unlimited.
///   A single frame larger than the whole budget never fits.
/// - `free_storage_mb`: free storage in MiB; negative means
///   unknown and does not block, below
///   `BAYER_MIN_FREE_STORAGE_MB` blocks.
///
/// Priority is invalid, then low storage (protect the disk
/// first), then queue depth, then byte budget, so the returned
/// code names the most fundamental reason for the drop.
pub fn bayer_frame_verdict(
    queue_depth: i32,
    max_queue: i32,
    frame_bytes: i64,
    budget_bytes: i64,
    free_storage_mb: i64,
) -> i32 {
    if frame_bytes <= 0 {
        return BAYER_DROP_INVALID;
    }
    if free_storage_mb >= 0 && free_storage_mb < BAYER_MIN_FREE_STORAGE_MB {
        return BAYER_DROP_LOW_STORAGE;
    }
    let depth = queue_depth.max(0);
    if max_queue > 0 && depth >= max_queue {
        return BAYER_DROP_QUEUE_FULL;
    }
    if budget_bytes > 0 {
        // i128 so a huge frame size cannot wrap past the budget.
        let queued_after = (depth as i128 + 1) * frame_bytes as i128;
        if queued_after > budget_bytes as i128 {
            return BAYER_DROP_BUDGET_EXCEEDED;
        }
    }
    BAYER_ACCEPT
}

/// Linear normalized Bayer sample (0..1) to a 10-bit limited
/// range code, through the existing S-Log3-like transfer curve
/// (`slog3_like_curve`). That curve already speaks 10-bit code
/// values (black 95, 18% grey 420, normalized saturation about
/// 610), all inside limited range 64..940, so the code is the
/// rounded curve output clamped to limited range, with no second
/// compression pass. Highlight headroom above 610 is deliberate:
/// it is where above-saturation sensor values would land.
/// Non-finite input reads as black; out-of-range input clamps.
pub fn bayer_log_code(normalized: f64) -> i32 {
    let x = if normalized.is_finite() {
        normalized.clamp(0.0, 1.0)
    } else if normalized == f64::INFINITY {
        1.0
    } else {
        0.0
    };
    ((slog3_like_curve(x) * 1023.0).round() as i32).clamp(64, 940)
}

/// Bayer metadata match verdict codes.
pub const BAYER_METADATA_MATCH: i32 = 0;
pub const BAYER_METADATA_RESULT_EARLY: i32 = 1;
pub const BAYER_METADATA_RESULT_LATE: i32 = 2;
pub const BAYER_METADATA_INVALID: i32 = 3;

/// Match a capture-result timestamp to a Bayer frame timestamp.
/// Within `tolerance_ns` (inclusive) is a match. A result older
/// than the frame by more than the tolerance is EARLY (it belongs
/// to an earlier frame; keep waiting for this frame's result),
/// and a newer one is LATE (this frame's result was missed; the
/// result belongs to a later frame, so pair by nearest instead
/// of forcing it onto this frame). Negative timestamps or a
/// negative tolerance are INVALID. Timestamps are nanoseconds
/// on the same clock, as Camera2 sensor/result timestamps are.
pub fn bayer_metadata_match(frame_ts_ns: i64, result_ts_ns: i64, tolerance_ns: i64) -> i32 {
    if frame_ts_ns < 0 || result_ts_ns < 0 || tolerance_ns < 0 {
        return BAYER_METADATA_INVALID;
    }
    // i128 so extreme timestamps cannot overflow the difference.
    let diff = result_ts_ns as i128 - frame_ts_ns as i128;
    let tol = tolerance_ns as i128;
    if diff.abs() <= tol {
        BAYER_METADATA_MATCH
    } else if diff < 0 {
        BAYER_METADATA_RESULT_EARLY
    } else {
        BAYER_METADATA_RESULT_LATE
    }
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeBayerFrameVerdict(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    queue_depth: i32,
    max_queue: i32,
    frame_bytes: i64,
    budget_bytes: i64,
    free_storage_mb: i64,
) -> i32 {
    bayer_frame_verdict(queue_depth, max_queue, frame_bytes, budget_bytes, free_storage_mb)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeBayerLogCode(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    normalized: f64,
) -> i32 {
    bayer_log_code(normalized)
}

#[no_mangle]
pub extern "C" fn Java_com_leunami_aetherlens_RustCore_nativeBayerMetadataMatch(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    frame_ts_ns: i64,
    result_ts_ns: i64,
    tolerance_ns: i64,
) -> i32 {
    bayer_metadata_match(frame_ts_ns, result_ts_ns, tolerance_ns)
}

#[cfg(test)]
mod bayer_pipeline_tests {
    use super::*;

    const FRAME: i64 = 16 * 1024 * 1024; // 16 MiB Bayer frame

    #[test]
    fn bayer_frame_accepts_within_all_limits() {
        assert_eq!(bayer_frame_verdict(0, 4, FRAME, 64 * 1024 * 1024, 4096), BAYER_ACCEPT);
        assert_eq!(bayer_frame_verdict(3, 4, FRAME, 64 * 1024 * 1024, 4096), BAYER_ACCEPT);
        // Exact byte-budget fit accepts; one byte over drops.
        assert_eq!(bayer_frame_verdict(0, 4, FRAME, FRAME, 4096), BAYER_ACCEPT);
        assert_eq!(
            bayer_frame_verdict(0, 4, FRAME, FRAME - 1, 4096),
            BAYER_DROP_BUDGET_EXCEEDED
        );
        // Unlimited depth and budget (<= 0) never block on those.
        assert_eq!(bayer_frame_verdict(10_000, 0, FRAME, 0, 4096), BAYER_ACCEPT);
        // Unknown free storage (negative) does not block.
        assert_eq!(bayer_frame_verdict(0, 4, FRAME, 0, -1), BAYER_ACCEPT);
        // Negative depth reads as an empty queue.
        assert_eq!(bayer_frame_verdict(-3, 4, FRAME, FRAME, 4096), BAYER_ACCEPT);
    }

    #[test]
    fn bayer_frame_drop_reasons_and_priority() {
        assert_eq!(
            bayer_frame_verdict(4, 4, FRAME, 0, 4096),
            BAYER_DROP_QUEUE_FULL
        );
        assert_eq!(
            bayer_frame_verdict(1, 4, FRAME, FRAME, 4096),
            BAYER_DROP_BUDGET_EXCEEDED
        );
        // Storage floor is inclusive, same 512 MiB as RAW queue.
        assert_eq!(bayer_frame_verdict(0, 4, FRAME, 0, 512), BAYER_ACCEPT);
        assert_eq!(
            bayer_frame_verdict(0, 4, FRAME, 0, 511),
            BAYER_DROP_LOW_STORAGE
        );
        // Invalid frame size beats every other reason; low
        // storage beats queue and budget pressure.
        assert_eq!(bayer_frame_verdict(4, 4, 0, 1, 0), BAYER_DROP_INVALID);
        assert_eq!(bayer_frame_verdict(0, 4, -1, 0, 4096), BAYER_DROP_INVALID);
        assert_eq!(
            bayer_frame_verdict(4, 4, FRAME, 1, 100),
            BAYER_DROP_LOW_STORAGE
        );
        // Huge frames cannot wrap the byte estimate past budget.
        assert_eq!(
            bayer_frame_verdict(2, 0, i64::MAX / 2, i64::MAX, 4096),
            BAYER_DROP_BUDGET_EXCEEDED
        );
    }

    #[test]
    fn bayer_log_code_anchors_and_limited_range() {
        // S-Log3-like published anchors, as 10-bit codes.
        assert_eq!(bayer_log_code(0.0), 95);
        assert_eq!(bayer_log_code(0.01125), 171);
        assert_eq!(bayer_log_code(0.18), 420);
        assert_eq!(bayer_log_code(1.0), 610);
        // Clamps and non-finite input stay inside limited range.
        assert_eq!(bayer_log_code(-1.0), 95);
        assert_eq!(bayer_log_code(2.0), 610);
        assert_eq!(bayer_log_code(f64::NAN), 95);
        assert_eq!(bayer_log_code(f64::INFINITY), 610);
        assert_eq!(bayer_log_code(f64::NEG_INFINITY), 95);
        let mut prev = bayer_log_code(0.0);
        for i in 1..=1000 {
            let code = bayer_log_code(i as f64 / 1000.0);
            assert!((64..=940).contains(&code));
            assert!(code >= prev, "code fell at step {i}");
            prev = code;
        }
        assert!(prev > bayer_log_code(0.0));
    }

    #[test]
    fn bayer_metadata_match_window_and_direction() {
        let frame = 1_000_000_000i64;
        let tol = 5_000_000i64; // 5 ms
        assert_eq!(bayer_metadata_match(frame, frame, tol), BAYER_METADATA_MATCH);
        assert_eq!(bayer_metadata_match(frame, frame + tol, tol), BAYER_METADATA_MATCH);
        assert_eq!(bayer_metadata_match(frame, frame - tol, tol), BAYER_METADATA_MATCH);
        assert_eq!(
            bayer_metadata_match(frame, frame - tol - 1, tol),
            BAYER_METADATA_RESULT_EARLY
        );
        assert_eq!(
            bayer_metadata_match(frame, frame + tol + 1, tol),
            BAYER_METADATA_RESULT_LATE
        );
        // Zero tolerance demands an exact timestamp.
        assert_eq!(bayer_metadata_match(frame, frame, 0), BAYER_METADATA_MATCH);
        assert_eq!(
            bayer_metadata_match(frame, frame + 1, 0),
            BAYER_METADATA_RESULT_LATE
        );
        // Invalid inputs never match by accident.
        assert_eq!(bayer_metadata_match(-1, frame, tol), BAYER_METADATA_INVALID);
        assert_eq!(bayer_metadata_match(frame, -1, tol), BAYER_METADATA_INVALID);
        assert_eq!(bayer_metadata_match(frame, frame, -1), BAYER_METADATA_INVALID);
        // Extreme timestamps do not overflow the difference.
        assert_eq!(
            bayer_metadata_match(0, i64::MAX, i64::MAX),
            BAYER_METADATA_MATCH
        );
        assert_eq!(
            bayer_metadata_match(i64::MAX, 0, 0),
            BAYER_METADATA_RESULT_EARLY
        );
    }
}
