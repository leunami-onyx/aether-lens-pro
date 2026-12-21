package com.leunami.aetherlens

import android.annotation.SuppressLint
import android.content.ContentValues
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.TotalCaptureResult
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.TonemapCurve
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Mesin kamera Camera2 langsung, tanpa CameraX, supaya kontrol manual penuh.
 *
 * Catatan jujur:
 * - EIS dimatikan lewat CONTROL_VIDEO_STABILIZATION_MODE_OFF.
 * - OIS dimatikan lewat LENS_OPTICAL_STABILIZATION_MODE_OFF, jalur
 *   resmi Camera2, hanya bila HAL mengekspos mode OFF itu di
 *   LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION. Kalau HAL tidak
 *   mengeksposnya, OIS tidak bisa dimatikan dari aplikasi dan kode
 *   ini mengatakannya, bukan berpura-pura. Kunci vendor LOG
 *   terdeteksi hanya dilaporkan: API publik Camera2 tidak
 *   mengekspos tipe kunci request, jadi tipe/nilainya tidak
 *   ditebak dan kunci itu tidak ditulis.
 * - LOG adalah aproksimasi flat tanpa akses istimewa: desaturasi kuat lewat matriks
 *   koreksi warna plus kurva tonemap yang mengangkat shadow dan menekan
 *   highlight. Itu bukan LOG asli dan bukan 10-bit.
 * - TODO perangkat: buktikan fps 24 diterima HAL perangkat Android. Banyak HAL hanya
 *   membuka range 30 dan 60. Kalau 24 none, kode memilih range terdekat
 *   dan MediaRecorder tetap requested 24 fps, hasilnya wajib dicek di file.
 */
