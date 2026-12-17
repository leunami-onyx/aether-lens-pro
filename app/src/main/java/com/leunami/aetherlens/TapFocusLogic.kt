package com.leunami.aetherlens

import kotlin.math.roundToInt

/**
 * State tap focus (1.0). IDLE menunggu trigger, SCANNING scan
 * berjalan, LOCKED hasil ditahan, FAILED hasil gagal ditahan di
 * titik yang sama. Tidak ada retrigger dan none fallback
 * area luas.
 */
enum class TapFocusState { IDLE, SCANNING, SETTLING, LOCKED, FAILED }

/**
 * Aturan murni tap focus, dipisah supaya bisa diuji unit test.
 *
 * Regresi 1.0 yang diperbaiki di sini:
 * - Region AF dihitung dari crop zoom: di 5x kotak tap menyusut
 *   jadi sekitar 2 persen lebar sensor, terlalu kecil untuk HAL
 *   mengunci. Sekarang ukuran region punya lantai terhadap
 *   active array, jadi kotak fisik di sensor tetap masuk akal di
 *   zoom berapa pun, tanpa melebar melewati porsi wajar frame
 *   yang terlihat.
 * - LOCKED/FAILED tanpa jarak lensa di CaptureResult dulu jatuh
 *   kembali ke AF AUTO, fokus lepas dan hunting. Sekarang hasil
 *   lock/gagal selalu ditahan AF OFF; jarak dipakai bila ada,
 *   bila none lensa dibiarkan di posisi terakhir HAL.
 */
object TapFocusLogic {

    /** Hasil lock/gagal wajib ditahan, tidak pernah AF AUTO lagi. */
    fun holdRequired(state: TapFocusState): Boolean =
        state == TapFocusState.LOCKED || state == TapFocusState.FAILED

    /**
     * Refresh repeating request (ISO Auto, zoom animasi, slider)
     * tidak boleh mengganti request di tengah scan sesi yang sama:
     * sebagian HAL membatalkan AF sebelum FOCUSED_LOCKED.
     * Sesudah LOCKED/FAILED refresh aman dan wajib jalan supaya
     * request AF OFF penahan benar-benar terpasang, dan refresh
     * itu sendiri tidak pernah melepas lock.
     */
    fun refreshBlocked(
        state: TapFocusState,
        tapActive: Boolean
    ): Boolean =
        tapActive && (state == TapFocusState.SCANNING ||
            state == TapFocusState.SETTLING)

    /**
     * Satu tap = maksimal satu koreksi fokus. Sesi baru di
     * tengah scan TIDAK memicu koreksi kedua: scan dianggap
     * selesai apa adanya dan posisi terakhir langsung dikunci
     * ditahan sampai user tap lagi atau masuk manual.
     * LOCKED/FAILED juga tidak berubah oleh sesi baru, zoom,
     * refresh, CaptureResult, cahaya, atau ISO lock.
     */
    fun onSessionChanged(state: TapFocusState): TapFocusState =
        if (state == TapFocusState.SCANNING ||
            state == TapFocusState.SETTLING
        ) TapFocusState.FAILED else state

    /**
     * Trigger koreksi hanya sah tepat sesudah user tap
     * ([armed] dipasang triggerTapFocus dan langsung habis
     * dipakai satu scan). Titik tap tersimpan, sesi baru,
     * zoom, dan refresh tidak pernah mengoreksi sendiri.
     */
    fun shouldTrigger(
        state: TapFocusState,
        armed: Boolean,
        tapActive: Boolean
    ): Boolean =
        tapActive && armed && state == TapFocusState.IDLE

    /** CaptureResult apa pun tidak melepas LOCKED/FAILED. */
    fun onCaptureResult(
        state: TapFocusState,
        focusedLocked: Boolean,
        notFocusedLocked: Boolean
    ): TapFocusState = when {
        state != TapFocusState.SCANNING -> state
        // 1.0: frame LOCKED pertama belum tentu jarak objek
        // tap, lensa bisa masih bergerak. Masuk SETTLING dulu,
        // kunci exact hanya sesudah distance settle. Ini akar
        // "tap benar tapi tidak fokus ke objek": kunci exact
        // dipasang memakai jarak sebelum scan selesai.
        focusedLocked || notFocusedLocked -> TapFocusState.SETTLING
        else -> state
    }

