package com.leunami.aetherlens

import android.util.Size

/**
 * Keluarga rasio aspek kamera: Full sensor dan 16:9.
 * Full memakai aspek active array perangkat, jadi nilainya
 * dinamis per HP dan crop-nya seluruh area aktif sensor.
 * Preview aplikasi selalu tegak portrait dan tidak ikut berputar
 * saat HP dimiringkan, jadi frame preview keluarga 16:9 tampil
 * 9:16. Hasil rekaman mengikuti rotasi awal
 * saat tombol rekam ditekan lewat hint rotasi file: mulai rekam
 * landscape menghasilkan file landscape, portrait menghasilkan
 * file portrait, dari crop sensor yang sama tanpa gepeng.
 * Ukuran encoder tetap kanonis landscape di sisi sensor.
 */
enum class AspectRatio(
    val label: String,
    val portraitLabel: String,
    val widthPart: Double,
    val heightPart: Double
) {
    FULL_SENSOR("FULL", "FULL", 0.0, 0.0),
    RATIO_16_9("16:9", "9:16", 16.0, 9.0);

    /**
     * Rasio kanonis sensor/encoder, lebar dibagi tinggi.
     * Full sensor dinamis, nilai ini hanya fallback aman sebelum
     * active array perangkat dibaca. Jalur utama memakai
     * LensSettings.aspectValue().
     */
    val value: Double
        get() = if (widthPart > 0.0 && heightPart > 0.0) {
            widthPart / heightPart
        } else {
            4.0 / 3.0
        }

    /** Label rasio efektif yang sedang berlaku untuk chip dan menu. */
    fun effectiveLabel(portrait: Boolean): String =
        if (portrait) portraitLabel else label

    /** Rasio efektif tampil, lebar dibagi tinggi di layar dan file. */
    fun effectiveValue(portrait: Boolean): Double =
        if (portrait) 1.0 / value else value
}

/**
 * Preset white balance untuk yang tidak mau utak-atik Kelvin.
 * Label Indonesia gampang dipahami, nilai Kelvin standar kamera.
 * MANUAL berarti nilai dari slider Kelvin.
 */
enum class WbPreset(val label: String, val kelvin: Int?) {
    AUTO("AUTO", null),
    DAYLIGHT("DAYLIGHT", 5500),
    CLOUDY("CLOUDY", 6500),
    SHADE("SHADE", 7500),
    TUNGSTEN("TUNGSTEN", 3200),
    FLUORESCENT("FLUORESCENT", 4000),
    MANUAL("MANUAL", null)
}

/**
 * Stabilization modes. HAL EIS is always requested OFF; the
 * in-app Rust EIS shifts a fixed-size crop from gyro data.
 */
enum class StabilizerMode(val label: String, val chipLabel: String) {
    OFF("OFF", "STAB OFF"),
    OIS_ONLY("OIS ONLY", "OIS"),
    RUST_EIS("RUST EIS", "RUST EIS"),
    OIS_RUST_EIS("OIS + RUST EIS", "OIS+RUST");

    val rustEisOn: Boolean get() = this == RUST_EIS || this == OIS_RUST_EIS
    val oisOn: Boolean get() = this == OIS_ONLY || this == OIS_RUST_EIS

    /** HAL EIS always OFF; OIS follows the mode. */
    val eisRequestMode: Int get() = 0
    val oisRequestMode: Int get() = if (oisOn) 1 else 0

    companion object {
        fun fromStored(name: String?): StabilizerMode = when (name) {
            "EIS_ONLY" -> RUST_EIS
            "EIS_OIS", "BOTH_ON" -> OIS_RUST_EIS
            "EIS_OFF" -> OIS_ONLY
            "BOTH_OFF" -> OFF
            else -> values().firstOrNull { it.name == name } ?: OFF
        }
    }
}

/**
 * Codec video pilihan user. H.264 selalu ada di Android, H.265
 * hanya ditawarkan bila encoder perangkat benar mendukung ukuran
 * dan fps terpilih, dicek MediaCodecList di UI dan engine.
 */
enum class VideoCodecChoice(val label: String, val mime: String) {
    H264("H.264", "video/avc"),
    HEVC("H.265", "video/hevc")
}

/** Output Format color space, Direct Log menu. AUTO resolves
    to BT.2020 for the 10-bit HLG10 chain and BT.709 for 8-bit. */
