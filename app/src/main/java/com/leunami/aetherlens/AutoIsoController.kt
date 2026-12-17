package com.leunami.aetherlens

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Rules Auto ISO ala kamera pabrik/stock (1.0).
 *
 * Masalah rules lama: deadband 0,06/0,10 EV terlalu sempit, EMA
 * cepat (tau 0,28 dtk), slew sampai >1 EV/dtk, jeda optimal cuma
 * 0,5 dtk, dan bias highlight/shadow saling melawan. Hasilnya ISO
 * naik-turun sendiri (hunting/pumping) walau cahaya stabil.
 *
 * Rules baru, meniru perilaku AE stock:
 * - Metering dihaluskan kuat: median 3 sampel (tolak outlier /
 *   objek lewat sesaat) lalu EMA tau 0,9 dtk.
 * - Deadband lebar dengan hysteresis: mulai bergerak hanya bila
 *   error terhaluskan >= 0,25 EV, berhenti saat <= 0,10 EV.
 *   Perubahan cahaya kecil diabaikan, ISO diam.
 * - Konfirmasi arah: butuh beberapa sampel searah berurutan
 *   sebelum mulai bergerak (perubahan besar/emergency lebih
 *   cepat), jadi gerakan tangan sesaat tidak memicu ISO.
 * - Saat bergerak: monoton satu arah, slew dibatasi
 *   0,35 EV/dtk (0,7 EV/dtk untuk perubahan besar), gain
 *   proporsional rendah sehingga konvergen lalu diam.
 * - Arah berbalik kecil tidak dilayani: berhenti dan hold,
 *   bukan langsung naik-turun berlawanan.
 * - Sesudah optimal: hold 1,8 dtk, bangun hanya bila error
 *   melewati 0,32 EV atau highlight emergency parah.
 * - Kuantisasi request: ISO yang requested hanya berubah bila
 *   bedanya >= maks(2, 2,5% ISO sekarang), tidak gelisah
 *   1-2 ISO, tapi nilai float internal tetap halus.
 *
 * Kelas murni tanpa Android supaya bisa diuji unit test.
 * Hanya ISO yang digerakkan di sini; shutter tidak disentuh.
 *
 * ISO tap lock (1.0): sesudah user tap, controller mengejar
 * exposure optimal area tap, lalu ISO langsung LOCK begitu
 * optimal stabil beberapa sampel. Lock hanya bangun oleh tap
 * baru, perubahan cahaya besar nyata (error terhaluskan
 * >= 0,65 EV dua sampel berurutan), highlight emergency parah,
 * atau user mengubah ISO/shutter/ratio/zoom/LOG (engine yang
 * me-rearm/melepas). Noise kecil tidak membuka lock.
 */
class AutoIsoController {
    var isoFloat: Double = 0.0
        private set
    var smoothedErrorEv: Double = 0.0
        private set
    var settled: Boolean = false
        private set

    private val recentRaw = ArrayDeque<Double>()
    private var movingDirection = 0
    private var confirmSign = 0
    private var confirmCount = 0
    private var holdUntilMs = 0L
    private var initialized = false

    /** Sedang mengejar optimal sesudah tap, belum terkunci. */
    var tapSeeking: Boolean = false
        private set
    /** ISO terkunci di titik tap, diam sampai bangun sah. */
    var tapLocked: Boolean = false
        private set
    private var optimalCount = 0
    private var wakeCount = 0
    private var meterResetPending = false

    val tapLockActive: Boolean get() = tapSeeking || tapLocked

    /**
     * Tap fokus/exposure.
     *
     * ISO sudah optimal/terkunci: tap TIDAK membuka lock dan
     * TIDAK menggerakkan ISO. Area metering saja yang pindah ke
     * titik tap baru; lock hanya bangun bila cahaya titik baru
     * memang di luar ambang besar, lalu optimal lock lagi.
     * Belum terkunci: kejar optimal area tap lalu lock.
     * Controller tidak pernah direset tiap tap.
     */
    fun armTapLock() {
        recentRaw.clear()
        meterResetPending = true
        wakeCount = 0
        if (tapLocked) return
        if (tapSeeking) {
            optimalCount = 0
            return
        }
        tapSeeking = true
        optimalCount = 0
        settled = false
        holdUntilMs = 0L
        confirmSign = 0
        confirmCount = 0
    }