    /**
     * Setengah ukuran region metering di satu sumbu.
     *
     * [visibleSize] ukuran crop yang terlihat (sudah kena zoom),
     * [activeSize] ukuran active array sumbu yang sama,
     * [halfFraction] porsi setengah kotak terhadap frame terlihat.
     * Lantai 2,5 persen active array menjaga kotak fisik sensor
     * tidak menyusut di zoom besar; langit-langit 18 persen frame
     * terlihat menjaga region tetap di titik ketuk, bukan area
     * luas. Di 1x perilaku lama persis dipertahankan.
     */
    fun regionHalfSize(
        visibleSize: Int,
        activeSize: Int,
        halfFraction: Float
    ): Int {
        val byVisible = (visibleSize * halfFraction).roundToInt()
        val floor = (activeSize * 0.025f).roundToInt()
        val ceiling = (visibleSize * 0.18f).roundToInt()
            .coerceAtLeast(8)
        return maxOf(8, byVisible, minOf(floor, ceiling))
    }
}


/**
 * Kunci jarak fokus keras (1.0), satu-satunya sumber
 * keputusan fokus untuk SETIAP CaptureRequest.Builder:
 * repeating, request tunggal precapture/trigger, sesi baru
 * (rekam mulai/berhenti, refresh, pindah lensa), animasi
 * zoom, update ISO Auto, stabilizer, torch, LOG, rasio.
 * Semua jalur itu lewat CameraEngine.applySettings, dan
 * applySettings hanya membaca keputusan dari sini.
 *
 * Akar fokus masih lepas di 1.0: jarak terkunci boleh
 * null (frame terminal dan scan tanpa LENS_FOCUS_DISTANCE),
 * lalu request AF OFF tanpa jarak membiarkan HAL melayang,
 * region AF tetap dipasang walau AF OFF, dan jarak terakhir
 * CaptureResult terus diperbarui sesudah lock sehingga
 * request berikutnya bisa memakai jarak yang sudah bergeser.
 * Sekarang jarak terkunci selalu angka pasti (hasil scan,
 * atau fallback slider manual terakhir), region AF tidak
 * dipasang saat terkunci, trigger selalu IDLE di repeating,
 * dan jarak terkunci tidak pernah ditimpa CaptureResult.
 */
object FocusLockLogic {

    /** Keputusan fokus satu request. */
    data class Decision(
        /** True = CONTROL_AF_MODE_OFF, false = AF AUTO scan. */
        val afOff: Boolean,
        /** Jarak exact yang wajib ditulis bila [afOff]. */
        val distanceDiopters: Float?,
        /** Region AF hanya saat scan, tidak saat terkunci. */
        val includeAfRegion: Boolean,
        /** Trigger START hanya untuk satu scan tap itu. */
        val triggerAllowed: Boolean
    )

    /**
     * Jarak yang dikunci sesudah scan selesai apa pun hasilnya
     * (lock, gagal, timeout, sesi berganti): jarak frame
     * terminal, lalu jarak terakhir selama scan, lalu jarak
     * terakhir sebelum scan, terakhir slider manual user.
     * Selalu angka pasti di dalam batas lensa, tidak pernah
     * null, jadi request penahan selalu membawa jarak exact.
     */
    fun resolveLockedDistance(
        resultDiopters: Float?,
        scanDiopters: Float?,
        lastKnownDiopters: Float?,
        sliderFallbackDiopters: Float,
        maxDiopters: Float
    ): Float {
        val max = maxDiopters.coerceAtLeast(0f)
        val raw = resultDiopters ?: scanDiopters
            ?: lastKnownDiopters ?: sliderFallbackDiopters
        return raw.coerceIn(0f, max)
    }

    /**
     * Keputusan request dari state tap. LOCKED/FAILED selalu
     * AF OFF di jarak terkunci exact yang sama, tanpa region
     * AF dan tanpa trigger, berapa kali pun request dibangun
     * ulang. IDLE/SCANNING adalah satu-satunya jendela scan:
     * AF AUTO plus region titik ketuk, trigger hanya sah dari
     * IDLE yang armed oleh tap user (lihat shouldTrigger).
     * [lockedDiopters] yang entah bagaimana null tetap
     * menghasilkan jarak pasti dari fallback slider, tidak
     * pernah AF OFF tanpa jarak.
     */
    fun decide(
        state: TapFocusState,
        lockedDiopters: Float?,
        sliderFallbackDiopters: Float,
        maxDiopters: Float,
        armed: Boolean = false
    ): Decision = if (TapFocusLogic.holdRequired(state) ||
        // IDLE without a fresh user tap is NOT autofocus: after
        // Reset, restore, or a session restart the lens holds
        // the manual distance with AF OFF. AF AUTO exists only
        // in the armed tap window and its scan/settle.
        (state == TapFocusState.IDLE && !armed)
    ) {
        Decision(
            afOff = true,
            distanceDiopters = resolveLockedDistance(
                lockedDiopters, null, null,
                sliderFallbackDiopters, maxDiopters
            ),
            includeAfRegion = false,
            triggerAllowed = false
        )
    } else {
        Decision(
            afOff = false,
            distanceDiopters = null,
            includeAfRegion = true,
            triggerAllowed = state == TapFocusState.IDLE && armed
        )
    }