enum class LogColorSpace(val label: String) {
    AUTO("Auto"), BT709("BT.709"), BT2020("BT.2020")
}

/** Output Format transfer function. AUTO resolves to HLG for
    10-bit and BT.709 for 8-bit. The HAL HLG10 stream fixes
    HLG transfer; a BT.709 choice therefore means 8-bit. */
enum class LogTransfer(val label: String) {
    AUTO("Auto"), BT709("BT.709"), HLG("HLG")
}

/** Format rekam tunggal: Video, LOG flat sebagai toggle terpisah. */
enum class CaptureFormat(val label: String) {
    VIDEO("VIDEO")
}

/**
 * Semua pengaturan kamera dalam satu tempat.
 * Nilai manual hanya dipakai saat mode manual aktif.
 */
/**
 * Focus control has exactly two states. There is no autofocus
 * state in the model at all: MANUAL (slider/lock, AF OFF) or
 * TAP (one user tap, one correction, then held). Reset, restore
 * and session restart can only ever land in one of these.
 */
enum class FocusControl { MANUAL, TAP }

data class LensSettings(
    /** Ukuran encoder efektif sesudah rasio diterapkan. Engine memakai ini. */
    var videoSize: Size = Size(1920, 1080),
    /** Resolusi dasar pilihan user (4K, 1080p, dan seterusnya). */
    var baseResolution: Size = Size(1920, 1080),
    var aspectRatio: AspectRatio = AspectRatio.RATIO_16_9,
    /**
     * Aspek active array sensor perangkat, lebar dibagi tinggi.
     * Diisi MainActivity dari CameraCapabilities. Dipakai rasio
     * Full supaya universal, bukan mengasumsikan sensor 4:3.
     */
    var fullSensorAspect: Double = 4.0 / 3.0,
    /**
     * Preview selalu portrait, tidak pernah berputar mengikuti HP.
     * Konstanta ini hanya untuk rasio efektif frame preview.
     * Orientasi file ditentukan terpisah dari rotasi fisik saat
     * rekaman dimulai.
     */
    val effectivePortrait: Boolean = true,
    /**
     * Aspek layar tampil preview full screen, lebar dibagi tinggi
     * portrait. Diisi MainActivity dari ukuran layar. Buffer preview
     * dan crop sensor dihitung dari sini supaya preview mengisi
     * layar tanpa gepeng, sementara garis rasio menunjukkan area
     * yang benar-benar masuk file.
     */
    var previewDisplayAspect: Double = 9.0 / 16.0,
    /** Ukuran buffer preview full screen terpilih, diisi MainActivity. */
    var previewSize: Size? = null,
    var fps: Int = 24,
    var stabilizerMode: StabilizerMode = StabilizerMode.OFF,
    var rustEisStrength: Int = 50,
    var gyroBiasX: Float = 0f,
    var gyroBiasY: Float = 0f,
    var gyroBiasZ: Float = 0f,
    var gyroCalibrated: Boolean = false,

    var manualEnabled: Boolean = true,
    /** LOG flat toggle sendiri, tidak memaksa fps atau shutter. */
    var logEnabled: Boolean = false,
    /** Pro capture mode: Photo, Video, or Direct Log. */
    var proCaptureMode: ProCaptureMode = ProCaptureMode.VIDEO,
    /** Photo still format: JPEG, or DNG RAW where the HAL exposes RAW. */
    var photoFormat: PhotoFormat = PhotoFormat.JPEG,
    /** Direct Log depth: true requests the 10-bit HLG10 chain;
        it only runs where every link is proven on the device,
        otherwise recording falls back to labelled 8-bit. */
    var log10Bit: Boolean = true,
    var logColorSpace: LogColorSpace = LogColorSpace.AUTO,
    var logTransfer: LogTransfer = LogTransfer.AUTO,
    /** Direct Log gamut and transfer curve (Bayer pipeline). */
    var logGamut: LogGamut = LogGamut.SONY_SGAMUT3,
    var logTransferCurve: LogTransferCurve =
        LogTransferCurve.SLOG3,
    /** PRESET log choice (curve + native gamut). The
        codec is always HEVC 10-bit; a preset never
        picks a codec. logGamut/logTransferCurve are
        always synced from here. */
    var logPreset: LogPreset = LogPreset.S_LOG3,
    /** Normalization LUT on the recording preview only;
        the recorded file stays clean LOG. */
    var previewLut: Boolean = true,
    var focusControl: FocusControl = FocusControl.MANUAL,
    /** Dioptri. 0 berarti fokus tak hingga. */
    var focusDiopters: Float = 0f,
    var focusLocked: Boolean = false,
    /**
     * LANDSCAPE toggle beside focus LOCK: user-chosen scenery
     * focus held at infinity, AF OFF, never releases until the
     * user turns it off, taps, or moves the manual slider.
     * Not autofocus.
     */
    var landscapeFocus: Boolean = false,
    /**
     * Jarak yang benar-benar ditahan saat terkunci, disalin dari slider
     * pada saat tombol Kunci ditekan. Engine memakai nilai ini selama
     * terkunci, jadi slider yang tersentuh tidak menggeser lensa.
     */
    var lockedFocusDiopters: Float = 0f,
    var iso: Int = 50,
    var isoLocked: Boolean = false,
    var isoAuto: Boolean = false,
    var lockedIso: Int = 50,
    var shutterLocked: Boolean = false,
    var shutterAuto: Boolean = false,
    var lockedExposureTimeNs: Long = 20_833_333L,
    var wbLocked: Boolean = false,
    var lockedWbKelvin: Int = 5500,
    var wbLockFromAuto: Boolean = false,
    /** Lama exposure dalam nanodetik. Default 1/48 detik untuk 24 fps. */
    var exposureTimeNs: Long = 20_833_333L,
    var wbAuto: Boolean = true,
    /** Suhu warna target untuk white balance manual, Kelvin. */
    var wbKelvin: Int = 5500,
    /** Preset WB terpilih. wbAuto dan wbKelvin selalu disinkronkan
        dari sini supaya engine tidak perlu tahu soal preset. */
    var wbPreset: WbPreset = WbPreset.AUTO,
    /** Kompensasi exposure EV untuk AE auto. Tidak bekerja saat
        exposure manual ISO/shutter aktif, UI mengatakannya jujur.
        Ini bukan ND filter: highlight yang sudah clip tidak kembali. */
    var exposureCompensationEv: Float = 0f,
    // Monitoring profesional, semua overlay preview saja, tidak
    // pernah masuk file. Saklarnya hanya di menu dock atas.
    var histogramEnabled: Boolean = false,
    var zebraEnabled: Boolean = false,
    var peakingEnabled: Boolean = false,
    var falseColorEnabled: Boolean = false,
    /** Tap fokus dan exposure terpisah: ketuk untuk fokus, tekan
        lama untuk exposure. Hanya bekerja di AF/AE auto. */
    var tapFocusEnabled: Boolean = false,
    /** Titik tap ternormalisasi di dalam garis rasio, -1 none. */
    var tapFocusU: Float = -1f,
    var tapFocusV: Float = -1f,
    var tapExposureU: Float = -1f,
    var tapExposureV: Float = -1f,
    var videoCodec: VideoCodecChoice = VideoCodecChoice.HEVC,
    /** Bitrate pilihan user Mbps, 0 berarti auto dari resolusi. */
    var videoBitrateMbps: Int = 0,
    /** Format rekam terpilih dari dock. Default video biasa. */
    var captureFormat: CaptureFormat = CaptureFormat.VIDEO,
    /** Torch video, hanya bila HAL membuka flash unit. */
    var torchEnabled: Boolean = false,
    /** Zoom digital crop tengah lensa utama: 1x, 3x, atau 5x.
        Disimpan dan dipulihkan seperti pengaturan terakhir lain.
        Bukan pindah lensa, bukan zoom optik. */
    var zoomRatio: Float = 1f
) {
    fun syncManualEnabled() { manualEnabled = !isoAuto || !shutterAuto }

    /**
     * Manual-panel Reset. ISO/shutter/WB return to Auto, but
     * focus NEVER does: autofocus was removed, so reset keeps
     * manual focus at the last locked/manual distance, clears
     * any tap point, and can never resurrect a focus-Auto state
     * whose button no longer exists.
     */
    fun resetManualPanel() {
        isoAuto = true; shutterAuto = true; syncManualEnabled()
        isoLocked = false; shutterLocked = false; wbLocked = false
        exposureCompensationEv = 0f
        if (focusLocked) focusDiopters = lockedFocusDiopters
        focusControl = FocusControl.MANUAL
        focusLocked = false
        landscapeFocus = false
        tapFocusEnabled = false
        tapFocusU = -1f; tapFocusV = -1f
        tapExposureU = -1f; tapExposureV = -1f
        applyWbPreset(WbPreset.AUTO)
    }

    /** Kurva LOG yang benar-benar aktif di preview dan file. */
    val logActive: Boolean
        get() = logEnabled

    /**
     * Rasio kanonis yang berlaku untuk Video.
     * Full dari active array perangkat, atau 16:9 pilihan user,
     * selalu crop tengah sensor tanpa stretch.
     */
    fun aspectValue(): Double =
        if (aspectRatio == AspectRatio.FULL_SENSOR) {
            fullSensorAspect.takeIf { it > 0.0 } ?: AspectRatio.FULL_SENSOR.value
        } else {
            aspectRatio.value
        }

    /** Rasio efektif tampil preview portrait atau file landscape. */
    fun effectiveAspectValue(portrait: Boolean): Double =
        if (portrait) 1.0 / aspectValue() else aspectValue()

    /** Pilih preset: Auto mengembalikan AWB, preset lain mengunci Kelvin-nya. */
    fun applyWbPreset(preset: WbPreset) {
        wbPreset = preset
        val k = preset.kelvin
        when {
            preset == WbPreset.MANUAL -> wbAuto = false
            k == null -> wbAuto = true
            else -> {
                wbAuto = false
                wbKelvin = k
            }
        }
    }

    /** Slider Kelvin digeser: pilihan jadi Manual dengan nilai itu. */
    fun applyWbManualKelvin(kelvin: Int) {
        wbPreset = WbPreset.MANUAL
        wbAuto = false
        wbKelvin = kelvin
    }

    /** Pilih preset log: kurva + gamut native-nya.
        Codec tetap HEVC 10-bit, tidak pernah diganti
        preset. */
    fun applyLogPreset(preset: LogPreset) {
        logPreset = preset
        logTransferCurve = preset.curve
        logGamut = preset.gamut
        videoCodec = VideoCodecChoice.HEVC
        log10Bit = true
    }

}