    /** Lepas tap lock sepenuhnya, kembali Auto ISO pabrik biasa. */
    fun releaseTapLock() {
        tapSeeking = false
        tapLocked = false
        optimalCount = 0
        wakeCount = 0
    }

    fun reset(startIso: Int) {
        isoFloat = startIso.toDouble()
        smoothedErrorEv = 0.0
        settled = false
        recentRaw.clear()
        movingDirection = 0
        confirmSign = 0
        confirmCount = 0
        holdUntilMs = 0L
        initialized = startIso > 0
        // Tap lock sengaja dipertahankan: reset juga dipanggil
        // saat inisialisasi ISO dan perubahan lock shutter,
        // tap yang baru di-arm tidak boleh hilang diam-diam.
    }

    /**
     * Satu sampel metering.
     * @param rawErrorEv error EV mentah (positif = terlalu gelap,
     *   ISO perlu naik; negatif = terlalu terang, ISO turun).
     * @param highlightEmergency highlight clip parah, boleh
     *   membangunkan hold dan mempercepat konfirmasi turun.
     * @return ISO integer baru untuk diminta, atau null bila
     *   ISO harus tetap (diam/hold/kuantisasi belum tercapai).
     */
    fun onSample(
        rawErrorEv: Double,
        highlightEmergency: Boolean,
        nowMs: Long,
        dtSec: Double,
        currentIso: Int,
        isoMin: Int,
        isoMax: Int
    ): Int? {
        if (!initialized || isoFloat <= 0.0) reset(currentIso)
        val dt = dtSec.coerceIn(0.05, 0.5)

        // Median 3 sampel: satu frame outlier tidak berpengaruh.
        recentRaw.addLast(rawErrorEv.coerceIn(-2.5, 2.5))
        while (recentRaw.size > 3) recentRaw.removeFirst()
        val median = recentRaw.sorted()[recentRaw.size / 2]

        // EMA lambat ala stock: tau 0,9 detik. Sampel pertama
        // sesudah tap memakai median area tap apa adanya.
        if (meterResetPending) {
            smoothedErrorEv = median
            meterResetPending = false
        } else {
            val alpha = dt / (dt + 0.9)
            smoothedErrorEv += (median - smoothedErrorEv) * alpha
        }
        val err = smoothedErrorEv
        val absErr = abs(err)
        val errSign = sign(err).toInt()

        // ISO tap lock: terkunci berarti diam total. Hanya
        // perubahan besar nyata yang membangunkan, itupun harus
        // terkonfirmasi dua sampel dan langsung mengejar optimal
        // lagi lalu lock lagi, bukan hunting bebas.
        if (tapLocked) {
            // Bangun hanya bila ISO benar-benar bisa bergerak
            // ke arah error: mentok batas ISO asli tetap lock,
            // tidak bangun-lock berulang.
            val canMove = (err > 0 && currentIso < isoMax) ||
                (err < 0 && currentIso > isoMin)
            val wake = canMove && (absErr >= TAP_WAKE_EV ||
                (highlightEmergency && err <= -0.35))
            if (!wake) {
                wakeCount = 0
                return null
            }
            if (++wakeCount < 2) return null
            tapLocked = false
            tapSeeking = true
            optimalCount = 0
            wakeCount = 0
            settled = false
            holdUntilMs = 0L
            movingDirection = 0
            confirmSign = 0
            confirmCount = 0
        }
        if (tapSeeking) {
            // Optimal = error di dalam deadband berhenti, atau
            // diam di dalam deadband mulai (ISO memang tidak akan
            // bergerak lagi ala pabrik), atau mentok batas ISO
            // asli. Wajib stabil beberapa sampel, bukan frame
            // pertama yang lewat target.
            // Mentok: butuh turun tapi sudah ISO minimum, atau
            // butuh naik tapi sudah ISO maksimum asli.
            val atLimit = (currentIso <= isoMin && err < 0) ||
                (currentIso >= isoMax && err > 0)
            val optimal = atLimit || absErr <= TAP_OPTIMAL_EV ||
                (movingDirection == 0 && absErr < START_EV)
            if (optimal) {
                if (++optimalCount >= TAP_OPTIMAL_SAMPLES) {
                    tapLocked = true
                    tapSeeking = false
                    optimalCount = 0
                    movingDirection = 0
                    enterSettled(nowMs)
                    snapTo(currentIso)
                    return null
                }
            } else {
                optimalCount = 0
            }
        }

        // Hold sesudah optimal / sesudah arah berbalik kecil.
        if (nowMs < holdUntilMs && !highlightEmergency &&
            absErr < WAKE_EV
        ) {
            return null
        }
        if (settled) {
            if (!highlightEmergency && absErr < WAKE_EV) {
                // Masih cukup dekat target: perpanjang hold,
                // ISO tetap diam seperti stock.
                holdUntilMs = nowMs + HOLD_MS
                return null
            }
            settled = false
            confirmSign = 0
            confirmCount = 0
        }

        if (movingDirection == 0) {
            // Diam: hanya mulai bila error cukup besar dan
            // terkonfirmasi searah beberapa sampel.
            if (absErr < START_EV && !highlightEmergency) {
                confirmSign = 0
                confirmCount = 0
                if (absErr <= STOP_EV) enterSettled(nowMs)
                return null
            }
            val needed = when {
                highlightEmergency && errSign < 0 -> 1
                absErr >= 0.8 -> 2
                else -> 3
            }
            if (errSign == confirmSign) confirmCount++
            else {
                confirmSign = errSign
                confirmCount = 1
            }
            if (confirmCount < needed) return null
            movingDirection = errSign
            confirmSign = 0
            confirmCount = 0
        } else {
            // Sedang bergerak: berhenti di deadband dalam.
            if (absErr <= STOP_EV) {
                movingDirection = 0
                enterSettled(nowMs)
                snapTo(currentIso)
                return null
            }
            // Arah berbalik: jangan langsung melawan. Berbalik
            // kecil = berhenti + hold. Berbalik besar harus
            // terkonfirmasi dulu, itupun mulai dari diam.
            if (errSign != 0 && errSign != movingDirection) {
                movingDirection = 0
                confirmSign = 0
                confirmCount = 0
                if (absErr < WAKE_EV && !highlightEmergency) {
                    enterSettled(nowMs)
                    snapTo(currentIso)
                }
                return null
            }
        }

        // Bergerak monoton, slew terbatas, gain rendah.
        val maxEvPerSec = if (absErr >= 0.8) 0.7 else 0.35
        val rateEvPerSec = (err * 0.6).coerceIn(-maxEvPerSec, maxEvPerSec)
        isoFloat = (isoFloat * 2.0.pow(rateEvPerSec * dt))
            .coerceIn(isoMin.toDouble(), isoMax.toDouble())

        val candidate = isoFloat.roundToInt().coerceIn(isoMin, isoMax)
        val minStep = maxOf(2.0, currentIso * 0.025)
        if (abs(candidate - currentIso) < minStep &&
            candidate != isoMin && candidate != isoMax
        ) {
            return null
        }
        if (candidate == currentIso) return null
        return candidate
    }

    private fun enterSettled(nowMs: Long) {
        settled = true
        holdUntilMs = nowMs + HOLD_MS
    }

    /** Cegah drift float menumpuk selama diam. */
    private fun snapTo(currentIso: Int) {
        if (currentIso > 0) isoFloat = currentIso.toDouble()
    }

    companion object {
        const val START_EV = 0.25
        const val STOP_EV = 0.10
        const val WAKE_EV = 0.32
        const val HOLD_MS = 1800L
        /** Error optimal untuk ISO tap lock langsung mengunci. */
        const val TAP_OPTIMAL_EV = 0.15
        /** Sampel optimal berurutan sebelum lock, sekitar 0,44 dtk. */
        const val TAP_OPTIMAL_SAMPLES = 4
        /** Ambang bangun tap lock, jauh di atas noise/deadband. */
        const val TAP_WAKE_EV = 0.65
    }
}