class CameraEngine(
    private val context: Context,
    private val previewView: TextureView,
    private val settings: LensSettings,
    capabilitiesIn: CameraCapabilities,
    private val onStatus: (String) -> Unit,
    private val onRecordingSaved: (Uri) -> Unit,
    private val onRecordingStateChanged: (Boolean) -> Unit = {},
    private val onActualFps: (Double) -> Unit = {},
    private val onFormatChanged: (CaptureFormat) -> Unit = {},
    private val onIsoTapLockChanged: (Boolean) -> Unit = {},
    /** Jarak fokus tap terkunci dioptri, null bila tidak terkunci. */
    private val onTapFocusLockChanged: (Float?) -> Unit = {}
) {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    @Volatile private var cameraOpening = false
    private var session: CameraCaptureSession? = null
    private var recorder: MediaRecorder? = null
    // Jembatan GPU rekaman LOG, null di rekaman normal.
    private var logBridge: LogEncoderBridge? = null
    // Pro pipelines: RAW DNG sequence and 10-bit LOG encoder.
    // At most one recording kind runs at a time; isRecording
    // covers all three so UI state stays single-sourced.
    private var rawRecorder: RawVideoRecorder? = null
    private var tenBitRecorder: TenBitRecorder? = null
    private var bayerRecorder: BayerLogRecorder? = null
    @Volatile private var rawRecording = false
    @Volatile private var tenBitRecording = false
    @Volatile private var bayerRecording = false
    // Direct Log fallback chain, reset on every record press:
    // Bayer RAW pipeline first, then HLG10 HAL, then labelled
    // 8-bit. Attempt flags stop async configure failures from
    // looping back into a pipeline that already failed.
    @Volatile private var bayerAttempted = false
    @Volatile private var tenBitAttempted = false
    @Volatile private var recordOrientationDegrees = 0
    // True between record press and the session actually
    // recording (or final failure), including async fallback.
    // Blocks a second press from starting a parallel session.
    @Volatile private var recordStarting = false
    private val proFinalizing =
        java.util.concurrent.atomic.AtomicBoolean(false)
    // stopRecording bisa requested UI, error encoder, dan error
    // jembatan LOG hampir bersamaan dari thread berbeda. Hanya
    // satu yang menjalankan finalisasi, sisanya kembali.
    private val stopInProgress =
        java.util.concurrent.atomic.AtomicBoolean(false)
    private var characteristics: CameraCharacteristics? = null
    private var physicalCharacteristics: CameraCharacteristics? = null
    private var cachedPreviewSurface: Surface? = null
    private var cachedPreviewTexture: SurfaceTexture? = null
    @Volatile private var activeSessionSurfaces: List<Surface> = emptyList()
    @Volatile private var requestedLogTransform: ColorSpaceTransform? = null
    // Lensa utama saja, zoom 1x/2x/3x/5x crop digital.
    private val mainCapabilities: CameraCapabilities = capabilitiesIn
    private var capabilities: CameraCapabilities = mainCapabilities
    private var cameraId: String = capabilities.cameraId

    /** Ukuran record persis setting user, tanpa clamp zoom. */
    fun effectiveVideoSize(): Size = settings.videoSize

    /** fps persis setting user, tanpa clamp zoom. */
    fun effectiveFps(): Int = settings.fps

    var isRecording: Boolean = false
        private set

    // Gains dan transform AWB terakhir dari hasil capture saat LOG mati.
    // Dipakai ulang saat LOG menyala, karena matriks manual hanya dihormati
    // HAL bila AWB OFF, dan gains netral 1,1,1,1 membuat warna rusak.
    @Volatile private var lastAwbGains: RggbChannelVector? = null
    @Volatile private var lastAwbTransform: ColorSpaceTransform? = null
    // Konfirmasi dari CaptureResult bahwa HAL benar menerapkan LOG.
    @Volatile private var logConfirmFrames = 0
    @Volatile private var logConfirmed = false
    @Volatile private var logFallbackUsed = false
    // Kurva tonemap benar-benar requested di request terakhir atau
    // tidak. Konfirmasi CaptureResult menilai persis yang diminta:
    // HAL tanpa titik kurva cukup tidak boleh dinyatakan menolak
    // LOG hanya karena kurva memang tidak pernah dikirim.
    @Volatile private var logCurveRequested = false
    @Volatile private var logRecordProofFrames = 0
    // Gains WB yang dibekukan selama LOG aktif. WB dikelola
    // aplikasi selama LOG menyala supaya flat-nya pas dan warna tidak
    // lari di tengah rekaman: snapshot diambil sekali saat LOG
    // dinyalakan (gains AWB auto terakhir bila WB Auto, gains Kelvin
    // preset/slider bila WB manual), lalu ditahan sampai LOG
    // mati. Sesudah mati, pilihan WB user berlaku lagi seperti biasa.
    // Konfirmasi stabilizer dari CaptureResult, sekali per perubahan
    // mode. HAL yang mengabaikan mode OFF dilaporkan jujur.
    @Volatile private var stabConfirmMode: StabilizerMode? = null
    @Volatile private var stabConfirmFrames = 0
    // Bukti stabilizer dari beberapa CaptureResult, bukan satu
    // frame. EIS dan OIS dinilai terpisah: dump perangkat user
    // membuktikan result OIS dan oisSamples ada, tetapi result
    // EIS tidak diekspos HAL, jadi EIS tidak boleh diklaim
    // dikonfirmasi hanya karena request OFF diterima.
    @Volatile private var stabEvidenceFrames = 0
    @Volatile private var stabEisResultCounts = linkedMapOf<String, Int>()
    @Volatile private var stabOisResultCounts = linkedMapOf<String, Int>()
    @Volatile private var stabOisSampleFrames = 0
    @Volatile private var stabOisSampleCount = 0
    @Volatile private var stabOisMaxAbsShift = 0f
    @Volatile private var stabEvidenceSummaryText =
        "Stabilizer CaptureResult evidence: no samples yet"
    private var mixedExposureNoted = false
    @Volatile var lastActualIso: Int? = null; private set
    @Volatile var lastActualExposureNs: Long? = null; private set
    private var lockProofFrames = 0
    // SS terkunci: AE HAL dimatikan total, ISO Auto dijalankan
    // loop metering perangkat lunak ini. Tanpa ini campuran
    // ISO Auto + SS Lock memakai AE ON dan HAL bebas menggeser
    // shutter walau exposure requested sebagai hint, apalagi saat
    // tap focus memasang region AE di titik ketuk.
    @Volatile private var autoIsoValue = 0
    // Rules Auto ISO ala pabrik/stock (1.0) di AutoIsoController:
    // deadband lebar + hysteresis, metering median+EMA lambat,
    // konfirmasi arah, slew terbatas monoton, hold 1,8 dtk.
    // Rules lama (deadband 0,06 EV, EMA cepat, jeda 0,5 dtk)
    // membuat ISO naik-turun sendiri walau cahaya stabil.
    private val autoIsoController = AutoIsoController()
    // Zoom digital smooth ala iPhone (1.0): crop tengah
    // lensa utama dianimasikan di domain log, ease in-out
    // 600 ms, langkah tiap frame di thread kamera. Crop yang
    // sama dipakai preview, encoder, dan pemetaan tap, jadi
    // hasil rekaman ikut zoom halus persis seperti preview,
    // termasuk saat diketuk di tengah recording. CONTROL_ZOOM_RATIO
    // tetap 1x dan pin fisik lensa utama tetap, none
    // pindah lensa. 3x/5x crop digital, lebih soft, bukan optik.
    @Volatile private var currentZoom = ZoomMath.clampZoom(settings.zoomRatio)
    @Volatile private var zoomAnimFrom = 1f
    @Volatile private var zoomAnimTo = 1f
    @Volatile private var zoomAnimStartMs = 0L
    @Volatile private var zoomAnimDurationMs = 600f
    private var zoomAnimRunnable: Runnable? = null
    @Volatile private var lastCropRegionText: String? = null
    // Rust EIS: gyro shifts a fixed-size crop; HAL EIS always OFF.
    private var gyroListener: SensorEventListener? = null
    @Volatile private var lastEisApplyMs = 0L
    fun hasGyroscope(): Boolean =
        (context.getSystemService(Context.SENSOR_SERVICE) as SensorManager)
            .getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
    private fun startGyro() {
        stopGyro()
        // Actually call the Rust EIS entry point on every engine
        // start, whatever the stabilizer mode: eisReset() runs
        // nativeEisReset() in Rust and only then sets
        // eisNative=true. Before this, eisNative stayed false
        // forever in the default OFF mode because nothing had
        // ever called Rust EIS, even though the library loaded.
        // Resetting is harmless while EIS is off (correction
        // stays zero) and required before gyro samples arrive
        // when it is on. eisNativeCalls still counts gyro
        // corrections only, so diagnostics distinguish a proven
        // native entry point from corrections actually applied.
        RustCore.eisReset()
        if (!settings.stabilizerMode.rustEisOn) return
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val changed = RustCore.eisOnGyro(
                    event.values[0] - settings.gyroBiasX,
                    event.values[1] - settings.gyroBiasY,
                    event.timestamp, settings.rustEisStrength,
                    frozen = focusScanActive()
                )
                val now = System.currentTimeMillis()
                // During Bayer recording the GPU crop reads
                // the correction per frame; rebuilding the
                // HAL request would only churn the RAW
                // session for nothing.
                if (changed && !bayerRecording &&
                    now - lastEisApplyMs >= 33L && !stopped) {
                    lastEisApplyMs = now
                    refreshSettings()
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        gyroListener = listener
        sm.registerListener(listener, gyro, SensorManager.SENSOR_DELAY_GAME, handler)
        DebugLog.log("Rust EIS gyro started strength=" + settings.rustEisStrength + " calibrated=" + settings.gyroCalibrated + " eisNative=" + RustCore.eisNative)
    }
    private fun stopGyro() {
        val listener = gyroListener ?: return
        (context.getSystemService(Context.SENSOR_SERVICE) as SensorManager)
            .unregisterListener(listener)
        gyroListener = null
    }
    /** Re-read stabilizer mode/strength after UI changes. */
    fun onStabilizerChanged() { RustCore.eisReset(); startGyro() }
    @Volatile private var lastAutoIsoAdjustMs = 0L
    @Volatile private var isoSettledLogged = false
    @Volatile private var lastIsoMeterLogMs = 0L
    // Diagnostik batas ISO asli: request sementara di bawah 50
    // hanya saat tidak merekam, lalu request normal dipulihkan.
    // Bukan ISO extended: nilai requested apa adanya ke HAL dan
    // CaptureResult yang membuktikan diterima atau di-clamp.
    @Volatile private var isoDiagnosticActive = false
    @Volatile private var isoDiagnosticRequested = 0
    @Volatile private var isoDiagnosticExposureNs = 0L
    @Volatile private var isoDiagnosticFrames = 0
    @Volatile private var isoDiagnosticMinResult = Int.MAX_VALUE
    @Volatile private var isoDiagnosticMaxResult = 0
    @Volatile private var isoDiagnosticLastResult: Int? = null
    @Volatile private var isoDiagnosticGeneration = 0
    private var isoDiagnosticTimeout: Runnable? = null

    /**
     * Statistik preview untuk metering ISO dan audit dynamic range
     * terpakai (bukan DR sensor terukur): mean terbobot region tap,
     * persentil luminance, dan fraksi piksel dekat clip/black.
     * Ambang dipilih engine sesuai LOG aktif atau tidak, karena
     * saturasi kurva mendekati S-Log3 berhenti sekitar 0,596
     * sedangkan preview normal clip di dekat 1,0.
     */
    data class PreviewMetering(
        val mean: Float,
        val p10: Float,
        val p50: Float,
        val p90: Float,
        val p98: Float,
        val fracAbove56: Float,
        val fracAbove90: Float,
        val fracBelow13: Float,
        val fracBelow05: Float
    )
    // Bukti tap focus saat SS terkunci: rentang SS/ISO hasil
    // CaptureResult selama 60 frame sesudah ketukan.
    @Volatile private var tapProofFrames = -1
    @Volatile private var tapProofBaselineExposureNs: Long? = null
    @Volatile private var tapProofBaselineIso: Int? = null
    @Volatile private var tapProofMinExposureNs = Long.MAX_VALUE
    @Volatile private var tapProofMaxExposureNs = 0L
    @Volatile private var tapProofMinIso = Int.MAX_VALUE
    @Volatile private var tapProofMaxIso = 0
    @Volatile private var shutterViolationNoted = false
    @Volatile private var lastShutterLockSignature = ""
    @Volatile private var lastTapLockSignature = ""
    private var frozenWbGains: RggbChannelVector? = null
    private var frozenWbTransform: ColorSpaceTransform? = null
    @Volatile private var captureErrorNoted = false
    @Volatile private var lastSessionCreateError = ""
    @Volatile private var frozenLogGains: RggbChannelVector? = null
    // Transform pasangan gains beku di atas, dibekukan bersamaan.
    // Akar preview LOG ungu: gains Kelvin hasil tebakan
    // gainsForKelvin (merah dan biru sama-sama di atas hijau)
    // dipasang dengan matriks desaturasi saja, tanpa transform
    // sensor ke sRGB pasangannya yang berisi suku negatif
    // penyeimbang. Hasilnya merah plus biru dominan, ungu.
    // Gains dan transform AWB adalah satu pasangan dari HAL;
    // memisahkannya atau mengganti salah satu dengan tebakan
    // merusak warna. Sekarang LOG hanya memakai pasangan utuh
    // hasil AWB auto terakhir, dibekukan bersamaan.
    @Volatile private var frozenLogTransform: ColorSpaceTransform? = null
    @Volatile private var wasLogEnabled = false
    // Rekam pernah ditolak karena LOG menunggu AWB konvergen, supaya
    // saat pasangan siap user diberi tahu untuk menekan rekam lagi.
    @Volatile private var logRecordWaitingNoted = false
    // Status WB manual menunggu AWB dan kegagalan frame LOG di tengah
    // rekam hanya dilaporkan sekali, tidak jadi toast beruntun.
    @Volatile private var wbManualWaitingNoted = false
    @Volatile private var logFailureNotedThisRecording = false
    private var lastPreviewBufferSize: Size? = null
    // Tap fokus: satu ketuk, satu scan terarah di titik itu.
    // IDLE menunggu trigger, SCANNING scan berjalan, LOCKED hasil
    // ditahan, FAILED hasil gagal ditahan di titik yang sama.
    // Tidak ada retrigger dan none fallback area luas, jadi
    // gagal tidak berubah jadi hunting kedut-kedut. State tidak
    // direset sesi baru, mulai rekam tidak memicu scan ulang.
    @Volatile private var tapFocusState = TapFocusState.IDLE
    // Jarak lensa terakhir selama scan berjalan, cadangan bila
    // frame FOCUSED_LOCKED tidak membawa LENS_FOCUS_DISTANCE.
    @Volatile private var scanFocusDiopters: Float? = null
    // Generasi ketukan: hasil/timeout scan lama tidak boleh
    // menimpa ketukan baru, manual, atau Reset Auto.
    @Volatile private var tapFocusGeneration = 0
    // Sesi tempat scan berjalan. Sesi baru (mulai/berhenti rekam,
    // refresh kamera) wajib satu trigger baru di titik yang sama,
    // sedangkan refresh request di sesi yang sama tidak boleh
    // membatalkan scan yang sedang berjalan.
    @Volatile private var focusScanSession: CameraCaptureSession? = null
    @Volatile private var focusScanTimeout: Runnable? = null
    // Refresh ISO Auto/slider yang datang di tengah scan ditahan
    // sampai lock/gagal/timeout, lalu diterapkan sekali. Mengganti
    // repeating request berulang di tengah scan membuat sebagian
    // HAL membatalkan AF sebelum FOCUSED_LOCKED, sesudah itu state
    // lama tidak pernah retrigger dan fokus terasa lepas/hunting.
    @Volatile private var refreshPendingAfterFocusScan = false
    // Jarak lensa terakhir dari CaptureResult apa pun. Frame
    // FOCUSED_LOCKED kadang tidak membawa LENS_FOCUS_DISTANCE;
    // tanpa cadangan ini kode lama kembali AF AUTO dan lock lepas.
    @Volatile private var lastFocusDistanceDiopters: Float? = null
    // Jarak fokus terkunci keras (1.0): satu-satunya nilai
    // yang ditulis ke setiap request sesudah tap lock/gagal/
    // timeout, AF OFF exact di angka ini. CaptureResult
    // sesudah lock tidak pernah menimpanya. Kamera digeser ke
    // objek lain tidak mengubah fokus. Hanya tap baru, manual,
    // atau Reset Auto sekali yang boleh mengubahnya.
    @Volatile private var lockedFocusDiopters: Float? = null
    @Volatile private var focusDriftFrames = 0
    // Settle sesudah AF LOCKED/FAILED (1.0) + diagnostik.
    @Volatile private var settleSamples: List<Float> = emptyList()
    @Volatile private var settleFocused = false
    // Jarak scan terakhir sebelum frame terminal. Lompatan dari
    // jarak dekat ke tepat 0.00 di settle adalah dropout laporan
    // HAL, bukan subjek jauh; Rust menolak sampel itu.
    @Volatile private var preSettleDistance: Float? = null
    @Volatile private var settleTimeout: Runnable? = null
    @Volatile var lastAfState: Int? = null; private set
    @Volatile var lastAfModeResult: Int? = null; private set
    @Volatile var lastOisResult: Int? = null; private set
    @Volatile var lastEisResult: Int? = null; private set
    @Volatile var lastRequestedFocusDiopters: Float? = null; private set
    fun focusDiagnostic(): String =
        "last AF state=" + lastAfState +
            " result AF mode=" + lastAfModeResult +
            " requested distance=" + lastRequestedFocusDiopters +
            " result distance=" + lastFocusDistanceDiopters +
            " minFocusDiopters=" + capabilities.maxFocusDiopters +
            " AF modes=" + capabilities.afModes +
            " OIS result=" + lastOisResult +
            " EIS result=" + lastEisResult +
            " requestedZoom=" + currentZoom +
            " cropTerakhir=" + lastCropRegionText +
            " state=" + tapFocusState +
            " native=" + RustCore.nativeLoaded +
            " focusVerdictNative=" + RustCore.lastFocusVerdictNative +
            " focusVerdictNativeCalls=" +
            RustCore.focusVerdictNativeCalls +
            " eisNative=" + RustCore.eisNative +
            " eisNativeCalls=" + RustCore.eisNativeCalls +
            " nativeError=" + RustCore.nativeError
    @Volatile private var focusDriftNoted = false
    // Koreksi fokus hanya karena user tap. Reset tidak pernah
    // memicu scan; tidak ada autofocus di model.
    // Satu tap = satu koreksi: armed dipasang triggerTapFocus,
    // habis dipakai satu-satunya scan tap itu.
    @Volatile private var tapScanArmed = false
    @Volatile private var tapExposureScanStarted = false
    @Volatile private var tapExposureLockApplied = false
    @Volatile private var tapExposureResultNoted = false
    @Volatile private var lastSensorTimestampNs = 0L
    @Volatile private var actualFpsEma = 0.0
    @Volatile private var fpsReportFrames = 0

    private var pendingUri: Uri? = null
    private var pendingPfd: ParcelFileDescriptor? = null
    @Volatile private var stopped = false
    @Volatile private var generation = 0
    @Volatile private var cameraReopenAttempts = 0
    @Volatile private var cameraRecoveryScheduled = false
    @Volatile private var recorderStarted = false
    /** Pin main physical ditolak HAL, sesi berikutnya tanpa pin dan dilaporkan. */
    @Volatile private var physicalPinFailed = false
    /** Waktu mulai rekam sebenarnya, untuk timer di dock. 0 belum rekam. */
    @Volatile var recordingStartedAtMs: Long = 0L
        private set
    /** Codec yang benar-benar dipakai rekaman berjalan. */
    @Volatile var activeCodec: VideoCodecChoice = VideoCodecChoice.H264
        private set
    /** Cache rentang bitrate encoder, MediaCodecList tidak discan
        berulang oleh meter dock yang berdenyut. */
    private val bitrateRangeCache = mutableMapOf<VideoCodecChoice, Range<Int>?>()
    private var pendingFile: File? = null

    private var pendingStream: FileOutputStream? = null

    fun start() {
        resetStaleRecordingFlagsIfIdle()
        if (thread != null) {
            // Start ulang sesudah onResume atau surface dibuat ulang:
            // thread lama masih hidup, buka kamera lagi bila belum.
            stopped = false
            // Do not reset a running Rust EIS correction just
            // because start() was called again; only start
            // the gyro when it is not already listening.
            if (gyroListener == null) startGyro()
            if (camera == null && !cameraOpening &&
                previewView.isAvailable
            ) openCamera()
            return
        }
        stopped = false
        generation++
        startGyro()
        // Sesi baru sesudah stop penuh boleh retrying pin fisik.
        logConfirmed = false
        logConfirmFrames = 0
        physicalPinFailed = false
        thread = HandlerThread("AetherLensCamera").also { it.start() }
        handler = Handler(thread!!.looper)
        previewView.surfaceTextureListener =
            object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(
                    surface: SurfaceTexture, w: Int, h: Int
                ) {
                    if (!stopped && camera == null && !cameraOpening) {
                        openCamera()
                    }
                }
                override fun onSurfaceTextureSizeChanged(
                    surface: SurfaceTexture, w: Int, h: Int
                ) {
                    // Akar preview tiba-tiba lonjong: TextureView
                    // yang berubah ukuran dapat mengembalikan
                    // default buffer SurfaceTexture ke ukuran view
                    // portrait, sementara stream HAL tetap aspek
                    // sensor landscape. Frame lama lalu ditarik ke
                    // aspek yang salah sampai sesi berikutnya.
                    // Tegaskan lagi ukuran buffer kamera yang
                    // diinginkan setiap view berubah ukuran, tanpa
                    // membuat ulang sesi bila aspeknya sama.
                    reassertPreviewBuffer(surface)
                }
                override fun onSurfaceTextureDestroyed(
                    surface: SurfaceTexture
                ): Boolean {
                    // Framework yang melepas SurfaceTexture. Cache
                    // Surface lama tidak boleh dipakai lagi.
                    if (cachedPreviewTexture === surface) {
                        cachedPreviewSurface?.release()
                        cachedPreviewSurface = null
                        cachedPreviewTexture = null
                        lastPreviewBufferSize = null
                    }
                    session?.close(); session = null
                    camera?.close(); camera = null
                    activeSessionSurfaces = emptyList()
                    return false
                }
                override fun onSurfaceTextureUpdated(
                    surface: SurfaceTexture
                ) {}
            }
        if (previewView.isAvailable) openCamera()
    }

    fun stop() {
        stopGyro()
        stopped = true
        generation++
        cameraOpening = false
        // Diagnostik ISO tidak boleh menggantung melewati stop:
        // batalkan tanpa verdict, request berikutnya normal.
        if (isoDiagnosticActive) {
            isoDiagnosticActive = false
            isoDiagnosticGeneration++
            isoDiagnosticTimeout?.let {
                handler?.removeCallbacks(it)
            }
            isoDiagnosticTimeout = null
            DebugLog.log("ISO diagnostics cancelled, camera stopped")
        }
        // Timeout scan tidak boleh hidup melewati stop. Satu tap
        // satu koreksi: sesi berikutnya mengunci posisi terakhir
        // apa adanya, tidak koreksi lagi.
        focusScanTimeout?.let { handler?.removeCallbacks(it) }
        focusScanTimeout = null
        focusScanSession = null
        // Pause during starting or finalizing must finalize
        // or cancel too, not only a running recording:
        // otherwise the pending session/pending file and the
        // starting flags outlive the quit handler and lock
        // the next start. stopRecording handles all three
        // states and its completion cannot be lost.
        if (isRecording || recordStarting ||
            recordingPipelineActive()
        ) {
            stopRecording()
        }
        session?.close(); session = null
        camera?.close(); camera = null
        activeSessionSurfaces = emptyList()
        if (recorder != null && !recorderStarted) {
            // Recorder sudah prepare tapi sesi belum jalan: entri
            // pending galeri tidak boleh menggantung.
            cleanupPendingRecording(deletePending = true)
        } else {
            recorder?.release(); recorder = null
        }
        cachedPreviewSurface?.release()
        cachedPreviewSurface = null
        cachedPreviewTexture = null
        lastPreviewBufferSize = null
        thread?.quitSafely(); thread = null
        handler = null
    }

    fun shutdown() {
        stop()
    }

    /**
     * Format rekam Video. Yang berubah hanya kurva LOG aktif.
     * Cukup pasang ulang
     * repeating request di thread kamera, tanpa membuat ulang sesi
     * dan tanpa jalur sequence/render terpisah.
     */
    fun onCaptureFormatChanged() {
        val apply = {
            logConfirmed = false
            logConfirmFrames = 0
            logFallbackUsed = false
            captureErrorNoted = false
            resetStabilizerConfirmation()
            if (!settings.logActive) {
                wasLogEnabled = false
                frozenLogGains = null
                frozenLogTransform = null
                requestedLogTransform = null
                logRecordWaitingNoted = false
            }
            applyRefreshSettings()
            DebugLog.log(
                "Recording format ${settings.captureFormat.label}, " +
                    "LOG active=${settings.logActive}, preview and file " +
                    "use the same curve"
            )
        }
        val h = handler
        if (h == null || Looper.myLooper() == h.looper) {
            try { apply() } catch (e: Exception) {
                onStatus("Format ${settings.captureFormat.label} failed to apply: ${e.message}")
            }
        } else {
            h.post {
                try { apply() } catch (e: Exception) {
                    onStatus("Format ${settings.captureFormat.label} failed to apply: ${e.message}")
                }
            }
        }
    }

    /** Bukti stabilizer terakhir untuk dump karakteristik. */
    fun stabilizerEvidenceSummary(): String = stabEvidenceSummaryText

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (camera != null || cameraOpening) return
        cameraOpening = true
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        // Kamera dan kemampuannya sudah dideteksi CameraCapabilities.probe,
        // jadi engine tidak menebak lagi per perangkat.
        try {
            characteristics = manager.getCameraCharacteristics(cameraId)
            physicalCharacteristics = capabilities.physicalCameraId?.let { id ->
                try {
                    manager.getCameraCharacteristics(id)
                } catch (e: Exception) { null }
            }
            val gen = generation
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraOpening = false
                    if (stopped || gen != generation) {
                        device.close()
                        return
                    }
                    camera = device
                    cameraReopenAttempts = 0
                    startPreview()
                }
                override fun onDisconnected(device: CameraDevice) {
                    cameraOpening = false
                    device.close()
                    if (camera === device) {
                        camera = null
                        session = null
                        activeSessionSurfaces = emptyList()
                    }
                    if (stopped) return
                    if (isRecording) {
                        onStatus("Camera disconnected during recording, finalizing file")
                        stopRecording()
                    } else {
                        onStatus("Camera disconnected, reopening camera")
                    }
                    scheduleCameraReopen()
                }
                override fun onError(device: CameraDevice, error: Int) {
                    cameraOpening = false
                    device.close()
                    if (camera === device) {
                        camera = null
                        session = null
                        activeSessionSurfaces = emptyList()
                    }
                    if (stopped) return
                    if (isRecording) {
                        onStatus("Camera error $error during recording, finalizing file")
                        stopRecording()
                    }
                    if (cameraReopenAttempts < 2) {
                        cameraReopenAttempts++
                        onStatus("Camera error $error, reopening camera")
                        scheduleCameraReopen()
                    } else {
                        onStatus("Camera error $error")
                    }
                }
            }, handler)
        } catch (e: Exception) {
            cameraOpening = false
            // HAL bisa sesaat belum siap membuka device. Coba lagi terbatas
            // dengan jeda, bukan menyerah di percobaan pertama
            // dan bukan loop selamanya.
            if (!stopped && cameraReopenAttempts < 3) {
                cameraReopenAttempts++
                onStatus(
                    "Camera is not ready to open (${e.message}), " +
                        "retrying"
                )
                scheduleCameraReopen()
            } else {
                onStatus(
                    "Camera cannot be opened on this device: " +
                        "${e.message}"
                )
            }
        }
    }

    private fun desiredPreviewSize(): Size =
        settings.previewSize
            ?: capabilities.choosePreviewSize(effectiveVideoSize())

    /**
     * Tegaskan ukuran buffer preview sesudah TextureView berubah
     * ukuran atau layout selesai. Ini bukan workaround visual:
     * ukuran buffer SurfaceTexture adalah kontrak stream ke HAL,
     * dan membiarkannya mengikuti ukuran view portrait membuat
     * HAL dan TextureView berbeda pendapat soal aspek.
     */
    fun reassertPreviewBuffer(texture: SurfaceTexture? = previewView.surfaceTexture) {
        val surfaceTexture = texture ?: return
        val size = desiredPreviewSize()
        try {
            surfaceTexture.setDefaultBufferSize(size.width, size.height)
            lastPreviewBufferSize = size
        } catch (e: Exception) {
            onStatus("Preview buffer rejected by the HAL: ${e.message}")
        }
    }

    private fun previewSurface(): Surface? {
        val texture = previewView.surfaceTexture ?: return null
        // Buffer preview full screen: aspeknya aspek layar, bukan
        // aspek rekaman, sisi panjang dibatasi 1920. Area di luar
        // garis rasio tetap terlihat di preview, digelapkan overlay,
        // dan tidak masuk file karena stream rekam terpotong
        // per-stream ke rasio terpilih dari crop region yang sama.
        val previewSize = desiredPreviewSize()
        // previewSurface hanya dipanggil saat sesi dibuat, bukan
        // tiap refresh slider. Di titik ini buffer wajib ditegaskan
        // ulang walau ukurannya sama, karena resize TextureView
        // sebelumnya bisa menggeser default buffer ke ukuran view.
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        lastPreviewBufferSize = previewSize
        // Satu Surface untuk satu SurfaceTexture. Membuat Surface
        // baru di tiap refresh slider membocorkan Surface dan
        // menargetkan objek yang bukan surface sesi aktif.
        val cached = cachedPreviewSurface
        if (cached != null && cachedPreviewTexture === texture &&
            cached.isValid
        ) {
            return cached
        }
        cached?.release()
        val surface = Surface(texture)
        cachedPreviewSurface = surface
        cachedPreviewTexture = texture
        return surface
    }

    /**
     * Crop region tengah sensor untuk preview full screen plus
     * rekaman berasio. Aspek crop adalah yang lebih lebar di antara
     * aspek buffer preview full screen dan aspek rekaman, di
     * koordinat sensor. Spesifikasi Camera2: tiap stream output
     * memotong crop region ini lebih lanjut di tengah untuk menjaga
     * aspek stream-nya sendiri, lalu menskalakan, tidak menarik.
     * Jadi preview full screen melihat area lebih luas, stream
     * rekam hanya mengambil bagian tengah berasio terpilih, dan
     * garis rasio di layar persis batas bagian yang masuk file.
     * Tanpa crop region eksplisit HAL menarik gambar sensor penuh
     * ke buffer dan subjek gepeng, itu akar bug lama.
     */
    private fun recordCropRegion(): Rect? {
        val active = capabilities.activeArraySize ?: return null
        if (active.width() <= 0 || active.height() <= 0) return null
        // Target crop adalah rasio terpilih exact, bukan yang
        // lebih lebar antara preview dan rekam. Preview dan
        // encoder sekarang sama-sama exact rasio ini, jadi satu
        // crop tengah sensor melayani keduanya tanpa stretch.
        val targetAspect = settings.aspectValue()
        val activeAspect = active.width().toDouble() / active.height()
        val cropWidth: Int
        val cropHeight: Int
        if (targetAspect > activeAspect) {
            cropWidth = active.width()
            cropHeight = (active.width() / targetAspect).roundToInt()
        } else {
            cropHeight = active.height()
            cropWidth = (active.height() * targetAspect).roundToInt()
        }
        // Origin dan ukuran genap supaya chroma tetap selaras 2x2.
        val baseW = (cropWidth.coerceIn(2, active.width()) / 2 * 2)
            .coerceAtLeast(2)
        val baseH = (cropHeight.coerceIn(2, active.height()) / 2 * 2)
            .coerceAtLeast(2)
        // Zoom: crop rasio 1x dibagi faktor zoom, tetap tengah,
        // aspek persis sama, tidak stretch di level berapa pun.
        if (currentZoom <= 0f) {
            currentZoom = ZoomMath.clampZoom(settings.zoomRatio)
        }
        val (zoomW, zoomH) = ZoomMath.zoomedCropSize(baseW, baseH, currentZoom)
        if (!settings.stabilizerMode.rustEisOn) {
            val (left, top) = ZoomMath.centeredOrigin(
                active.left, active.top, active.width(), active.height(), zoomW, zoomH
            )
            return Rect(left, top, left + zoomW, top + zoomH)
        }
        // Fixed size from strength only; gyro only translates the
        // origin, edge clamping never changes width or height.
        val w = RustEisMath.fixedSize(zoomW, settings.rustEisStrength)
        val h = RustEisMath.fixedSize(zoomH, settings.rustEisStrength)
        val (centerLeft, centerTop) = ZoomMath.centeredOrigin(
            active.left, active.top, active.width(), active.height(), w, h
        )
        val left = active.left + RustEisMath.clampedOrigin(
            centerLeft - active.left,
            RustEisMath.quantizedShiftPx(RustCore.eisCorrectionX, w), active.width(), w
        )
        val top = active.top + RustEisMath.clampedOrigin(
            centerTop - active.top,
            RustEisMath.quantizedShiftPx(RustCore.eisCorrectionY, h), active.height(), h
        )
        return Rect(left, top, left + w, top + h)
    }

    /** Buka ulang kamera sesudah error fatal, sekali saja per pemulihan. */
    private fun scheduleCameraReopen() {
        if (cameraRecoveryScheduled || stopped) return
        cameraRecoveryScheduled = true
        val h = handler
        if (h == null) {
            cameraRecoveryScheduled = false
            return
        }
        val posted = h.postDelayed({
            cameraRecoveryScheduled = false
            if (!stopped && camera == null && !cameraOpening &&
                previewView.isAvailable
            ) {
                openCamera()
            }
        }, 1200L)
        if (!posted) cameraRecoveryScheduled = false
    }

    /** True while any record pipeline or its finalization
        is genuinely active. recordStarting alone is not
        activity: it is the flag that used to stick. */
    private fun recordingPipelineActive(): Boolean =
        rawRecording || tenBitRecording || bayerRecording ||
            recorder != null || proFinalizing.get() ||
            stopInProgress.get()

    /**
     * Clear recording flags that no live pipeline owns.
     * Called from start(): after a pause during starting or
     * finalizing, a lost callback must not lock the record
     * button forever. A genuinely active pipeline or
     * finalization keeps its flags; its completion clears
     * them through postToCameraOrRun even if the camera
     * handler has quit.
     */
    private fun resetStaleRecordingFlagsIfIdle() {
        if (recordingPipelineActive()) return
        if (proFinalizing.get() || recordStarting || isRecording) {
            DebugLog.log(
                "Reset stale recording flags on start: " +
                    "proFinalizing=${proFinalizing.get()} " +
                    "recordStarting=$recordStarting " +
                    "isRecording=$isRecording, no active pipeline"
            )
        }
        proFinalizing.set(false)
        stopInProgress.set(false)
        recordStarting = false
        isRecording = false
        recordingStartedAtMs = 0L
    }

    /**
     * Post to the camera thread, or run inline when that
     * handler is gone or has quit. Finalization and error
     * completions use this: handler?.post silently dropped
     * them after stop() quit the thread, leaving
     * proFinalizing/isRecording stuck true forever.
     * quitSafely still runs messages already due, so a
     * successful post is never lost either.
     */
    // Completion callbacks marshal to the UI thread
    // themselves (MainActivity onStatus /
    // onRecordingStateChanged use runOnUiThread); camera
    // session work re-posts through the session executor.
    // Running inline on a drain thread when the handler has
    // quit is the point of this helper, not a UI violation.
    private fun postToCameraOrRun(block: () -> Unit) {
        val h = handler
        if (h == null || !h.post(block)) {
            DebugLog.log(
                "Camera handler unavailable, running " +
                    "recording completion inline"
            )
            block()
        }
    }

    /** UI record press: stop also cancels a starting or
        finalizing recording, not only a running one. */
    fun isRecordStartingOrFinalizing(): Boolean =
        recordStarting || proFinalizing.get()

    private fun notifyRecordingState(recording: Boolean) {
        // Both outcomes end the starting phase: recording
        // actually began, or it finally failed. Fallback
        // transitions never notify false in between, they
        // keep recordStarting set until the next pipeline
        // reports its own outcome.
        recordStarting = false
        onRecordingStateChanged(recording)
    }

    /**
     * Sesi dibuat dengan session parameter berisi mode stabilizer.
     * Dokumentasi Camera2: kunci stabilisasi bisa jadi session key,
     * dan mengubahnya di tengah sesi bisa diabaikan atau glitch.
     * Jadi mode ditulis sejak sesi dibuat, untuk preview maupun
     * rekam, dan UI membuat ulang sesi saat mode diganti.
     */
    private fun createSession(
        device: CameraDevice,
        surfaces: List<Surface>,
        callback: CameraCaptureSession.StateCallback,
        usePhysicalPin: Boolean = true,
        recordSurface: Surface? = null,
        hlg10RecordSurface: Boolean = false
    ): Boolean {
        return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // SessionParameters sengaja tidak dipasang. Builder
            // template membawa default semua kunci, termasuk zoom
            // ratio, yang bisa dimenangkan HAL atas crop region
            // exact (rasio jadi stretch). Stabilizer tetap
            // ditulis eksplisit di repeating request.
            // Pin fisik lensa utama supaya HAL tidak pindah lensa.
            val pinId = capabilities.physicalCameraId
                ?.takeIf { usePhysicalPin && !physicalPinFailed }
            val outputs = surfaces.map { surface ->
                OutputConfiguration(surface).apply {
                    if (pinId != null) setPhysicalCameraId(pinId)
                    if (surface === recordSurface &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ) {
                        // Jangan serahkan basis timestamp stream rekam
                        // ke tebakan HAL dari jenis surface. Audio
                        // MediaRecorder berjalan di clock monotonic;
                        // stream video/bridge wajib basis yang sama
                        // supaya muxer tidak menulis durasi mustahil.
                        setTimestampBase(
                            OutputConfiguration.TIMESTAMP_BASE_MONOTONIC
                        )
                        if (hlg10RecordSurface) {
                            // 10-bit LOG: the HAL delivers an
                            // HLG10 stream into the encoder
                            // surface. Preview stays SDR. If the
                            // HAL rejects the combination the
                            // session fails honestly and the UI
                            // says so; nothing is relabelled.
                            setDynamicRangeProfile(
                                android.hardware.camera2.params
                                    .DynamicRangeProfiles.HLG10
                            )
                        }
                    }
                }
            }
            val config = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                // Callback sesi di thread kamera, bukan thread
                // binder HAL, supaya mutasi session dan recorder
                // tidak berlomba dengan refresh dari UI.
                { runnable ->
                    // A failed post (handler quit during
                    // pause) must not swallow the session
                    // callback: run it inline so configure
                    // success/failure always resolves state.
                    val h = handler
                    if (h == null || !h.post(runnable)) {
                        runnable.run()
                    }
                },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) =
                        callback.onConfigured(s)

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (pinId != null && !physicalPinFailed) {
                            // HAL menolak pin fisik untuk kombinasi
                            // stream ini. Ulangi sekali tanpa pin dan
                            // katakan jujur, jangan diam-diam pindah
                            // lensa tanpa user tahu.
                            physicalPinFailed = true
                            onStatus(
                                "Main lens pin rejected by the HAL, session without physical pin"
                            )
                            createSession(device, surfaces, callback, recordSurface = recordSurface, hlg10RecordSurface = hlg10RecordSurface)
                        } else {
                            callback.onConfigureFailed(s)
                        }
                    }
                }
            )
            device.createCaptureSession(config)
        } else {
            @Suppress("DEPRECATION")
            device.createCaptureSession(surfaces, callback, handler)
        }
        true
        } catch (e: Exception) {
            lastSessionCreateError =
                "${e.javaClass.simpleName}: ${e.message}"
            onStatus("Camera session creation failed: $lastSessionCreateError")
            false
        }
    }

    private fun startPreview() {
        val device = camera ?: return
        val surface = try {
            previewSurface()
        } catch (e: Exception) {
            onStatus("Preview setup failed: ${e.message}")
            return
        } ?: return
        // Sesi ulang saat record memakai surface yang sama,
        // termasuk encoder/bridge LOG: satu file utuh.
        val surfaces = if (isRecording &&
            activeSessionSurfaces.size > 1
        ) {
            activeSessionSurfaces
        } else {
            listOf(surface)
        }
        val recordSurface = surfaces.getOrNull(1)
        createSession(
            device,
            surfaces,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    activeSessionSurfaces = surfaces
                    tapExposureScanStarted = false
                    try {
                        applyRepeatingRequest(surfaces)
                    } catch (e: Exception) {
                        onStatus("Preview request rejected by the HAL: ${e.message}")
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    onStatus("Preview session creation failed")
                }
            },
            recordSurface = recordSurface
        )
    }

    /** Minta konfirmasi stabilizer dinilai ulang, misalnya sesudah sesi dibuat ulang. */
    fun resetStabilizerConfirmation() {
        stabConfirmMode = null
        stabConfirmFrames = 0
        stabEvidenceFrames = 0
        stabEisResultCounts = linkedMapOf()
        stabOisResultCounts = linkedMapOf()
        stabOisSampleFrames = 0
        stabOisSampleCount = 0
        stabOisMaxAbsShift = 0f
    }

    /**
     * Terapkan ulang pengaturan, diserialkan di thread kamera.
     * UI slider, callback capture, dan pergantian format tidak
     * boleh memasang repeating request bersamaan ke sesi yang
     * sedang ditutup/dibuat ulang.
     */
    /** Scan fokus yang tidak boleh diganggu ganti repeating request. */
    private fun focusScanActive(): Boolean =
        TapFocusLogic.refreshBlocked(
            tapFocusState, tapFocusActive()
        )

    /**
     * Ketuk 1x/2x/3x/5x: animasikan crop tengah lensa utama
     * halus 600 ms domain log. Aman saat preview maupun
     * recording, repeating request yang sama membawa crop baru
     * ke preview dan encoder sekaligus, file ikut sama.
     * Shutter, ISO rules, stabilizer, dan LOG tidak disentuh.
     */
    fun setZoom(target: Float): Boolean {
        val to = ZoomMath.clampZoom(target)
        settings.zoomRatio = to
        if (currentZoom <= 0f) currentZoom = to
        val from = ZoomMath.clampZoom(currentZoom)
        zoomAnimRunnable?.let { handler?.removeCallbacks(it) }
        if (from == to) {
            currentZoom = to
            refreshSettings()
            return true
        }
        zoomAnimFrom = from
        zoomAnimTo = to
        zoomAnimDurationMs = 600f
        zoomAnimStartMs = System.currentTimeMillis()
        val step = object : Runnable {
            override fun run() {
                val elapsed = System.currentTimeMillis() -
                    zoomAnimStartMs
                val t = (elapsed / zoomAnimDurationMs)
                    .coerceIn(0f, 1f)
                currentZoom = ZoomMath.interpolateZoom(
                    zoomAnimFrom, zoomAnimTo, t
                )
                refreshSettings()
                if (t < 1f && !stopped) {
                    handler?.postDelayed(this, 16L)
                } else {
                    currentZoom = zoomAnimTo
                    zoomAnimRunnable = null
                    DebugLog.log(
                        "Zoom complete: ${zoomAnimTo}x " +
                            "crop=${recordCropRegion()}"
                    )
                    if (autoIsoController.tapLockActive &&
                        softwareAutoIsoActive()
                    ) {
                        armIsoTapLock("zoom complete ${zoomAnimTo}x")
                    }
                }
            }
        }
        zoomAnimRunnable = step
        val h = handler
        if (h == null) {
            currentZoom = to
            refreshSettings()
        } else {
            h.post(step)
        }
        return true
    }

    fun refreshSettings() {
        if (focusScanActive()) {
            // ISO Auto tetap menghitung di latar, nilai terbarunya
            // diterapkan sekali sesudah scan selesai. SS terkunci
            // tidak disentuh sama sekali oleh penundaan ini.
            refreshPendingAfterFocusScan = true
            return
        }
        refreshPendingAfterFocusScan = false
        mixedExposureNoted = false
        // lockProofFrames tidak direset di sini: loop ISO Auto
        // saat SS terkunci me-refresh request berkala dan bukti
        // 15 frame tidak akan pernah tercapai. Reset terjadi
        // saat signature lock berubah di applySettings.
        val h = handler
        if (h == null || Looper.myLooper() == h.looper) {
            applyRefreshSettings()
        } else {
            h.post {
                try {
                    applyRefreshSettings()
                } catch (e: Exception) {
                    onStatus(
                        "Request ${settings.captureFormat.label} failed to apply: ${e.message}"
                    )
                }
            }
        }
    }

    /** SS Lock yang benar-benar ditegakkan, persis 1.3.7:
        terkunci, shutter tidak Auto, HAL manual. */
    fun shutterLockEnforced(): Boolean =
        settings.shutterLocked && !settings.shutterAuto &&
            capabilities.manualSensor

    private fun lockedExposureClamped(): Long =
        ShutterMath.quantize(
            settings.lockedExposureTimeNs,
            capabilities.exposureMinNs, capabilities.exposureMaxNs
        )

    /**
     * Jalur ISO Auto perangkat lunak, persis 1.3.7: shutter
     * manual (tidak Auto), ISO Auto dan tidak terkunci, HAL
     * manual. Di luar itu AE HAL yang pegang exposure,
     * termasuk ISO manual + shutter Auto (nilai manual
     * dikirim sebagai hint di cabang AE ON applySettings).
     */
    fun softwareAutoIsoActive(): Boolean =
        !settings.shutterAuto && settings.isoAuto &&
            !settings.isoLocked && capabilities.manualSensor

    /** Indikator UI: ISO terkunci di titik tap. */
    fun isoTapLocked(): Boolean = autoIsoController.tapLocked

    /**
     * Tap fokus/exposure: ISO Auto mengejar optimal area tap
     * lalu langsung lock. Hanya jalur ISO perangkat lunak
     * (shutter manual/terkunci): shutter tidak pernah disentuh,
     * hanya ISO yang bergerak. ISO manual/lock user tidak
     * diubah tap sama sekali.
     */
    private fun armIsoTapLock(reason: String) {
        if (!TapIsoRules.tapMayMoveIso(
                settings.isoAuto, settings.isoLocked
            )
        ) return
        if (!softwareAutoIsoActive()) return
        autoIsoController.armTapLock()
        isoSettledLogged = false
        DebugLog.log("ISO tap lock seeking optimal exposure: $reason")
        onIsoTapLockChanged(false)
    }

    /** Ketuk ISO Auto lagi / manual / tap dihapus: lock lepas. */
    fun releaseIsoTapLock() {
        if (!autoIsoController.tapLockActive) return
        autoIsoController.releaseTapLock()
        DebugLog.log("ISO tap lock released by user")
        onIsoTapLockChanged(false)
    }

    /** ISO untuk request AE OFF: lock, auto perangkat lunak, atau slider. */
    private fun isoForManualRequest(): Int {
        val iso = when {
            settings.isoLocked -> settings.lockedIso
            settings.isoAuto -> {
                if (autoIsoValue <= 0) {
                    autoIsoValue = (lastActualIso ?: settings.iso)
                        .coerceIn(capabilities.isoMin, capabilities.isoMax)
                    autoIsoController.reset(autoIsoValue)
                    isoSettledLogged = false
                }
                autoIsoValue
            }
            else -> settings.iso
        }
        // EV saat dua-duanya manual/lock: AE mati, jadi EV
        // jadi offset gain ISO (x2^EV), shutter tidak
        // disentuh. Jalur Auto tidak masuk sini, EV di sana
        // sudah menggeser target metering / kompensasi AE,
        // jadi tidak dobel.
        if (!settings.isoAuto && !settings.shutterAuto) {
            return EvMath.effectiveIso(
                iso, settings.exposureCompensationEv,
                capabilities.isoMin, capabilities.isoMax
            )
        }
        return iso.coerceIn(capabilities.isoMin, capabilities.isoMax)
    }

    /** Nilai preview ter-encode ke linear kira-kira untuk error EV. */
    private fun previewToLinear(v: Float): Double {
        val x = v.toDouble().coerceIn(0.001, 0.999)
        return if (settings.logActive &&
            settings.logTransferCurve != LogTransferCurve.SLOG3
        ) {
            // 1.3.16: idle preview follows the selected preset
            // curve, so metering inverts that curve. S-Log
            // keeps the exact legacy branch below.
            IdlePreviewCurve.decode(settings.logTransferCurve, x)
                .coerceAtLeast(0.0001)
        } else if (settings.logActive) {
            // Invers formula mendekati S-Log3 yang sama dengan kurva
            // tonemap: segmen linear di bawah 171,21/1023, log di atas.
            val toe = 171.2102946929 / 1023.0
            if (x <= toe) {
                val black = 95.0 / 1023.0
                ((x - black) / (toe - black) * 0.01125)
                    .coerceAtLeast(0.0001)
            } else {
                (0.19 * Math.pow(10.0, (x * 1023.0 - 420.0) / 261.5) - 0.01)
                    .coerceAtLeast(0.0001)
            }
        } else {
            Math.pow(x, 2.2)
        }
    }

    /**
     * Metering ISO Auto saja, persis 1.3.7: shutter
     * manual/terkunci + ISO Auto, hanya
     * SENSOR_SENSITIVITY berubah, shutter tidak disentuh.
     * ISO manual + shutter Auto tidak masuk loop ini; AE
     * HAL yang pegang exposure di kombinasi itu.
     *
     * Audit dynamic range terpakai: mean saja (1.0) buta terhadap
     * highlight yang sudah clip dan shadow yang crush, dan langkah
     * 25% tiap 350 ms terasa kasar. Sekarang error dihitung di
     * domain EV dari mean terbobot plus median, dihaluskan EMA,
     * dibatasi slew-rate (kecil saat dekat target, lebih cepat saat
     * transisi terang-gelap besar), dan dibias menjaga highlight:
     * fraksi dekat saturasi menahan/menurunkan ISO walau mean masih
     * gelap, shadow hanya diangkat bila highlight aman. Ini menjaga
     * rentang yang muat di file 8-bit, bukan klaim DR sensor terukur.
     * EV user menggeser target, bukan shutter.
     */
    fun onPreviewMetering(m: PreviewMetering) {
        if (isoDiagnosticActive || !softwareAutoIsoActive() ||
            m.mean <= 0f || m.mean >= 1f
        ) return
        val now = System.currentTimeMillis()
        val dtMs = now - lastAutoIsoAdjustMs
        if (lastAutoIsoAdjustMs != 0L && dtMs < 110L) return
        val dtSec = (if (lastAutoIsoAdjustMs == 0L) 0.12
            else dtMs / 1000.0).coerceIn(0.05, 0.5)
        lastAutoIsoAdjustMs = now

        val ev = settings.exposureCompensationEv
        // Target mean+median: LOG sedikit di bawah abu tengah
        // 420/1023=0,411 supaya highlight punya ruang, normal
        // sedikit di bawah 0,45. EV menggeser target dalam EV asli
        // lewat domain linear di bawah.
        val baseTarget = if (settings.logActive) {
            IdlePreviewCurve.meteringTarget(
                settings.logTransferCurve
            )
        } else 0.44
        val targetLinear = previewToLinear(baseTarget.toFloat()) *
            Math.pow(2.0, ev.toDouble())
        val currentEncoded = (0.62 * m.mean + 0.38 * m.p50)
            .toFloat().coerceIn(0.01f, 0.99f)
        var errorEv = (Math.log(targetLinear /
            previewToLinear(currentEncoded)) / Math.log(2.0))
            .coerceIn(-2.5, 2.5)

        // Jaga highlight, tapi lembut ala stock (1.0): bias
        // lama (ambang clip 3% memaksa turun, shadow +0,12 EV
        // memaksa naik) saling melawan dan bikin ISO hunting.
        // Sekarang ambang lebih tinggi, bias lebih kecil, dan
        // shadow hanya menguatkan error positif yang sudah ada.
        // fracAbove56 is an S-Log-encoded bucket; for other
        // preset curves the p98 limit below carries the
        // highlight guard on its own.
        val highlightFrac = when {
            !settings.logActive -> m.fracAbove90
            settings.logTransferCurve ==
                LogTransferCurve.SLOG3 -> m.fracAbove56
            else -> 0f
        }
        val highlightP98Limit = if (settings.logActive) {
            IdlePreviewCurve.highlightP98Limit(
                settings.logTransferCurve
            )
        } else 0.985f
        if (highlightFrac > 0.05f || m.p98 > highlightP98Limit + 0.01f) {
            val excess = ((highlightFrac - 0.05f) * 3f)
                .coerceIn(0f, 0.45f) +
                ((m.p98 - highlightP98Limit - 0.01f) * 2f)
                    .coerceIn(0f, 0.2f)
            if (excess > 0f) errorEv = minOf(errorEv, -excess.toDouble())
        } else if (errorEv > 0.05 &&
            m.p10 <= (if (settings.logActive) 0.105f else 0.03f) &&
            (if (settings.logActive) m.fracBelow13 else m.fracBelow05) > 0.25f
        ) {
            errorEv += 0.05
        }

        // Emergency hanya clip parah: boleh membangunkan hold.
        val highlightEmergency = highlightFrac > 0.12f ||
            m.p98 > highlightP98Limit + 0.05f
        val current = isoForManualRequest()
        val wasTapLocked = autoIsoController.tapLocked
        val next = autoIsoController.onSample(
            rawErrorEv = errorEv,
            highlightEmergency = highlightEmergency,
            nowMs = now,
            dtSec = dtSec,
            currentIso = current,
            isoMin = capabilities.isoMin,
            isoMax = capabilities.isoMax
        )
        if (autoIsoController.tapLocked != wasTapLocked) {
            onIsoTapLockChanged(autoIsoController.tapLocked)
            if (autoIsoController.tapLocked) {
                DebugLog.log(
                    "ISO locked at tap point: iso=$current " +
                        "errorEv=%.3f".format(
                            autoIsoController.smoothedErrorEv
                        )
                )
                onStatus("ISO locked at tap point: $current")
            } else {
                DebugLog.log("ISO tap lock resumed, large light change")
                onStatus("Large light change, ISO adjusting again")
            }
        }
        if (autoIsoController.settled && !isoSettledLogged) {
            isoSettledLogged = true
            DebugLog.log(
                "Auto ISO optimal, holding: iso=$current " +
                    "errorEv=%.3f".format(autoIsoController.smoothedErrorEv)
            )
        }
        if (!autoIsoController.settled) isoSettledLogged = false
        if (now - lastIsoMeterLogMs >= 2000L) {
            lastIsoMeterLogMs = now
            DebugLog.log(
                "Metering ISO Auto: mean=%.3f p10=%.3f p50=%.3f p90=%.3f p98=%.3f clip=%.3f black=%.3f errorEv=%.2f iso=%d settled=%s shutterLock=%s log=%s".format(
                    m.mean, m.p10, m.p50, m.p90, m.p98, highlightFrac,
                    if (settings.logActive) m.fracBelow13 else m.fracBelow05,
                    autoIsoController.smoothedErrorEv, next ?: current,
                    autoIsoController.settled, shutterLockEnforced(),
                    settings.logActive
                )
            )
        }
        if (next == null || next == current) return
        autoIsoValue = next
        refreshSettings()
    }

    /**
     * Cek batas ISO asli dari menu Monitor. Rentang logikal dan
     * main physical dicatat terpisah, lalu satu request diagnostik
     * di bawah 50 dijalankan sekitar 30 frame preview: nilai
     * minimum asli bila minimum itu sendiri di bawah 50 (bukti
     * diterima), atau ISO 25 bila minimum 50 ke atas/tidak
     * dikenal (bukti clamp dari CaptureResult). AE mati selama
     * diagnostik supaya sensitivity benar-benar diminta, shutter
     * memakai nilai lock/manual/terakhir, dan sesudah selesai
     * request normal dipulihkan. Tidak jalan saat merekam dan
     * tidak membuat ISO extended palsu.
     */
    fun runIsoRangeDiagnostic() {
        val summary = capabilities.isoRangeSummary()
        DebugLog.log("Native ISO limit check requested: $summary")
        when {
            isRecording || recorder != null -> {
                onStatus("Stop recording before checking the native ISO limit")
                return
            }
            isoDiagnosticActive -> {
                onStatus("Native ISO limit check in progress")
                return
            }
            !capabilities.manualSensor -> {
                DebugLog.log(
                    "Native ISO limit check: the HAL does not expose " +
                        "MANUAL_SENSOR, request sensitivity " +
                        "not tested"
                )
                onStatus("$summary. MANUAL_SENSOR is not exposed by the " +
                    "HAL, manual ISO cannot be tested")
                return
            }
            camera == null || session == null -> {
                onStatus("$summary. Camera is not ready, " +
                    "try again after the preview starts")
                return
            }
        }
        val requested = if (capabilities.isoRangeKnown &&
            capabilities.isoMin < 50
        ) {
            // Minimum asli sendiri di bawah 50: minta persis
            // minimum itu (atau 25 bila minimum lebih rendah)
            // sebagai bukti nilai di bawah 50 benar diterima.
            maxOf(capabilities.isoMin, 25).coerceAtMost(49)
        } else {
            25
        }
        val exposure = when {
            settings.shutterLocked -> settings.lockedExposureTimeNs
            !settings.shutterAuto -> settings.exposureTimeNs
            else -> lastActualExposureNs ?: (1_000_000_000L / 48L)
        }.coerceIn(
            capabilities.exposureMinNs, capabilities.exposureMaxNs
        )
        isoDiagnosticRequested = requested
        isoDiagnosticExposureNs = exposure
        isoDiagnosticFrames = 0
        isoDiagnosticMinResult = Int.MAX_VALUE
        isoDiagnosticMaxResult = 0
        isoDiagnosticLastResult = null
        isoDiagnosticActive = true
        val generationAtStart = ++isoDiagnosticGeneration
        DebugLog.log(
            "ISO below 50 diagnostics started: requested=$requested" +
                " shutterNs=$exposure aeMode=OFF" +
                " rangeKnown=${capabilities.isoRangeKnown}" +
                " slider=${capabilities.isoMin}-${capabilities.isoMax}"
        )
        onStatus("$summary. Testing ISO request $requested...")
        refreshSettings()
        // Batas waktu aman: frame hasil tidak cukup berarti
        // diagnostik ditutup dengan bukti parsial, bukan
        // menggantung di request diagnostik selamanya.
        val timeout = Runnable {
            if (isoDiagnosticActive &&
                generationAtStart == isoDiagnosticGeneration
            ) {
                finishIsoDiagnostic(timedOut = true)
            }
        }
        isoDiagnosticTimeout = timeout
        handler?.postDelayed(timeout, 5_000L)
    }

    /** Tutup diagnostik ISO, catat verdict, pulihkan request. */
    private fun finishIsoDiagnostic(timedOut: Boolean = false) {
        if (!isoDiagnosticActive) return
        isoDiagnosticActive = false
        isoDiagnosticGeneration++
        isoDiagnosticTimeout?.let { handler?.removeCallbacks(it) }
        isoDiagnosticTimeout = null
        val requested = isoDiagnosticRequested
        val frames = isoDiagnosticFrames
        val last = isoDiagnosticLastResult
        val verdict = when {
            frames == 0 || last == null ->
                "The HAL did not report a CaptureResult ISO" +
                    if (timedOut) " before the timeout" else ""
            isoDiagnosticMinResult == requested &&
                isoDiagnosticMaxResult == requested ->
                "The HAL accepted ISO $requested as requested"
            isoDiagnosticMinResult > requested ->
                "The HAL clamped ISO request $requested to " +
                    "$isoDiagnosticMinResult" +
                    if (isoDiagnosticMaxResult !=
                        isoDiagnosticMinResult
                    ) "-$isoDiagnosticMaxResult" else ""
            else ->
                "CaptureResult ISO " +
                    "$isoDiagnosticMinResult-$isoDiagnosticMaxResult" +
                    " for request $requested"
        }
        DebugLog.log(
            "ISO below 50 diagnostics complete: " +
                "requested=$requested frames=$frames" +
                " resultMin=" +
                (if (frames > 0) isoDiagnosticMinResult else -1) +
                " resultMax=" +
                (if (frames > 0) isoDiagnosticMaxResult else -1) +
                " lastResult=$last timeout=$timedOut" +
                " verdict=$verdict" +
                " | " + capabilities.isoRangeSummary()
        )
        onStatus(
            "Native ISO check: $verdict. " +
                capabilities.isoRangeSummary()
        )
        if (!isRecording && recorder == null) refreshSettings()
    }

    private fun applyRefreshSettings() {
        // LOG toggle sendiri. Transisi nyala: bekukan gains WB dan
        // reset status konfirmasi/fallback supaya tiap sesi LOG
        // dinilai ulang. Transisi mati: lepas bekukan, WB user berlaku.
        if (settings.logActive && !wasLogEnabled) {
            // LOG pendekatan aman sesudah bukti perangkat nyata:
            // preview ungu tetap terjadi walau pasangan gains dan
            // transform AWB utuh dibekukan, jadi jalur gains dan
            // matriks manual ditinggalkan untuk LOG. LOG sekarang
            // AWB auto dari HAL plus kurva tonemap flat saja.
            logFallbackUsed = false
            logConfirmed = false
            logConfirmFrames = 0
        }
        if (!settings.logActive) {
            logFallbackUsed = false
            logConfirmed = false
            frozenLogGains = null
            frozenLogTransform = null
            logRecordWaitingNoted = false
        }
        wasLogEnabled = settings.logActive
        if (!tapExposureActive()) tapExposureLockApplied = false
        if (camera == null || session == null) return
        // Target hanya surface sesi aktif.
        val surfaces = activeSessionSurfaces.ifEmpty {
            val preview = previewSurface() ?: return
            listOf(preview)
        }
        applyRepeatingRequest(surfaces)
    }

    /** Tap fokus benar-benar berlaku: menyala, ada titik, AF auto. */
    private fun tapFocusActive(): Boolean =
        settings.tapFocusEnabled && settings.tapFocusU >= 0f &&
            settings.tapFocusV >= 0f && capabilities.afMaxRegions > 0 &&
            settings.focusControl != FocusControl.MANUAL && !settings.focusLocked

    /** Jarak tap terkunci untuk indikator UI, null bila belum terkunci. */
    /** Jarak fokus hasil terakhir, untuk AUTO dimatikan. */
    fun currentFocusDiopters(): Float? = lastFocusDistanceDiopters

    fun tapLockedDistanceDiopters(): Float? =
        if (tapFocusState == TapFocusState.LOCKED &&
            tapFocusActive()
        ) lockedFocusDiopters else null

    /**
     * Kunci jarak fokus keras sekarang: selalu angka pasti
     * dari hasil scan atau fallback slider, disimpan satu
     * tempat, diberitahukan ke UI, dan sesudah ini setiap
     * request menulis AF OFF di angka exact ini.
     */
    private fun lockFocusDistance(resultDiopters: Float?): Float {
        val distance = FocusLockLogic.resolveLockedDistance(
            resultDiopters = resultDiopters,
            // A lone 0.00 scan sample never overrides the last
            // known/manual distance on a timeout hold.
            scanDiopters = scanFocusDiopters?.takeIf {
                resultDiopters != null || it > 0f
            },
            lastKnownDiopters = lastFocusDistanceDiopters,
            sliderFallbackDiopters = settings.focusDiopters,
            maxDiopters = capabilities.maxFocusDiopters
        )
        lockedFocusDiopters = distance
        focusDriftFrames = 0
        focusDriftNoted = false
        onTapFocusLockChanged(distance)
        return distance
    }

    /**
     * Tap exposure HAL berlaku: menyala, ada titik, AE auto.
     * Saat SS terkunci tidak pernah: precapture dan AE lock
     * adalah jalur AE menggeser shutter. Titik tap
     * tetap dipakai MainActivity sebagai region metering ISO
     * perangkat lunak, jadi exposure tetap merespons titik itu
     * lewat ISO saja.
     */
    private fun tapExposureActive(): Boolean =
        !softwareAutoIsoActive() &&
            TapIsoRules.tapExposureAllowed(
                settings.isoAuto, settings.isoLocked,
                settings.shutterAuto, capabilities.manualSensor
            ) &&
            settings.tapFocusEnabled && settings.tapExposureU >= 0f &&
            settings.tapExposureV >= 0f && capabilities.aeMaxRegions > 0

    /**
     * Ketuk fokus baru: batalkan lock lama, pasang region baru di
     * repeating request mode AF AUTO, lalu trigger scan. Di mode
     * AUTO hasil scan terkunci (FOCUSED_LOCKED) dan ditahan selama
     * marker aktif, tidak balik ke tengah seperti CONTINUOUS_VIDEO
     * lama yang hanya diberi region tanpa trigger sama sekali,
     * akar tap terasa tidak ngunci.
     */
    /** Semua perintah AF diserialkan di thread kamera. */
    private fun postToCamera(action: () -> Unit) {
        val h = handler
        if (h == null || Looper.myLooper() == h.looper) {
            action()
        } else {
            h.post {
                try {
                    action()
                } catch (e: Exception) {
                    onStatus("Focus command rejected by the HAL: ${e.message}")
                }
            }
        }
    }

    private fun cancelFocusScanTimeout() {
        focusScanTimeout?.let { handler?.removeCallbacks(it) }
        focusScanTimeout = null
    }

    /**
     * Batas scan: HAL yang tidak pernah memberi FOCUSED_LOCKED
     * atau NOT_FOCUSED_LOCKED tidak boleh meninggalkan AF AUTO
     * hunting selamanya. Sesudah batas, jarak terakhir ditahan
     * AF OFF sampai tap lagi atau manual. Tidak ada retrigger.
     */
    private fun scheduleFocusScanTimeout(generationAtStart: Int) {
        cancelFocusScanTimeout()
        val timeout = Runnable {
            if (generationAtStart != tapFocusGeneration) return@Runnable
            if (!focusScanActive()) return@Runnable
            // Sesi hilang di tengah scan pun none koreksi
            // kedua: satu tap satu koreksi, posisi terakhir
            // langsung dikunci ditahan sampai tap lagi/manual.
            val wasTap = tapFocusActive() &&
                tapFocusState == TapFocusState.SCANNING
            if (wasTap) tapFocusState = TapFocusState.FAILED
            lockFocusDistance(null)
            if (wasTap) onTapFocusLockChanged(null)
            focusScanTimeout = null
            DebugLog.log(
                "Focus scan timed out without AF LOCKED, distance held=" +
                    lockedFocusDiopters + " tap=" + wasTap +
                    " " + focusDiagnostic()
            )
            onStatus(
                "AF did not lock on the tapped subject, distance held. " +
                    "Tap again or use manual focus"
            )
            refreshSettings()
        }
        focusScanTimeout = timeout
        handler?.postDelayed(timeout, 3_000L)
    }

    fun triggerTapFocus() {
        // Cukup tap sekali: ketukan ini yang mengunci, user tidak
        // perlu menahan layar. Tekan lama tetap exposure saja dan
        // tidak menyentuh state fokus.
        val generationAtTap = ++tapFocusGeneration
        cancelFocusScanTimeout()
        tapFocusState = TapFocusState.IDLE
        scanFocusDiopters = null
        preSettleDistance = null
        settleSamples = emptyList()
        onTapFocusLockChanged(null)
        tapScanArmed = true
        armIsoTapLock("tap focus")
        refreshPendingAfterFocusScan = false
        if (shutterLockEnforced()) {
            // Bukti sesudah ketukan: 60 frame CaptureResult
            // direntang di handleCaptureCompleted lalu dicatat.
            tapProofFrames = 0
            tapProofBaselineExposureNs = lastActualExposureNs
            tapProofBaselineIso = lastActualIso
            tapProofMinExposureNs = Long.MAX_VALUE
            tapProofMaxExposureNs = 0L
            tapProofMinIso = Int.MAX_VALUE
            tapProofMaxIso = 0
            DebugLog.log(
                "Tap focus with locked shutter: requestedShutterNs=" +
                    lockedExposureClamped() +
                    " baselineShutterHasilNs=" + lastActualExposureNs +
                    " baselineIsoHasil=" + lastActualIso +
                    " isoAuto=" + settings.isoAuto +
                    " aeHal=OFF tapAeRegion=no precapture=no"
            )
        }
        postToCamera {
            if (generationAtTap != tapFocusGeneration) return@postToCamera
            // 1.0: TANPA AF_TRIGGER_CANCEL sebelum scan.
            // Cancel yang antre tepat sebelum START bisa
            // membatalkan scan baru di HAL vendor, result tap
            // diam tapi tidak fokus ke objek. Urutan sekarang:
            // repeating AF AUTO + region titik, lalu satu
            // START dari startTapScansIfNeeded.
            refreshSettings()
        }
    }

    /**
     * Lepas jalur tap sepenuhnya saat user beralih ke manual,
     * mematikan tap, menghapus titik, atau Reset. Tanpa ini state
     * tap lama hidup lagi sesudah manual dilepas dan fokus terasa
     * ke-lock tidak bisa dimainkan.
     */
    fun clearTapFocus() {
        lockedFocusDiopters = null
        settleSamples = emptyList()
        preSettleDistance = null
        settleTimeout?.let { handler?.removeCallbacks(it) }
        settleTimeout = null
        tapScanArmed = false
        releaseIsoTapLock()
        val generationAtClear = ++tapFocusGeneration
        cancelFocusScanTimeout()
        tapFocusState = TapFocusState.IDLE
        onTapFocusLockChanged(null)
        refreshPendingAfterFocusScan = false
        postToCamera {
            if (generationAtClear != tapFocusGeneration) {
                return@postToCamera
            }
            submitSingleRequest {
                it.set(
                    CaptureRequest.CONTROL_AF_TRIGGER,
                    CaptureRequest.CONTROL_AF_TRIGGER_CANCEL
                )
            }
            refreshSettings()
        }
    }

    /** Reset: tahan jarak manual exact, AF OFF, tanpa scan auto. */
    fun holdManualFocus() {
        tapScanArmed = false
        releaseIsoTapLock()
        val generationAtReset = ++tapFocusGeneration
        cancelFocusScanTimeout()
        lockedFocusDiopters = null
        onTapFocusLockChanged(null)
        tapFocusState = TapFocusState.IDLE
        refreshPendingAfterFocusScan = false
        postToCamera {
            if (generationAtReset != tapFocusGeneration) {
                return@postToCamera
            }
            submitSingleRequest {
                it.set(
                    CaptureRequest.CONTROL_AF_TRIGGER,
                    CaptureRequest.CONTROL_AF_TRIGGER_CANCEL
                )
            }
            refreshSettings()
        }
    }

    /** Tekan lama exposure baru: region AE baru plus precapture. */
    fun triggerTapExposure() {
        armIsoTapLock("tap exposure")
        tapExposureResultNoted = false
        tapExposureScanStarted = false
        tapExposureLockApplied = false
        refreshSettings()
    }

    /** Satu request tunggal dengan setting yang sama persis. */
    private fun submitSingleRequest(
        configure: (CaptureRequest.Builder) -> Unit
    ) {
        val device = camera ?: return
        val s = session ?: return
        val surfaces = activeSessionSurfaces.ifEmpty {
            val preview = previewSurface() ?: return
            listOf(preview)
        }
        try {
            val request = device
                .createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                .apply {
                    surfaces.forEach { addTarget(it) }
                    applySettings(this, withLog = !logFallbackUsed)
                    configure(this)
                }.build()
            s.capture(request, captureCallback, handler)
        } catch (e: Exception) {
            onStatus("Tap trigger rejected by the HAL: ${e.message}")
        }
    }

    /**
     * Sesudah repeating request terpasang, trigger satu-satunya
     * scan untuk ketukan ini. Hanya dari IDLE: refresh setting,
     * sesi rekam baru, LOCKED, dan FAILED tidak pernah memicu
     * scan ulang. Hasil apa pun ditahan di titik ketuk.
     */
    private fun startTapScansIfNeeded() {
        if (session !== focusScanSession) {
            // Satu tap satu koreksi: sesi baru di tengah scan
            // tidak memicu koreksi kedua. Posisi terakhir
            // langsung dikunci ditahan (FAILED = AF OFF hold)
            // sampai user tap lagi atau masuk manual.
            val prevState = tapFocusState
            tapFocusState = TapFocusLogic.onSessionChanged(tapFocusState)
            focusScanSession = session
            if (prevState == TapFocusState.SCANNING &&
                tapFocusState == TapFocusState.FAILED
            ) {
                cancelFocusScanTimeout()
                lockFocusDistance(null)
                DebugLog.log(
                    "New session during tap scan: no further correction, " +
                        "focus locked and held at distance=" +
                        lockedFocusDiopters
                )
                // Pasang request AF OFF penahan sekarang juga.
                refreshSettings()
                return
            }
        }
        if (TapFocusLogic.shouldTrigger(
                tapFocusState, tapScanArmed, tapFocusActive()
            )
        ) {
            // Satu-satunya koreksi untuk tap ini.
            tapScanArmed = false
            tapFocusState = TapFocusState.SCANNING
            scanFocusDiopters = null
            focusScanSession = session
            scheduleFocusScanTimeout(tapFocusGeneration)
            DebugLog.log(
                "Tap focus scan started: u=" + settings.tapFocusU +
                    " v=" + settings.tapFocusV +
                    " ssLock=" + shutterLockEnforced()
            )
            submitSingleRequest {
                it.set(
                    CaptureRequest.CONTROL_AF_TRIGGER,
                    CaptureRequest.CONTROL_AF_TRIGGER_START
                )
            }
        }
        if (tapExposureActive()) {
            if (!tapExposureScanStarted) {
                tapExposureScanStarted = true
                submitSingleRequest {
                    it.set(
                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START
                    )
                }
            }
        } else {
            tapExposureScanStarted = false
            tapExposureLockApplied = false
        }
    }

    /**
     * Nilai hasil tap dari CaptureResult dan laporkan sekali per
     * ketuk: fokus terkunci atau tidak, exposure konvergen lalu
     * dikunci selama marker aktif. Tanpa ini user tidak punya
     * bukti lock benar terjadi di titik yang diketuk.
     */
    private fun finishSettle(timedOut: Boolean = false) {
        if (tapFocusState != TapFocusState.SETTLING) return
        // Rust decides: verdict and exact distance, infinity
        // included. A failure notice is allowed only on verdict
        // 2, never after a successful lock.
        val (verdict, decidedDistance) = RustCore.focusSettleVerdict(
            settleSamples, settleFocused, timedOut, preSettleDistance
        )
        if (verdict == 0) return
        settleTimeout?.let { handler?.removeCallbacks(it) }
        settleTimeout = null
        // Verdict 2 with no decided distance means the only
        // reports were rejected 0.00 dropouts: hold the last
        // manual distance, never lock a fake 0.00, and say so.
        val distance = if (verdict == 2 && decidedDistance == null) {
            val held = lockedFocusDiopters ?: settings.focusDiopters
            lockedFocusDiopters = held
            focusDriftFrames = 0
            focusDriftNoted = false
            held
        } else {
            lockFocusDistance(decidedDistance)
        }
        tapFocusState = if (verdict == 1) {
            TapFocusState.LOCKED
        } else TapFocusState.FAILED
        DebugLog.log(
            "Tap focus settle complete: verdict=" + verdict +
                " focused=" + settleFocused +
                " prevDistance=" + preSettleDistance +
                " samples=" + settleSamples + " distance=" + distance +
                " " + focusDiagnostic()
        )
        if (verdict != 1) onTapFocusLockChanged(null)
        // Install the AF OFF exact-distance request first; the
        // locked notice is only shown after that request.
        refreshSettings()
        onStatus(
            when {
                verdict == 1 ->
                    "Focus locked on the tapped subject, lens distance " +
                        "%.2f diopters".format(distance)
                decidedDistance == null ->
                    "Focus distance not confirmed, manual distance held. " +
                        "Tap again or use manual focus"
                else ->
                    "AF did not lock on the tapped subject, distance held. " +
                        "Tap again or use manual focus"
            }
        )
    }

    private fun confirmTapResults(result: TotalCaptureResult) {
        lastAfState = result.get(CaptureResult.CONTROL_AF_STATE)
        lastAfModeResult = result.get(CaptureResult.CONTROL_AF_MODE)
        lastOisResult = result.get(
            CaptureResult.LENS_OPTICAL_STABILIZATION_MODE
        )
        lastEisResult = result.get(
            CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE
        )
        if (tapFocusActive() &&
            (tapFocusState == TapFocusState.SCANNING ||
                tapFocusState == TapFocusState.SETTLING)
        ) {
            val prevScanDistance = scanFocusDiopters
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let {
                scanFocusDiopters = it
                // Settle evidence only from frames where AF is
                // not searching: a distance reported mid-scan
                // is the lens passing through, not sharpness.
                val afSearching =
                    lastAfState ==
                        CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN ||
                        lastAfState ==
                        CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN
                if (tapFocusState == TapFocusState.SETTLING &&
                    !afSearching
                ) {
                    settleSamples = settleSamples + it
                }
            }
            if (tapFocusState == TapFocusState.SETTLING &&
                lastAfState ==
                CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
            ) {
                // AF itself withdrew the lock during settle; the
                // success verdict is no longer available.
                settleFocused = false
            }
            when {
                tapFocusState == TapFocusState.SCANNING &&
                    (lastAfState ==
                        CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        lastAfState ==
                        CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) -> {
                    settleFocused = lastAfState ==
                        CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                    tapFocusState = TapFocusLogic.onCaptureResult(
                        tapFocusState,
                        focusedLocked = settleFocused,
                        notFocusedLocked = !settleFocused
                    )
                    cancelFocusScanTimeout()
                    preSettleDistance = prevScanDistance
                    settleSamples = listOfNotNull(
                        result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                    )
                    val gen = tapFocusGeneration
                    val timeout = Runnable {
                        if (gen == tapFocusGeneration) {
                            finishSettle(timedOut = true)
                        }
                    }
                    settleTimeout = timeout
                    // Far subjects need longer for the lens to
                    // arrive at infinity; locking early at a
                    // nearer distance is the reported softness.
                    handler?.postDelayed(timeout, 1_600L)
                    DebugLog.log(
                        "Tap AF terminal, waiting for distance to settle: " +
                            focusDiagnostic()
                    )
                }
                tapFocusState == TapFocusState.SETTLING &&
                    RustCore.focusSettleVerdict(
                        settleSamples, settleFocused, false,
                        preSettleDistance
                    ).first != 0 ->
                    finishSettle()
            }
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            // Callback sesi lama yang sedang ditutup saat ganti
            // format tidak boleh menilai format baru.
            if (session !== this@CameraEngine.session) return
            try {
                handleCaptureCompleted(session, request, result)
            } catch (e: Exception) {
                // Callback HAL tidak boleh membunuh aplikasi.
                if (!isRecording && !captureErrorNoted) {
                    captureErrorNoted = true
                    onStatus(
                        "Capture result processing failed " +
                            "(${e.javaClass.simpleName}: ${e.message}), " +
                            "format remains ${settings.captureFormat.label}"
                    )
                }
            }
        }

        private fun handleCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            // Monitoring fps aktual sensor untuk chip dock atas.
            // Timestamp sensor, bukan janji setting: membuktikan
            // 24 fps benar diterima HAL atau diam-diam jadi 30.
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
            if (ts > 0L && lastSensorTimestampNs > 0L && ts > lastSensorTimestampNs) {
                val instant = 1_000_000_000.0 / (ts - lastSensorTimestampNs)
                if (instant in 1.0..240.0) {
                    actualFpsEma = if (actualFpsEma == 0.0) instant
                        else actualFpsEma * 0.85 + instant * 0.15
                    if (++fpsReportFrames >= 15) {
                        fpsReportFrames = 0
                        onActualFps(actualFpsEma)
                    }
                }
            }
            if (ts > 0L) lastSensorTimestampNs = ts
            if (rawRecording) rawRecorder?.onResult(result)
            if (bayerRecording) bayerRecorder?.onResult(result)
            confirmStabilizer(result)
            if (isRecording && settings.logActive && logBridge != null &&
                ++logRecordProofFrames == 15
            ) {
                val forwarded = logBridge?.framesForwarded?.get() ?: 0
                DebugLog.log(
                    "LOG recording evidence, 15 frames: tonemapResult=" +
                        result.get(CaptureResult.TONEMAP_MODE) +
                        " targetRequest=" + activeSessionSurfaces.size +
                        " frameJembatanKeEncoder=" + forwarded
                )
                if (forwarded == 0L) {
                    // 15 hasil capture sudah lewat tetapi belum ada
                    // satu frame pun masuk encoder: file sedang
                    // merekam tanpa gambar. Katakan sekarang,
                    // bukan sesudah user membuka file-nya.
                    onStatus(
                        "The LOG bridge has not forwarded frames to the " +
                            "encoder; the file may contain no image. " +
                            "Stop and check the debug log"
                    )
                }
            }
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let {
                lastFocusDistanceDiopters = it
            }
            confirmTapResults(result)
            // Drift guard kunci keras: HAL menggeser jarak
            // walau AF OFF + jarak exact di setiap request.
            // Sepuluh frame menyimpang berturut-turut memicu
            // reassert repeating request yang sama persis dan
            // dicatat jujur, jarak terkunci tidak diubah.
            val lockedDist = lockedFocusDiopters
            val resultDist =
                result.get(CaptureResult.LENS_FOCUS_DISTANCE)
            if (lockedDist != null && resultDist != null &&
                TapFocusLogic.holdRequired(tapFocusState) &&
                tapFocusActive()
            ) {
                if (RustCore.focusDrifted(lockedDist, resultDist)) {
                    if (++focusDriftFrames >= 10) {
                        focusDriftFrames = 0
                        DebugLog.log(
                            "Locked focus moved by the HAL: locked=" +
                                lockedDist + " result=" + resultDist +
                                ", reasserting AF OFF at the exact distance"
                        )
                        // Silent reassert: the locked distance
                        // never changed, so this is not a failure
                        // and no notice is shown.
                        focusDriftNoted = true
                        refreshSettings()
                    }
                } else {
                    focusDriftFrames = 0
                }
            }
            lastActualIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            lastActualExposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            if (isoDiagnosticActive &&
                request.get(CaptureRequest.SENSOR_SENSITIVITY) ==
                isoDiagnosticRequested &&
                request.get(CaptureRequest.CONTROL_AE_MODE) ==
                CaptureRequest.CONTROL_AE_MODE_OFF
            ) {
                // Hanya frame dari request diagnostik sendiri yang
                // dinilai, frame transisi request lama dilewati.
                lastActualIso?.let {
                    isoDiagnosticMinResult =
                        minOf(isoDiagnosticMinResult, it)
                    isoDiagnosticMaxResult =
                        maxOf(isoDiagnosticMaxResult, it)
                    isoDiagnosticLastResult = it
                }
                if (++isoDiagnosticFrames >= 30) {
                    finishIsoDiagnostic()
                }
            }
            if (shutterLockEnforced()) {
                val wanted = lockedExposureClamped()
                val actual = lastActualExposureNs
                // Pelanggaran SS dikatakan jujur sekali per
                // sesi lock, bukan diam-diam diterima.
                if (actual != null &&
                    kotlin.math.abs(actual - wanted) >
                    maxOf(wanted / 50, 50_000L) &&
                    !shutterViolationNoted
                ) {
                    shutterViolationNoted = true
                    DebugLog.log(
                        "Locked shutter violated by the HAL: requestedNs=" + wanted +
                            " resultNs=" + actual +
                            " resultAeMode=" +
                            result.get(CaptureResult.CONTROL_AE_MODE) +
                            " resultIso=" + lastActualIso
                    )
                    onStatus(
                        "The HAL moved the locked shutter: requested " +
                            "1/${(1_000_000_000.0 / wanted).roundToInt()}" +
                            ", result " +
                            "1/${(1_000_000_000.0 / actual).roundToInt()}"
                    )
                }
                if (tapProofFrames >= 0) {
                    actual?.let {
                        tapProofMinExposureNs =
                            minOf(tapProofMinExposureNs, it)
                        tapProofMaxExposureNs =
                            maxOf(tapProofMaxExposureNs, it)
                    }
                    lastActualIso?.let {
                        tapProofMinIso = minOf(tapProofMinIso, it)
                        tapProofMaxIso = maxOf(tapProofMaxIso, it)
                    }
                    if (++tapProofFrames == 60) {
                        tapProofFrames = -1
                        DebugLog.log(
                            "Tap focus with locked shutter evidence, 60 frames: " +
                                "shutterDimintaNs=" + wanted +
                                " baselineShutterNs=" +
                                tapProofBaselineExposureNs +
                                " shutterHasilMinNs=" +
                                tapProofMinExposureNs +
                                " shutterHasilMaxNs=" +
                                tapProofMaxExposureNs +
                                " baselineIso=" + tapProofBaselineIso +
                                " isoHasilMin=" + tapProofMinIso +
                                " isoHasilMax=" + tapProofMaxIso +
                                " resultAeMode=" +
                                result.get(CaptureResult.CONTROL_AE_MODE) +
                                " afStateHasil=" +
                                result.get(CaptureResult.CONTROL_AF_STATE)
                        )
                    }
                }
            }
            if ((settings.isoLocked || settings.shutterLocked || settings.focusLocked || settings.wbLocked) && ++lockProofFrames == 15) {
                val g = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
                DebugLog.log("Lock CaptureResult evidence, 15 frames: requestedIso=" + (if (settings.isoLocked) settings.lockedIso else -1) + " resultIso=" + lastActualIso + " requestedShutterNs=" + (if (settings.shutterLocked) settings.lockedExposureTimeNs else -1) + " resultShutterNs=" + lastActualExposureNs + " requestedFocus=" + (if (settings.focusLocked) settings.lockedFocusDiopters else -1f) + " resultFocus=" + result.get(CaptureResult.LENS_FOCUS_DISTANCE) + " wbLock=" + settings.wbLocked + " wbFromAuto=" + settings.wbLockFromAuto + " resultAwbMode=" + result.get(CaptureResult.CONTROL_AWB_MODE) + " resultGains=" + (if (g==null) "null" else "R%.2f G%.2f B%.2f".format(g.red,g.greenEven,g.blue)) + " requestedEv=" + settings.exposureCompensationEv + " resultEvComp=" + result.get(CaptureResult.CONTROL_AE_EXPOSURE_COMPENSATION) + " resultAeMode=" + result.get(CaptureResult.CONTROL_AE_MODE))
            }
            // Pasangan AWB hanya disimpan utuh dari frame yang sama,
            // dari request AWB auto, dan hanya sesudah AWB konvergen
            // atau terkunci. Menyimpan gains dari satu frame dan
            // transform dari frame lain adalah resep warna ungu, dan
            // membekukan frame pertama yang belum konvergen mengunci
            // cast warna ke seluruh rekaman LOG. Hasil WB manual
            // (AWB OFF) juga tidak disimpan, itu gains pilihan user,
            // bukan AWB, dan menyimpannya mengotori snapshot berikut.
            fun storeAwbPair(): Boolean {
                if (result.get(CaptureResult.CONTROL_AWB_MODE) !=
                    CaptureRequest.CONTROL_AWB_MODE_AUTO
                ) return false
                val awbState = result.get(CaptureResult.CONTROL_AWB_STATE)
                if (awbState != CaptureResult.CONTROL_AWB_STATE_CONVERGED &&
                    awbState != CaptureResult.CONTROL_AWB_STATE_LOCKED
                ) return false
                val g = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
                val t = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
                if (g == null || t == null) return false
                lastAwbGains = g
                lastAwbTransform = t
                return true
            }
            // WB manual yang dipilih sebelum ada pasangan konvergen
            // berjalan sebagai AWB auto netral dulu (lihat
            // applySettings). Begitu pasangan konvergen pertama
            // tersimpan, terapkan WB manualnya, jangan menunggu user
            // menggeser slider lagi.
            fun applyWbManualIfReady(hadPair: Boolean) {
                // Di tengah file jangan ganti warna: WB manual yang
                // baru siap diterapkan sesudah rekaman berhenti,
                // saat sesi preview dibuat ulang.
                if (hadPair || settings.wbAuto ||
                    !capabilities.manualWhiteBalance ||
                    isRecording || recorder != null
                ) return
                if (lastAwbGains == null || lastAwbTransform == null) return
                wbManualWaitingNoted = false
                onStatus("Manual WB active, AWB converged")
                refreshSettings()
            }
            val flatPreview = settings.logActive
            if (!flatPreview) {
                val hadPair = lastAwbGains != null && lastAwbTransform != null
                storeAwbPair()
                applyWbManualIfReady(hadPair)
                logConfirmFrames = 0
                logConfirmed = false
                return
            }
            // LOG aman: AWB auto tetap jalan, pasangan AWB tetap
            // disimpan. Persis 1.3.7, cabang LOG ini tidak
            // memanggil applyWbManualIfReady.
            storeAwbPair()
            if (logConfirmed) return
            // Bukti LOG diterapkan: AWB auto dan kurva tonemap
            // CONTRAST_CURVE dari CaptureResult. Diagnostik gains
            // HAL disertakan di toast supaya tes memberi data.
            val awbMode = result.get(CaptureResult.CONTROL_AWB_MODE)
            val tonemap = result.get(CaptureResult.TONEMAP_MODE)
            val g = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
            val diag = if (g != null) {
                "gains R%.2f G%.2f B%.2f".format(g.red, g.greenEven, g.blue)
            } else "gains not reported by the HAL"
            val applied = !logCurveRequested ||
                tonemap == CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE
            if (applied) {
                logConfirmed = true
                onStatus(
                    "LOG active, ${settings.logPreset.label} idle " +
                        "preview curve ${settings.logTransferCurve.label} " +
                        "(gamut applies while recording), auto AWB, $diag"
                )
            } else if (++logConfirmFrames >= 30) {
                // Jujur, jangan diam: HAL menerima request tapi tidak
                // menerapkan matriks/kurva LOG di hasil capture.
                logConfirmed = true
                onStatus("Flat preview curve not applied by the HAL, awbMode=$awbMode tonemap=$tonemap, $diag")
            }
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: android.hardware.camera2.CaptureFailure
        ) {
            if (session !== this@CameraEngine.session) return
            if (!settings.logActive || logFallbackUsed) return
            if (isRecording || recorder != null) {
                // Di tengah file: jangan turun ke normal diam-diam,
                // itu lompatan warna di tengah rekaman. Setting LOG
                // dipertahankan apa adanya dan kegagalannya dikatakan
                // jujur sekali saja.
                if (!logFailureNotedThisRecording) {
                    logFailureNotedThisRecording = true
                    onStatus(
                        "LOG frame failed during recording; LOG setting " +
                            "retained, check the resulting file"
                    )
                }
                return
            }
            logFallbackUsed = true
            onStatus("LOG rejected by the HAL, falling back to normal recording without LOG")
            refreshSettings()
        }
    }

    /**
     * Bukti stabilizer dari beberapa CaptureResult.
     *
     * Dump perangkat user: EIS modes [0,1,2], OIS modes [0,1],
     * result OIS dan oisSamples diekspos, result EIS tidak
     * diekspos. Jadi OIS OFF bisa dibuktikan dari result=0,
     * sedangkan EIS OFF hanya bisa dikatakan requested eksplisit
     * di session key bila tersedia dan selalu di repeating
     * request. Aplikasi tidak mengklaim EIS confirmed by the HAL
     * bila HAL tidak melaporkannya.
     */
    private fun confirmStabilizer(result: TotalCaptureResult) {
        val mode = settings.stabilizerMode
        if (stabConfirmMode == mode) return

        val eisResult =
            result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
        val oisResult =
            result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
        val eisRequest = result.request.get(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE
        )
        val oisRequest = result.request.get(
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE
        )
        val oisSamples = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            try {
                result.get(CaptureResult.STATISTICS_OIS_SAMPLES)
            } catch (e: Exception) {
                null
            }
        } else {
            null
        }

        stabEvidenceFrames++
        stabConfirmFrames++
        fun bump(map: MutableMap<String, Int>, value: Int?) {
            val key = value?.toString() ?: "null"
            map[key] = (map[key] ?: 0) + 1
        }
        bump(stabEisResultCounts, eisResult)
        bump(stabOisResultCounts, oisResult)
        if (!oisSamples.isNullOrEmpty() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            stabOisSampleFrames++
            stabOisSampleCount += oisSamples.size
            for (sample in oisSamples) {
                val shift = maxOf(
                    kotlin.math.abs(sample.xshift),
                    kotlin.math.abs(sample.yshift)
                )
                if (shift.isFinite() && shift > stabOisMaxAbsShift) {
                    stabOisMaxAbsShift = shift
                }
            }
        }

        // Kumpulkan 15 frame supaya oisSamples dan konsistensi
        // mode benar-benar terlihat, bukan vonis satu frame.
        if (stabEvidenceFrames < 15) return

        val eisDesired = if (false) {
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
        } else {
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        }
        val oisDesired = if (mode.oisOn) {
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
        } else {
            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
        }
        val eisMatches = stabEisResultCounts[
            eisDesired.toString()
        ] ?: 0
        val eisMismatches = stabEvidenceFrames -
            eisMatches - (stabEisResultCounts["null"] ?: 0)
        val oisMatches = oisDesired?.let {
            stabOisResultCounts[it.toString()] ?: 0
        } ?: 0
        val oisMismatches = if (oisDesired == null) {
            0
        } else {
            stabEvidenceFrames - oisMatches -
                (stabOisResultCounts["null"] ?: 0)
        }
        val sessionKeys = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            try {
                characteristics?.availableSessionKeys
                    ?.map { it.name }?.toSet() ?: emptySet()
            } catch (e: Exception) {
                emptySet()
            }
        } else {
            emptySet()
        }
        val eisSession = "android.control.videoStabilizationMode" in
            sessionKeys
        val oisSession = "android.lens.opticalStabilizationMode" in
            sessionKeys

        val eisPart = when {
            eisMismatches > 0 ->
                "EIS result mismatch $stabEisResultCounts"
            eisMatches > 0 ->
                "EIS ${if (eisDesired == 0) "OFF" else "ON"} " +
                    "confirmed by the HAL $eisMatches/$stabEvidenceFrames"
            !capabilities.eisResultKeyExposed ->
                "EIS ${if (eisDesired == 0) "OFF" else "ON"} requested " +
                    (if (eisSession) "session+request" else "request") +
                    "=$eisRequest, the HAL does not expose an EIS result"
            else ->
                "EIS ${if (eisDesired == 0) "OFF" else "ON"} requested " +
                    "request=$eisRequest, result not reported by the HAL"
        }
        val oisPart = when {
            !capabilities.oisPresent ->
                "OIS not detected"
            oisMismatches > 0 ->
                "OIS result mismatch $stabOisResultCounts"
            oisMatches > 0 ->
                "OIS ${if (oisDesired == 0) "OFF" else "ON"} " +
                    "confirmed by the HAL $oisMatches/$stabEvidenceFrames"
            !capabilities.oisResultKeyExposed ->
                "OIS requested " +
                    (if (oisSession) "session+request" else "request") +
                    "=$oisRequest, the HAL does not expose an OIS result"
            else ->
                "OIS requested request=$oisRequest, " +
                    "result not reported by the HAL"
        }
        val samplePart = if (stabOisSampleCount > 0) {
            "oisSamples $stabOisSampleCount samples/" +
                "$stabOisSampleFrames frame, max shift " +
                "%.3f".format(stabOisMaxAbsShift)
        } else if (capabilities.oisSamplesResultKeyExposed) {
            "oisSamples exposed but empty in this sample"
        } else {
            "oisSamples not exposed by the HAL"
        }

        stabEvidenceSummaryText =
            "Stabilizer CaptureResult evidence: mode=${mode.label}, " +
                "frame=$stabEvidenceFrames, EIS request=$eisRequest, " +
                "EIS sessionKey=$eisSession, EIS result=" +
                "$stabEisResultCounts, OIS request=$oisRequest, " +
                "OIS sessionKey=$oisSession, OIS result=" +
                "$stabOisResultCounts, $samplePart"
        stabConfirmMode = mode
        stabConfirmFrames = 0
        onStatus("Stabilizer: $eisPart; $oisPart; $samplePart")
    }

    private fun applyRepeatingRequest(surfaces: List<Surface>) {
        val device = camera ?: return
        val s = session ?: return
        if (focusScanActive() && s === focusScanSession) {
            // Jalur langsung mana pun (format, ISO Auto, slider)
            // tidak boleh mengganti repeating request di tengah
            // scan sesi yang sama. Sesi baru tetap lolos dan
            // mengunci posisi terakhir di startTapScansIfNeeded,
            // tanpa koreksi kedua.
            refreshPendingAfterFocusScan = true
            return
        }
        fun build(withLog: Boolean) = device
            .createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                surfaces.forEach { addTarget(it) }
                // RAW Bayer must not carry the LOG tonemap
                // curve or video crop: HALs reject that
                // combination and Bayer is processed by our
                // own GPU pipeline anyway.
                applySettings(this, withLog && !bayerRecording && !rawRecording)
                if (rawRecording || bayerRecording) {
                    // RAW stays the full sensor readout: a
                    // cropped Bayer stream is rejected by
                    // many HALs. Zoom and Rust EIS are not
                    // lost, they are applied as a crop window
                    // in the Bayer GPU demosaic (BayerCropMath)
                    // for both file and preview.
                    capabilities.activeArraySize?.let { active ->
                        set(
                            CaptureRequest.SCALER_CROP_REGION,
                            active
                        )
                    }
                    // CONTROL_ZOOM_RATIO is API 30.
                    if (Build.VERSION.SDK_INT >=
                        Build.VERSION_CODES.R
                    ) {
                        try {
                            set(
                                CaptureRequest
                                    .CONTROL_ZOOM_RATIO, 1f
                            )
                        } catch (e: Exception) { }
                    }
                }
            }.build()
        try {
            s.setRepeatingRequest(build(withLog = !logFallbackUsed), captureCallback, handler)
            startTapScansIfNeeded()
        } catch (e: Exception) {
            if (settings.logActive && !logFallbackUsed &&
                (isRecording || recorder != null)
            ) {
                // Di tengah file jangan turun ke normal, itu lompatan
                // warna di tengah rekaman. Request lama yang sedang
                // jalan dipertahankan dan kegagalannya dikatakan.
                if (!logFailureNotedThisRecording) {
                    logFailureNotedThisRecording = true
                    onStatus(
                        "LOG request failed during recording; LOG setting " +
                            "retained, check the resulting file"
                    )
                }
            } else if (settings.logActive && !logFallbackUsed) {
                // Fallback yang tetap bekerja: ulangi tanpa kunci LOG,
                // dan katakan apa adanya ke user, tidak diam-diam gagal.
                logFallbackUsed = true
                onStatus("LOG rejected by the HAL, falling back to normal recording without LOG")
                try {
                    s.setRepeatingRequest(build(withLog = false), captureCallback, handler)
                    startTapScansIfNeeded()
                } catch (e2: Exception) {
                    onStatus("Request rejected by the HAL: ${e2.message}")
                }
            } else {
                onStatus("Request rejected by the HAL: ${e.message}")
            }
        }
    }

    private fun applySettings(
        builder: CaptureRequest.Builder,
        withLog: Boolean = true,
        sessionOnly: Boolean = false
    ) {
        if (sessionOnly) {
            val sessionKeys = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            ) {
                try {
                    characteristics?.availableSessionKeys
                        ?.map { it.name }?.toSet() ?: emptySet()
                } catch (e: Exception) {
                    emptySet()
                }
            } else {
                emptySet()
            }
            if ("android.control.mode" in sessionKeys) {
                builder.set(
                    CaptureRequest.CONTROL_MODE,
                    CaptureRequest.CONTROL_MODE_AUTO
                )
            }
            if ("android.control.sceneMode" in sessionKeys) {
                builder.set(
                    CaptureRequest.CONTROL_SCENE_MODE,
                    CaptureRequest.CONTROL_SCENE_MODE_DISABLED
                )
            }
            // Stabilizer eksplisit di session hanya bila HAL
            // mendaftarkannya sebagai session key. Di repeating
            // request di bawah selalu ditulis eksplisit.
            if ("android.control.videoStabilizationMode" in sessionKeys) {
                builder.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    if (false) {
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    } else {
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                    }
                )
            }
            if ("android.lens.opticalStabilizationMode" in sessionKeys) {
                if (settings.stabilizerMode.oisOn) {
                    if (capabilities.oisPresent) {
                        builder.set(
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                            CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                        )
                    }
                } else {
                    builder.set(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                    )
                }
            }
            return
        }
        // Scene mode bisa menimpa stabilisasi dan 3A sekaligus menurut
        // spesifikasi Camera2. Template RECORD di sebagian HAL
        // membawa scene mode, jadi matikan eksplisit supaya pilihan
        // stabilizer dan manual di bawah benar-benar yang dipakai.
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(
            CaptureRequest.CONTROL_SCENE_MODE,
            CaptureRequest.CONTROL_SCENE_MODE_DISABLED
        )
        // Crop region tengah sensor exact rasio terpilih, zoom
        // ratio 1x eksplisit, dan distortion correction FAST bila
        // HAL membukanya. Tiga-tiganya satu kontrak geometri:
        // zoom 1x berarti FOV penuh lensa utama, crop region
        // memilih aspek di dalam FOV itu, dan mode distortion
        // bukan OFF membuat koordinat crop mengikuti active array
        // yang dipakai recordCropRegion. Tanpa ketegasan ini
        // default template/session HAL bisa memakai sistem
        // koordinat lain dan aspek stream jadi tidak konsisten
        // antara preview dan file.
        val cropRegion = recordCropRegion()
        if (cropRegion != null) {
            builder.set(CaptureRequest.SCALER_CROP_REGION, cropRegion)
            val text = cropRegion.toShortString()
            if (text != lastCropRegionText) {
                // Evidence for the next device test: every crop
                // change with its exact size and the locked zoom
                // ratio, so a breathing FOV can be proven or
                // ruled out from the log alone.
                DebugLog.log(
                    "Crop rect=" + text +
                        " size=" + cropRegion.width() + "x" +
                        cropRegion.height() +
                        " zoomRatio=1.0 currentZoom=" + currentZoom +
                        " mode=" + settings.stabilizerMode
                )
            }
            lastCropRegionText = text
            lastCropSizeText =
                cropRegion.width().toString() + "x" + cropRegion.height()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            characteristics?.availableCaptureRequestKeys
                ?.contains(CaptureRequest.CONTROL_ZOOM_RATIO) == true
        ) {
            // Zoom digital adalah crop region, ratio ditahan 1x
            // supaya tidak zoom ganda atau pindah lensa.
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            characteristics?.availableCaptureRequestKeys
                ?.contains(CaptureRequest.DISTORTION_CORRECTION_MODE) == true &&
            characteristics?.get(
                CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES
            )?.contains(
                CaptureRequest.DISTORTION_CORRECTION_MODE_FAST
            ) == true
        ) {
            builder.set(
                CaptureRequest.DISTORTION_CORRECTION_MODE,
                CaptureRequest.DISTORTION_CORRECTION_MODE_FAST
            )
        }
        // HAL EIS always OFF (Rust EIS runs in-app); OIS follows mode.
        builder.set(
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (false) {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            } else {
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
        )
        if (settings.stabilizerMode.oisOn) {
            if (capabilities.oisPresent) builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
        } else {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }

        builder.set(
            CaptureRequest.FLASH_MODE,
            if (settings.torchEnabled && capabilities.torchSupported) {
                CaptureRequest.FLASH_MODE_TORCH
            } else {
                CaptureRequest.FLASH_MODE_OFF
            }
        )
        // Sampel OIS resmi hanya requested bila HAL membuka kunci
        // request dan mode ON. Dump user tidak membuka kunci ini,
        // jadi di perangkat itu none tebakan vendor; sampel
        // yang HAL laporkan sendiri tetap dibaca sebagai bukti.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            CaptureRequest.STATISTICS_OIS_DATA_MODE_ON in
            capabilities.oisDataModes &&
            characteristics?.availableCaptureRequestKeys?.contains(
                CaptureRequest.STATISTICS_OIS_DATA_MODE
            ) == true
        ) {
            builder.set(
                CaptureRequest.STATISTICS_OIS_DATA_MODE,
                CaptureRequest.STATISTICS_OIS_DATA_MODE_ON
            )
        }

        // fps range target AE selalu requested, persis 1.3.7,
        // apa pun cabang exposure di bawah.
        chooseFpsRange(effectiveFps())?.let {
            builder.set(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it
            )
        }

        // ---- Fokus: satu sumber keputusan untuk semua request ----
        // applySettings adalah satu-satunya jalur builder
        // (repeating dan request tunggal precapture/trigger),
        // jadi repeating, sesi baru rekam/refresh,
        // animasi zoom, update ISO Auto, stabilizer, torch,
        // LOG, dan rasio semuanya menulis keputusan yang sama
        // dari FocusLockLogic. Trigger selalu IDLE di sini;
        // satu-satunya START adalah request tunggal scan tap
        // yang menimpa sesudah applySettings, dan CANCEL hanya
        // dari tap baru/manual/Reset pilihan user.
        builder.set(
            CaptureRequest.CONTROL_AF_TRIGGER,
            CaptureRequest.CONTROL_AF_TRIGGER_IDLE
        )
        val tapPointSet = settings.tapFocusEnabled &&
            settings.tapFocusU >= 0f && settings.tapFocusV >= 0f
        when {
            settings.landscapeFocus -> {
                // LANDSCAPE toggle: user-chosen scenery focus,
                // AF OFF at infinity in every request until the
                // user turns it off, taps, or moves the slider.
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_OFF
                )
                builder.set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    0f.also { lastRequestedFocusDiopters = it }
                )
            }
            settings.focusControl == FocusControl.MANUAL ||
                settings.focusLocked -> {
                // Slider manual selalu menulis AF OFF + jarak
                // exact, tidak digerbang deteksi manualFocus:
                // HAL yang memisah AF modes dan minimum focus
                // distance di logikal/fisik tidak boleh membuat
                // slider bergerak di layar tapi lensa diam.
                val decision = FocusRequestLogic.manualDecision(
                    focusLocked = settings.focusLocked,
                    sliderDiopters = settings.focusDiopters,
                    lockedDiopters = settings.lockedFocusDiopters,
                    reportedMax = capabilities.maxFocusDiopters
                )
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_OFF
                )
                builder.set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    (decision.distanceDiopters
                        ?: settings.focusDiopters)
                        .also { lastRequestedFocusDiopters = it }
                )
            }
            tapFocusActive() -> {
                val decision = FocusLockLogic.decide(
                    tapFocusState,
                    lockedFocusDiopters,
                    settings.focusDiopters,
                    capabilities.maxFocusDiopters,
                    armed = tapScanArmed
                )
                if (decision.afOff) {
                    // Terkunci keras: AF OFF + jarak exact yang
                    // sama di setiap request, tanpa region AF,
                    // tanpa trigger, sampai tap berikutnya.
                    builder.set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_OFF
                    )
                    builder.set(
                        CaptureRequest.LENS_FOCUS_DISTANCE,
                        (decision.distanceDiopters
                            ?: settings.focusDiopters)
                            .also { lastRequestedFocusDiopters = it }
                    )
                } else {
                    // Satu-satunya jendela scan tap ini.
                    builder.set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_AUTO
                    )
                    if (decision.includeAfRegion) {
                        tapRegion(
                            settings.tapFocusU,
                            settings.tapFocusV, 0.08f
                        )?.let {
                            builder.set(
                                CaptureRequest.CONTROL_AF_REGIONS,
                                arrayOf(it)
                            )
                        }
                    }
                }
            }
            lockedFocusDiopters != null -> {
                // Jarak manual sesudah Reset ditahan sama kerasnya.
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_OFF
                )
                builder.set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    lockedFocusDiopters!!.coerceIn(
                        0f,
                        FocusRequestLogic.effectiveMaxDiopters(
                            capabilities.maxFocusDiopters
                        )
                    ).also { lastRequestedFocusDiopters = it }
                )
            }
            else -> {
                // No autofocus: AF OFF, hold the manual distance.
                builder.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_OFF
                )
                builder.set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    settings.focusDiopters.coerceIn(
                        0f,
                        FocusRequestLogic.effectiveMaxDiopters(
                            capabilities.maxFocusDiopters
                        )
                    ).also { lastRequestedFocusDiopters = it }
                )
            }
        }
        // Region AE/AWB titik ketuk untuk exposure dan warna.
        // Saat SS terkunci region
        // AE tidak dipasang: ISO perangkat lunak yang metering
        // titik itu, shutter tidak disentuh.
        if (tapPointSet && settings.focusControl != FocusControl.MANUAL &&
            !settings.focusLocked
        ) {
            if (capabilities.aeMaxRegions > 0 &&
                !softwareAutoIsoActive() &&
                TapIsoRules.tapExposureAllowed(
                    settings.isoAuto, settings.isoLocked,
                    settings.shutterAuto, capabilities.manualSensor
                ) &&
                !tapExposureActive()
            ) {
                tapRegion(
                    settings.tapFocusU, settings.tapFocusV, 0.09f
                )?.let {
                    builder.set(
                        CaptureRequest.CONTROL_AE_REGIONS,
                        arrayOf(it)
                    )
                }
            }
            if (capabilities.awbMaxRegions > 0 &&
                (settings.wbAuto || settings.logActive)
            ) {
                tapRegion(
                    settings.tapFocusU, settings.tapFocusV, 0.09f
                )?.let {
                    builder.set(
                        CaptureRequest.CONTROL_AWB_REGIONS,
                        arrayOf(it)
                    )
                }
            }
        }
        // Deteksi wajah resmi HAL membantu AF kontinu menahan
        // subjek manusia. Mati saat tap aktif: titik ketuk user
        // adalah satu-satunya target, wajah atau area lain tidak
        // boleh menarik fokus dari titik itu. Mati juga saat
        // fokus manual mengunci lensa.
        if (false && !tapFocusActive() &&
            settings.focusControl != FocusControl.MANUAL && !settings.focusLocked &&
            capabilities.maxFaces > 0 &&
            characteristics?.availableCaptureRequestKeys?.contains(
                CaptureRequest.STATISTICS_FACE_DETECT_MODE
            ) == true
        ) {
            val faceMode = when {
                CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL in
                    capabilities.faceDetectModes ->
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
                CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE in
                    capabilities.faceDetectModes ->
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
                else -> null
            }
            if (faceMode != null) {
                builder.set(
                    CaptureRequest.STATISTICS_FACE_DETECT_MODE, faceMode
                )
            }
        }

        // Signature lock untuk reset bukti/pelanggaran sekali
        // per perubahan lock, bukan per refresh ISO Auto.
        val lockSignature = "${settings.shutterLocked}/" +
            "${settings.lockedExposureTimeNs}/${settings.isoLocked}/" +
            "${settings.lockedIso}/${settings.focusLocked}/" +
            "${settings.wbLocked}"
        if (lockSignature != lastShutterLockSignature) {
            lastShutterLockSignature = lockSignature
            lockProofFrames = 0
            shutterViolationNoted = false
            if (settings.isoAuto) {
                autoIsoValue = 0
                autoIsoController.reset(0)
                isoSettledLogged = false
            }
        }
        // ISO tap lock bangun/rearm bila user mengubah ISO,
        // shutter, rasio, LOG, atau EV. ISO manual/lock user
        // melepas tap lock sepenuhnya dan tidak diubah tap.
        // Signature persis 1.3.7 (tanpa nilai ISO/lockedIso).
        val tapLockSignature = "${settings.isoAuto}/" +
            "${settings.isoLocked}/${settings.shutterAuto}/" +
            "${settings.shutterLocked}/" +
            "${settings.lockedExposureTimeNs}/" +
            "${settings.exposureTimeNs}/" +
            "${settings.aspectRatio}/${settings.logActive}/" +
            "${settings.exposureCompensationEv}"
        if (tapLockSignature != lastTapLockSignature) {
            val first = lastTapLockSignature.isEmpty()
            lastTapLockSignature = tapLockSignature
            if (!first && autoIsoController.tapLockActive) {
                if (softwareAutoIsoActive()) {
                    armIsoTapLock("exposure setting changed")
                } else {
                    releaseIsoTapLock()
                }
            }
        }
        if (isoDiagnosticActive && !isRecording) {
            // Diagnostik batas ISO asli: AE mati dan sensitivity
            // requested apa adanya di bawah 50 tanpa clamp aplikasi,
            // supaya CaptureResult membuktikan diterima atau
            // di-clamp HAL. Shutter tetap nilai yang dipilih saat
            // diagnostik dimulai. Ini sementara dan dipulihkan
            // finishIsoDiagnostic, bukan ISO extended.
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
            builder.set(
                CaptureRequest.SENSOR_SENSITIVITY,
                isoDiagnosticRequested
            )
            builder.set(
                CaptureRequest.SENSOR_EXPOSURE_TIME,
                isoDiagnosticExposureNs
            )
            builder.set(
                CaptureRequest.SENSOR_FRAME_DURATION,
                maxOf(
                    isoDiagnosticExposureNs,
                    1_000_000_000L / effectiveFps().coerceAtLeast(1)
                )
            )
        } else if (softwareAutoIsoActive() ||
            (!settings.isoAuto && !settings.shutterAuto &&
                capabilities.manualSensor)
        ) {
            // AE OFF hanya untuk software-ISO (shutter manual
            // + ISO Auto) atau dua-duanya manual, persis
            // 1.3.7. Nilai exact requested ke sensor.
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
            // Clamp ke rentang sensor terdeteksi. Default ISO 50
            // di HP dengan minimum lebih tinggi tidak boleh
            // requested mentah ke HAL sambil UI mengklaim 50.
            builder.set(
                CaptureRequest.SENSOR_SENSITIVITY,
                isoForManualRequest()
            )
            builder.set(
                CaptureRequest.SENSOR_EXPOSURE_TIME,
                ShutterMath.quantize(
                    if (settings.shutterLocked) {
                        settings.lockedExposureTimeNs
                    } else {
                        settings.exposureTimeNs
                    },
                    capabilities.exposureMinNs,
                    capabilities.exposureMaxNs
                )
            )
            builder.set(
                CaptureRequest.SENSOR_FRAME_DURATION,
                1_000_000_000L /
                    effectiveFps().coerceAtLeast(1)
            )
        } else {
            // Cabang AE ON persis 1.3.7: dua-duanya Auto, satu
            // manual + satu Auto, atau HAL tanpa manual
            // sensor. Komponen manual dikirim sebagai hint
            // (SENSOR_SENSITIVITY / SENSOR_EXPOSURE_TIME) yang
            // HAL boleh abaikan; itu trade-off yang kembali
            // di 1.3.12, terutama ISO manual + shutter Auto
            // tidak lagi exact.
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            if (capabilities.manualSensor &&
                settings.isoAuto != settings.shutterAuto
            ) {
                if (!settings.isoAuto) {
                    builder.set(
                        CaptureRequest.SENSOR_SENSITIVITY,
                        (if (settings.isoLocked) {
                            settings.lockedIso
                        } else {
                            settings.iso
                        }).coerceIn(
                            capabilities.isoMin,
                            capabilities.isoMax
                        )
                    )
                }
                if (!settings.shutterAuto) {
                    val exposureNs = ShutterMath.quantize(
                        if (settings.shutterLocked) {
                            settings.lockedExposureTimeNs
                        } else {
                            settings.exposureTimeNs
                        },
                        capabilities.exposureMinNs,
                        capabilities.exposureMaxNs
                    )
                    builder.set(
                        CaptureRequest.SENSOR_EXPOSURE_TIME,
                        exposureNs
                    )
                    builder.set(
                        CaptureRequest.SENSOR_FRAME_DURATION,
                        maxOf(
                            exposureNs,
                            1_000_000_000L /
                                effectiveFps().coerceAtLeast(1)
                        )
                    )
                }
            }
            // Kompensasi EV di AE auto.
            if (capabilities.aeCompensationStepEv > 0f) {
                val steps = (settings.exposureCompensationEv /
                    capabilities.aeCompensationStepEv).roundToInt().coerceIn(
                    capabilities.aeCompensationMin,
                    capabilities.aeCompensationMax
                )
                builder.set(
                    CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps
                )
            }
            // Tap exposure: region AE persis di titik tap,
            // sesudah konvergen AE dikunci selama marker aktif.
            if (tapExposureActive()) {
                tapRegion(settings.tapExposureU, settings.tapExposureV)?.let {
                    builder.set(
                        CaptureRequest.CONTROL_AE_REGIONS,
                        arrayOf(it)
                    )
                }
                builder.set(
                    CaptureRequest.CONTROL_AE_LOCK,
                    tapExposureLockApplied
                )
            }
        }

        // White balance dan LOG terbatas berbagi jalur koreksi warna.
        // LOG toggle sendiri di bar mode, cabang ini jalan saat
        // chip LOG aktif.
        //
        // Akar bug LOG terasa tidak aktif: dulu AWB dibiarkan AUTO saat
        // LOG menyala. Spesifikasi Camera2: matriks TRANSFORM_MATRIX hanya
        // dipakai bila AWB OFF, jadi HAL mengabaikan matriks flat dan
        // preview maupun file tidak berubah sama sekali. Sekarang LOG
        // menyala berarti AWB OFF, gains memakai hasil AWB auto terakhir
        // (atau gains Kelvin bila WB manual), dan matriks desaturasi
        // dikomposisikan di atas transform AWB terakhir, bukan mengganti
        // konversi warna sensor begitu saja.
        //
        // Jujur: ini bukan LOG asli dan bukan 10-bit. Detail highlight
        // yang sudah terpotong pipeline tidak kembali. Jalur penuh
        fun applyFlatTonemap(flat: Boolean) {
            val curve = if (flat) flatTonemapCurve() else null
            logCurveRequested = curve != null
            if (curve != null) {
                builder.set(
                    CaptureRequest.TONEMAP_MODE,
                    CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE
                )
                builder.set(CaptureRequest.TONEMAP_CURVE, curve)
            } else {
                builder.set(
                    CaptureRequest.TONEMAP_MODE,
                    CaptureRequest.TONEMAP_MODE_FAST
                )
            }
        }
        if (settings.wbLocked && settings.wbLockFromAuto) {
            if (frozenWbGains == null) { frozenWbGains = lastAwbGains; frozenWbTransform = lastAwbTransform }
        } else { frozenWbGains = null; frozenWbTransform = null }
        val logSupported = capabilities.tonemapMaxCurvePoints >= 5
        // Toggle LOG use the same curve di preview dan file.
        val logActive = withLog && logSupported && settings.logActive
        if (logActive && (settings.wbAuto ||
                !capabilities.manualWhiteBalance)
        ) {
            // Pendekatan aman terbukti netral: jangan sentuh gains
            // dan matriks koreksi warna sama sekali. Bukti perangkat
            // nyata menunjukkan jalur itu membuat preview ungu di
            // HAL ini walau pasangan AWB utuh. AWB auto HAL menjaga
            // warna netral, kurva tonemap flat mengangkat shadow
            // dan menekan highlight untuk grading. Request yang
            // sama untuk preview dan stream jembatan GPU rekaman,
            // file menerima frame flat yang sama lewat jembatan.
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CaptureRequest.COLOR_CORRECTION_MODE_FAST
            )
            val curve = flatTonemapCurve()
            logCurveRequested = curve != null
            if (curve != null) {
                builder.set(
                    CaptureRequest.TONEMAP_MODE,
                    CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE
                )
                builder.set(CaptureRequest.TONEMAP_CURVE, curve)
            } else {
                builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
            }
        } else if ((settings.wbAuto && !(settings.wbLocked && settings.wbLockFromAuto)) || !capabilities.manualWhiteBalance) {
            logCurveRequested = false
            wbManualWaitingNoted = false
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CaptureRequest.COLOR_CORRECTION_MODE_FAST
            )
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_FAST)
        } else if (lastAwbGains == null || lastAwbTransform == null) {
            // WB manual dipilih sebelum ada pasangan AWB konvergen.
            // Jangan pasang gains tebakan tanpa transform pasangannya,
            // itu jalur ungu yang sama dengan bug LOG dulu. Jalur
            // netral: AWB auto dulu sampai pasangan konvergen pertama
            // tersimpan, captureCallback lalu menerapkan WB manual
            // ini. Statusnya dikatakan sekali, jujur.
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CaptureRequest.COLOR_CORRECTION_MODE_FAST
            )
            applyFlatTonemap(logActive)
            if (!wbManualWaitingNoted) {
                wbManualWaitingNoted = true
                onStatus("Manual WB waiting for AWB to converge, auto for now")
            }
        } else {
            wbManualWaitingNoted = false
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
            )
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, if (settings.wbLocked && settings.wbLockFromAuto) (frozenWbGains ?: manualWbGains()) else manualWbGains())
            // Transform pasangan gains wajib ikut dipasang. Tanpa
            // itu gains berdiri sendiri di atas matriks identitas dan
            // warna jadi ungu, akar yang sama dengan bug LOG.
            // Pasangan AWB konvergen terakhir adalah transform sensor
            // perangkat ini yang sebenarnya.
            val transform = if (settings.wbLocked && settings.wbLockFromAuto) (frozenWbTransform ?: lastAwbTransform) else lastAwbTransform
            if (transform == null) {
                builder.set(
                    CaptureRequest.CONTROL_AWB_MODE,
                    CaptureRequest.CONTROL_AWB_MODE_AUTO
                )
                return
            }
            builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, transform)
            applyFlatTonemap(logActive)
        }
    }


    /**
     * Persegi metering dari titik tap ternormalisasi di dalam garis
     * rasio. Frame preview portrait, sensor kanonis landscape, jadi
     * sumbu diputar mengikuti orientasi sensor. Titik dipetakan ke
     * sub-persegi rekam di tengah crop region, bukan ke seluruh
     * sensor, supaya yang diketuk di dalam garis adalah yang
     * dimetering. Ukuran region 14 persen sisi crop, bobot penuh.
     */
    private fun tapRegion(
        u: Float, v: Float, halfFraction: Float = 0.07f
    ): MeteringRectangle? {
        if (u < 0f || v < 0f) return null
        val crop = recordCropRegion()
            ?: capabilities.activeArraySize ?: return null
        // Sub-persegi rekam di tengah crop, aspek encoder aktual.
        val recordAspect = effectiveVideoSize().width.toDouble() /
            effectiveVideoSize().height
        val cropAspect = crop.width().toDouble() / crop.height()
        val recW: Int
        val recH: Int
        if (recordAspect > cropAspect) {
            recW = crop.width()
            recH = (crop.width() / recordAspect).roundToInt()
        } else {
            recH = crop.height()
            recW = (crop.height() * recordAspect).roundToInt()
        }
        val recLeft = crop.left + (crop.width() - recW) / 2
        val recTop = crop.top + (crop.height() - recH) / 2
        val uu = u.coerceIn(0f, 1f)
        val vv = v.coerceIn(0f, 1f)
        // Display portrait ke koordinat sensor. SENSOR_ORIENTATION
        // adalah sudut searah jarum jam output sensor harus diputar
        // supaya tegak di layar portrait. Orientasi 90 kamera
        // belakang umum: output diputar 90 searah jarum jam, jadi
        // atas layar berasal dari kiri sensor dan kanan layar dari
        // atas sensor. Inversnya su = vv, sv = 1 - uu. Kode lama
        // memakai kebalikannya (pemetaan 270 untuk sensor 90),
        // jadi region AF/AE mendarat di titik cermin dari jari dan
        // fokus terasa ngaco walau marker terlihat benar.
        val (su, sv) = when (capabilities.sensorOrientation) {
            90 -> vv to (1f - uu)
            270 -> (1f - vv) to uu
            180 -> (1f - uu) to (1f - vv)
            else -> uu to vv
        }
        val cx = recLeft + (su * recW).roundToInt()
        val cy = recTop + (sv * recH).roundToInt()
        // Lantai ukuran region terhadap active array: di zoom
        // 3x/5x kotak tap tidak menyusut jadi terlalu kecil
        // untuk HAL mengunci (regresi 1.0), tetap di titik
        // ketuk dan tidak jadi area luas.
        val active = capabilities.activeArraySize
        val halfW = TapFocusLogic.regionHalfSize(
            recW, active?.width() ?: recW, halfFraction
        )
        val halfH = TapFocusLogic.regionHalfSize(
            recH, active?.height() ?: recH, halfFraction
        )
        val rect = Rect(
            (cx - halfW).coerceAtLeast(crop.left),
            (cy - halfH).coerceAtLeast(crop.top),
            (cx + halfW).coerceAtMost(crop.right),
            (cy + halfH).coerceAtMost(crop.bottom)
        )
        if (rect.width() <= 0 || rect.height() <= 0) return null
        return MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX)
    }

    /** Amplitudo audio maksimum sejak panggilan terakhir, untuk meter dock. */
    fun maxAmplitude(): Int = try {
        recorder?.maxAmplitude ?: 0
    } catch (e: Exception) {
        0
    }

    /**
     * Encoder perangkat benar mendukung codec, ukuran, dan fps ini.
     * Dicek dari MediaCodecList, bukan ditebak dari nama perangkat.
     */
    fun codecSupported(choice: VideoCodecChoice): Boolean {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            list.codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any {
                    it.equals(choice.mime, ignoreCase = true)
                } && try {
                    val caps = info.getCapabilitiesForType(choice.mime)
                    val video = caps.videoCapabilities
                    video != null && video.areSizeAndRateSupported(
                        effectiveVideoSize().width,
                        effectiveVideoSize().height,
                        effectiveFps().toDouble()
                    )
                } catch (e: Exception) {
                    false
                }
            }
        } catch (e: Exception) {
            choice == VideoCodecChoice.H264
        }
    }

    /** Rentang bitrate encoder terpilih, null bila tidak terbaca. */
    private fun encoderBitrateRange(choice: VideoCodecChoice): Range<Int>? {
        if (bitrateRangeCache.containsKey(choice)) {
            return bitrateRangeCache[choice]
        }
        val result = try {
            // Never clamp to the first encoder in the list:
            // that can be a software encoder with a low
            // bitrate ceiling while the hardware encoder
            // that actually records accepts far more (a
            // 75 Mbps request producing a ~1.8 Mbps file is
            // exactly that shape). Prefer hardware encoders
            // that support the selected size/fps, then the
            // widest range among them.
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            val candidates = list.codecInfos.mapNotNull { info ->
                if (!info.isEncoder) return@mapNotNull null
                if (info.supportedTypes.none {
                        it.equals(choice.mime, ignoreCase = true)
                    }
                ) return@mapNotNull null
                try {
                    val video = info.getCapabilitiesForType(
                        choice.mime
                    ).videoCapabilities
                        ?: return@mapNotNull null
                    val range = video.bitrateRange
                        ?: return@mapNotNull null
                    val hardware =
                        Build.VERSION.SDK_INT < 29 ||
                            info.isHardwareAccelerated
                    val sizeRate = try {
                        video.areSizeAndRateSupported(
                            effectiveVideoSize().width,
                            effectiveVideoSize().height,
                            effectiveFps().toDouble()
                        )
                    } catch (e: Exception) {
                        false
                    }
                    Triple(hardware, sizeRate, range)
                } catch (e: Exception) {
                    null
                }
            }
            val preferred = candidates.filter {
                it.first && it.second
            }.ifEmpty {
                candidates.filter { it.first }
            }.ifEmpty { candidates }
            preferred.maxByOrNull { it.third.upper }?.third
                .also { range ->
                    DebugLog.log(
                        "Encoder bitrate range ${choice.label}: " +
                            "$range from ${candidates.size} " +
                            "encoders"
                    )
                }
        } catch (e: Exception) {
            null
        }
        bitrateRangeCache[choice] = result
        return result
    }

    /**
     * Bitrate efektif bps: pilihan user Mbps bila diisi, auto dari
     * resolusi bila 0, selalu di-clamp ke rentang encoder supaya
     * prepare tidak gagal hanya karena angka di luar rentang.
     */
    fun effectiveBitrateBps(choice: VideoCodecChoice = settings.videoCodec): Int =
        effectiveBitrateBpsFor(effectiveVideoSize(), choice)

    /** Bitrate untuk ukuran encode tertentu. */
    fun effectiveBitrateBpsFor(
        size: Size,
        choice: VideoCodecChoice = settings.videoCodec
    ): Int {
        val wanted = if (settings.videoBitrateMbps > 0) {
            settings.videoBitrateMbps * 1_000_000
        } else {
            bitRateFor(size)
        }
        val range = encoderBitrateRange(choice) ?: return wanted
        return wanted.coerceIn(range.lower, range.upper)
    }

    private fun freeStorageBytes(): Long = try {
        StatFs(
            (context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
                ?: context.getExternalFilesDir(null) ?: context.filesDir).path
        ).availableBytes
    } catch (e: Exception) {
        Long.MAX_VALUE
    }

    private fun chooseFpsRange(target: Int): Range<Int>? {
        // Range dari gabungan logikal dan main physical terpilih yang
        // dideteksi CameraCapabilities. Karakteristik logikal saja
        // hanya cadangan bila deteksi tidak membawa range sama sekali.
        val ranges = capabilities.fpsRanges.ifEmpty {
            characteristics
                ?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList() ?: emptyList()
        }
        if (ranges.isEmpty()) return null
        // Range tersempit yang memuat target: [24,24] menang atas
        // [15,30] supaya AE auto tidak bebas lari dari 24 fps.
        return ranges.filter { it.lower <= target && target <= it.upper }
            .minByOrNull { it.upper - it.lower }
            ?: ranges.minByOrNull { kotlin.math.abs(it.upper - target) }
    }

    /** Aproksimasi gains RGGB dari suhu warna. Cukup untuk scaffold, kalibrasi di perangkat. */
    private fun gainsForKelvin(kelvin: Int): RggbChannelVector {
        val t = (kelvin.coerceIn(2500, 8000) - 2500) / 5500f // 0 hangat, 1 dingin
        val r = 1.6f - 0.7f * t
        val b = 0.7f + 0.9f * t
        return RggbChannelVector(r, 1f, 1f, b)
    }

    /**
     * Gains WB manual yang aman dipasangkan dengan transform AWB
     * terakhir: gains AWB digeser relatif terhadap titik siang
     * 5500K, bukan diganti tebakan absolut. Di 5500K hasilnya
     * persis gains AWB, jadi netral; lebih hangat menaikkan merah
     * relatif biru, lebih dingin sebaliknya. Tanpa pasangan AWB
     * konvergen fungsi ini tidak dipanggil, applySettings berjalan
     * AWB auto netral dulu; penjaga di bawah tetap netral, bukan
     * tebakan Kelvin, kalau suatu saat terpanggil.
     */
    private fun manualWbGains(): RggbChannelVector {
        val base = lastAwbGains ?: return RggbChannelVector(1f, 1f, 1f, 1f)
        val target = gainsForKelvin(if (settings.wbLocked) settings.lockedWbKelvin else settings.wbKelvin)
        val daylight = gainsForKelvin(5500)
        // Gains koreksi berlawanan arah dengan warna cahaya:
        // preset hangat (Kelvin rendah) berarti kamera mengoreksi
        // dengan menaikkan biru dan menurunkan merah relatif
        // titik siang, preset teduh sebaliknya. Rasio dibalik
        // dari tebakan absolut lama yang membuat Tungsten makin
        // hangat dan slider Kelvin tinggi makin biru.
        fun scale(v: Float, t: Float, d: Float) =
            (v * d / t).coerceIn(0.25f, 8f)
        return RggbChannelVector(
            scale(base.red, target.red, daylight.red),
            base.greenEven,
            base.greenOdd,
            scale(base.blue, target.blue, daylight.blue)
        )
    }

    /**
     * Matriks flat = desaturasi dikomposisikan di atas transform AWB
     * terakhir: hasil = D x T. Elemen desaturasi dihitung Rust core,
     * fallback Kotlin identik. Tanpa transform terakhir, D dipakai
     * langsung.
     */
    private fun flatMatrix(saturation: Float): ColorSpaceTransform {
        val d = FloatArray(9) { RustCore.flatMatrixElement(saturation, it) }
        // Transform beku pasangan gains LOG, bukan transform AWB
        // terbaru yang bisa sudah bergeser dari gains-nya.
        val t = frozenLogTransform
        val m = FloatArray(9)
        for (row in 0..2) for (col in 0..2) {
            var sum = 0f
            for (k in 0..2) {
                val tVal = t?.getElement(k, col)?.toFloat()
                    ?: if (k == col) 1f else 0f
                sum += d[row * 3 + k] * tVal
            }
            m[row * 3 + col] = sum
        }
        val flat = IntArray(18)
        for (i in 0..8) {
            flat[i * 2] = (m[i] * 10000).roundToInt()
            flat[i * 2 + 1] = 10000
        }
        return ColorSpaceTransform(flat)
    }

    /**
     * Kurva mendekati S-Log3 memakai formula transfer publik Sony:
     * hitam 95/1023, abu tengah linear 18% di 420/1023, putih 90%
     * sekitar 598/1023. Ini bukan S-Log3 asli dan bukan S-Gamut:
     * warna tetap jalur AWB perangkat, file tetap 8-bit, dan
     * domain tonemap Camera2 berhenti di saturasi ternormalisasi
     * 1,0 sehingga highlight terpotong sekitar 0,596, tanpa
     * headroom reflektansi di atas 100% seperti kamera Sony.
     *
     * Titik kontrol non-uniform mengikuti stop di sekitar toe dan
     * abu tengah. HAL menginterpolasi linear antar titik, jadi
     * titik uniform lama meleset besar di shadow. Sampai 25 titik
     * geometris dipakai bila HAL mendukung. Kurva yang
     * sama dipakai request preview dan stream jembatan GPU
     * rekaman 1.0, jadi preview dan file menerima frame yang
     * sama persis. Null bila HAL tidak membuka titik kurva cukup.
     */
    private fun flatTonemapCurve(): TonemapCurve? {
        val maxPoints = capabilities.tonemapMaxCurvePoints
        // Audit 1.0: set 2 titik lama galat interpolasinya
        // sampai 0,23 (kurva nyaris garis lurus, bukan S-Log3-like)
        // dan set 5 titik lama 0,033. Di bawah 5 titik LOG
        // dinyatakan tidak didukung daripada diklaim. Set kecil
        // di bawah dipilih meminimalkan galat interpolasi linear
        // HAL, dan HAL yang membuka banyak titik kini dipakai
        // sampai 25 titik geometris (galat sekitar 0,0006),
        // bukan berhenti di 13 titik (galat sekitar 0,005).
        val xs: DoubleArray = when {
            maxPoints >= 17 -> {
                val n = minOf(maxPoints, 25)
                val geoCount = n - 2
                DoubleArray(n) { i ->
                    when (i) {
                        0 -> 0.0
                        1 -> 0.005625
                        else -> 0.01125 * Math.pow(
                            1.0 / 0.01125,
                            (i - 2).toDouble() / (geoCount - 1)
                        )
                    }
                }
            }
            maxPoints >= 13 -> doubleArrayOf(
                0.0, 0.005625, 0.01125, 0.0225, 0.045, 0.09,
                0.135, 0.18, 0.27, 0.36, 0.54, 0.72, 1.0
            )
            maxPoints >= 9 -> doubleArrayOf(
                0.0, 0.01125, 0.0225, 0.045, 0.09, 0.18, 0.36,
                0.54, 1.0
            )
            maxPoints >= 7 -> doubleArrayOf(
                0.0, 0.005625, 0.0225, 0.0675, 0.18, 0.45, 1.0
            )
            maxPoints >= 5 -> doubleArrayOf(
                0.0, 0.0225, 0.09, 0.27, 1.0
            )
            else -> return null
        }
        val points = FloatArray(xs.size * 2)
        // 1.3.16: idle preview tonemap follows the selected
        // preset curve (audit: it was always S-Log3-like, so
        // switching log changed nothing on screen). S-Log
        // keeps the exact legacy Rust curve; other presets
        // use their published ColorPipeline curve, the same
        // definition the Bayer file path applies. Gamut is
        // not applied here: HAL preview AWB auto ignores a
        // colour matrix, gamut applies while recording.
        val curve = settings.logTransferCurve
        for (i in xs.indices) {
            points[i * 2] = xs[i].toFloat()
            points[i * 2 + 1] = if (
                curve == LogTransferCurve.SLOG3
            ) {
                RustCore.slog3LikeCurve(xs[i])
            } else {
                IdlePreviewCurve.encode(curve, xs[i])
            }.toFloat().coerceIn(0f, 1f)
        }
        return try {
            TonemapCurve(points, points.copyOf(), points.copyOf())
        } catch (e: Exception) {
            null
        }
    }

    // Recordings go to shared storage Movies/Aether through
    // MediaStore, visible in the gallery, no broad storage
    // permission. Existing videos are not moved.
    /**
     * @return true kalau permintaan rekam diterima dan sesi sedang
     * dibuat. Visual tombol mengikuti onRecordingStateChanged, karena
     * sesi bisa gagal sesudah fungsi ini kembali.
     */

    /**
     * RAW video: RAW_SENSOR stream to a DNG sequence. Only
     * where the HAL exposes RAW; otherwise an honest refusal,
     * never a renamed video file. Full sensor readout, no
     * crop, no EIS crop, manual settings still apply.
     */
    private fun startRawRecording(
        orientationDegrees: Int
    ): Boolean {
        val device = camera ?: run {
            onStatus("Camera is not ready. Wait for the preview, then press record again")
            return false
        }
        val preview = previewSurface() ?: run {
            onStatus("Preview is not ready. Wait a moment, then press record again")
            return false
        }
        if (isRecording || recorder != null) {
            onStatus("Previous recording or finalization is not complete")
            return false
        }
        if (!capabilities.dngRawSupported) {
            onStatus(
                "RAW video is not exposed by this device HAL " +
                    "(no RAW_SENSOR stream)"
            )
            notifyRecordingState(false)
            return false
        }
        if (freeStorageBytes() < 1024L * 1024L * 1024L) {
            onStatus(
                "RAW video needs at least 1 GB free storage, " +
                    "recording not started"
            )
            return false
        }
        val sizePair = RawVideoMath.chooseRawVideoSize(
            capabilities.rawSensorSizes.map { it.width to it.height }
        ) ?: run {
            onStatus("RAW video size not exposed by this device HAL")
            return false
        }
        val chars = (if (physicalPinFailed) null
            else physicalCharacteristics) ?: characteristics
            ?: run {
                onStatus("Camera characteristics unavailable")
                return false
            }
        val raw = RawVideoRecorder(
            context, chars,
            Size(sizePair.first, sizePair.second),
            PhotoFormatLogic.dngExifOrientation(
                PhotoSizeMath.jpegOrientation(
                    capabilities.sensorOrientation,
                    orientationDegrees
                )
            ),
            freeStorageMb = {
                freeStorageBytes() / (1024L * 1024L)
            },
            onStatus = onStatus,
            onLog = { DebugLog.log(it) }
        )
        rawRecorder = raw
        rawRecording = true
        val gen = generation
        val started = createSession(
            device,
            listOf(preview, raw.surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (stopped || gen != generation) {
                        if (rawRecorder === raw) {
                            rawRecording = false
                            rawRecorder = null
                            notifyRecordingState(false)
                        }
                        return
                    }
                    session = s
                    activeSessionSurfaces =
                        listOf(preview, raw.surface)
                    raw.start()
                    isRecording = true
                    recordingStartedAtMs =
                        SystemClock.elapsedRealtime()
                    applyRepeatingRequest(
                        listOf(preview, raw.surface)
                    )
                    notifyRecordingState(true)
                    onStatus(
                        "RAW video recording " +
                            "${sizePair.first}x${sizePair.second} " +
                            "DNG sequence, no audio, frame rate " +
                            "is whatever storage sustains"
                    )
                }
                override fun onConfigureFailed(
                    s: CameraCaptureSession
                ) {
                    if (rawRecorder !== raw) return
                    rawRecording = false
                    rawRecorder = null
                    isRecording = false
                    onStatus(
                        "RAW stream rejected by the HAL in " +
                            "combination with preview; RAW video " +
                            "cannot run on this device"
                    )
                    notifyRecordingState(false)
                    if (!stopped) startPreview()
                }
            },
            recordSurface = raw.surface
        )
        if (!started) {
            rawRecording = false
            rawRecorder = null
            if (!stopped) startPreview()
            return false
        }
        return true
    }

    /**
     * 10-bit LOG: HLG10 stream from the HAL into an HEVC
     * Main10 encoder (TenBitRecorder). Every chain link was
     * probed before this is called; a session rejection here
     * is reported as a HAL limit, not hidden.
     */
    @SuppressLint("ThreadConstraint")
    private fun startTenBitRecording(
        orientationDegrees: Int
    ): Boolean {
        val device = camera ?: run {
            onStatus("Camera is not ready. Wait for the preview, then press record again")
            return false
        }
        val preview = previewSurface() ?: run {
            onStatus("Preview is not ready. Wait a moment, then press record again")
            return false
        }
        if (isRecording || recorder != null) {
            onStatus("Previous recording or finalization is not complete")
            return false
        }
        if (freeStorageBytes() < 256L * 1024L * 1024L) {
            onStatus("Storage nearly full, recording not started")
            return false
        }
        val name = "AETHER_LOG10_" + SimpleDateFormat(
            "yyyyMMdd_HHmmss", Locale.US
        ).format(Date()) + ".mp4"
        val hasAudio = context.checkSelfPermission(
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val pfd: ParcelFileDescriptor
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        RecordingPath.RELATIVE_PATH
                    )
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    values
                ) ?: throw IllegalStateException(
                    "MediaStore rejected the new file"
                )
                pendingUri = uri
                pfd = context.contentResolver
                    .openFileDescriptor(uri, "w")
                    ?: throw IllegalStateException(
                        "Cannot open the gallery file"
                    )
                pendingPfd = pfd
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_MOVIES
                    ), RecordingPath.FOLDER_NAME
                )
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, name)
                pendingFile = file
                pfd = ParcelFileDescriptor.open(
                    file,
                    ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE or
                        ParcelFileDescriptor.MODE_READ_WRITE
                )
                pendingPfd = pfd
            }
        } catch (e: Exception) {
            onStatus("LOG 10-bit file creation failed: ${e.message}")
            cleanupPendingRecording(deletePending = true)
            return false
        }
        val tenBit = TenBitRecorder(
            onError = { message ->
                onStatus(message)
                postToCameraOrRun {
                    if (tenBitRecording) {
                        // Error before any frame reached the
                        // file: fall back instead of ending
                        // with no recording at all.
                        if ((tenBitRecorder?.framesWritten ?: 0L) == 0L) {
                            abortProAndFallback(false, message)
                        } else {
                            stopRecording()
                        }
                    }
                }
            },
            onLog = { DebugLog.log(it) }
        )
        val encoderSurface = tenBit.prepare(
            effectiveVideoSize().width,
            effectiveVideoSize().height,
            effectiveFps(),
            effectiveBitrateBps(VideoCodecChoice.HEVC),
            orientationDegrees, hasAudio, pfd
        ) ?: run {
            cleanupPendingRecording(deletePending = true)
            return false
        }
        tenBitRecorder = tenBit
        tenBitRecording = true
        val gen = generation
        val started = createSession(
            device,
            listOf(preview, encoderSurface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (stopped || gen != generation) {
                        if (tenBitRecorder === tenBit) {
                            tenBitRecording = false
                            tenBitRecorder = null
                            cleanupPendingRecording(
                                deletePending = true
                            )
                            notifyRecordingState(false)
                        }
                        return
                    }
                    session = s
                    activeSessionSurfaces =
                        listOf(preview, encoderSurface)
                    activeCodec = VideoCodecChoice.HEVC
                    tenBit.start()
                    isRecording = true
                    recordingStartedAtMs =
                        SystemClock.elapsedRealtime()
                    applyRepeatingRequest(
                        listOf(preview, encoderSurface)
                    )
                    notifyRecordingState(true)
                    onStatus(
                        "Recording LOG 10-bit HLG10 " +
                            "${effectiveVideoSize().width}x" +
                            "${effectiveVideoSize().height} " +
                            "${effectiveFps()} fps HEVC Main10"
                    )
                }
                override fun onConfigureFailed(
                    s: CameraCaptureSession
                ) {
                    if (tenBitRecorder !== tenBit) return
                    tenBitRecording = false
                    tenBitRecorder = null
                    isRecording = false
                    try { s.close() } catch (e: Exception) { }
                    cleanupPendingRecording(deletePending = true)
                    if (stopped) {
                        // Pause during starting: resolve the
                        // starting state instead of leaving
                        // recordStarting stuck for next start.
                        recordStarting = false
                        notifyRecordingState(false)
                    } else {
                        val ok = startLegacyRecording(
                            recordOrientationDegrees,
                            "HAL rejected the HLG10 stream " +
                                "with preview; LOG 10-bit " +
                                "cannot run in this " +
                                "combination."
                        )
                        if (!ok) {
                            recordStarting = false
                            notifyRecordingState(false)
                            startPreview()
                        }
                    }
                }
            },
            recordSurface = encoderSurface,
            hlg10RecordSurface = true
        )
        if (!started) {
            tenBitRecording = false
            tenBitRecorder = null
            cleanupPendingRecording(deletePending = true)
            if (!stopped) startPreview()
            return false
        }
        return true
    }


    /**
     * Bayer Direct Log: RAW_SENSOR Bayer stream demosaiced on
     * GPU, chosen gamut and transfer curve, P010 into HEVC
     * Main10. This is the MotionCam-class pipeline; the HLG10
     * HAL path below is only the fallback when RAW is not
     * exposed, and it is labelled as such.
     */
    @SuppressLint("ThreadConstraint")
    private fun startBayerRecording(
        orientationDegrees: Int
    ): Boolean {
        val device = camera ?: return false
        val preview = previewSurface() ?: return false
        if (isRecording || recorder != null) return false
        if (!capabilities.dngRawSupported) return false
        val sizePair = RawVideoMath.chooseRawVideoSize(
            capabilities.rawSensorSizes.map { it.width to it.height }
        ) ?: return false
        val chars = (if (physicalPinFailed) null
            else physicalCharacteristics) ?: characteristics
            ?: return false
        val outPair = BayerPipelineMath.outputSizeFor(
            sizePair.first, sizePair.second,
            maxOf(effectiveVideoSize().width,
                effectiveVideoSize().height)
        )
        val recordFps = effectiveFps()
        val name = "AETHER_DIRECTLOG_" + SimpleDateFormat(
            "yyyyMMdd_HHmmss", Locale.US
        ).format(Date()) + ".mp4"
        val hasAudio = context.checkSelfPermission(
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val pfd: ParcelFileDescriptor
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE,
                        "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH,
                        RecordingPath.RELATIVE_PATH)
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
                ) ?: throw IllegalStateException(
                    "MediaStore rejected the new file")
                pendingUri = uri
                pfd = context.contentResolver
                    .openFileDescriptor(uri, "w")
                    ?: throw IllegalStateException(
                        "Cannot open the gallery file")
                pendingPfd = pfd
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_MOVIES),
                    RecordingPath.FOLDER_NAME)
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, name)
                pendingFile = file
                pfd = ParcelFileDescriptor.open(file,
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE or
                    ParcelFileDescriptor.MODE_READ_WRITE)
                pendingPfd = pfd
            }
        } catch (e: Exception) {
            onStatus("Direct Log file creation failed: ${e.message}")
            cleanupPendingRecording(deletePending = true)
            return false
        }
        val bayer = BayerLogRecorder(
            chars,
            Size(sizePair.first, sizePair.second),
            Size(outPair.first, outPair.second),
            recordFps,
            effectiveBitrateBps(VideoCodecChoice.HEVC),
            preview,
            settings.logGamut,
            settings.logTransferCurve,
            cropProvider = {
                BayerCropMath.cropRect(
                    sizePair.first, sizePair.second,
                    currentZoom,
                    settings.stabilizerMode.rustEisOn,
                    settings.rustEisStrength,
                    RustCore.eisCorrectionX,
                    RustCore.eisCorrectionY
                )
            },
            previewLut = if (settings.previewLut)
                LutCube.load(context, settings.logPreset)
            else null,
            freeStorageMb = {
                freeStorageBytes() / (1024L * 1024L)
            },
            onStatus = onStatus,
            onLog = { DebugLog.log(it) },
            onError = { message ->
                onStatus(message)
                postToCameraOrRun {
                    if (bayerRecording) {
                        if ((bayerRecorder?.framesWritten?.get()
                                ?: 0L) == 0L
                        ) {
                            abortProAndFallback(true, message)
                        } else {
                            stopRecording()
                        }
                    }
                }
            }
        )
        if (!bayer.prepare(orientationDegrees, hasAudio, pfd)) {
            cleanupPendingRecording(deletePending = true)
            return false
        }
        bayerRecorder = bayer
        bayerRecording = true
        val gen = generation
        // RAW-only session. The preview surface is NOT a camera
        // target here: BayerGpuProcessor renders the preview
        // from the Bayer stream itself. Asking the HAL for a
        // preview stream plus full-sensor RAW at once is a
        // combination many HALs reject at configure time,
        // which is how record used to fail with nothing saved.
        val started = createSession(
            device,
            listOf(bayer.surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (stopped || gen != generation) {
                        if (bayerRecorder === bayer) {
                            bayerRecording = false
                            bayerRecorder = null
                            cleanupPendingRecording(
                                deletePending = true
                            )
                            notifyRecordingState(false)
                        }
                        return
                    }
                    session = s
                    activeSessionSurfaces =
                        listOf(bayer.surface)
                    activeCodec = settings.videoCodec
                    bayer.start()
                    isRecording = true
                    recordingStartedAtMs =
                        SystemClock.elapsedRealtime()
                    applyRepeatingRequest(
                        listOf(bayer.surface))
                    notifyRecordingState(true)
                    onStatus(
                        "Recording DIRECT LOG VIDEO Bayer " +
                        "${outPair.first}x${outPair.second} " +
                        "HEVC 10-bit " +
                        "${settings.logGamut.label} " +
                        settings.logTransferCurve.label +
                        (if (settings.logTransferCurve.exact &&
                            settings.logGamut.exact) ""
                        else " (approx curve/gamut)") +
                        " zoom=" + currentZoom + "x" +
                        (if (settings.stabilizerMode.rustEisOn)
                            " " + settings.stabilizerMode.label
                        else "") +
                        if (settings.previewLut)
                            " LUT preview"
                        else "")
                }
                override fun onConfigureFailed(
                    s: CameraCaptureSession
                ) {
                    if (bayerRecorder !== bayer) return
                    bayerRecording = false
                    bayerRecorder = null
                    isRecording = false
                    try { s.close() } catch (e: Exception) { }
                    cleanupPendingRecording(deletePending = true)
                    if (stopped) {
                        recordStarting = false
                        notifyRecordingState(false)
                    } else {
                        val ok = startDirectLogFallback(
                            "HAL rejected the RAW Bayer " +
                                "stream; Bayer Direct Log " +
                                "cannot run on this device."
                        )
                        if (!ok) {
                            recordStarting = false
                            notifyRecordingState(false)
                            startPreview()
                        }
                    }
                }
            },
            recordSurface = bayer.surface
        )
        if (!started) {
            bayerRecording = false
            bayerRecorder = null
            cleanupPendingRecording(deletePending = true)
            return false
        }
        return true
    }

    /**
     * Next Direct Log pipeline after Bayer failed: HLG10 HAL
     * when the whole chain is proven, otherwise the labelled
     * 8-bit Direct Log recorder. The reason is always shown;
     * a fallback file is never labelled 10-bit.
     */
    private fun startDirectLogFallback(reason: String): Boolean {
        if (!tenBitAttempted && capabilities.tenBitChain.ready) {
            tenBitAttempted = true
            onStatus(
                "$reason Trying HLG10 HEVC Main10 instead."
            )
            if (startTenBitRecording(recordOrientationDegrees)) {
                return true
            }
        }
        return startLegacyRecording(
            recordOrientationDegrees,
            "$reason " + capabilities.tenBitChain.summary()
        )
    }

    /**
     * A pro pipeline errored before any frame reached the
     * file. Tear it down, discard the empty pending file, and
     * start the next pipeline instead of ending the record
     * press with nothing saved.
     */
    @SuppressLint("ThreadConstraint")
    private fun abortProAndFallback(
        bayer: Boolean, reason: String
    ) {
        if (proFinalizing.get()) return
        proFinalizing.set(true)
        recordStarting = true
        try { session?.stopRepeating() } catch (e: Exception) { }
        try { session?.abortCaptures() } catch (e: Exception) { }
        try { session?.close() } catch (e: Exception) { }
        session = null
        activeSessionSurfaces = emptyList()
        val bayerRec = if (bayer) bayerRecorder else null
        val tenRec = if (bayer) null else tenBitRecorder
        bayerRecording = false
        tenBitRecording = false
        bayerRecorder = null
        tenBitRecorder = null
        isRecording = false
        recordingStartedAtMs = 0L
        Thread {
            try { bayerRec?.stop() } catch (e: Exception) { }
            try { tenRec?.stop() } catch (e: Exception) { }
            postToCameraOrRun {
                cleanupPendingRecording(deletePending = true)
                proFinalizing.set(false)
                if (!stopped) {
                    val ok = if (bayer) {
                        startDirectLogFallback(reason)
                    } else {
                        startLegacyRecording(
                            recordOrientationDegrees, reason
                        )
                    }
                    if (!ok) {
                        recordStarting = false
                        notifyRecordingState(false)
                        startPreview()
                    }
                } else {
                    recordStarting = false
                    notifyRecordingState(false)
                }
            }
        }.start()
    }

    fun startRecording(orientationDegrees: Int): Boolean {
        if (proFinalizing.get()) {
            onStatus(
                "Previous recording is finalizing, " +
                    "wait a moment"
            )
            return false
        }
        if (isRecording) {
            onStatus("Recording already in progress")
            return false
        }
        if (recordStarting) {
            onStatus("Recording is starting, wait a moment")
            return false
        }
        recordStarting = true
        recordOrientationDegrees = orientationDegrees
        bayerAttempted = false
        tenBitAttempted = false
        // Pro pipelines first: RAW video and 10-bit LOG are
        // different recorders, not relabelled MediaRecorder.
        val started = when {
            settings.proCaptureMode ==
                ProCaptureMode.RAW_VIDEO ->
                startRawRecording(orientationDegrees)
            // 10-bit pipelines are HEVC Main10 by
            // construction: they run only for the explicit
            // HEVC 10-bit selection. H264 / 8-bit labels
            // record exactly that in the legacy recorder.
            settings.logActive &&
                DirectLogCodecLogic.tenBitPipelineSelected(
                    settings.videoCodec, settings.log10Bit
                ) -> {
                // Bayer pipeline first: our own demosaic,
                // gamut and transfer curve, MotionCam class.
                // Synchronous failure and async configure
                // failure both continue down the labelled
                // fallback chain; a record press must not
                // end with nothing saved just because the
                // first pipeline was rejected.
                if (capabilities.dngRawSupported) {
                    bayerAttempted = true
                    if (startBayerRecording(
                            orientationDegrees
                        )
                    ) {
                        true
                    } else {
                        startDirectLogFallback(
                            "Bayer Direct Log could not " +
                                "start on this device."
                        )
                    }
                } else {
                    startDirectLogFallback(
                        "RAW Bayer stream is not exposed " +
                            "by this HAL."
                    )
                }
            }
            else -> startLegacyRecording(
                orientationDegrees, null
            )
        }
        if (!started) {
            recordStarting = false
            notifyRecordingState(false)
            if (!stopped && !isRecording) startPreview()
        }
        return started
    }

    /**
     * Labelled 8-bit recorder (MediaRecorder + GPU LOG
     * bridge). Also the final Direct Log fallback: when
     * [fallbackReason] is set the status says plainly that
     * this file is 8-bit and why 10-bit did not run.
     */
    @SuppressLint("ThreadConstraint")
    private fun startLegacyRecording(
        orientationDegrees: Int,
        fallbackReason: String?
    ): Boolean {
        if (fallbackReason != null) {
            onStatus(
                "$fallbackReason Recording labelled " +
                    "8-bit Direct Log instead."
            )
            DebugLog.log(
                "Direct Log fallback to 8-bit: " +
                    fallbackReason
            )
        }
        if (isoDiagnosticActive) {
            // Rekaman tidak pernah memakai request diagnostik.
            isoDiagnosticActive = false
            isoDiagnosticGeneration++
            isoDiagnosticTimeout?.let {
                handler?.removeCallbacks(it)
            }
            isoDiagnosticTimeout = null
            DebugLog.log(
                "ISO diagnostics cancelled, recording started"
            )
        }
        val device = camera ?: run {
            onStatus("Camera is not ready. Wait for the preview, then press record again")
            return false
        }
        val preview = previewSurface() ?: run {
            onStatus("Preview is not ready. Wait a moment, then press record again")
            return false
        }
        if (isRecording || recorder != null) {
            onStatus("Previous recording or finalization is not complete")
            return false
        }
        if (settings.logActive && logFallbackUsed) {
            onStatus(
                "LOG rejected by the HAL; recording cancelled so the " +
                    "file does not silently record as normal"
            )
            notifyRecordingState(false)
            return false
        }
        if (freeStorageBytes() < 256L * 1024L * 1024L) {
            onStatus("Storage nearly full, recording not started")
            return false
        }
        logFailureNotedThisRecording = false
        logRecordProofFrames = 0
        recorderStarted = false
        val name = "AETHER_LENS_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val hasAudio = context.checkSelfPermission(
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        // Codec pilihan user dulu, H.264 sebagai fallback jujur bila
        // encoder H.265 menolak kombinasi ini di prepare. File
        // pending dibersihkan di antara percobaan, none entri
        // galeri menggantung dan none klaim codec palsu.
        val codecAttempts = if (settings.videoCodec == VideoCodecChoice.HEVC) {
            listOf(VideoCodecChoice.HEVC, VideoCodecChoice.H264)
        } else {
            listOf(VideoCodecChoice.H264)
        }
        var lastPrepareError: Exception? = null
        var prepared = false
        for (codec in codecAttempts) {
          try {
            recorder = newRecorder().apply {
                if (hasAudio) setAudioSource(MediaRecorder.AudioSource.MIC)
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setVideoEncoder(
                    if (codec == VideoCodecChoice.HEVC) {
                        MediaRecorder.VideoEncoder.HEVC
                    } else {
                        MediaRecorder.VideoEncoder.H264
                    }
                )
                if (hasAudio) setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setVideoSize(effectiveVideoSize().width, effectiveVideoSize().height)
                setVideoFrameRate(effectiveFps())
                setVideoEncodingBitRate(effectiveBitrateBps(codec))
                if (hasAudio) {
                    setAudioEncodingBitRate(192_000)
                    setAudioSamplingRate(48_000)
                }
                setOrientationHint(orientationDegrees)
                setOnErrorListener { _, what, extra ->
                    onStatus(
                        "Encoder error $what/$extra, recording stopped"
                    )
                    postToCameraOrRun { if (isRecording) stopRecording() }
                }
                setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder
                            .MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED ||
                        what == MediaRecorder
                            .MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
                    ) {
                        onStatus("File size limit reached, recording stopped")
                        postToCameraOrRun { if (isRecording) stopRecording() }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, name)
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, RecordingPath.RELATIVE_PATH)
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                    val uri = context.contentResolver.insert(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
                    ) ?: throw IllegalStateException("MediaStore rejected the new file")
                    pendingUri = uri
                    val pfd = context.contentResolver.openFileDescriptor(uri, "w")
                        ?: throw IllegalStateException("Cannot open the gallery file")
                    pendingPfd = pfd
                    setOutputFile(pfd.fileDescriptor)
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_MOVIES
                        ),
                        RecordingPath.FOLDER_NAME
                    )
                    if (!dir.exists() && !dir.mkdirs()) {
                        throw IllegalStateException("Cannot create the Movies/Aether folder")
                    }
                    val file = File(dir, name)
                    pendingFile = file
                    setOutputFile(file.absolutePath)
                }
                prepare()
            }
            activeCodec = codec
            prepared = true
            break
          } catch (e: Exception) {
            lastPrepareError = e
            cleanupPendingRecording(deletePending = true)
            if (codec == VideoCodecChoice.HEVC) {
                onStatus("H.265 rejected by the encoder, falling back to H.264")
            }
          }
        }
        if (!prepared) {
            // Encoder, MediaStore, atau izin storage menolak: bersihkan
            // pending supaya none entri galeri menggantung, jangan crash.
            onStatus(
                "Recording failed to start: ${lastPrepareError?.message}, " +
                    "lower the resolution, frame rate, or bitrate"
            )
            notifyRecordingState(false)
            return false
        }
        if (!hasAudio) onStatus("No microphone permission, recording without audio")
        // Bukti geometri satu baris untuk audit gepeng: semua
        // stream exact-aspect di koordinat sensor, orientasi file
        // hanya hint. Preview portrait dan file landscape/portrait
        // berasal dari crop tengah yang sama, tanpa stretch.
        DebugLog.log(
            "Recording geometry: format=${settings.captureFormat.label} " +
                "aspectRatio=${settings.aspectRatio.label} " +
                "encoder=${effectiveVideoSize().width}x${effectiveVideoSize().height} " +
                "preview=${desiredPreviewSize().width}x${desiredPreviewSize().height} " +
                "crop=${recordCropRegion()} " +
                "active=${capabilities.activeArraySize} " +
                "hintOrientasi=$orientationDegrees " +
                "sensor=${capabilities.sensorOrientation}"
        )
        // LOG: kamera menargetkan SurfaceTexture jembatan GPU,
        // bukan permukaan encoder langsung. Bukti perangkat: HAL
        // menerapkan kurva tonemap LOG ke stream preview tetapi
        // melewatkannya di stream encoder, jadi file normal walau
        // preview flat dari request yang sama. Jembatan meneruskan
        // frame kelas preview yang sudah flat ke encoder, sehingga
        // file menerima tonemap yang sama persis dengan preview.
        // Gagal membuat jembatan dikatakan jujur dan rekaman
        // dibatalkan, bukan diam-diam kembali ke file normal.
        val recordSurface: Surface
        var bridgeInputSize: Size? = null
        if (settings.logActive && !logFallbackUsed) {
            // Input jembatan adalah stream kelas preview, jadi
            // ukurannya dibatasi kelas preview HAL (aspek exact
            // sama, sisi panjang maks 1920, area maks 1080p),
            // bukan ukuran encoder penuh. Stream SurfaceTexture
            // 4K atau Full besar hampir selalu ditolak HAL walau
            // encoder sanggup, dan sesi rekam LOG gagal dibuat
            // padahal rekaman normal jalan. Di 1080p ke bawah
            // input sama persis dengan ukuran file. Di atas itu
            // GPU menaikkan skala frame flat ke ukuran encoder
            // dan hal itu dikatakan di log dan status rekam.
            val inputSize =
                capabilities.choosePreviewSize(effectiveVideoSize())
            bridgeInputSize = inputSize
            val bridge = LogEncoderBridge(
                recorder!!.surface,
                inputSize,
                effectiveVideoSize(),
                onFirstFrame = {
                    DebugLog.log(
                        "LOG bridge: first flat frame reached the encoder"
                    )
                },
                onError = { message ->
                    DebugLog.log(message)
                    onStatus(message)
                    // Jembatan mati di tengah rekam berarti tidak
                    // ada frame lagi yang masuk encoder. Rekaman
                    // dihentikan dan file difinalisasi sampai titik
                    // error, bukan dibiarkan jalan menghasilkan
                    // file tanpa gambar sambil UI bilang merekam.
                    if (isRecording) {
                        val h = handler
                        if (h != null) {
                            h.post { if (isRecording) stopRecording() }
                        } else {
                            stopRecording()
                        }
                    }
                },
                onGeometry = { message -> DebugLog.log(message) }
            )
            if (!bridge.create() || bridge.inputSurface == null) {
                bridge.release()
                onStatus(
                    "LOG bridge creation failed; recording cancelled " +
                        "so the file does not silently record as normal"
                )
                cleanupPendingRecording(deletePending = true)
                notifyRecordingState(false)
                if (!stopped) startPreview()
                return false
            }
            logBridge = bridge
            recordSurface = bridge.inputSurface!!
            DebugLog.log(
                "LOG bridge active: camera to SurfaceTexture " +
                    "${inputSize.width}x${inputSize.height}, " +
                    "forwarded to the encoder " +
                    "${effectiveVideoSize().width}x" +
                    "${effectiveVideoSize().height}" +
                    if (inputSize != effectiveVideoSize()) {
                        ", input limited to preview class and " +
                            "GPU-scaled to the file size"
                    } else {
                        ""
                    }
            )
        } else {
            recordSurface = recorder!!.surface
        }
        val gen = generation
        val legacyRecorder = recorder
        val sessionStarted = createSession(
            device,
            listOf(preview, recordSurface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (stopped || gen != generation) {
                        // Only clean up our own pending file;
                        // a newer recording's pending entry is
                        // not ours to delete.
                        if (recorder === legacyRecorder) {
                            cleanupPendingRecording(
                                deletePending = true
                            )
                            notifyRecordingState(false)
                        }
                        return
                    }
                    session = s
                    activeSessionSurfaces = listOf(preview, recordSurface)
                    tapExposureScanStarted = false
                    try {
                        // Recorder start sebelum frame mengalir. Frame
                        // yang masuk surface encoder sebelum start bisa
                        // membawa timestamp prerekam dan menggeser
                        // basis waktu muxer terhadap audio.
                        recorder?.start()
                        recorderStarted = true
                        recordingStartedAtMs = SystemClock.elapsedRealtime()
                        logBridge?.setEnabled(true)
                        isRecording = true
                        applyRepeatingRequest(listOf(preview, recordSurface))
                        notifyRecordingState(true)
                    } catch (e: Exception) {
                        onStatus("Recording failed to start: ${e.message}")
                        cleanupPendingRecording(deletePending = true)
                        isRecording = false
                        notifyRecordingState(false)
                        if (!stopped) startPreview()
                        return
                    }
                    onStatus(
                        "Recording ${effectiveVideoSize().width}x${effectiveVideoSize().height} " +
                            "${effectiveFps()} fps ${activeCodec.label} " +
                            "${effectiveBitrateBps(activeCodec) / 1_000_000} Mbps" + when {
                                settings.logActive && !logFallbackUsed &&
                                    bridgeInputSize != null &&
                                    bridgeInputSize != effectiveVideoSize() ->
                                    " LOG via GPU bridge, input " +
                                        "${bridgeInputSize!!.width}x" +
                                        "${bridgeInputSize!!.height} " +
                                        "scaled to the file size"
                                settings.logActive && !logFallbackUsed ->
                                    " LOG limited via GPU bridge"
                                settings.logActive ->
                                    " LOG rejected by the HAL, normal recording"
                                else -> ""
                            }
                    )
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (recorder !== legacyRecorder) return
                    onStatus("Recording session could not be created on this device. Try a lower resolution")
                    cleanupPendingRecording(deletePending = true)
                    isRecording = false
                    notifyRecordingState(false)
                    if (!stopped) startPreview()
                }
            },
            recordSurface = recordSurface
        )
        if (!sessionStarted) {
            cleanupPendingRecording(deletePending = true)
            isRecording = false
            notifyRecordingState(false)
            if (!stopped) startPreview()
            return false
        }
        return true
    }



    // ------------------------------------------------------------------
    // Photo mode (Pro): one JPEG or DNG RAW still through a
    // dedicated still session. The proven video session is never
    // touched: photo builds preview+still, captures with the exact
    // same applySettings manual decisions (no autofocus, tap/
    // manual/LANDSCAPE focus, ISO/shutter/WB, crop/zoom, Rust EIS
    // crop), saves to Pictures/Aether, then restores the preview
    // session. DNG is a real RAW_SENSOR stream written with
    // DngCreator, only where the HAL exposes RAW; where it does
    // not, capture fails honestly and no JPEG is renamed or
    // silently substituted. Success is reported only after the
    // written file is verified non-empty in MediaStore.
    private val photoInProgress =
        java.util.concurrent.atomic.AtomicBoolean(false)

    fun capturePhoto(orientationDegrees: Int): Boolean {
        if (isRecording || recorder != null) {
            onStatus("Stop recording before taking a photo")
            return false
        }
        val device = camera ?: run {
            onStatus("Camera is not ready. Wait for the preview, then take the photo again")
            return false
        }
        val preview = previewSurface() ?: run {
            onStatus("Preview is not ready. Wait a moment, then take the photo again")
            return false
        }
        if (!photoInProgress.compareAndSet(false, true)) {
            onStatus("Photo capture already in progress")
            return false
        }
        val format = settings.photoFormat
        // For DNG the characteristics must match the sensor that
        // produces the RAW image: the pinned main physical camera
        // when it exposes RAW sizes, otherwise the logical camera.
        // If the physical pin already failed on this device, only
        // the logical camera can be the RAW source.
        var dngCharacteristics: CameraCharacteristics? = null
        val size: Pair<Int, Int>? = when (format) {
            PhotoFormat.JPEG -> {
                val jpegSizes = try {
                    characteristics
                        ?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(ImageFormat.JPEG)
                        ?.map { it.width to it.height }
                        ?: emptyList()
                } catch (e: Exception) {
                    emptyList()
                }
                PhotoSizeMath.chooseJpegSize(
                    jpegSizes, settings.aspectValue()
                )
            }
            PhotoFormat.DNG -> {
                val candidates = listOfNotNull(
                    if (physicalPinFailed) null else physicalCharacteristics,
                    characteristics
                )
                var chosen: Pair<Int, Int>? = null
                for (chars in candidates) {
                    val rawSizes = try {
                        chars.get(
                            CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
                        )?.getOutputSizes(ImageFormat.RAW_SENSOR)
                            ?.map { it.width to it.height }
                            ?: emptyList()
                    } catch (e: Exception) {
                        emptyList()
                    }
                    val rawCapability = candidates.any { c ->
                        try {
                            c.get(
                                CameraCharacteristics
                                    .REQUEST_AVAILABLE_CAPABILITIES
                            )?.contains(
                                CameraCharacteristics
                                    .REQUEST_AVAILABLE_CAPABILITIES_RAW
                            ) == true
                        } catch (e: Exception) {
                            false
                        }
                    }
                    if (PhotoFormatLogic.dngAvailable(
                            rawCapability, rawSizes
                        )
                    ) {
                        chosen = PhotoSizeMath.chooseRawSize(rawSizes)
                        dngCharacteristics = chars
                        break
                    }
                }
                chosen
            }
        }
        if (size == null) {
            photoInProgress.set(false)
            onStatus(
                if (format == PhotoFormat.DNG) {
                    "DNG RAW is not exposed by this device HAL " +
                        "(no RAW_SENSOR stream). Switch Photo format " +
                        "to JPEG in Tools"
                } else {
                    "JPEG photo capture is not exposed by this device HAL"
                }
            )
            return false
        }
        val reader = ImageReader.newInstance(
            size.first, size.second,
            if (format == PhotoFormat.DNG) {
                ImageFormat.RAW_SENSOR
            } else {
                ImageFormat.JPEG
            },
            2
        )
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        // DNG rendezvous: DngCreator needs the RAW image AND the
        // TotalCaptureResult of the same capture. Both callbacks
        // run on the camera handler thread, so they are serialized
        // and whichever arrives second triggers the write.
        var dngImage: Image? = null
        var dngResult: TotalCaptureResult? = null
        fun finish(restorePreview: Boolean) {
            if (!finished.compareAndSet(false, true)) return
            try { dngImage?.close() } catch (e: Exception) { }
            dngImage = null
            try { reader.close() } catch (e: Exception) { }
            photoInProgress.set(false)
            if (restorePreview && !stopped) {
                try { session?.close() } catch (e: Exception) { }
                session = null
                activeSessionSurfaces = emptyList()
                startPreview()
            }
        }
        fun reportSaved(savedUri: Uri?) {
            if (savedUri != null) {
                onRecordingSaved(savedUri)
                onStatus(
                    "Photo saved to Pictures/Aether " +
                        "(${size.first}x${size.second} ${format.label})"
                )
            } else {
                onStatus("Photo capture produced no image")
            }
            finish(restorePreview = true)
        }
        fun tryWriteDng() {
            val image = dngImage ?: return
            val result = dngResult ?: return
            val chars = dngCharacteristics ?: run {
                onStatus("DNG write failed: camera characteristics unavailable")
                finish(restorePreview = true)
                return
            }
            var savedUri: Uri? = null
            try {
                savedUri = savePhotoFile(
                    extension = "dng",
                    mimeType = "image/x-adobe-dng"
                ) { stream ->
                    DngCreator(chars, result).use { creator ->
                        creator.setOrientation(
                            PhotoFormatLogic.dngExifOrientation(
                                orientationDegrees
                            )
                        )
                        creator.writeImage(stream, image)
                    }
                }
            } catch (e: Exception) {
                onStatus("DNG save failed: ${e.message}")
                finish(restorePreview = true)
                return
            }
            reportSaved(savedUri)
        }
        reader.setOnImageAvailableListener({ r ->
            if (format == PhotoFormat.DNG) {
                try {
                    dngImage = r.acquireNextImage()
                } catch (e: Exception) {
                    onStatus("DNG capture failed: ${e.message}")
                    finish(restorePreview = true)
                    return@setOnImageAvailableListener
                }
                if (dngImage == null) {
                    onStatus("Photo capture produced no image")
                    finish(restorePreview = true)
                    return@setOnImageAvailableListener
                }
                tryWriteDng()
            } else {
                var savedUri: Uri? = null
                try {
                    val image = r.acquireNextImage()
                    if (image != null) {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        image.close()
                        savedUri = savePhotoFile(
                            extension = "jpg",
                            mimeType = "image/jpeg"
                        ) { stream -> stream.write(bytes) }
                    }
                } catch (e: Exception) {
                    onStatus("Photo save failed: ${e.message}")
                    finish(restorePreview = true)
                    return@setOnImageAvailableListener
                }
                reportSaved(savedUri)
            }
        }, handler)
        val gen = generation
        val sessionStarted = createSession(
            device,
            listOf(preview, reader.surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (stopped || gen != generation) {
                        finish(restorePreview = false)
                        return
                    }
                    session = s
                    activeSessionSurfaces = listOf(preview, reader.surface)
                    tapExposureScanStarted = false
                    try {
                        applyRepeatingRequest(listOf(preview))
                        val still = device.createCaptureRequest(
                            CameraDevice.TEMPLATE_STILL_CAPTURE
                        ).apply {
                            addTarget(reader.surface)
                            // Same manual decisions as preview/video,
                            // for JPEG and DNG alike.
                            applySettings(this, withLog = !logFallbackUsed)
                            if (format == PhotoFormat.JPEG) {
                                set(
                                    CaptureRequest.JPEG_ORIENTATION,
                                    orientationDegrees
                                )
                                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                            }
                        }.build()
                        s.capture(
                            still,
                            object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(
                                    session: CameraCaptureSession,
                                    request: CaptureRequest,
                                    result: TotalCaptureResult
                                ) {
                                    if (format == PhotoFormat.DNG) {
                                        dngResult = result
                                        tryWriteDng()
                                    }
                                }

                                override fun onCaptureFailed(
                                    session: CameraCaptureSession,
                                    request: CaptureRequest,
                                    failure: android.hardware.camera2.CaptureFailure
                                ) {
                                    onStatus(
                                        "Photo capture failed " +
                                            "(reason ${failure.reason})"
                                    )
                                    finish(restorePreview = true)
                                }
                            },
                            handler
                        )
                        handler?.postDelayed({
                            if (!finished.get()) {
                                onStatus("Photo capture timed out")
                                finish(restorePreview = true)
                            }
                        }, 10_000L)
                    } catch (e: Exception) {
                        onStatus("Photo capture failed: ${e.message}")
                        finish(restorePreview = true)
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    onStatus(
                        if (format == PhotoFormat.DNG) {
                            "DNG RAW session could not be created on " +
                                "this device. Switch Photo format to " +
                                "JPEG in Tools"
                        } else {
                            "Photo session could not be created on this device"
                        }
                    )
                    finish(restorePreview = true)
                }
            }
        )
        if (!sessionStarted) {
            finish(restorePreview = true)
            return false
        }
        DebugLog.log(
            "Photo capture requested ${size.first}x${size.second} " +
                "${format.label} orientation=$orientationDegrees " +
                "mode=${settings.proCaptureMode} " +
                "eisNative=${RustCore.eisNative}"
        )
        return true
    }

    /**
     * Still photo to Pictures/Aether through MediaStore. The
     * writer runs against a pending item; the item is published
     * and returned only after the written size is verified
     * non-zero, so a reported save is a file that really exists.
     * Any failure deletes the pending item and rethrows.
     */
    private fun savePhotoFile(
        extension: String,
        mimeType: String,
        write: (OutputStream) -> Unit
    ): Uri? {
        val name = "AETHER_LENS_PRO_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(Date()) + "." + extension
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "Pictures/Aether"
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ) ?: return null
            try {
                context.contentResolver.openOutputStream(uri)?.use {
                    write(it)
                } ?: throw IllegalStateException("Cannot open photo file")
                val written = queryMediaSize(uri)
                if (written == null || written <= 0L) {
                    throw IllegalStateException(
                        "Photo file was not written (size $written)"
                    )
                }
                val publish = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, publish, null, null)
            } catch (e: Exception) {
                try {
                    context.contentResolver.delete(uri, null, null)
                } catch (ignored: Exception) { }
                throw e
            }
            return uri
        }
        @Suppress("DEPRECATION")
        val dir = File(
            Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES
            ),
            RecordingPath.FOLDER_NAME
        )
        if (!dir.exists() && !dir.mkdirs()) return null
        val file = File(dir, name)
        try {
            FileOutputStream(file).use { write(it) }
            if (file.length() <= 0L) {
                throw IllegalStateException("Photo file was not written")
            }
        } catch (e: Exception) {
            try { file.delete() } catch (ignored: Exception) { }
            throw e
        }
        val values = ContentValues().apply {
            @Suppress("DEPRECATION")
            put(MediaStore.Images.Media.DATA, file.absolutePath)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
        }
        return context.contentResolver.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        )
    }

    /** Written size of a MediaStore item, null when unreadable. */
    private fun queryMediaSize(uri: Uri): Long? = try {
        context.contentResolver.query(
            uri,
            arrayOf(MediaStore.Images.Media.SIZE),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(
                    MediaStore.Images.Media.SIZE
                )
                if (idx >= 0 && !cursor.isNull(idx)) {
                    cursor.getLong(idx)
                } else {
                    null
                }
            } else {
                null
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun recordedDurationMs(uri: Uri?, file: File?): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            when {
                uri != null -> retriever.setDataSource(context, uri)
                file != null -> retriever.setDataSource(file.absolutePath)
                else -> return null
            }
            val duration = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull()
            DebugLog.log(
                "Recording file metadata: duration=" + duration + "ms " +
                    "dimensions=" + retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
                    ) + "x" + retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
                    ) + " rotation=" + retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
                    ) + " encoderDiminta=" +
                    "${effectiveVideoSize().width}x${effectiveVideoSize().height}"
            )
            duration
        } catch (e: Exception) {
            DebugLog.log("File duration validation could not be read: ${e.message}")
            null
        } finally {
            try { retriever.release() } catch (e: Exception) { }
        }
    }

    private fun cleanupPendingRecording(deletePending: Boolean) {
        logBridge?.let { bridge ->
            DebugLog.log(
                "LOG bridge released, frames forwarded to the encoder=" +
                    bridge.framesForwarded.get() +
                    ", duplicate/regressing frames skipped=" +
                    bridge.framesSkipped.get()
            )
            bridge.release()
        }
        logBridge = null
        try { recorder?.reset() } catch (e: Exception) { }
        try { recorder?.release() } catch (e: Exception) { }
        recorder = null
        recorderStarted = false
        try { pendingPfd?.close() } catch (e: Exception) { }
        pendingPfd = null
        try { pendingStream?.close() } catch (e: Exception) { }
        pendingStream = null
        if (deletePending) {
            pendingUri?.let {
                try { context.contentResolver.delete(it, null, null) }
                catch (e: Exception) { }
            }
            pendingFile?.let { try { it.delete() } catch (e: Exception) { } }
            pendingUri = null
            pendingFile = null
        }
    }

    /**
     * Cancel a recording that is still starting (session
     * configuring, nothing recording yet): stop press or
     * pause in that window. In 1.3.2 stop() only finalized
     * isRecording, so a starting pipeline and its pending
     * file outlived the quit handler and recordStarting
     * could stick. Generation bump invalidates the pending
     * configure callback, the pipeline recorder is torn
     * down off-thread, the pending file is discarded, and
     * completion runs through postToCameraOrRun so it
     * cannot be lost when the handler quits.
     */
    @SuppressLint("ThreadConstraint")
    private fun cancelStartingRecording() {
        generation++
        try { session?.stopRepeating() } catch (e: Exception) { }
        try { session?.abortCaptures() } catch (e: Exception) { }
        try { session?.close() } catch (e: Exception) { }
        session = null
        activeSessionSurfaces = emptyList()
        val raw = rawRecorder
        val bayer = bayerRecorder
        val tenBit = tenBitRecorder
        rawRecording = false
        bayerRecording = false
        tenBitRecording = false
        rawRecorder = null
        bayerRecorder = null
        tenBitRecorder = null
        isRecording = false
        recordingStartedAtMs = 0L
        if (raw == null && bayer == null && tenBit == null) {
            // Legacy recorder still preparing/configuring.
            cleanupPendingRecording(deletePending = true)
            recordStarting = false
            notifyRecordingState(false)
            onStatus("Recording start cancelled")
            if (!stopped) startPreview()
            return
        }
        proFinalizing.set(true)
        Thread {
            try { raw?.stop() } catch (e: Exception) { }
            try { bayer?.stop() } catch (e: Exception) { }
            try { tenBit?.stop() } catch (e: Exception) { }
            postToCameraOrRun {
                cleanupPendingRecording(deletePending = true)
                proFinalizing.set(false)
                isRecording = false
                recordingStartedAtMs = 0L
                recordStarting = false
                notifyRecordingState(false)
                onStatus("Recording start cancelled")
                if (!stopped) startPreview()
            }
        }.start()
    }

    @SuppressLint("ThreadConstraint")
    fun stopRecording() {
        // Finalisasi hanya sekali: permintaan stop bersamaan dari
        // UI, error encoder, atau error jembatan LOG tidak boleh
        // menjalankan cleanup dan publish galeri dua kali.
        // Finalizing already: its completion is guaranteed
        // by postToCameraOrRun and clears every flag, so
        // returning here cannot lock the record button.
        if (proFinalizing.get()) return
        if (!stopInProgress.compareAndSet(false, true)) return
        try {
        if (recordStarting && !isRecording) {
            cancelStartingRecording()
            return
        }
        if (rawRecording) {
            proFinalizing.set(true)
            try { session?.stopRepeating() } catch (e: Exception) { }
            try { session?.abortCaptures() } catch (e: Exception) { }
            try { session?.close() } catch (e: Exception) { }
            session = null
            activeSessionSurfaces = emptyList()
            val raw = rawRecorder
            rawRecording = false
            rawRecorder = null
            // DNG draining can take seconds; keep it off the
            // UI thread, then restore preview and state.
            Thread {
                raw?.stop()
                postToCameraOrRun {
                    proFinalizing.set(false)
                    isRecording = false
                    recordingStartedAtMs = 0L
                    notifyRecordingState(false)
                    if (!stopped) startPreview()
                }
            }.start()
            return
        }
        if (bayerRecording) {
            proFinalizing.set(true)
            try { session?.stopRepeating() } catch (e: Exception) { }
            try { session?.abortCaptures() } catch (e: Exception) { }
            try { session?.close() } catch (e: Exception) { }
            session = null
            activeSessionSurfaces = emptyList()
            val bayer = bayerRecorder
            bayerRecording = false
            bayerRecorder = null
            val savedUri = pendingUri
            Thread {
                val ok = bayer?.stop() == true
                postToCameraOrRun {
                    if (ok && savedUri != null) {
                        try {
                            val values = ContentValues().apply {
                                put(MediaStore.Video.Media
                                    .IS_PENDING, 0)
                            }
                            context.contentResolver.update(
                                savedUri, values, null, null)
                            onRecordingSaved(savedUri)
                            onStatus(
                                "Saved DIRECT LOG VIDEO to " +
                                "Movies/Aether, dropped=" +
                                "${bayer?.framesDropped?.get()}")
                        } catch (e: Exception) {
                            onStatus(
                                "File complete but could not " +
                                "be published to the gallery")
                        }
                        pendingUri = null
                        pendingFile = null
                        try { pendingPfd?.close() }
                        catch (e: Exception) { }
                        pendingPfd = null
                    } else {
                        onStatus(
                            "Direct Log recording failed or " +
                            "too short, file discarded")
                        cleanupPendingRecording(
                            deletePending = true)
                    }
                    proFinalizing.set(false)
                    isRecording = false
                    recordingStartedAtMs = 0L
                    notifyRecordingState(false)
                    if (!stopped) startPreview()
                }
            }.start()
            return
        }
        if (tenBitRecording) {
            proFinalizing.set(true)
            try { session?.stopRepeating() } catch (e: Exception) { }
            try { session?.abortCaptures() } catch (e: Exception) { }
            try { session?.close() } catch (e: Exception) { }
            session = null
            activeSessionSurfaces = emptyList()
            val tenBit = tenBitRecorder
            tenBitRecording = false
            tenBitRecorder = null
            val savedUri = pendingUri
            Thread {
                val ok = tenBit?.stop() == true
                postToCameraOrRun {
                    if (ok && savedUri != null) {
                        try {
                            val values = ContentValues().apply {
                                put(
                                    MediaStore.Video.Media
                                        .IS_PENDING, 0
                                )
                            }
                            context.contentResolver.update(
                                savedUri, values, null, null
                            )
                            onRecordingSaved(savedUri)
                            onStatus(
                                "Saved LOG 10-bit to Movies/Aether"
                            )
                        } catch (e: Exception) {
                            onStatus(
                                "File complete but could not be " +
                                    "published to the gallery"
                            )
                        }
                        pendingUri = null
                        pendingFile = null
                        try { pendingPfd?.close() }
                        catch (e: Exception) { }
                        pendingPfd = null
                    } else {
                        onStatus(
                            "LOG 10-bit recording failed or too " +
                                "short, file discarded"
                        )
                        cleanupPendingRecording(
                            deletePending = true
                        )
                    }
                    proFinalizing.set(false)
                    isRecording = false
                    recordingStartedAtMs = 0L
                    notifyRecordingState(false)
                    if (!stopped) startPreview()
                }
            }.start()
            return
        }
        var stopOk = false
        val elapsedMs = if (recordingStartedAtMs > 0L) {
            (SystemClock.elapsedRealtime() - recordingStartedAtMs)
                .coerceAtLeast(0L)
        } else 0L
        // Hentikan aliran frame sebelum recorder stop di Video
        // normal maupun LOG, supaya none frame masuk
        // permukaan encoder yang sedang difinalisasi muxer.
        logBridge?.setEnabled(false)
        try { session?.stopRepeating() } catch (e: Exception) { }
        try { session?.abortCaptures() } catch (e: Exception) { }
        try { session?.close() } catch (e: Exception) { }
        session = null
        activeSessionSurfaces = emptyList()
        if (recorderStarted) {
            try {
                recorder?.stop()
                stopOk = true
            } catch (e: Exception) {
                // Terlalu pendek atau encoder gagal: file tidak valid,
                // hapus pending, jangan finalisasi video rusak ke galeri.
                onStatus("Recording too short or failed, file discarded")
            }
        }
        val savedUri = pendingUri
        val savedFile = pendingFile
        if (stopOk) {
            val durationMs = recordedDurationMs(savedUri, savedFile)
            DebugLog.log(
                "Recording file validation: elapsed=" + elapsedMs +
                    "ms metadataDuration=" + durationMs + "ms format=" +
                    settings.captureFormat.label
            )
            if (durationMs != null && elapsedMs > 0L &&
                durationMs > elapsedMs * 3L + 10_000L
            ) {
                stopOk = false
                onStatus(
                    "Recording file corrupt, metadata duration implausible, file discarded"
                )
            }
        }
        cleanupPendingRecording(deletePending = !stopOk)
        isRecording = false
        recordingStartedAtMs = 0L
        notifyRecordingState(false)
        if (stopOk) {
            savedUri?.let { uri ->
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    context.contentResolver.update(uri, values, null, null)
                    onRecordingSaved(uri)
                    onStatus("Saved to Movies/Aether")
                } catch (e: Exception) {
                    onStatus("File complete but could not be published to the gallery")
                }
            }
            savedFile?.let { file ->
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DATA, file.absolutePath)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                }
                @Suppress("DEPRECATION")
                context.contentResolver.insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
                )
                onStatus("Saved to Movies/Aether")
            }
            pendingUri = null
            pendingFile = null
        }
        if (!stopped) startPreview()
        } finally {
            stopInProgress.set(false)
        }
    }

    @Suppress("DEPRECATION")
    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context)
        else MediaRecorder()

    private fun bitRateFor(size: Size): Int = when {
        // Sisi terpanjang, supaya frame portrait 9:16 tidak kekurangan
        // bitrate hanya karena lebarnya kecil.
        maxOf(size.width, size.height) >= 3840 -> 80_000_000
        maxOf(size.width, size.height) >= 2560 -> 50_000_000
        maxOf(size.width, size.height) >= 1920 -> 30_000_000
        else -> 16_000_000
    }

    /**
     * Batas manual untuk skala slider, dari deteksi gabungan kamera
     * logikal dan main physical terpilih di CameraCapabilities. Bukan
     * dari karakteristik logikal saja: kalau batas ISO, exposure,
     * atau fokus hanya ada di main physical, skala slider harus ikut
     * batas itu, sama dengan clamp default di MainActivity.
     */
    fun manualRanges(): ManualRanges = ManualRanges(
        isoMin = capabilities.isoMin,
        isoMax = capabilities.isoMax,
        exposureMinNs = capabilities.exposureMinNs,
        exposureMaxNs = capabilities.exposureMaxNs,
        maxFocusDiopters = capabilities.maxFocusDiopters
    )

    data class ManualRanges(
        val isoMin: Int,
        val isoMax: Int,
        val exposureMinNs: Long,
        val exposureMaxNs: Long,
        val maxFocusDiopters: Float
    )

    companion object {
        /** Last crop size written to a request, for About. */
        @Volatile var lastCropSizeText: String? = null
    }
}