/**
 * Penyimpanan pengaturan kamera terakhir. Dibuka lagi berarti
 * pulih persis pilihan terakhir user, bukan default paksa.
 * Default di LensSettings hanya untuk pemasangan pertama.
 * Nilai turunan perangkat seperti aspek full sensor dan ukuran
 * preview tidak disimpan, selalu dibaca ulang dari HAL.
 */
object LensSettingsStore {
    private const val PREFS = "aether_lens_settings"

    fun load(context: android.content.Context, s: LensSettings): Boolean =
        decode(
            context.getSharedPreferences(
                PREFS, android.content.Context.MODE_PRIVATE
            ).all,
            s
        )

    /**
     * Gyro calibration is written from About while Main is
     * paused. Main reloads just these fields on resume so
     * its next save cannot overwrite a fresh calibration
     * with the stale copy it held before About opened.
     */
    fun loadGyro(context: android.content.Context, s: LensSettings) {
        val p = context.getSharedPreferences(
            PREFS, android.content.Context.MODE_PRIVATE
        )
        if (!p.contains("gyroCalibrated")) return
        s.gyroBiasX = p.getFloat("gyroBiasX", s.gyroBiasX)
        s.gyroBiasY = p.getFloat("gyroBiasY", s.gyroBiasY)
        s.gyroBiasZ = p.getFloat("gyroBiasZ", s.gyroBiasZ)
        s.gyroCalibrated = p.getBoolean("gyroCalibrated", s.gyroCalibrated)
    }