    /**
     * Drift guard: jarak hasil CaptureResult sesudah lock
     * menyimpang jauh dari jarak terkunci berarti HAL
     * menggeser lensa walau AF OFF. Ambang longgar supaya
     * kuantisasi laporan HAL tidak memicu reassert palsu.
     */
    fun drifted(lockedDiopters: Float, resultDiopters: Float): Boolean =
        FocusSettleLogic.drifted(lockedDiopters, resultDiopters)
}

/**
 * Settle decisions after AF LOCKED/FAILED, decided by the Rust
 * core (nativeFocusSettleVerdict) with this identical Kotlin
 * mirror as fallback. Far subjects sit near 0 diopters:
 * infinity is a valid locked distance, and a lens still
 * creeping toward it must not be locked early at a nearer
 * distance. Tolerance is relative to the distance, with a
 * tight absolute floor near infinity.
 */
object FocusSettleLogic {
    /** Above this the subject is nearer than about 2.9 m. */
    const val NEAR_EVIDENCE_DIOPTERS = 0.35f

    fun snapInfinity(distance: Float): Float =
        if (distance.isFinite() && distance >= 0f && distance < 0.03f) {
            0f
        } else distance

    private fun valid(samples: List<Float>): List<Float> =
        samples.filter { it.isFinite() && it >= 0f }

    /**
     * True when the scan was at a near distance and the settle
     * window opens at exactly infinity: a discontinuity the lens
     * cannot make, so the 0.00 reports are dropouts, not a far
     * subject. This is the cardboard-up-close false lock.
     */
    fun jumpedToZero(
        samples: List<Float>,
        prevDistance: Float?
    ): Boolean {
        val prev = prevDistance?.takeIf { it.isFinite() } ?: return false
        if (prev <= NEAR_EVIDENCE_DIOPTERS) return false
        val first = valid(samples).firstOrNull() ?: return false
        return first < 0.03f
    }

    /**
     * Samples that may decide the lock. Exact-zero dropouts
     * beside near evidence are removed; if every sample was a
     * rejected zero the result is empty and no distance may be
     * locked from it.
     */
    fun decidingSamples(
        samples: List<Float>,
        prevDistance: Float? = null
    ): List<Float> {
        val v = valid(samples)
        val nearEvidence = jumpedToZero(samples, prevDistance) ||
            v.any { it > NEAR_EVIDENCE_DIOPTERS }
        val kept = if (nearEvidence) v.filter { it >= 0.03f } else v
        // Outlier rejection: with enough samples, drop reports
        // far from the window median; the median of what
        // remains is the actual sharp distance that locks.
        if (kept.size < 5) return kept
        val median = kept.sorted()[kept.size / 2]
        val tolerance = maxOf(0.35f, 0.5f * median)
        val filtered = kept.filter {
            kotlin.math.abs(it - median) <= tolerance
        }
        return filtered.ifEmpty { kept }
    }

    fun settled(samples: List<Float>): Boolean {
        val v = valid(samples)
        if (v.size >= 12) return true
        if (v.size < 4) return false
        val tail = v.takeLast(4)
        val median = finalDistance(v) ?: return false
        val range = (tail.max() - tail.min())
        return range <= maxOf(0.012f, 0.10f * median)
    }

    fun finalDistance(
        samples: List<Float>,
        prevDistance: Float? = null
    ): Float? {
        val v = decidingSamples(samples, prevDistance)
        if (v.isEmpty()) return null
        val tail = v.takeLast(4).sorted()
        val median = if (tail.size % 2 == 1) tail[tail.size / 2]
            else (tail[tail.size / 2 - 1] + tail[tail.size / 2]) / 2f
        // Lock at the actual sharp distance, near or far.
        // Infinity is never a mandatory target: no snap to 0.00.
        return median
    }