    /** Frequent saves (every UI refresh): async disk write. */
    fun save(context: android.content.Context, s: LensSettings) {
        write(context, s, commit = false)
    }

    /**
     * Exit save (onPause, gyro calibration): synchronous
     * commit, so leaving or swipe-killing the app right
     * after a change cannot lose it before apply() flushes.
     */
    fun saveNow(context: android.content.Context, s: LensSettings): Boolean =
        write(context, s, commit = true)

    private fun write(
        context: android.content.Context, s: LensSettings, commit: Boolean
    ): Boolean {
        val editor = context.getSharedPreferences(
            PREFS, android.content.Context.MODE_PRIVATE
        ).edit()
        for ((key, value) in encode(s)) {
            when (value) {
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is String -> editor.putString(key, value)
            }
        }
        // Legacy keys from removed focus/EV models.
        editor.remove("focusManualEnabled")
        editor.remove("evLocked")
        editor.remove("lockedEv")
        editor.remove("evAuto")
        return if (commit) editor.commit() else {
            editor.apply(); true
        }
    }

    /**
     * Every persisted setting as a plain map. Pure (no
     * Android types beyond the Size already in the model)
     * so the save/restore roundtrip is unit tested field
     * by field: a setting missing here fails the test
     * instead of silently resetting on the next launch.
     * Device-derived values (videoSize, fullSensorAspect,
     * preview size/aspect) are not stored; they are read
     * back from the HAL on every launch.
     */
    fun encode(s: LensSettings): Map<String, Any> = mapOf(
        "baseWidth" to s.baseResolution.width,
        "baseHeight" to s.baseResolution.height,
        "aspectRatio" to s.aspectRatio.name,
        "fps" to s.fps,
        "stabilizerMode" to s.stabilizerMode.name,
        "rustEisStrength" to s.rustEisStrength.coerceIn(0, 100),
        "gyroBiasX" to s.gyroBiasX,
        "gyroBiasY" to s.gyroBiasY,
        "gyroBiasZ" to s.gyroBiasZ,
        "gyroCalibrated" to s.gyroCalibrated,
        "manualEnabled" to s.manualEnabled,
        "logEnabled" to s.logEnabled,
        "proCaptureMode" to s.proCaptureMode.name,
        "photoFormat" to s.photoFormat.name,
        "log10Bit" to s.log10Bit,
        "logColorSpace" to s.logColorSpace.name,
        "logTransfer" to s.logTransfer.name,
        "logGamut" to s.logGamut.name,
        "logTransferCurve" to s.logTransferCurve.name,
        "logPreset" to s.logPreset.name,
        "previewLut" to s.previewLut,
        "focusControl" to s.focusControl.name,
        "focusDiopters" to s.focusDiopters,
        "focusLocked" to s.focusLocked,
        "landscapeFocus" to s.landscapeFocus,
        "lockedFocusDiopters" to s.lockedFocusDiopters,
        "iso" to s.iso,
        "isoLocked" to s.isoLocked,
        "lockedIso" to s.lockedIso,
        "isoAuto" to s.isoAuto,
        "shutterLocked" to s.shutterLocked,
        "lockedExposureTimeNs" to s.lockedExposureTimeNs,
        "shutterAuto" to s.shutterAuto,
        "wbLocked" to s.wbLocked,
        "lockedWbKelvin" to s.lockedWbKelvin,
        "wbLockFromAuto" to s.wbLockFromAuto,
        "exposureTimeNs" to s.exposureTimeNs,
        "wbPreset" to s.wbPreset.name,
        "wbKelvin" to s.wbKelvin,
        "wbAuto" to s.wbAuto,
        "ev" to s.exposureCompensationEv,
        "histogram" to s.histogramEnabled,
        "zebra" to s.zebraEnabled,
        "peaking" to s.peakingEnabled,
        "falseColor" to s.falseColorEnabled,
        "tapFocus" to s.tapFocusEnabled,
        "tapFocusU" to s.tapFocusU,
        "tapFocusV" to s.tapFocusV,
        "tapExposureU" to s.tapExposureU,
        "tapExposureV" to s.tapExposureV,
        "videoCodec" to s.videoCodec.name,
        "bitrateMbps" to s.videoBitrateMbps,
        "captureFormat" to s.captureFormat.name,
        "torch" to s.torchEnabled,
        "zoomRatio" to ZoomMath.clampZoom(s.zoomRatio)
    )

    /**
     * Restore into [s] from a stored map, with the same
     * migrations the SharedPreferences loader always did.
     * Returns false when nothing was ever saved (no fps
     * key), leaving first-install defaults untouched.
     * A value stored with a wrong type falls back to the
     * current field instead of crashing the launch.
     */
    fun decode(stored: Map<String, *>, s: LensSettings): Boolean {
        if (!stored.containsKey("fps")) return false
        fun int(key: String, fallback: Int): Int =
            stored[key] as? Int ?: fallback
        fun long(key: String, fallback: Long): Long =
            stored[key] as? Long ?: fallback
        fun float(key: String, fallback: Float): Float =
            stored[key] as? Float ?: fallback
        fun bool(key: String, fallback: Boolean): Boolean =
            stored[key] as? Boolean ?: fallback
        fun string(key: String): String? = stored[key] as? String
        fun <T : Enum<T>> enum(name: String, values: Array<T>, fallback: T): T =
            values.firstOrNull { it.name == string(name) } ?: fallback
        // Resolusi tersimpan di bawah 1080p migrasi naik ke 1080p.
        val (migratedW, migratedH) = ResolutionMath.migrate(
            int("baseWidth", s.baseResolution.width),
            int("baseHeight", s.baseResolution.height)
        )
        s.baseResolution = Size(migratedW, migratedH)
        s.aspectRatio = enum("aspectRatio", AspectRatio.values(), s.aspectRatio)
        s.fps = int("fps", s.fps)
        s.stabilizerMode = StabilizerMode.fromStored(string("stabilizerMode"))
        s.rustEisStrength = int("rustEisStrength", s.rustEisStrength).coerceIn(0, 100)
        s.gyroBiasX = float("gyroBiasX", 0f)
        s.gyroBiasY = float("gyroBiasY", 0f)
        s.gyroBiasZ = float("gyroBiasZ", 0f)
        s.gyroCalibrated = bool("gyroCalibrated", false)
        s.manualEnabled = bool("manualEnabled", s.manualEnabled)
        s.logEnabled = bool("logEnabled", s.logEnabled)
        s.proCaptureMode = ProModeLogic.modeForStored(
            string("proCaptureMode"), s.logEnabled
        )
        s.logEnabled = ProModeLogic.logEnabledFor(s.proCaptureMode)
        s.photoFormat = PhotoFormatLogic.fromStored(
            string("photoFormat")
        )
        s.log10Bit = bool("log10Bit", false)
        s.logColorSpace = enum(
            "logColorSpace", LogColorSpace.values(), s.logColorSpace
        )
        s.logTransfer = enum(
            "logTransfer", LogTransfer.values(), s.logTransfer
        )
        s.logGamut = enum(
            "logGamut", LogGamut.values(), s.logGamut
        )
        s.logTransferCurve = enum(
            "logTransferCurve", LogTransferCurve.values(),
            s.logTransferCurve
        )
        // This phase is Direct Log Video only. Codec and depth
        // are NOT forced here: the stored HEVC 10-bit / HEVC
        // 8-bit / H264 8-bit choice survives every load, so the
        // label the user picked is the pipeline that records.
        // (1.3.2 forced log10Bit=true on every load while the
        // stored codec could stay H264, so the bar said
        // "H264 (8 Bit)" and the Bayer HEVC Main10 pipeline
        // recorded anyway.)
        s.proCaptureMode = ProCaptureMode.DIRECT_LOG
        s.logEnabled = true
        // 1.3.15: PRESET picks a log (curve + native
        // gamut), never a codec. A stored logPreset
        // wins; an upgrade without one keeps the stored
        // curve/gamut pair when it matches a preset
        // (1.3.7-1.3.14 stored S-Log3/S-Gamut3.Cine, so
        // upgrades land on S-Log, the proven default).
        s.logPreset = LogPreset.values().firstOrNull {
            it.name == string("logPreset")
        } ?: LogPreset.matching(
            s.logTransferCurve, s.logGamut
        ) ?: LogPreset.S_LOG3
        s.applyLogPreset(s.logPreset)
        s.previewLut = bool("previewLut", s.previewLut)
        s.logColorSpace = LogColorSpace.AUTO
        s.logTransfer = LogTransfer.AUTO
        // Focus model has no Auto state. New storage is the enum;
        // legacy focusManualEnabled=false meant tap OR the removed
        // focus-Auto. Only a stored tap point proves TAP; anything
        // else (old Auto) migrates to MANUAL at the last distance.
        s.focusControl = when (string("focusControl")) {
            "TAP" -> FocusControl.TAP
            "MANUAL" -> FocusControl.MANUAL
            else -> if (!bool("focusManualEnabled", true) &&
                bool("tapFocus", false) &&
                float("tapFocusU", -1f) >= 0f &&
                float("tapFocusV", -1f) >= 0f &&
                !bool("focusLocked", false)
            ) FocusControl.TAP else FocusControl.MANUAL
        }
        if (s.focusControl == FocusControl.MANUAL) {
            s.tapFocusEnabled = false
            s.tapFocusU = -1f; s.tapFocusV = -1f
            s.tapExposureU = -1f; s.tapExposureV = -1f
        }
        s.focusDiopters = float("focusDiopters", s.focusDiopters)
        s.focusLocked = bool("focusLocked", s.focusLocked)
        s.landscapeFocus = bool("landscapeFocus", s.landscapeFocus)
        if (s.landscapeFocus) {
            s.focusControl = FocusControl.MANUAL
            s.focusLocked = false
            s.tapFocusEnabled = false
            s.tapFocusU = -1f; s.tapFocusV = -1f
        }
        s.lockedFocusDiopters = float("lockedFocusDiopters", s.lockedFocusDiopters)
        s.iso = int("iso", s.iso)
        s.isoLocked = bool("isoLocked", s.isoLocked)
        s.lockedIso = int("lockedIso", s.iso)
        s.isoAuto = bool("isoAuto", !s.manualEnabled)
        s.shutterLocked = bool("shutterLocked", s.shutterLocked)
        s.lockedExposureTimeNs = ShutterMath.quantize(long("lockedExposureTimeNs", s.exposureTimeNs))
        s.shutterAuto = bool("shutterAuto", !s.manualEnabled)
        s.syncManualEnabled()
        s.wbLocked = bool("wbLocked", s.wbLocked)
        s.lockedWbKelvin = int("lockedWbKelvin", s.wbKelvin)
        s.wbLockFromAuto = bool("wbLockFromAuto", false)
        s.exposureTimeNs = ShutterMath.quantize(long("exposureTimeNs", s.exposureTimeNs))
        s.wbPreset = enum("wbPreset", WbPreset.values(), s.wbPreset)
        s.wbKelvin = int("wbKelvin", s.wbKelvin)
        s.wbAuto = bool("wbAuto", s.wbAuto)
        // EV has no Auto and no Lock anymore: a stored Auto
        // migrates to manual 0, a stored locked EV migrates to
        // that value as the manual slider value.
        s.exposureCompensationEv = when {
            bool("evLocked", false) ->
                float("lockedEv", float("ev", 0f))
            bool("evAuto", false) -> 0f
            else -> float("ev", s.exposureCompensationEv)
        }.takeIf { it.isFinite() } ?: 0f
        s.histogramEnabled = bool("histogram", s.histogramEnabled)
        s.zebraEnabled = bool("zebra", s.zebraEnabled)
        s.peakingEnabled = bool("peaking", s.peakingEnabled)
        s.falseColorEnabled = bool("falseColor", s.falseColorEnabled)
        s.tapFocusEnabled = bool("tapFocus", s.tapFocusEnabled) &&
            s.focusControl == FocusControl.TAP && !s.focusLocked
        if (s.focusControl == FocusControl.TAP) {
            s.tapFocusU = float("tapFocusU", s.tapFocusU)
            s.tapFocusV = float("tapFocusV", s.tapFocusV)
            s.tapExposureU = float("tapExposureU", s.tapExposureU)
            s.tapExposureV = float("tapExposureV", s.tapExposureV)
        }
        s.videoCodec = enum("videoCodec", VideoCodecChoice.values(), s.videoCodec)
        // Codec is always HEVC 10-bit. A stored ProRes
        // choice (removed in 1.3.15, enum value gone)
        // falls back to HEVC in the enum decode above;
        // stored H264/8-bit migrates the same way.
        s.videoCodec = VideoCodecChoice.HEVC
        s.log10Bit = true
        s.videoBitrateMbps = int("bitrateMbps", s.videoBitrateMbps)
        // Migrasi format lama yang sudah dihapus (RAW_DNG, DIRECT_LOG)
        // ke Video dengan toggle LOG menyala, sesuai perilaku terakhirnya.
        if (string("captureFormat") in setOf("RAW_DNG", "DIRECT_LOG")) {
            s.logEnabled = true
        }
        s.captureFormat = CaptureFormat.VIDEO
        s.torchEnabled = bool("torch", s.torchEnabled)
        s.zoomRatio = ZoomMath.clampZoom(float("zoomRatio", s.zoomRatio))
        return true
    }
}