    /**
     * 0 wait, 1 lock success (no failure notice), 2 held after
     * failure. Infinity (candidate exactly 0.0) needs
     * focused-locked plus a stable run of near-zero samples,
     * never one frame; a jumped 0.00 never locks, and on
     * timeout it fails with no distance so the caller holds
     * the manual distance instead of a fake 0.00 lock.
     */
    fun verdict(
        samples: List<Float>,
        focused: Boolean,
        timedOut: Boolean,
        prevDistance: Float? = null
    ): Int {
        val v = valid(samples)
        val deciding = decidingSamples(samples, prevDistance)
        val candidate = finalDistance(samples, prevDistance)
            ?: return if (timedOut) 2 else 0
        if (candidate < 0.05f) {
            // Near-infinity candidate still needs a stable run
            // with AF focused-locked, then locks at its actual
            // value, not forced back to 0.00.
            val stableZero = v.all { it < 0.05f }
            return if (timedOut) {
                if (focused && v.size >= 4 && stableZero) 1 else 2
            } else {
                if (focused && v.size >= 8 && stableZero &&
                    settled(v)
                ) 1 else 0
            }
        }
        if (!timedOut && !settled(deciding)) return 0
        return if (focused) 1 else 2
    }

    /** Far-distance HAL reporting noise is not lens movement. */
    fun drifted(locked: Float, result: Float): Boolean {
        if (!locked.isFinite() || !result.isFinite()) return false
        val threshold = if (locked < 0.25f) 0.20f
            else maxOf(0.08f, locked * 0.15f)
        return kotlin.math.abs(result - locked) > threshold
    }
}

/**
 * Mapping slider fokus manual (1.0): kurva kuadrat supaya
 * area jauh (0 sampai sekitar 1 dioptri, objek 1m ke infinity)
 * dapat porsi slider besar dan terasa bergerak halus. Mapping
 * linear lama 0-10 dioptri membuat separuh slider hanya untuk
 * objek di bawah 20cm, geseran di area jauh terasa tidak fungsi.
 * Ujung tetap exact: 0 = infinity, 1000 = jarak terdekat HAL.
 */
object FocusSliderLogic {
    fun diopters(progress: Int, maxDiopters: Float): Float {
        val max = if (maxDiopters.isFinite() && maxDiopters > 0f) {
            maxDiopters
        } else 0f
        val t = progress.coerceIn(0, 1000) / 1000f
        return max * t * t
    }
    fun progress(diopters: Float, maxDiopters: Float): Int {
        if (maxDiopters <= 0f || diopters <= 0f) return 0
        val t = kotlin.math.sqrt(
            (diopters / maxDiopters).coerceIn(0f, 1f)
        )
        return (t * 1000f).roundToInt().coerceIn(0, 1000)
    }
}

/**
 * Manual focus slider decision: the exact request every
 * builder must write in MANUAL mode. AF OFF plus the slider
 * distance, clamped only to a known lens range. This is never
 * gated on a capability flag: a HAL that splits AF modes and
 * minimum focus distance across logical/physical
 * characteristics must not turn the slider into a dead
 * control that moves on screen while the lens never moves.
 */
object FocusRequestLogic {
    /** Fallback range when the HAL reports no minimum focus. */
    const val FALLBACK_MAX_DIOPTERS = 10f

    fun effectiveMaxDiopters(reportedMax: Float): Float =
        if (reportedMax.isFinite() && reportedMax > 0f) {
            reportedMax
        } else FALLBACK_MAX_DIOPTERS

    /** Distance written for a slider position, exact. */
    fun sliderDistance(progress: Int, reportedMax: Float): Float =
        FocusSliderLogic.diopters(
            progress, effectiveMaxDiopters(reportedMax)
        )

    /**
     * Request decision for MANUAL/locked focus: always AF OFF
     * at the held distance (locked value wins over slider),
     * regardless of tap state or capability detection.
     */
    fun manualDecision(
        focusLocked: Boolean,
        sliderDiopters: Float,
        lockedDiopters: Float,
        reportedMax: Float
    ): FocusLockLogic.Decision {
        val held = if (focusLocked) lockedDiopters else sliderDiopters
        return FocusLockLogic.Decision(
            afOff = true,
            distanceDiopters = held.coerceIn(
                0f, effectiveMaxDiopters(reportedMax)
            ),
            includeAfRegion = false,
            triggerAllowed = false
        )
    }
}
