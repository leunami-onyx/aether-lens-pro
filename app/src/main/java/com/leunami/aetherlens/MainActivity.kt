package com.leunami.aetherlens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.os.Bundle
import android.util.Size
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.PopupWindow
import android.widget.ScrollView
import android.view.Gravity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import java.util.concurrent.Executors
import kotlin.math.log10
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

/**
 * Aether Lens Pro UI, LOG video only. Dock language
 * follows Aether Lens: slim black top dock with the Aether
 * logo, segmented mode bar, gallery/record/zoom row.
 * Every function has exactly one control; the
 * camera-settings readout is one horizontal row fixed
 * vertically at the right edge in portrait and
 * landscape alike, never hidden in portrait.
 *
 * Activity, docks, and preview stay portrait and do not
 * rotate with the phone. Physical rotation is read once
 * when record is pressed to decide the output file
 * orientation. Bottom dock order: resolution, FPS, PRESET,
 * ADJUST (ISO/shutter/EV), FOCUS (focus slider and LOCK),
 * WB. Each of PRESET/ADJUST/FOCUS/WB opens its own panel
 * just above the bottom dock, one at a time.
 */
class MainActivity : AppCompatActivity() {

    private val settings = LensSettings()
    private lateinit var engine: CameraEngine

    /** 0 portrait, 90 landscape kanan, 270 landscape kiri. */
    private var deviceOrientation = 0
    private var orientationListener: OrientationEventListener? = null
    private var lastShownActualFps = 0.0

    /** Panel ADJUST terbuka atau tidak. Terpisah dari nilai manualnya:
        menutup panel tidak membatalkan pengaturan yang sudah dipilih. */
    /** Last recorded video, for the gallery thumbnail. */
    @Volatile private var lastRecordingUri: Uri? = null
    private var adjustPanelOpen = false
    private var outputPanelOpen = false
    private var fpsMenuOpen = false
    private var topDockBg: NotchDockDrawable? = null
    private var modeBarBg: NotchDockDrawable? = null
    private var resolutionMenuOpen = false
    /** Panel FOCUS sendiri dari dock bawah, kanan ADJUST. */
    private var focusPanelOpen = false
    /** Panel WB sendiri dari dock bawah, kanan FOCUS. */
    private var wbPanelOpen = false
    private var activeTab = "output"
    private var dropdownPopup: PopupWindow? = null
    /** Menu preset WB di dalam panel WB terbuka atau tidak. */
    private var wbMenuOpen = false
    /** PRESET log rows, built once from LogPreset. */
    private var presetButtons:
        List<Pair<Button, LogPreset>> = emptyList()
    /** Menu rasio terbuka atau tidak. */
    private var ratioMenuOpen = false
    private var stabMenuOpen = false
    private var monitorMenuOpen = false
    /** Analisis monitoring dibatasi resolusi dan frekuensi, satu
        frame pada satu waktu, supaya preview dan rekam tidak jank. */
    private val monitorHandler = Handler(Looper.getMainLooper())
    private val monitorExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var monitorAnalysisBusy = false
    private var monitorPollCount = 0
    private var monitorLoopRunning = false
    /** In-app notice stacked beside the landscape readout. */
    private val noticeHandler = Handler(Looper.getMainLooper())
    private var noticeHideRunnable: Runnable? = null
    private var cachedStorageText = ""
    private var lastRecordTimerText = ""
    private var fixedStatusText: String? = null
    private var lastRecordDb = -60.0
    /**
     * Ruang aman frame aktif: di bawah dock atas
     * sampai di atas bar bawah, dalam piksel layar. Diukur ulang tiap
     * layout berubah di applyPreviewTransform. Garis rasio tidak
     * pernah keluar dari ruang ini.
     * 0 berarti belum terukur, overlay memakai seluruh tinggi.
     */
    private var frameSafeTopPx = 0f
    private var frameSafeBottomPx = 0f
    /** Skala koreksi aspek TextureView di applyPreviewTransform.
        Tap harus membalik skala ini supaya titik jari sama persis
        dengan titik konten preview yang dimetering HAL. */
    private var previewTransformScaleX = 1f
    private var previewTransformScaleY = 1f

    // Diisi dari deteksi kemampuan perangkat, bukan daftar tetap.
    // HP lain hanya ditawari resolusi dan fps yang HAL-nya benar buka.
    private lateinit var capabilities: CameraCapabilities
    private var resolutions: List<Pair<Size, String>> = listOf(Size(1920, 1080) to "1080p")
    private var resolutionIndex = 0
    private var fpsOptions: List<Int> = listOf(30)
    private var fpsIndex = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLog.install(this)
        setContentView(R.layout.activity_main)
        // Notch dock style: black bar, white raised circle
        // at the active item; top dock flipped.
        val density = resources.displayMetrics.density
        topDockBg = NotchDockDrawable(density, flipped = true)
        findViewById<LinearLayout>(R.id.topDock).background = topDockBg
        modeBarBg = NotchDockDrawable(density, flipped = false)
        findViewById<LinearLayout>(R.id.modeBar).background = modeBarBg
        findViewById<LinearLayout>(R.id.modeBar).clipChildren = false
        findViewById<LinearLayout>(R.id.bottomDock).clipChildren = false
        findViewById<LinearLayout>(R.id.topDock).clipChildren = false

        val preview = findViewById<TextureView>(R.id.preview)

        capabilities = CameraCapabilities.probe(this)
        // Batas ISO asli dicatat sejak dibuka: logikal dan fisik
        // utama terpisah, fallback tidak menyamar sebagai asli.
        DebugLog.log(capabilities.isoRangeSummary())
        settings.fullSensorAspect = capabilities.fullSensorAspect
        resolutions = capabilities.supportedResolutions
        fpsOptions = capabilities.supportedFps
        // Pulihkan pengaturan terakhir setiap aplikasi dibuka.
        // Default LensSettings hanya pemasangan pertama, tidak
        // ada default paksa yang menimpa pilihan user. Nilai
        // tersimpan hanya di-clamp ke batas HAL perangkat ini.
        val restored = LensSettingsStore.load(this, settings)
        // Zoom tersimpan di bawah 1x dari versi lama migrasi ke 1x.
        settings.zoomRatio = ZoomMath.clampZoom(settings.zoomRatio)
        resolutionIndex = resolutions.indexOfFirst {
            it.first.width == settings.baseResolution.width &&
                it.first.height == settings.baseResolution.height
        }.takeIf { it >= 0 }
            ?: resolutions.indices.minByOrNull { i ->
                kotlin.math.abs(
                    resolutions[i].first.width.toLong() *
                        resolutions[i].first.height -
                        settings.baseResolution.width.toLong() *
                        settings.baseResolution.height
                )
            } ?: 0
        settings.baseResolution = resolutions[resolutionIndex].first
        settings.videoSize = capabilities
            .chooseRecordSize(settings.baseResolution, settings.aspectRatio).size
        settings.fps = RustCore.nearestFps(fpsOptions, settings.fps)
        fpsIndex = fpsOptions.indexOf(settings.fps).coerceAtLeast(0)
        settings.iso = settings.iso.coerceIn(
            capabilities.isoMin, capabilities.isoMax
        )
        settings.exposureTimeNs = ShutterMath.quantize(
            settings.exposureTimeNs,
            capabilities.exposureMinNs, capabilities.exposureMaxNs
        )
        settings.lockedExposureTimeNs = ShutterMath.quantize(
            settings.lockedExposureTimeNs,
            capabilities.exposureMinNs, capabilities.exposureMaxNs
        )
        if (!capabilities.manualSensor) { settings.isoAuto = true; settings.shutterAuto = true; settings.syncManualEnabled() }
        if (!capabilities.manualFocus) {
            // No manual focus in HAL still never means autofocus:
            // state stays manual, engine writes AF OFF.
            settings.focusControl = FocusControl.MANUAL
            settings.focusLocked = false
        }
        val maxFocus = capabilities.maxFocusDiopters.takeIf { it > 0f }
        if (maxFocus != null) {
            settings.focusDiopters =
                settings.focusDiopters.coerceIn(0f, maxFocus)
            settings.lockedFocusDiopters =
                settings.lockedFocusDiopters.coerceIn(0f, maxFocus)
        }
        if (!capabilities.manualWhiteBalance) {
            settings.wbAuto = true
            settings.wbPreset = WbPreset.AUTO
        }
        // This phase is LOG video only: no Photo, Video or
        // RAW mode exists in the UI, whatever an older build stored.
        settings.proCaptureMode = ProCaptureMode.DIRECT_LOG
        settings.logEnabled = true
        val uiPrefs = getSharedPreferences("direct_log_ui", MODE_PRIVATE)
        if (!uiPrefs.getBoolean("v1_applied", false)) {
            // One-time Direct Log defaults for a first
            // install only. An upgrade with saved settings
            // keeps its preset, bitrate and monitor tools;
            // this migration must never clobber a restore.
            if (!restored) {
                settings.videoCodec = VideoCodecChoice.HEVC
                settings.log10Bit = true
                if (settings.videoBitrateMbps == 0) {
                    settings.videoBitrateMbps = 75
                }
                settings.applyLogPreset(LogPreset.S_LOG3)
                settings.histogramEnabled = true
                syncLegacyColor()
            }
            uiPrefs.edit().putBoolean("v1_applied", true).apply()
        }
        if (!capabilities.torchSupported) settings.torchEnabled = false
        if (restored) {
            DebugLog.log("Last camera settings restored")
        }

        engine = CameraEngine(
            context = this,
            previewView = preview,
            settings = settings,
            capabilitiesIn = capabilities,
            onStatus = { msg ->
                // Status messages show as the in-app notice
                // (stacked beside the landscape readout),
                // never as a floating system toast.
                runOnUiThread { if (!isDestroyed) toast(msg) }
            },
            onRecordingSaved = { uri ->
                lastRecordingUri = uri
                loadGalleryThumbnail(uri)
            },
            onRecordingStateChanged = { recording ->
                runOnUiThread { if (!isDestroyed) setRecordingVisual(recording) }
            },
            onFormatChanged = {
                runOnUiThread {
                    if (!isDestroyed) {
                        cachedStorageText = ""
                        refreshUiStates()
                        updateMonitorInfo(forceStorage = true)
                    }
                }
            },
            onIsoTapLockChanged = { locked ->
                runOnUiThread {
                    if (!isDestroyed) {
                        findViewById<Button>(R.id.btnIsoAuto).text =
                            if (locked) "AUTO \u25cf" else "AUTO"
                    }
                }
            },
            onTapFocusLockChanged = { distance ->
                runOnUiThread {
                    if (!isDestroyed) {
                        // Persist the tap-locked distance as
                        // the held focus distance, so leaving
                        // and reopening restores the exact
                        // lock instead of the old slider value.
                        if (distance != null) {
                            settings.focusDiopters = distance
                            LensSettingsStore.save(this, settings)
                        }
                        findViewById<TextView>(R.id.valueFocus).text =
                            if (distance != null) {
                                "LOCK %.2f".format(distance)
                            } else "%.2f".format(settings.focusDiopters)
                        findViewById<ImageButton>(R.id.btnTapFocus)
                            .isSelected = distance != null ||
                            settings.tapFocusEnabled
                    }
                }
            },
            onActualFps = { fps ->
                // Panel FPS saja, diperbarui hemat.
                if (kotlin.math.abs(fps - lastShownActualFps) >= 0.1) {
                    lastShownActualFps = fps
                    runOnUiThread {
                        if (!isDestroyed) {
                            findViewById<Button>(R.id.btnFps).text =
                                "%.0f FPS".format(fps)
                        }
                    }
                }
            }
        )

        // Edge-to-edge Android 16: dock digeser inset manual.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyWindowInsets()
        applyCapabilities()
        // Garis rasio menunjukkan area yang benar-benar
        // terekam, selalu utuh di antara dock atas dan bar bawah.
        // Dihitung ulang tiap ukuran layar berubah.
        findViewById<View>(R.id.mainLayout)
            .addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                applyPreviewTransform()
            }
        wireButtons()
        loadLastRecordingThumbnail()
        wireMonitor()
        updateMonitorInfo(forceStorage = true)
        wireSliders()
        syncSlidersFromSettings()
        if (capabilities.oisPresent && !capabilities.oisOffSupported) {
            toast("Stabilizer: the HAL does not expose OIS OFF, OIS stays on")
        }
        // Preview selalu portrait: pinggir frame tegak mengikuti
        // rasio preview sejak frame pertama.
        syncFrameOverlay()
        refreshUiStates()
        watchOrientation()

        if (hasPermissions()) engine.start()
        requestPermissions()
    }

    override fun onResume() {
        super.onResume()
        // Gyro calibration may have been written from
        // About while this activity was paused; reload it
        // before refreshUiStates saves, or the stale copy
        // held here would overwrite the calibration.
        LensSettingsStore.loadGyro(this, settings)
        loadLastRecordingThumbnail()
        syncFrameOverlay()
        refreshUiStates()
        orientationListener?.enable()
        startMonitorLoop()
        if (::engine.isInitialized && hasPermissions()) engine.start()
    }

    override fun onPause() {
        // Leaving the app: synchronous commit, so a
        // swipe-kill right after cannot lose the last
        // settings before an async apply() flushes.
        LensSettingsStore.saveNow(this, settings)
        // Kamera dan loop monitor tidak jalan di background.
        // Rekaman aktif difinalisasi engine.stop, bukan dibiarkan
        // merekam tanpa UI terlihat.
        orientationListener?.disable()
        monitorHandler.removeCallbacksAndMessages(null)
        monitorLoopRunning = false
        if (::engine.isInitialized) engine.stop()
        super.onPause()
    }

    override fun onDestroy() {
        orientationListener?.disable()
        monitorHandler.removeCallbacksAndMessages(null)
        monitorLoopRunning = false
        monitorExecutor.shutdownNow()
        if (::engine.isInitialized) engine.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ UI

    /** Dock melayang tidak boleh tertutup notch atau navigation bar. */
    private fun applyWindowInsets() {
        val main = findViewById<View>(R.id.mainLayout)
        val topDock = findViewById<LinearLayout>(R.id.topDock)
        val density = resources.displayMetrics.density
        ViewCompat.setOnApplyWindowInsetsListener(main) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            val topParams = topDock.layoutParams as FrameLayout.LayoutParams
            topParams.topMargin = bars.top + (12 * density).toInt()
            topDock.layoutParams = topParams
            // Inset kiri/kanan (cutout samping, gesture bar) jadi
            // padding dock supaya bar tidak masuk area aman
            // perangkat di layar sempit maupun lebar.
            val sidePad = (8 * density).toInt()
            topDock.setPadding(
                bars.left + sidePad, topDock.paddingTop,
                bars.right + sidePad, topDock.paddingBottom
            )
            // Bar bawah full width menempel tepi layar: inset navigasi
            // jadi padding di dalam bar, bukan celah di bawahnya.
            val bottomDock = findViewById<LinearLayout>(R.id.bottomDock)
            bottomDock.setPadding(
                bars.left + sidePad,
                bottomDock.paddingTop,
                bars.right + sidePad,
                bars.bottom + (12 * density).toInt()
            )
            // Inset mengubah posisi dan tinggi dock tanpa mengubah
            // ukuran layar, jadi ruang aman frame dihitung ulang
            // sesudah layout berikutnya, bukan dari posisi lama.
            main.post { applyPreviewTransform() }
            insets
        }
    }

    /**
     * Universal: fitur yang tidak didukung HP ini dimatikan dan diberi
     * label jujur, bukan disembunyikan diam-diam atau dipaksakan.
     */
    private fun applyCapabilities() {
        // Lensa utama tetap terkunci di engine, tanpa badge di UI.
        findViewById<Button>(R.id.btnResolution).text =
            resolutionChipLabel()
        findViewById<Button>(R.id.btnFps).text =
            "${settings.fps} FPS"

        fun disable(view: View, label: String? = null) {
            view.isEnabled = false
            view.alpha = 0.38f
            if (view is Button && label != null) view.text = label
        }
        // Pilihan stabilizer yang tidak didukung HAL dimatikan jujur.
        // Both off butuh OIS OFF diekspos HAL, atau memang
        // none OIS sama sekali di HP ini.
        if (capabilities.oisPresent && !capabilities.oisOffSupported) {
            disable(findViewById(R.id.btnStabOff))
            disable(findViewById(R.id.btnStabEisOnly))
        }
        if (!capabilities.anyManual) {
            disable(findViewById(R.id.btnAdjust))
        }
        // Kontrol fokus tidak pernah dimatikan di sini. Satu-satunya
        // keadaan yang menahan slider fokus adalah Lock aktif, diatur
        // terpusat di refreshUiStates. Deteksi kemampuan HAL tidak
        // boleh membuat slider terasa mati di perangkat user.
        if (!capabilities.manualSensor) {
            listOf(R.id.seekIso, R.id.seekShutter, R.id.btnIsoAuto,
                R.id.btnIsoLock, R.id.btnShutterAuto,
                R.id.btnShutterLock)
                .forEach { disable(findViewById(it)) }
            findViewById<TextView>(R.id.labelIso).alpha = 0.38f
            findViewById<TextView>(R.id.labelShutter).alpha = 0.38f
            findViewById<TextView>(R.id.valueIso).text = "AUTO"
            findViewById<TextView>(R.id.valueShutter).text = "AUTO"
        }
        if (!capabilities.manualWhiteBalance) {
            listOf(R.id.seekWb, R.id.btnWbLock)
                .forEach { disable(findViewById(it)) }
            disable(findViewById(R.id.btnWbPreset), "Presets \u25be")
            wbPresetButtons().forEach { (button, _) -> disable(button) }
            findViewById<TextView>(R.id.labelWb).alpha = 0.38f
            findViewById<TextView>(R.id.valueWb).text = "AUTO"
        }
    }

    /** Satu tempat untuk semua state visual bar, panel, dan daftar. */
    private fun refreshUiStates() {
        LensSettingsStore.save(this, settings)
        // Baris stabilizer menunjukkan mode terpilih. Teks baris
        // adalah yang diminta, konfirmasi HAL datang
        // lewat toast dari CaptureResult, jadi keduanya tidak dicampur.
        val btnTorch = findViewById<ImageButton>(R.id.btnTorch)
        btnTorch.isSelected = settings.torchEnabled
        btnTorch.alpha = if (capabilities.torchSupported) 1f else 0.35f
        btnTorch.contentDescription =
            if (settings.torchEnabled) "Torch on" else "Torch off"
        val btnEis = findViewById<ImageButton>(R.id.btnEis)
        btnEis.contentDescription =
            "Stabilizer " + settings.stabilizerMode.chipLabel
        btnEis.isSelected = settings.stabilizerMode != StabilizerMode.OFF
        stabButtons().forEach { (button, mode) ->
            button.isSelected = mode == settings.stabilizerMode
        }
        findViewById<LinearLayout>(R.id.rustEisStrengthRow).visibility =
            if (settings.stabilizerMode.rustEisOn) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.valueRustEisStrength).text =
            settings.rustEisStrength.toString()
        val seekStrength = findViewById<SeekBar>(R.id.seekRustEisStrength)
        if (seekStrength.progress != settings.rustEisStrength) {
            seekStrength.progress = settings.rustEisStrength
        }
        syncDirectLogUi()
        // LOG depth section, LOG mode only.
        findViewById<View>(R.id.logDepthSection).visibility =
            if (outputPanelOpen) View.VISIBLE else View.GONE
        // PRESET rows: log choices only, codec is always
        // HEVC 10-bit. Alpha marks whether a 10-bit chain
        // can run at all; the row still applies either way
        // and the fallback is labelled at record time.
        val tenBitPossible = capabilities.dngRawSupported ||
            capabilities.tenBitChain.ready
        presetButtons.forEach { (button, preset) ->
            button.isSelected = preset == settings.logPreset
            button.alpha = if (tenBitPossible) 1f else 0.45f
            button.text = preset.rowLabel +
                if (tenBitPossible) "" else " N/A"
        }
        findViewById<Button>(R.id.btnBitrate).text =
            "Bitrate: " + bitrateBarLabel() + "  \u25be"
        findViewById<Button>(R.id.btnPreviewLut).text =
            "Preview LUT: " +
                if (settings.previewLut) "On" else "Off"
        findViewById<TextView>(R.id.logDepthNote).text =
            if (capabilities.dngRawSupported) {
                "${settings.logPreset.label} preset: " +
                    "${settings.logTransferCurve.label} / " +
                    "${settings.logGamut.label}, HEVC " +
                    "10-bit, Bayer pipeline first, " +
                    "labelled fallback if it cannot run. " +
                    "Idle preview follows the selected " +
                    "log curve (HAL tonemap, gamut not " +
                    "applied); while recording, preview " +
                    "and file share the selected curve " +
                    "and gamut matrix. " +
                    "WB gains from the HAL are applied in " +
                    "the Bayer pipeline; absolute colour " +
                    "is approximate (no HAL colour " +
                    "correction matrix is composed) and " +
                    "the container is tagged BT.2020, so " +
                    "the selected gamut/curve must be " +
                    "reinterpreted in grading."
            } else {
                capabilities.tenBitChain.summary() +
                    " Recording will be labelled 8-bit."
            }
        if (!engine.isRecording) {
            findViewById<Button>(R.id.btnRecord).background =
                recordBg(false)
        }
        val btnAdjust = findViewById<Button>(R.id.btnAdjust)
        val adjustActive = settings.manualEnabled
        val btnFocus = findViewById<Button>(R.id.btnFocus)
        btnFocus.isSelected = focusPanelOpen ||
            settings.focusLocked
        btnFocus.text = if (settings.focusLocked) {
            "FOCUS \u25cf"
        } else {
            "FOCUS"
        }
        val btnWb = findViewById<Button>(R.id.btnWb)
        btnWb.isSelected = wbPanelOpen ||
            !settings.wbAuto || settings.wbLocked
        btnWb.text = if (!settings.wbAuto || settings.wbLocked) {
            "WB \u25cf"
        } else {
            "WB"
        }
        btnAdjust.isSelected = adjustPanelOpen || adjustActive
        btnAdjust.text = if (adjustActive) {
            "ADJUST \u25cf"
        } else {
            "ADJUST"
        }
        findViewById<Button>(R.id.btnTabOutput).isSelected =
            outputPanelOpen
        val btnResolutionPanel = findViewById<Button>(R.id.btnResolution)
        btnResolutionPanel.isEnabled = true
        btnResolutionPanel.alpha = 1f
        btnResolutionPanel.text = resolutionChipLabel()
        if (lastShownActualFps <= 0.0) {
            findViewById<Button>(R.id.btnFps).text =
                "${settings.fps} FPS"
        }
        val btnRatioRow = findViewById<ImageButton>(R.id.btnRatio)
        btnRatioRow.isEnabled = true
        btnRatioRow.alpha = 1f
        btnRatioRow.contentDescription =
            "Ratio " + settings.aspectRatio.label
        ratioButtons().forEach { (button, ratio) ->
            button.isSelected = ratio == settings.aspectRatio
            button.text =
                if (ratio == AspectRatio.FULL_SENSOR) "Full"
                else ratio.label
            button.isEnabled = true
            button.alpha = 1f
        }
        val btnFocusLock = findViewById<Button>(R.id.btnFocusLock)
        btnFocusLock.isSelected = settings.focusLocked
        btnFocusLock.text = "LOCK"
        findViewById<Button>(R.id.btnFocusLandscape).isSelected =
            settings.landscapeFocus
        findViewById<Button>(R.id.btnIsoAuto).isSelected = settings.isoAuto
        findViewById<Button>(R.id.btnIsoAuto).text =
            if (engine.isoTapLocked()) "AUTO \u25cf" else "AUTO"
        findViewById<Button>(R.id.btnShutterAuto).isSelected =
            settings.shutterAuto
        findViewById<Button>(R.id.btnIsoLock).isSelected =
            settings.isoLocked
        findViewById<Button>(R.id.btnShutterLock).isSelected =
            settings.shutterLocked
        findViewById<Button>(R.id.btnWbLock).isSelected =
            settings.wbLocked
        findViewById<Button>(R.id.btnMonHistogram).isSelected =
            settings.histogramEnabled
        findViewById<Button>(R.id.btnMonZebra).isSelected =
            settings.zebraEnabled
        findViewById<Button>(R.id.btnMonPeaking).isSelected =
            settings.peakingEnabled
        findViewById<Button>(R.id.btnMonFalseColor).isSelected =
            settings.falseColorEnabled
        findViewById<ImageButton>(R.id.btnTapFocus).isSelected =
            settings.tapFocusEnabled
        findViewById<ImageButton>(R.id.btnMonitor).isSelected =
            settings.histogramEnabled || settings.zebraEnabled ||
                settings.peakingEnabled ||
                settings.falseColorEnabled
        btnFocusLock.isEnabled = true
        btnFocusLock.alpha = 1f
        syncWbUi()
        val focusAlpha = if (settings.focusLocked) 0.35f else 1f
        val seekFocus = findViewById<SeekBar>(R.id.seekFocus)
        seekFocus.alpha = focusAlpha
        seekFocus.isEnabled = !settings.focusLocked
        engine.tapLockedDistanceDiopters()?.let { distance ->
            findViewById<TextView>(R.id.valueFocus).text =
                "LOCK %.2f".format(distance)
        }
        seekFocus.isClickable = seekFocus.isEnabled
        seekFocus.isFocusable = seekFocus.isEnabled
        fun rowEnabled(
            seekId: Int, locked: Boolean, supported: Boolean
        ) {
            val seek = findViewById<View>(seekId)
            seek.isEnabled = supported && !locked
            seek.alpha =
                if (!supported) 0.38f
                else if (locked) 0.45f else 1f
        }
        rowEnabled(
            R.id.seekIso,
            settings.isoLocked, capabilities.manualSensor
        )
        rowEnabled(
            R.id.seekShutter,
            settings.shutterLocked, capabilities.manualSensor
        )
        rowEnabled(
            R.id.seekWb,
            settings.wbLocked, capabilities.manualWhiteBalance
        )
        findViewById<TextView>(R.id.labelFocus).alpha = focusAlpha
        findViewById<TextView>(R.id.valueFocus).alpha = focusAlpha
        val frame = findViewById<View>(R.id.focusFrame)
        frame.visibility =
            if (settings.focusControl == FocusControl.MANUAL ||
                settings.focusLocked
            ) View.VISIBLE else View.GONE
        frame.setBackgroundResource(
            if (settings.focusLocked) {
                R.drawable.bg_focus_frame_locked
            } else {
                R.drawable.bg_focus_frame
            }
        )
        syncNotchDocks()
        syncPanelReadouts()
    }

    // ------------------------------------------------ LOG UI

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).roundToInt()

    private fun roundedBg(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    /**
     * Modern simple record button: thin cream ring with a
     * red dot inside; while recording the dot becomes a
     * small rounded square. No glyph text.
     */
    private fun recordBg(recording: Boolean): LayerDrawable {
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x33000000)
            setStroke(dp(3), 0xFFF5F0E8.toInt())
        }
        val inner = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = if (recording) {
                dp(8).toFloat()
            } else {
                dp(37).toFloat()
            }
            setColor(0xFFE63A2E.toInt())
        }
        val inset = if (recording) dp(23) else dp(11)
        return LayerDrawable(arrayOf(ring, inner)).apply {
            setLayerInset(1, inset, inset, inset, inset)
        }
    }

    private fun codecBarLabel(): String = "HEVC (10 Bit)"

    private fun bitrateBarLabel(): String =
        if (settings.videoBitrateMbps > 0) {
            "${settings.videoBitrateMbps} Mbps"
        } else {
            "Auto Mbps"
        }

    /** Legacy 8-bit fallback fields: S-Log3 is neither
        HLG nor BT.709, so both stay AUTO (S-Log3-like). */
    private fun syncLegacyColor() {
        settings.logColorSpace = LogColorSpace.AUTO
        settings.logTransfer = LogTransfer.AUTO
    }

    /** PRESET picks a log (curve + native gamut),
        never a codec; codec stays HEVC 10-bit. */
    private fun applyPreset(preset: LogPreset) {
        if (engine.isRecording) {
            toast("Stop recording before changing preset")
            return
        }
        settings.applyLogPreset(preset)
        syncLegacyColor()
        toast(
            "${preset.label} preset: ${preset.curve.label}" +
                " / ${preset.gamut.label}, " +
                codecBarLabel()
        )
        refreshUiStates()
        engine.refreshSettings()
    }

    private fun applyBitrate(mbps: Int) {
        if (engine.isRecording) {
            toast("Stop recording before changing bitrate")
            return
        }
        settings.videoBitrateMbps = mbps
        toast(
            if (mbps > 0) {
                "Bitrate $mbps Mbps requested, effective " +
                    "${engine.effectiveBitrateBps() / 1_000_000} Mbps"
            } else {
                "Bitrate Auto, effective " +
                    "${engine.effectiveBitrateBps() / 1_000_000} Mbps"
            }
        )
        refreshUiStates()
    }

    /**
     * Navy dropdown list like the reference: a tall column on
     * the side of the tapped field, white labels, selected row
     * highlighted. Clean-room, drawn with plain views.
     */
    private fun showDropdown(
        anchor: View,
        labels: List<String>,
        selectedIndex: Int,
        onPick: (Int) -> Unit
    ) {
        dropdownPopup?.dismiss()
        val main = findViewById<View>(R.id.mainLayout)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xF2000000.toInt())
        }
        labels.forEachIndexed { index, label ->
            val item = TextView(this).apply {
                text = label
                setTextColor(0xFFF5F0E8.toInt())
                textSize = 16f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(16), dp(18), dp(16))
                if (index == selectedIndex) {
                    setBackgroundColor(0x33FFFFFF.toInt())
                }
                isClickable = true
                setOnClickListener {
                    dropdownPopup?.dismiss()
                    onPick(index)
                }
            }
            column.addView(
                item,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xF2000000.toInt())
            addView(column)
        }
        val width = (main.width * 0.46f).roundToInt()
            .coerceIn(dp(230), dp(370))
        val height = (main.height * 0.72f).roundToInt()
            .coerceAtLeast(dp(280))
        val popup = PopupWindow(scroll, width, height, true).apply {
            isOutsideTouchable = true
            elevation = dp(10).toFloat()
        }
        dropdownPopup = popup
        val anchorLoc = IntArray(2)
        val mainLoc = IntArray(2)
        anchor.getLocationOnScreen(anchorLoc)
        main.getLocationOnScreen(mainLoc)
        val anchorLeft = anchorLoc[0] - mainLoc[0]
        val anchorTop = anchorLoc[1] - mainLoc[1]
        val x = if (anchorLeft + anchor.width / 2 > main.width / 2) {
            (anchorLeft + anchor.width - width)
                .coerceAtLeast(dp(4))
        } else {
            anchorLeft.coerceAtLeast(dp(4))
        }
        val y = if (anchorTop > main.height / 2) {
            (anchorTop + anchor.height - height)
                .coerceAtLeast(dp(4))
        } else {
            anchorTop + anchor.height
        }
        popup.showAtLocation(
            main, Gravity.NO_GRAVITY,
            mainLoc[0] + x, mainLoc[1] + y
        )
    }

    private fun showBitrateDropdown(anchor: View) {
        val options = listOf(0, 16, 30, 50, 75, 100, 150)
        showDropdown(
            anchor,
            options.map {
                if (it == 0) "Auto" else "$it Mbps"
            },
            options.indexOf(settings.videoBitrateMbps)
        ) { applyBitrate(options[it]) }
    }

    private fun selectTab(tab: String) {
        activeTab = tab
        syncDirectLogUi()
    }

    /**
     * Notch dock state: active item gets the raised white
     * circle/pill in the scooped notch, black icon/text.
     * Top dock flipped (circle hangs below), bottom mode
     * bar circle rises above. Colours black and white.
     */
    private fun syncNotchDocks() {
        val density = resources.displayMetrics.density
        fun whiteOval(): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        fun whitePill(): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 20f * density
            setColor(Color.WHITE)
        }
        val topIds = listOf(
            R.id.btnAbout, R.id.btnRefreshCamera, R.id.btnMonitor,
            R.id.btnRatio, R.id.btnEis, R.id.btnTapFocus, R.id.btnTorch
        )
        val topActive = when {
            monitorMenuOpen -> R.id.btnMonitor
            ratioMenuOpen -> R.id.btnRatio
            stabMenuOpen -> R.id.btnEis
            // Tap focus and torch are plain toggles with no
            // menu: no waterdrop style for them.
            else -> -1
        }
        val topDock = findViewById<LinearLayout>(R.id.topDock)
        topIds.forEach { id ->
            val button = findViewById<ImageButton>(id)
            if (id == topActive) {
                button.background = whiteOval()
                button.setColorFilter(Color.BLACK)
                button.translationY = 14f * density
            } else {
                button.setBackgroundResource(R.drawable.bg_chip)
                button.clearColorFilter()
                button.translationY = 0f
            }
        }
        topDock.post {
            val active = if (topActive > 0) {
                findViewById<ImageButton>(topActive)
            } else null
            topDockBg?.notchCenterX = if (active != null) {
                active.left + active.width / 2f
            } else -1f
            topDockBg?.notchRadius = 34f * density
        }
        val bottomActive = when {
            resolutionMenuOpen -> R.id.btnResolution
            fpsMenuOpen -> R.id.btnFps
            outputPanelOpen -> R.id.btnTabOutput
            adjustPanelOpen -> R.id.btnAdjust
            focusPanelOpen -> R.id.btnFocus
            wbPanelOpen -> R.id.btnWb
            else -> -1
        }
        val bottomIds = listOf(
            R.id.btnResolution, R.id.btnFps, R.id.btnTabOutput,
            R.id.btnAdjust, R.id.btnFocus, R.id.btnWb
        )
        val modeBar = findViewById<LinearLayout>(R.id.modeBar)
        bottomIds.forEach { id ->
            val button = findViewById<Button>(id)
            if (id == bottomActive) {
                button.background = whitePill()
                button.setTextColor(Color.BLACK)
                button.translationY = -14f * density
            } else {
                button.background =
                    roundedBg(Color.TRANSPARENT, 8)
                button.setTextColor(0xFFF5F0E8.toInt())
                button.translationY = 0f
            }
        }
        modeBar.post {
            val active = if (bottomActive > 0) {
                findViewById<Button>(bottomActive)
            } else null
            modeBarBg?.notchCenterX = if (active != null) {
                active.left + active.width / 2f
            } else -1f
            modeBarBg?.notchRadius = 42f * density
        }
    }

    /**
     * Bottom panels are mutually exclusive: PRESET, ADJUST,
     * FOCUS and WB share the space just above the bottom
     * dock, so opening one closes the other three. Closing
     * cancels any fade still running, otherwise its end
     * action could hide a panel that was just reopened.
     */
    private fun closeBottomPanelsExcept(keep: String) {
        if (keep != "preset" && outputPanelOpen) {
            outputPanelOpen = false
            findViewById<View>(R.id.logDepthSection)
                .visibility = View.GONE
        }
        if (keep != "adjust" && adjustPanelOpen) {
            adjustPanelOpen = false
            findViewById<LinearLayout>(R.id.adjustPanel).apply {
                animate().cancel()
                visibility = View.GONE
            }
        }
        if (keep != "focus" && focusPanelOpen) {
            focusPanelOpen = false
            findViewById<LinearLayout>(R.id.focusPanel).apply {
                animate().cancel()
                visibility = View.GONE
            }
        }
        if (keep != "fps" && fpsMenuOpen) {
            fpsMenuOpen = false
            findViewById<LinearLayout>(R.id.fpsMenu)
                .visibility = View.GONE
        }
        if (keep != "resolution" && resolutionMenuOpen) {
            resolutionMenuOpen = false
            findViewById<LinearLayout>(R.id.resolutionMenu)
                .visibility = View.GONE
        }
        if (keep != "wb" && wbPanelOpen) {
            wbPanelOpen = false
            wbMenuOpen = false
            findViewById<LinearLayout>(R.id.wbPanel).apply {
                animate().cancel()
                visibility = View.GONE
            }
            findViewById<LinearLayout>(R.id.wbMenu)
                .visibility = View.GONE
        }
    }

    /**
     * Show a bottom panel (ADJUST/FOCUS/WB) with the same
     * fade and rotation fitting for all three. Jangan
     * bringToFront(): panel dan dock bawah adalah anak
     * LinearLayout vertikal yang sama, jadi mengubah urutan
     * anak memindahkan panel ke bawah dock dan mendorong
     * dock naik ke tengah. Urutan layout tetap, panel di
     * atas dock; elevation saja cukup untuk gambar dan
     * sentuhan di atas dock. Posisi, skala dan rotasi
     * dihitung applyMenuRotation dari rotasi perangkat
     * supaya panel landscape utuh, tidak tercrop, dan
     * terkunci tegak seperti panel lain.
     */
    private fun showBottomPanel(panel: LinearLayout) {
        // Batalkan animasi tutup yang masih jalan, kalau tidak
        // withEndAction-nya menyembunyikan panel yang baru
        // dibuka dan kontrol di dalamnya terasa mati.
        panel.animate().cancel()
        panel.elevation = 12f * resources.displayMetrics.density
        panel.isClickable = true
        panel.visibility = View.VISIBLE
        panel.alpha = 0f
        panel.post { applyMenuRotation() }
        panel.animate().alpha(1f).setDuration(180).start()
    }

    private fun hideBottomPanel(panel: LinearLayout) {
        panel.animate().alpha(0f).setDuration(150)
            .withEndAction { panel.visibility = View.GONE }
            .start()
    }

    private fun setOutputPanelOpen(open: Boolean) {
        outputPanelOpen = open
        if (open) closeBottomPanelsExcept("preset")
        findViewById<View>(R.id.logDepthSection)
            .visibility = if (open) View.VISIBLE else View.GONE
        refreshUiStates()
    }

    private fun resolutionChipLabel(): String {
        val h = minOf(settings.videoSize.width, settings.videoSize.height)
        return when {
            h >= 2160 -> "4K"
            h >= 1440 -> "1440p"
            h >= 1080 -> "1080p"
            else -> "${settings.videoSize.width}x${settings.videoSize.height}"
        }
    }

    /** Mode-bar state and the small right-side readout. */
    private fun syncDirectLogUi() {
        findViewById<FrameLayout>(R.id.histogramBox).visibility =
            if (settings.histogramEnabled) View.VISIBLE
            else View.GONE
        // Idle preview tonemap follows the selected preset
        // curve since 1.3.16; gamut applies only in the
        // Bayer recording pipeline. Label it honestly.
        findViewById<TextView>(R.id.txtHistLabel).text =
            if (engine.isRecording) {
                settings.logTransferCurve.label
            } else {
                "Preview ${settings.logPreset.label} curve idle"
            }
        val zoomText =
            if (settings.zoomRatio ==
                settings.zoomRatio.toInt().toFloat()
            ) {
                "${settings.zoomRatio.toInt()}X"
            } else {
                "${settings.zoomRatio}X"
            }
        findViewById<Button>(R.id.btnLens).text = zoomText
        syncPanelReadouts()
    }

    /**
     * The only preview readout: camera settings in one
     * horizontal row, plain text, no box, fixed vertically
     * at the right edge in portrait and landscape alike
     * (placement in fitCameraSettingsRotation).
     */
    private fun syncPanelReadouts() {
        val focal = capabilities.equivalentFocalMm
            .takeIf { it > 0f } ?: capabilities.focalLengthMm
        val items = mutableListOf<String>()
        items += "LOG"
        items += "HEVC 10-bit"
        items += settings.logPreset.label
        items += settings.logTransferCurve.label
        items += settings.logGamut.label
        items += "${settings.videoSize.width}x" +
            "${settings.videoSize.height}"
        items += "${settings.fps} FPS"
        items += bitrateBarLabel()
        val exposure = if (settings.shutterAuto ||
            !capabilities.manualSensor
        ) {
            "AUTO"
        } else {
            "1/${ShutterMath.denominator(settings.exposureTimeNs)}"
        }
        val iso = if (settings.isoAuto ||
            !capabilities.manualSensor
        ) {
            "AUTO"
        } else {
            "${settings.iso}"
        }
        items += "ISO $iso"
        items += exposure
        items += "EV " +
            "%+.2f".format(settings.exposureCompensationEv)
        val diopters = when {
            settings.landscapeFocus -> 0f
            settings.focusLocked -> settings.lockedFocusDiopters
            else -> engine.tapLockedDistanceDiopters()
                ?: settings.focusDiopters
        }
        val focus = if (diopters > 0.05f) {
            "%.2fm".format(1f / diopters)
        } else {
            "\u221em"
        }
        val temp = if (settings.wbAuto) {
            "AUTO"
        } else {
            "${settings.wbKelvin}K"
        }
        if (focal > 0f) items += "${focal.roundToInt()}mm"
        items += "FOCUS $focus"
        items += "WB $temp"
        val active = mutableListOf<String>()
        if (settings.stabilizerMode != StabilizerMode.OFF) {
            active += settings.stabilizerMode.chipLabel
        }
        if (settings.histogramEnabled) active += "HISTOGRAM"
        if (settings.zebraEnabled) active += "ZEBRA"
        if (settings.peakingEnabled) active += "PEAKING"
        if (settings.falseColorEnabled) active += "FALSE COLOR"
        if (settings.tapFocusEnabled) active += "TAP FOCUS"
        if (settings.torchEnabled) active += "TORCH"
        items += active
        fixedStatusText?.let { items += it }
        if (engine.isRecording) {
            items += "\u25cf $lastRecordTimerText"
            items += "%.0f dB".format(lastRecordDb)
        }
        val readout = findViewById<TextView>(R.id.txtCameraSettings)
        val text = items.joinToString(" \u00b7 ")
        if (readout.text.toString() != text) {
            readout.text = text
        }
        // Re-anchor on every sync, not only on text change:
        // panel open/close and rotation must never leave the
        // readout shifted from its fixed right-edge position.
        readout.post { fitCameraSettingsRotation() }
    }

    private fun wireButtons() {
        // Every function has exactly one control. PRESET opens
        // the preset panel; ADJUST opens ISO/shutter/EV; FOCUS
        // opens the focus slider and LOCK; WB opens
        // its own white balance panel; MONITOR
        // holds the preview tools; ratio, stabilizer, torch
        // and refresh live in the top dock only.
        findViewById<Button>(R.id.btnTabOutput)
            .setOnClickListener {
                selectTab("output")
                setOutputPanelOpen(!outputPanelOpen)
            }
        findViewById<Button>(R.id.btnBitrate)
            .setOnClickListener { showBitrateDropdown(it) }
        findViewById<Button>(R.id.btnPreviewLut)
            .setOnClickListener {
                if (engine.isRecording) {
                    toast(
                        "Stop recording before changing " +
                            "Preview LUT"
                    )
                    return@setOnClickListener
                }
                settings.previewLut = !settings.previewLut
                toast(
                    if (settings.previewLut)
                        "Preview LUT on, file stays clean LOG"
                    else "Preview LUT off"
                )
                refreshUiStates()
            }
        findViewById<Button>(R.id.btnRender)
            .setOnClickListener {
                if (engine.isRecording) {
                    toast("Stop recording before rendering")
                    return@setOnClickListener
                }
                startActivity(
                    Intent(this, RenderActivity::class.java)
                )
            }
        // PRESET log rows from LogPreset, one row per
        // log; bitrate row below them stays in layout.
        val presetList =
            findViewById<LinearLayout>(R.id.presetList)
        presetButtons = LogPreset.values().map { preset ->
            val row = Button(this, null, 0, R.style.ProListRow)
            row.minHeight = (40 * resources.displayMetrics.density).toInt()
            row.height = (40 * resources.displayMetrics.density).toInt()
            row.textSize = 13f
            row.text = preset.rowLabel
            row.contentDescription =
                "${preset.label} preset, " +
                    "${preset.curve.label}, " +
                    "${preset.gamut.label}, HEVC 10-bit"
            row.setOnClickListener { applyPreset(preset) }
            presetList.addView(row)
            row to preset
        }
        // Zoom chip: main lens only, tap cycles digital crop.
        findViewById<Button>(R.id.btnLens).setOnClickListener {
            val next = ProModeLogic.nextZoom(settings.zoomRatio)
            engine.setZoom(next)
            toast(
                "Main lens, ${next.toInt()}X digital crop zoom"
            )
            refreshUiStates()
        }
        // Top dock logo (existing Aether logo) opens About.
        findViewById<ImageButton>(R.id.btnAbout).setOnClickListener {
            startActivity(Intent(this, AboutActivity::class.java))
        }
        // Gallery thumbnail left of record opens the gallery.
        findViewById<ImageView>(R.id.btnGallery).setOnClickListener {
            openGallery()
        }
        findViewById<ImageButton>(R.id.btnRefreshCamera).setOnClickListener {
            if (engine.isRecording) {
                toast("Stop recording before refreshing the camera")
                return@setOnClickListener
            }
            toast("Refresh camera")
            engine.stop(); engine.start()
        }
        findViewById<ImageButton>(R.id.btnTorch).setOnClickListener {
            if (!capabilities.torchSupported) {
                toast("Flash/torch is not available on this device")
                return@setOnClickListener
            }
            settings.torchEnabled = !settings.torchEnabled
            toast(if (settings.torchEnabled) "Torch on" else "Torch off")
            refreshUiStates()
            engine.refreshSettings()
        }
        // Baris stabilizer membuka daftar pilihan Camera2.
        findViewById<ImageButton>(R.id.btnEis).setOnClickListener {
            stabMenuOpen = !stabMenuOpen
            ratioMenuOpen = false
            monitorMenuOpen = false
            findViewById<LinearLayout>(R.id.monitorMenu).visibility = View.GONE
            findViewById<LinearLayout>(R.id.ratioMenu).visibility = View.GONE
            // Menu stabilizer selalu tepat di bawah dock atas,
            // bukan di bawah layar. Posisikan ulang dari dock
            // yang sebenarnya sebelum menu ditampilkan.
            val main = findViewById<View>(R.id.mainLayout)
            syncMonitorOverlay(main.width, main.height)
            val menu = findViewById<LinearLayout>(R.id.stabMenu)
            menu.rotation = 0f
            menu.visibility = if (stabMenuOpen) View.VISIBLE else View.GONE
            refreshUiStates()
        }
        stabButtons().forEach { (button, mode) ->
            button.setOnClickListener {
                if (engine.isRecording) {
                    toast("Stop recording before changing stabilization")
                    return@setOnClickListener
                }
                if (!mode.oisOn &&
                    capabilities.oisPresent && !capabilities.oisOffSupported
                ) {
                    toast("This device HAL does not expose OIS OFF; OIS cannot be disabled from the app")
                    return@setOnClickListener
                }
                if (mode.rustEisOn && !engine.hasGyroscope()) {
                    toast("Rust EIS needs a gyroscope; this device has none")
                    return@setOnClickListener
                }
                settings.stabilizerMode = mode
                stabMenuOpen = false
                findViewById<LinearLayout>(R.id.stabMenu).visibility =
                    if (stabMenuOpen) View.VISIBLE else View.GONE
                toast(
                    when (mode) {
                        StabilizerMode.OFF ->
                            "Stabilization off, waiting for HAL confirmation"
                        StabilizerMode.OIS_RUST_EIS ->
                            "OIS + Rust EIS on, HAL EIS off"
                        StabilizerMode.RUST_EIS ->
                            "Rust EIS on, OIS and HAL EIS off"
                        StabilizerMode.OIS_ONLY -> "OIS only, EIS off"
                    }
                )
                refreshUiStates()
                // Sesi dibuat ulang supaya mode masuk sebagai session
                // parameter sejak awal, bukan diubah di tengah sesi
                // yang bisa diabaikan HAL.
                engine.resetStabilizerConfirmation()
                engine.stop(); engine.start()
            }
        }

        findViewById<SeekBar>(R.id.seekRustEisStrength)
            .setOnSeekBarChangeListener(slider { progress ->
                settings.rustEisStrength = progress.coerceIn(0, 100)
                refreshUiStates()
                engine.refreshSettings()
            })

        // Resolution and FPS are menus now; the dock chips
        // stay dynamic, always showing the selected value.
        val resolutionMenu =
            findViewById<LinearLayout>(R.id.resolutionMenu)
        resolutions.forEachIndexed { index, (_, label) ->
            val row = Button(this, null, 0, R.style.ProListRow)
            row.text = label
            row.setOnClickListener {
                if (engine.isRecording) {
                    toast("Stop recording before changing resolution")
                    return@setOnClickListener
                }
                resolutionIndex = index
                settings.baseResolution = resolutions[index].first
                resolutionMenuOpen = false
                resolutionMenu.visibility = View.GONE
                applyAspectRatio(announce = false)
                refreshUiStates()
                engine.stop(); engine.start()
            }
            resolutionMenu.addView(row)
        }
        findViewById<Button>(R.id.btnResolution)
            .setOnClickListener {
                resolutionMenuOpen = !resolutionMenuOpen
                if (resolutionMenuOpen) {
                    closeBottomPanelsExcept("resolution")
                }
                resolutionMenu.visibility =
                    if (resolutionMenuOpen) View.VISIBLE else View.GONE
                refreshUiStates()
            }

        findViewById<ImageButton>(R.id.btnMonitor).setOnClickListener {
            monitorMenuOpen = !monitorMenuOpen
            ratioMenuOpen = false
            stabMenuOpen = false
            findViewById<LinearLayout>(R.id.ratioMenu).visibility = View.GONE
            findViewById<LinearLayout>(R.id.stabMenu).visibility = View.GONE
            findViewById<LinearLayout>(R.id.monitorMenu).visibility =
                if (monitorMenuOpen) View.VISIBLE else View.GONE
            if (monitorMenuOpen) {
                updateMonitorInfo(forceStorage = true)
                val main = findViewById<View>(R.id.mainLayout)
                syncMonitorOverlay(main.width, main.height)
                findViewById<LinearLayout>(R.id.monitorMenu).post {
                    applyMenuRotation()
                }
            }
            refreshUiStates()
        }
        val fpsMenu = findViewById<LinearLayout>(R.id.fpsMenu)
        fpsOptions.forEachIndexed { index, fps ->
            val row = Button(this, null, 0, R.style.ProListRow)
            row.text = "$fps FPS"
            row.setOnClickListener {
                if (engine.isRecording) {
                    toast("Stop recording before changing frame rate")
                    return@setOnClickListener
                }
                fpsIndex = index
                settings.fps = fpsOptions[index]
                lastShownActualFps = 0.0
                fpsMenuOpen = false
                fpsMenu.visibility = View.GONE
                findViewById<Button>(R.id.btnFps).text =
                    "${settings.fps} FPS"
                refreshUiStates()
                engine.refreshSettings()
            }
            fpsMenu.addView(row)
        }
        findViewById<Button>(R.id.btnFps).setOnClickListener {
            fpsMenuOpen = !fpsMenuOpen
            if (fpsMenuOpen) closeBottomPanelsExcept("fps")
            fpsMenu.visibility =
                if (fpsMenuOpen) View.VISIBLE else View.GONE
            refreshUiStates()
        }

        // Zoom lives on the dock chip only, no zoom pill.

        // ADJUST: ISO, shutter and EV sliders only. Focus
        // and WB have their own chips and panels.
        findViewById<Button>(R.id.btnAdjust).setOnClickListener {
            adjustPanelOpen = !adjustPanelOpen
            activeTab = if (adjustPanelOpen) "quick" else "output"
            val panel = findViewById<LinearLayout>(R.id.adjustPanel)
            if (adjustPanelOpen) {
                closeBottomPanelsExcept("adjust")
                syncSlidersFromSettings()
                syncEvUi()
                showBottomPanel(panel)
            } else {
                hideBottomPanel(panel)
            }
            refreshUiStates()
        }

        // FOCUS menu sendiri di dock bawah, sebelah kanan
        // ADJUST: slider fokus dan LOCK pindah keluar panel
        // ADJUST, id dan jalur request-nya sama persis
        // (applyFocus lewat wireSliders). Panel kompak satu
        // baris, nempel sedikit di atas dock bawah, rotasi
        // terkunci tegak lewat applyMenuRotation seperti
        // panel bawah lain.
        findViewById<Button>(R.id.btnFocus).setOnClickListener {
            focusPanelOpen = !focusPanelOpen
            val panel = findViewById<LinearLayout>(R.id.focusPanel)
            if (focusPanelOpen) {
                closeBottomPanelsExcept("focus")
                // Thumb dan nilai harus mewakili dioptri yang
                // dipakai sebelum panel terlihat, sama seperti
                // saat slider masih di panel ADJUST.
                syncSlidersFromSettings()
                showBottomPanel(panel)
                DebugLog.log("Focus panel opened: focusControl=${settings.focusControl} lock=${settings.focusLocked} tap=${settings.tapFocusEnabled} sliderEnabled=${findViewById<SeekBar>(R.id.seekFocus).isEnabled}")
            } else {
                hideBottomPanel(panel)
            }
            refreshUiStates()
        }

        // WB menu sendiri di dock bawah, sebelah kanan FOCUS:
        // slider Kelvin, preset, dan LOCK, jalur request-nya
        // sama persis (applyWb).
        findViewById<Button>(R.id.btnWb).setOnClickListener {
            wbPanelOpen = !wbPanelOpen
            val panel = findViewById<LinearLayout>(R.id.wbPanel)
            if (wbPanelOpen) {
                closeBottomPanelsExcept("wb")
                syncWbUi()
                showBottomPanel(panel)
            } else {
                wbMenuOpen = false
                findViewById<LinearLayout>(R.id.wbMenu)
                    .visibility = View.GONE
                hideBottomPanel(panel)
            }
            refreshUiStates()
        }

        findViewById<Button>(R.id.btnAdjustReset).setOnClickListener {
            // Reset never touches focus-Auto: it does not exist.
            // Focus stays manual at the last distance (pure logic
            // in LensSettings.resetManualPanel, unit tested).
            val hadTap = settings.tapFocusEnabled ||
                settings.tapFocusU >= 0f || settings.tapFocusV >= 0f
            settings.resetManualPanel()
            syncEvUi()
            if (hadTap) { syncFrameOverlay(); engine.clearTapFocus() }
            findViewById<TextView>(R.id.valueFocus).text = "%.2f".format(settings.focusDiopters)
            // Posisi slider fokus disinkronkan ulang ke dioptri terakhir
            // dan state enabled/alpha slider plus tombol Kunci ditegaskan
            // lagi lewat refreshUiStates. Reset mengembalikan ISO/SS/WB ke auto, fokus tetap manual,
            // tapi slider dan kunci harus langsung bisa dipakai lagi.
            syncSlidersFromSettings()
            toast("Reset done; focus stays manual, no autofocus")
            refreshUiStates()
            engine.holdManualFocus()
        }

        val btnFocusLock = findViewById<Button>(R.id.btnFocusLock)
        btnFocusLock.setOnClickListener {
            settings.landscapeFocus = false
            if (settings.focusLocked) {
                settings.focusLocked = false
                settings.focusControl = FocusControl.MANUAL
                settings.focusDiopters = settings.lockedFocusDiopters
                findViewById<TextView>(R.id.valueFocus).text =
                    "%.2f".format(settings.focusDiopters)
                toast("Focus lock released, manual retained")
            } else {
                // Baca posisi slider saat ini langsung, bukan dioptri lama
                // di settings yang bisa basi sesudah Reset. Jadi Kunci
                // yang ditekan tepat sesudah Reset tetap mengunci jarak
                // yang terlihat di slider.
                val seekFocus = findViewById<SeekBar>(R.id.seekFocus)
                val max = engine.manualRanges().maxFocusDiopters
                    .takeIf { it > 0f } ?: capabilities.maxFocusDiopters
                settings.focusDiopters =
                    FocusRequestLogic.sliderDistance(seekFocus.progress, max)
                settings.lockedFocusDiopters = settings.focusDiopters
                settings.focusLocked = true
                settings.focusControl = FocusControl.MANUAL
                selectManualFocus()
                val d = settings.lockedFocusDiopters
                toast(
                    if (d > 0.05f) "Focus locked at approximately %.1f m".format(1f / d)
                    else "Focus locked at infinity"
                )
            }
            refreshUiStates()
            engine.refreshSettings()
        }

        // LANDSCAPE seperti Lens biasa: fokus pemandangan di
        // tak hingga, AF OFF, lepas hanya bila dimatikan,
        // di-tap, atau slider manual digeser.
        findViewById<Button>(R.id.btnFocusLandscape)
            .setOnClickListener {
                if (settings.landscapeFocus) {
                    settings.landscapeFocus = false
                    settings.focusControl = FocusControl.MANUAL
                    findViewById<TextView>(R.id.valueFocus).text =
                        "%.2f".format(settings.focusDiopters)
                    toast("Landscape focus off, manual retained")
                } else {
                    settings.landscapeFocus = true
                    settings.focusLocked = false
                    settings.focusControl = FocusControl.MANUAL
                    selectManualFocus()
                    findViewById<TextView>(R.id.valueFocus).text =
                        "\u221e"
                    toast("Landscape focus at infinity")
                }
                LensSettingsStore.save(this, settings)
                refreshUiStates()
                engine.refreshSettings()
            }

        // Klik WB membuka menu preset, klik lagi menutupnya.
        findViewById<Button>(R.id.btnWbPreset).setOnClickListener {
            wbMenuOpen = !wbMenuOpen
            val menu = findViewById<LinearLayout>(R.id.wbMenu)
            if (wbMenuOpen) {
                syncWbUi()
                menu.visibility = View.VISIBLE
                menu.alpha = 0f
                menu.animate().alpha(1f).setDuration(150).start()
            } else {
                menu.visibility = View.GONE
            }
            // Tinggi panel berubah, hitung ulang batas rotasi
            // landscape sesudah layout baru selesai.
            findViewById<LinearLayout>(R.id.wbPanel).post {
                applyMenuRotation()
            }
        }
        // Pilih preset langsung diterapkan lalu menu ditutup.
        wbPresetButtons().forEach { (button, preset) ->
            button.setOnClickListener {
                settings.wbLocked = false
                settings.wbLockFromAuto = false
                settings.applyWbPreset(preset)
                wbMenuOpen = false
                findViewById<LinearLayout>(R.id.wbMenu).visibility = View.GONE
                findViewById<LinearLayout>(R.id.wbPanel).post {
                    applyMenuRotation()
                }
                toast(
                    when {
                        settings.logActive ->
                            "WB selected for LOG"
                        preset == WbPreset.AUTO -> "WB Auto"
                        else -> "WB ${preset.label} ${preset.kelvin}K"
                    }
                )
                refreshUiStates()
                engine.refreshSettings()
            }
        }

        // Baris rasio membuka daftar rasio seperti stabilizer,
        // tepat di bawah dock atas dan tidak rotate. Satu menu
        // terbuka pada satu waktu supaya tidak berantakan.
        findViewById<ImageButton>(R.id.btnRatio).setOnClickListener {
            ratioMenuOpen = !ratioMenuOpen
            stabMenuOpen = false
            monitorMenuOpen = false
            findViewById<LinearLayout>(R.id.monitorMenu).visibility = View.GONE
            findViewById<LinearLayout>(R.id.stabMenu).visibility = View.GONE
            // Bar rasio selalu tepat di bawah dock atas seperti
            // bar stabilizer, bukan di bawah layar.
            val main = findViewById<View>(R.id.mainLayout)
            syncMonitorOverlay(main.width, main.height)
            val menu = findViewById<LinearLayout>(R.id.ratioMenu)
            menu.rotation = 0f
            menu.visibility = if (ratioMenuOpen) View.VISIBLE else View.GONE
            refreshUiStates()
        }
        ratioButtons().forEach { (button, ratio) ->
            button.setOnClickListener {
                if (engine.isRecording) {
                    toast("Stop recording before changing aspect ratio")
                    return@setOnClickListener
                }
                settings.aspectRatio = ratio
                ratioMenuOpen = false
                findViewById<LinearLayout>(R.id.ratioMenu).visibility = View.GONE
                applyAspectRatio(announce = true)
                refreshUiStates()
                engine.stop(); engine.start()
            }
        }
        val btnRecord = findViewById<Button>(R.id.btnRecord)
        btnRecord.setOnClickListener {
            if (engine.isRecording ||
                engine.isRecordStartingOrFinalizing()
            ) {
                // Stop also cancels a recording that is
                // still starting; finalizing resolves on
                // its own and cannot lock the button.
                engine.stopRecording()
            } else {
                // Rotasi dibaca sekali di sini, saat rekaman dimulai.
                engine.startRecording(recordingOrientationDegrees())
            }
        }
    }


    /**
     * Monitoring dari daftar Tools: histogram, zebra, focus
     * peaking, false color, dan tap focus. Semua overlay hanya
     * preview dari sampel kecil,
     * tidak masuk file dan tidak menyentuh sesi kamera, jadi LOG
     * dan rekaman tidak regresi oleh monitoring.
     */
    private fun wireMonitor() {
        fun toggle(buttonId: Int, label: String, apply: (Boolean) -> Unit) {
            findViewById<Button>(buttonId).setOnClickListener {
                val view = findViewById<Button>(buttonId)
                val next = !view.isSelected
                apply(next)
                toast(
                    if (next) "$label on, preview only"
                    else "$label off"
                )
                syncFrameOverlay()
                val main = findViewById<View>(R.id.mainLayout)
                syncMonitorOverlay(main.width, main.height)
                refreshUiStates()
            }
        }
        toggle(R.id.btnMonHistogram, "Histogram") {
            settings.histogramEnabled = it
        }
        toggle(R.id.btnMonZebra, "Zebra clipping") {
            settings.zebraEnabled = it
        }
        toggle(R.id.btnMonPeaking, "Focus peaking") {
            settings.peakingEnabled = it
        }
        toggle(R.id.btnMonFalseColor, "False color") {
            settings.falseColorEnabled = it
        }
        findViewById<ImageButton>(R.id.btnTapFocus).setOnClickListener {
            settings.tapFocusEnabled = !settings.tapFocusEnabled
            if (!settings.tapFocusEnabled) {
                // Mati berarti kembali ke manual aktif: lock tap
                // dilepas, slider fokus dan tombol Lock hidup
                // lagi dengan dioptri terakhir. State eksklusif
                // tidak boleh tertinggal setengah mati.
                settings.tapFocusU = -1f
                settings.tapFocusV = -1f
                settings.tapExposureU = -1f
                settings.tapExposureV = -1f
                settings.focusLocked = false
                settings.focusControl = FocusControl.MANUAL
                findViewById<TextView>(R.id.valueFocus).text =
"%.2f".format(settings.focusDiopters)
                syncFrameOverlay()
                engine.clearTapFocus()
                syncSlidersFromSettings()
                engine.refreshSettings()
            }
            toast(
                if (settings.tapFocusEnabled) {
                    "Tap focus on: tap once, one correction, immediate lock"
                } else {
                    "Tap focus off"
                }
            )
            refreshUiStates()
        }
        findViewById<Button>(R.id.btnMonClearTap).setOnClickListener {
            settings.tapFocusU = -1f
            settings.tapFocusV = -1f
            settings.tapExposureU = -1f
            settings.tapExposureV = -1f
            syncFrameOverlay()
            engine.clearTapFocus()
            refreshUiStates()
            toast("Tap point cleared")
        }
        // Codec and bitrate live on the format bar and in
        // Output Format, not duplicated in Tools.
        wireEv()
        wireTapFocus()
        startMonitorLoop()
    }


    /** Slider EV di panel ADJUST, hanya untuk AE auto. */
    private fun wireEv() {
        val seek = findViewById<SeekBar>(R.id.seekEv)
        seek.max = 1000
        syncEvUi()
        seek.setOnSeekBarChangeListener(slider { progress -> applyEv(progress) })
        guardSliderDrag(seek)
        wireStepButtons(R.id.btnEvMinus, R.id.btnEvPlus, seek) { applyEv(it) }
        findViewById<Button>(R.id.btnEvReset).setOnClickListener {
            settings.exposureCompensationEv = 0f
            syncEvUi()
            refreshUiStates()
            engine.refreshSettings()
        }
    }

    private fun applyEv(progress: Int) {
        run {
            val minEv = capabilities.aeCompensationMin *
                capabilities.aeCompensationStepEv
            val maxEv = capabilities.aeCompensationMax *
                capabilities.aeCompensationStepEv
            if (capabilities.aeCompensationStepEv <= 0f || maxEv <= minEv) {
                toast("The HAL does not expose EV compensation")
                return
            }
            settings.exposureCompensationEv =
                minEv + (maxEv - minEv) * progress / 1000f
            // Save on change, not only on slider release:
            // every other manual slider saves through
            // refreshUiStates, EV used to be the exception.
            LensSettingsStore.save(this, settings)
            syncEvUi(updateSlider = false)
            engine.refreshSettings()
        }
    }

    private fun syncEvUi(updateSlider: Boolean = true) {
        val supported = capabilities.aeCompensationStepEv > 0f &&
            capabilities.aeCompensationMax > capabilities.aeCompensationMin
        val seek = findViewById<SeekBar>(R.id.seekEv)
        seek.isEnabled = supported
        seek.alpha = if (!supported) 0.38f else 1f
        listOf(R.id.btnEvReset).forEach {
            findViewById<Button>(it).isEnabled = seek.isEnabled
            findViewById<Button>(it).alpha = seek.alpha
        }
        findViewById<TextView>(R.id.valueEv).text =
            "%+.1f".format(settings.exposureCompensationEv)
        syncPanelReadouts()
        findViewById<TextView>(R.id.evInfo).text = when {
            !supported ->
                "The HAL does not expose EV compensation. EV is unavailable on this device."
            !settings.isoAuto && !settings.shutterAuto ->
                "Manual ISO and shutter: EV offsets ISO gain (x2^EV), shutter untouched. It is not an ND filter; clipped highlights cannot be recovered."
            else ->
                "EV works in every mode. Fully manual: EV offsets ISO gain, shutter untouched. It is not an ND filter; clipped highlights cannot be recovered."
        }
        if (updateSlider && supported) {
            val minEv = capabilities.aeCompensationMin *
                capabilities.aeCompensationStepEv
            val maxEv = capabilities.aeCompensationMax *
                capabilities.aeCompensationStepEv
            seek.progress = ((settings.exposureCompensationEv - minEv) /
                (maxEv - minEv) * 1000f).roundToInt().coerceIn(0, 1000)
        }
    }

    /** Ketuk sekali: satu koreksi fokus lalu kunci sampai tap
     * lagi. Tidak ada gestur tahan di preview sama sekali. */
    private fun wireTapFocus() {
        // Gestur tahan dihapus tuntas (1.0): none
        // long-press di preview, titik exposure lama dibersihkan.
        settings.tapExposureU = -1f
        settings.tapExposureV = -1f
        val preview = findViewById<TextureView>(R.id.preview)
        val detector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean =
                    settings.tapFocusEnabled

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    if (!settings.tapFocusEnabled) return false
                    val point = framePoint(e.x, e.y) ?: return false
                    // Eksklusif: memilih tap mematikan manual.
                    selectTapFocus()
                    if (capabilities.afMaxRegions <= 0) {
                        toast("The HAL does not expose AF regions; tap focus is not supported")
                        return true
                    }
                    settings.tapFocusU = point.first
                    settings.tapFocusV = point.second
                    syncFrameOverlay()
                    refreshUiStates()
                    engine.triggerTapFocus()
                    toast("Focus at tap point")
                    return true
                }

            }
        )
        preview.setOnTouchListener { _, event ->
            if (settings.tapFocusEnabled) detector.onTouchEvent(event) else false
        }
    }

    /**
     * Titik sentuh ke koordinat ternormalisasi konten preview.
     *
     * Akar bug tap ngaco di 0.1.3: listener dipasang di TextureView
     * preview yang ukurannya persis frame rasio dan posisinya diberi
     * margin di dalam layar, jadi MotionEvent.x/y adalah koordinat
     * lokal preview, bukan koordinat layar. Kode lama memperlakukannya
     * sebagai koordinat layar lalu mengurangi frame.left/top, sehingga
     * tap di sepertiga bawah bergeser naik ke arah tengah dan marker
     * tidak pernah tepat di jari.
     *
     * Sekarang: bagi langsung dengan ukuran preview lokal, lalu balik
     * skala koreksi aspek TextureView (scale di sekitar tengah) supaya
     * yang disimpan adalah titik konten yang benar-benar terlihat di
     * bawah jari. Marker digambar dengan transform kebalikannya di
     * syncGridOverlay, jadi marker tetap tepat di jari.
     */
    private fun framePoint(x: Float, y: Float): Pair<Float, Float>? {
        val preview = findViewById<TextureView>(R.id.preview)
        if (preview.width <= 0 || preview.height <= 0) return null
        val viewU = x / preview.width
        val viewV = y / preview.height
        if (viewU < 0f || viewU > 1f || viewV < 0f || viewV > 1f) {
            return null
        }
        val u = 0.5f + (viewU - 0.5f) / previewTransformScaleX
        val v = 0.5f + (viewV - 0.5f) / previewTransformScaleY
        return u.coerceIn(0f, 1f) to v.coerceIn(0f, 1f)
    }

    /** Koordinat konten tap ke koordinat tampil untuk marker. */
    private fun tapDisplayPoint(u: Float, v: Float): Pair<Float, Float> {
        if (u < 0f || v < 0f) return u to v
        return (0.5f + (u - 0.5f) * previewTransformScaleX) to
            (0.5f + (v - 0.5f) * previewTransformScaleY)
    }

    private fun anyMonitorEnabled(): Boolean =
        settings.histogramEnabled || settings.zebraEnabled ||
            settings.peakingEnabled || settings.falseColorEnabled

    /**
     * Loop monitoring hemat: sampel preview maksimum lebar 216 px,
     * sekitar 8 kali per detik, satu analisis pada satu waktu di
     * thread terpisah. Mati total bila none overlay aktif,
     * jadi default aplikasi tidak membayar biaya apa pun.
     */
    private fun startMonitorLoop() {
        if (monitorLoopRunning) return
        monitorLoopRunning = true
        val runnable = object : Runnable {
            override fun run() {
                if (isDestroyed || !monitorLoopRunning) return
                monitorPollCount++
                if (engine.isRecording || monitorMenuOpen) {
                    updateMonitorInfo(
                        forceStorage = monitorPollCount % 4 == 0
                    )
                }
                // Metering perangkat lunak ISO Auto saja
                // (ISO Auto + shutter manual, persis 1.3.7)
                // butuh sampel preview walau none overlay:
                // hanya ISO yang berubah, shutter manual
                // exact (AE HAL mati di engine).
                val isoMetering = engine.softwareAutoIsoActive()
                if ((anyMonitorEnabled() || isoMetering) &&
                    !monitorAnalysisBusy
                ) {
                    analyzePreviewSample()
                } else if (!anyMonitorEnabled()) {
                    val overlay = findViewById<MonitorOverlayView>(
                        R.id.monitorOverlay
                    )
                    if (overlay.maskBitmap != null) overlay.maskBitmap = null
                    val histogram = findViewById<HistogramView>(
                        R.id.histogramView
                    )
                    if (histogram.bins != null) histogram.bins = null
                }
                // Zebra butuh tracking rapat, false color/peaking
                // lebih berat jadi lebih jarang. Sampel kecil di
                // bawah menjaga preview tetap mulus.
                val delay = when {
                    isoMetering && !anyMonitorEnabled() -> 120L
                    settings.zebraEnabled && !settings.falseColorEnabled &&
                        !settings.peakingEnabled -> 66L
                    settings.falseColorEnabled || settings.peakingEnabled -> 160L
                    else -> 100L
                }
                monitorHandler.postDelayed(this, delay)
            }
        }
        monitorHandler.post(runnable)
    }

    private fun analyzePreviewSample() {
        val preview = findViewById<TextureView>(R.id.preview)
        if (!preview.isAvailable || preview.width <= 0 || preview.height <= 0) return
        // Preview sekarang persis frame rasio, jadi sampel langsung
        // dari TextureView tanpa crop pemetaan layar. Lebar kecil
        // 176 px cukup untuk zebra/false color dan jauh lebih
        // ringan daripada sampel layar penuh lama.
        val sampleWidth = 176
        val sampleHeight = (sampleWidth * preview.height / preview.width)
            .coerceIn(120, 360)
        val crop: Bitmap = try {
            preview.getBitmap(sampleWidth, sampleHeight) ?: return
        } catch (e: Exception) {
            return
        }
        val pixels = IntArray(sampleWidth * sampleHeight)
        try {
            crop.getPixels(
                pixels, 0, sampleWidth, 0, 0, sampleWidth, sampleHeight
            )
        } catch (e: Exception) {
            crop.recycle()
            return
        }
        crop.recycle()
        // Statistik metering ISO Auto perangkat lunak:
        // mean terbobot halus di sekitar titik tap
        // fokus (bukan kotak keras yang melompat saat subjek
        // bergerak), ditambah persentil dan fraksi clip/black
        // seluruh frame untuk menjaga dynamic range terpakai.
        // Titik tap menggerakkan ISO Auto saja, tidak pernah
        // komponen manual/terkunci.
        if (engine.softwareAutoIsoActive()) {
            val u = when {
                settings.tapExposureU >= 0f -> settings.tapExposureU
                settings.tapFocusU >= 0f -> settings.tapFocusU
                else -> -1f
            }
            val v = when {
                settings.tapExposureV >= 0f -> settings.tapExposureV
                settings.tapFocusV >= 0f -> settings.tapFocusV
                else -> -1f
            }
            val histogram = IntArray(256)
            var weightedSum = 0.0
            var weightTotal = 0.0
            var count = 0
            var above56 = 0
            var above90 = 0
            var below13 = 0
            var below05 = 0
            val step = 3
            var y = 0
            while (y < sampleHeight) {
                var x = 0
                while (x < sampleWidth) {
                    val pixel = pixels[y * sampleWidth + x]
                    val lum = MonitorAnalyzer.luminance(pixel)
                    // Clip per kanal: lampu berwarna bisa blow di
                    // satu kanal sebelum luminance terlihat tinggi.
                    val maxChannel = maxOf(
                        android.graphics.Color.red(pixel),
                        android.graphics.Color.green(pixel),
                        android.graphics.Color.blue(pixel)
                    )
                    histogram[lum.coerceIn(0, 255)]++
                    count++
                    if (maxChannel > 143) above56++
                    if (maxChannel > 230) above90++
                    if (lum < 33) below13++
                    if (lum < 13) below05++
                    // Bobot dasar seluruh frame menjaga highlight
                    // di luar titik tap tetap terlihat controller.
                    var weight = 0.22
                    if (u >= 0f) {
                        val dx = x.toFloat() / sampleWidth - u
                        val dy = y.toFloat() / sampleHeight - v
                        val dist2 = dx * dx + dy * dy
                        weight += 0.78 * kotlin.math.exp(
                            (-dist2 / 0.045f).toDouble()
                        )
                    }
                    weightedSum += lum * weight
                    weightTotal += weight
                    x += step
                }
                y += step
            }
            if (count > 0 && weightTotal > 0.0) {
                fun percentile(q: Double): Float {
                    val need = (count * q).toInt().coerceAtLeast(1)
                    var seen = 0
                    for (i in histogram.indices) {
                        seen += histogram[i]
                        if (seen >= need) return i / 255f
                    }
                    return 1f
                }
                engine.onPreviewMetering(
                    CameraEngine.PreviewMetering(
                        mean = (weightedSum / weightTotal / 255.0).toFloat(),
                        p10 = percentile(0.10),
                        p50 = percentile(0.50),
                        p90 = percentile(0.90),
                        p98 = percentile(0.98),
                        fracAbove56 = above56.toFloat() / count,
                        fracAbove90 = above90.toFloat() / count,
                        fracBelow13 = below13.toFloat() / count,
                        fracBelow05 = below05.toFloat() / count
                    )
                )
            }
        }
        val wantHistogram = settings.histogramEnabled
        val wantZebra = settings.zebraEnabled
        val wantPeaking = settings.peakingEnabled
        val wantFalse = settings.falseColorEnabled
        val startedAt = System.currentTimeMillis()
        monitorAnalysisBusy = true
        try {
            monitorExecutor.execute {
              try {
                val bins = if (wantHistogram) {
                    MonitorAnalyzer.histogram(pixels)
                } else {
                    null
                }
                val clip = if (wantHistogram) {
                    MonitorAnalyzer.clipPercents(pixels)
                } else {
                    null
                }
                val mask = if (wantZebra || wantPeaking || wantFalse) {
                    MonitorAnalyzer.buildMask(
                        pixels, sampleWidth, sampleHeight,
                        wantZebra, wantPeaking, wantFalse
                    )
                } else null
                runOnUiThread {
                    monitorAnalysisBusy = false
                    if (isDestroyed) {
                        mask?.recycle()
                        return@runOnUiThread
                    }
                    // Hasil basi dibuang: zebra yang telat lebih
                    // menyesatkan daripada tidak tampil sesaat.
                    if (System.currentTimeMillis() - startedAt > 300L) {
                        mask?.recycle()
                        return@runOnUiThread
                    }
                    if (wantHistogram && settings.histogramEnabled) {
                        findViewById<HistogramView>(R.id.histogramView)
                            .bins = bins
                        // Real shadow/highlight clip from the
                        // same sample; these labels were
                        // static 0.0% in 1.3.2.
                        if (clip != null) {
                            findViewById<TextView>(
                                R.id.txtHistClipL
                            ).text = "%.1f%%".format(clip.first)
                            findViewById<TextView>(
                                R.id.txtHistClipR
                            ).text = "%.1f%%".format(clip.second)
                        }
                    }
                    val overlay = findViewById<MonitorOverlayView>(
                        R.id.monitorOverlay
                    )
                    if ((wantZebra || wantPeaking || wantFalse) &&
                        (settings.zebraEnabled || settings.peakingEnabled ||
                            settings.falseColorEnabled)
                    ) {
                        overlay.maskBitmap = mask
                    } else {
                        mask?.recycle()
                        overlay.maskBitmap = null
                    }
                }
              } catch (e: Exception) {
                monitorAnalysisBusy = false
              }
            }
        } catch (e: Exception) {
            monitorAnalysisBusy = false
        }
    }

    /**
     * Meter audio, timer durasi, dan sisa storage untuk dock.
     * Amplitudo dari MediaRecorder, skala dB kasar untuk meter,
     * bukan pengukuran kalibrasi. Storage dari volume eksternal
     * tempat galeri Movies berada, plus estimasi menit rekam pada
     * bitrate efektif saat ini.
     */
    private fun updateMonitorInfo(forceStorage: Boolean = false) {
        if (forceStorage || cachedStorageText.isEmpty()) {
            cachedStorageText = try {
                val stat = StatFs(
                    (getExternalFilesDir(null) ?: filesDir).path
                )
                val freeBytes = stat.availableBytes
                val freeGb = freeBytes / 1_000_000_000.0
                val bps = engine.effectiveBitrateBps().toDouble()
                val minutes = if (bps > 0) {
                    freeBytes * 8.0 / bps / 60.0
                } else {
                    0.0
                }
                "%.1f GB free, approximately %.0f min at %s"
                    .format(freeGb, minutes, bitrateBarLabel())
            } catch (e: Exception) {
                "Storage unavailable"
            }
        }
        val recording = engine.isRecording
        val elapsedMs = if (recording && engine.recordingStartedAtMs > 0L) {
            SystemClock.elapsedRealtime() - engine.recordingStartedAtMs
        } else {
            0L
        }
        val totalSeconds = elapsedMs / 1000
        val timer = "%02d:%02d".format(totalSeconds / 60, totalSeconds % 60)
        val amplitude = if (recording) engine.maxAmplitude() else 0
        val db = if (amplitude > 0) {
            (20.0 * log10(amplitude / 32767.0)).coerceIn(-60.0, 0.0)
        } else {
            -60.0
        }
        lastRecordTimerText = timer
        lastRecordDb = db
        val codecText = if (recording) {
            engine.activeCodec.label
        } else {
            settings.videoCodec.label
        }
        val bitrateText = "${
            engine.effectiveBitrateBps(
                if (recording) engine.activeCodec
                else settings.videoCodec
            ) / 1_000_000
        } Mbps"
        val info = if (recording) {
            "● $timer · LOG · Audio %.0f dB · $codecText $bitrateText · $cachedStorageText"
                .format(db)
        } else {
            "Ready · LOG · $codecText $bitrateText · $cachedStorageText"
        }
        findViewById<TextView>(R.id.monitorInfo).text =
            info + "\n" + capabilities.isoRangeSummary()
        syncPanelReadouts()
    }

    /** Lingkaran merah saat siap, kotak membulat saat merekam. */
    private fun setRecordingVisual(recording: Boolean) {
        val btnRecord = findViewById<Button>(R.id.btnRecord)
        btnRecord.background = recordBg(recording)
        btnRecord.text = ""
        btnRecord.contentDescription =
            getString(if (recording) R.string.stop else R.string.record)
        if (recording) updateMonitorInfo(forceStorage = true)
        refreshUiStates()
    }

    private fun applyFocus(progress: Int) {
        if (settings.focusLocked) return
        settings.landscapeFocus = false
        // Setting manual ditulis SEBELUM clearTapFocus async,
        // supaya request penahan tap lama tidak menimpa slider.
        settings.focusLocked = false
        settings.focusControl = FocusControl.MANUAL
        val max = engine.manualRanges().maxFocusDiopters
            .takeIf { it > 0f } ?: capabilities.maxFocusDiopters
        settings.focusDiopters =
            FocusRequestLogic.sliderDistance(progress, max)
        selectManualFocus()
        findViewById<TextView>(R.id.valueFocus).text =
            "%.2f".format(settings.focusDiopters)
        refreshUiStates()
        engine.refreshSettings()
    }

    private fun applyIso(progress: Int) {
        settings.isoAuto = false
        settings.syncManualEnabled()
        settings.isoLocked = false
        val r = engine.manualRanges()
        settings.iso = RustCore.logScale(
            progress, r.isoMin.toDouble(), r.isoMax.toDouble()
        ).roundToInt()
        findViewById<TextView>(R.id.valueIso).text = "${settings.iso}"
        // Shutter Auto digerakkan metering perangkat lunak,
        // labelnya tetap auto, bukan nilai slider lama.
        findViewById<TextView>(R.id.valueShutter).text =
            if (settings.shutterAuto && !settings.shutterLocked) {
                "auto"
            } else {
                "1/${ShutterMath.denominator(settings.exposureTimeNs)}"
            }
        syncEvUi()
        refreshUiStates()
        engine.refreshSettings()
    }

    private fun applyShutter(progress: Int) {
        settings.shutterAuto = false
        settings.syncManualEnabled()
        settings.shutterLocked = false
        val r = engine.manualRanges()
        settings.exposureTimeNs = ShutterMath.quantize(
            RustCore.logScale(
                progress, r.exposureMinNs.toDouble(),
                r.exposureMaxNs.toDouble()
            ).toLong(),
            r.exposureMinNs, r.exposureMaxNs
        )
        findViewById<TextView>(R.id.valueShutter).text =
            "1/${ShutterMath.denominator(settings.exposureTimeNs)}"
        findViewById<TextView>(R.id.valueIso).text =
            if (settings.isoAuto && !settings.isoLocked) {
                "auto"
            } else {
                "${settings.iso}"
            }
        syncEvUi()
        refreshUiStates()
        engine.refreshSettings()
    }

    private fun applyWb(progress: Int) {
        settings.wbLocked = false
        settings.applyWbManualKelvin(RustCore.wbKelvin(progress))
        syncWbUi(updateSlider = false)
        refreshUiStates()
        engine.refreshSettings()
    }

    private fun isoAutoOnly() {
        if (settings.isoAuto && !engine.isoTapLocked()) {
            // AUTO dimatikan: ISO berhenti di nilai terakhir,
            // jadi manual, slider bisa digeser, tidak lompat.
            engine.lastActualIso?.let { settings.iso = it }
            settings.isoAuto = false
            settings.isoLocked = false
            settings.syncManualEnabled()
            syncSlidersFromSettings(); syncEvUi()
            refreshUiStates(); engine.refreshSettings()
            toast("ISO Auto off, manual ${settings.iso}")
            return
        }
        // Ketuk ISO Auto saat tap-lock melepas ISO tap lock.
        engine.releaseIsoTapLock()
        settings.isoAuto = true
        settings.isoLocked = false
        settings.syncManualEnabled()
        syncSlidersFromSettings(); syncEvUi(); refreshUiStates(); engine.refreshSettings()
        toast(if (settings.shutterLocked) "ISO Auto, locked shutter unchanged" else "ISO Auto only")
    }
    private fun shutterAutoOnly() {
        if (settings.shutterAuto) {
            // AUTO dimatikan: shutter berhenti di nilai terakhir.
            engine.lastActualExposureNs?.let {
                settings.exposureTimeNs = ShutterMath.quantize(it)
            }
            settings.shutterAuto = false
            settings.shutterLocked = false
            settings.syncManualEnabled()
            syncSlidersFromSettings(); syncEvUi()
            refreshUiStates(); engine.refreshSettings()
            toast("Shutter Auto off, manual 1/" +
                ShutterMath.denominator(settings.exposureTimeNs))
            return
        }
        settings.shutterAuto = true
        settings.shutterLocked = false
        settings.syncManualEnabled()
        syncSlidersFromSettings(); syncEvUi(); refreshUiStates(); engine.refreshSettings()
        toast(if (settings.isoLocked) "Shutter Auto, locked ISO unchanged" else "Shutter Auto only")
    }

    /** Drag slider tidak boleh dicuri parent/overlay mana pun. */
    private fun guardSliderDrag(seek: SeekBar) {
        seek.setOnTouchListener { view, event ->
            view.parent?.requestDisallowInterceptTouchEvent(
                event.action != MotionEvent.ACTION_UP &&
                    event.action != MotionEvent.ACTION_CANCEL
            )
            false
        }
    }

    /** Minus/plus langkah 4 dari 1000, tahan untuk
     * mengulang. Slider sendiri ikut sentuhan. */
    private fun wireStepButtons(
        minusId: Int, plusId: Int, seek: SeekBar, apply: (Int) -> Unit
    ) {
        fun bind(id: Int, delta: Int) {
            val button = findViewById<Button>(id)
            var repeat: Runnable? = null
            fun step() {
                if (!seek.isEnabled) return
                val next = (seek.progress + delta).coerceIn(0, seek.max)
                if (next == seek.progress) return
                seek.progress = next
                apply(next)
                LensSettingsStore.save(this, settings)
            }
            button.setOnClickListener { step() }
            button.setOnLongClickListener {
                val runnable = object : Runnable {
                    override fun run() {
                        step()
                        monitorHandler.postDelayed(this, 90)
                    }
                }
                repeat = runnable
                monitorHandler.postDelayed(runnable, 350)
                true
            }
            button.setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP ||
                    event.action == MotionEvent.ACTION_CANCEL
                ) {
                    repeat?.let { monitorHandler.removeCallbacks(it) }
                    repeat = null
                }
                false
            }
        }
        bind(minusId, -4)
        bind(plusId, 4)
    }

    private fun wireSliders() {
        val seekFocus = findViewById<SeekBar>(R.id.seekFocus)
        seekFocus.setOnSeekBarChangeListener(slider { applyFocus(it) })
        guardSliderDrag(seekFocus)
        wireStepButtons(R.id.btnFocusMinus, R.id.btnFocusPlus, seekFocus) { applyFocus(it) }
        val seekIso = findViewById<SeekBar>(R.id.seekIso)
        seekIso.setOnSeekBarChangeListener(slider { applyIso(it) })
        guardSliderDrag(seekIso)
        wireStepButtons(R.id.btnIsoMinus, R.id.btnIsoPlus, seekIso) { applyIso(it) }
        findViewById<Button>(R.id.btnIsoAuto).setOnClickListener { isoAutoOnly() }
        findViewById<Button>(R.id.btnIsoLock).setOnClickListener {
            if (!settings.isoLocked) {
                if (settings.isoAuto) engine.lastActualIso?.let { settings.iso = it }
                    ?: applyIso(seekIso.progress)
                else applyIso(seekIso.progress)
                settings.isoAuto = false; settings.syncManualEnabled()
                settings.lockedIso = settings.iso
                DebugLog.log("ISO lock requested ${settings.lockedIso}, shutterAuto=${settings.shutterAuto} shutterLocked=${settings.shutterLocked}")
            }
            settings.isoLocked = !settings.isoLocked
            syncSlidersFromSettings(); refreshUiStates(); engine.refreshSettings()
            toast(if (settings.isoLocked) "ISO locked at ${settings.lockedIso}" else "ISO lock released, manual retained")
        }

        val seekShutter = findViewById<SeekBar>(R.id.seekShutter)
        seekShutter.setOnSeekBarChangeListener(slider { applyShutter(it) })
        guardSliderDrag(seekShutter)
        wireStepButtons(R.id.btnShutterMinus, R.id.btnShutterPlus, seekShutter) { applyShutter(it) }
findViewById<Button>(R.id.btnShutterAuto).setOnClickListener { shutterAutoOnly() }
        findViewById<Button>(R.id.btnShutterLock).setOnClickListener {
            if (!settings.shutterLocked) {
                if (settings.shutterAuto) engine.lastActualExposureNs?.let { settings.exposureTimeNs = ShutterMath.quantize(it) }
                    ?: applyShutter(seekShutter.progress)
                else applyShutter(seekShutter.progress)
                settings.shutterAuto = false; settings.syncManualEnabled()
                settings.lockedExposureTimeNs = settings.exposureTimeNs
                DebugLog.log("Shutter lock requested ${settings.lockedExposureTimeNs}ns, isoAuto=${settings.isoAuto} isoLocked=${settings.isoLocked}")
            }
            settings.shutterLocked = !settings.shutterLocked
            syncSlidersFromSettings(); refreshUiStates(); engine.refreshSettings()
            toast(if (settings.shutterLocked) "Shutter locked at 1/${ShutterMath.denominator(settings.lockedExposureTimeNs)}" else "Shutter lock released, manual retained")
        }

        val seekWb = findViewById<SeekBar>(R.id.seekWb)
        seekWb.setOnSeekBarChangeListener(slider { applyWb(it) })
        guardSliderDrag(seekWb)
        wireStepButtons(R.id.btnWbMinus, R.id.btnWbPlus, seekWb) { applyWb(it) }
        findViewById<Button>(R.id.btnWbLock).setOnClickListener {
            if (!settings.wbLocked) {
                settings.wbLockFromAuto = settings.wbAuto
                if (!settings.wbAuto) applyWb(seekWb.progress)
                settings.lockedWbKelvin = settings.wbKelvin
                DebugLog.log("WB lock requested fromAuto=${settings.wbLockFromAuto} kelvin=${settings.lockedWbKelvin}")
            } else settings.wbLockFromAuto = false
            settings.wbLocked = !settings.wbLocked
            refreshUiStates(); engine.refreshSettings()
            toast(if (settings.wbLocked) "WB locked" else "WB lock released")
        }
    }

    /** Tombol rasio beserta rasionya, satu daftar untuk semua. */
    /** Tombol stabilizer beserta modenya, satu daftar untuk semua. */
    private fun stabButtons(): List<Pair<Button, StabilizerMode>> = listOf(
        findViewById<Button>(R.id.btnStabOff) to StabilizerMode.OFF,
        findViewById<Button>(R.id.btnStabOisOnly) to StabilizerMode.OIS_ONLY,
        findViewById<Button>(R.id.btnStabEisOnly) to StabilizerMode.RUST_EIS,
        findViewById<Button>(R.id.btnStabEisOis) to StabilizerMode.OIS_RUST_EIS
    )

    /**
     * Ekspor dump karakteristik ke Downloads, aman: hanya mode dan
     * nama kunci yang diekspos HAL, termasuk vendor tag, tanpa serial.
     * Ini bukti dari perangkat user sendiri untuk riset OIS/vendor.
     */
    /** Ekspor log crash/debug ke Downloads untuk dikirim ke pengembang. */
    private fun exportDebugLog() {
        Thread {
            try {
                val version = try {
                    packageManager.getPackageInfo(packageName, 0).versionName
                        ?: "?"
                } catch (e: Exception) { "?" }
                val text = DebugLog.exportText(version)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = android.content.ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME,
                            "aether-lens-log-crash.txt")
                        put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                        put(MediaStore.Downloads.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                    ) ?: throw IllegalStateException("MediaStore rejected the request")
                    val stream = contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("log file cannot be opened")
                    stream.use { it.write(text.toByteArray()) }
                    runOnUiThread {
                        toast("Log saved to Downloads: aether-lens-log-crash.txt. Please send that file")
                    }
                } else {
                    val file = java.io.File(getExternalFilesDir(null),
                        "aether-lens-log-crash.txt")
                    file.writeText(text)
                    runOnUiThread { toast("Log saved: ${file.absolutePath}") }
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Log could not be saved: ${e.message}") }
            }
        }.start()
    }

    private fun exportCharacteristicsDump() {
        Thread {
            val text = CameraCapabilities.dumpCharacteristics(this) +
                "\n" + engine.stabilizerEvidenceSummary() + "\n"
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = android.content.ContentValues().apply {
                        put(
                            MediaStore.Downloads.DISPLAY_NAME,
                            "aether-lens-characteristics.txt"
                        )
                        put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                        put(
                            MediaStore.Downloads.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_DOWNLOADS
                        )
                    }
                    val uri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                    ) ?: throw IllegalStateException("MediaStore rejected the request")
                    val stream = contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException(
                            "dump file cannot be opened"
                        )
                    stream.use { it.write(text.toByteArray()) }
                    runOnUiThread {
                        toast(
                            "Dump saved to Downloads: " +
                                "aether-lens-characteristics.txt"
                        )
                    }
                } else {
                    val file = java.io.File(
                        getExternalFilesDir(null),
                        "aether-lens-characteristics.txt"
                    )
                    file.writeText(text)
                    runOnUiThread {
                        toast("Dump saved: ${file.absolutePath}")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("Dump could not be saved: ${e.message}")
                }
            }
        }.start()
    }

    private fun ratioButtons(): List<Pair<Button, AspectRatio>> = listOf(
        findViewById<Button>(R.id.btnRatioFull) to AspectRatio.FULL_SENSOR,
        findViewById<Button>(R.id.btnRatio169) to AspectRatio.RATIO_16_9,
    )

    /**
     * Terapkan rasio terpilih ke ukuran encoder efektif, preview, dan
     * grid. Ukuran dipilih dari daftar HAL paling dekat dengan rasio
     * dan resolusi dasar. Kalau HAL tidak membuka rasio itu persis,
     * toast mengatakannya apa adanya beserta ukuran terdekat yang
     * dipakai, tidak diam-diam dan tidak crash.
     */
    private fun applyAspectRatio(announce: Boolean) {
        // Ukuran encoder dipilih untuk keluarga rasio kanonis
        // landscape. Bentuk portrait tidak mengubah ukuran encoder,
        // hanya persegi panjang preview dan hint rotasi file.
        val choice = capabilities.chooseRecordSize(
            settings.baseResolution, settings.aspectRatio
        )
        settings.videoSize = choice.size
        DebugLog.log(
            "Aspect ratio ${settings.aspectRatio.label} " +
                "(${settings.aspectValue()}) , encoder " +
                "${choice.size.width}x${choice.size.height}, center crop " +
                "full sensor, active " +
                "${capabilities.activeArraySize?.width()}x" +
                "${capabilities.activeArraySize?.height()}"
        )
        applyPreviewTransform()
        syncFrameOverlay()
        if (announce) {
            toast(
                if (choice.exact)
                    "Aspect ratio ${settings.aspectRatio.label}, recording area frame lines, file follows initial rotation"
                else
                    "Aspect ratio ${settings.aspectRatio.label}, center crop " +
                        "${choice.size.width}x${choice.size.height}, " +
                        "this exact size is not registered in the HAL"
            )
        }
    }

    /**
     * Aspek tampil area rekam dari ukuran encoder aktual terpilih,
     * bukan dari enum rasio. Kalau HAL tidak membuka rasio persis
     * dan ukuran terdekat yang dipakai, garis rasio, grid, dan
     * transform preview tetap sama persis dengan isi file.
     * Ukuran encoder kanonis landscape di sisi sensor, preview
     * selalu portrait, jadi aspek tampilnya kebalikan aspek sensor.
     */
    private fun recordDisplayAspect(): Double =
        settings.effectiveAspectValue(settings.effectivePortrait)

    /**
     * Preview hanya sebesar frame rasio aktif, sebesar mungkin di
     * ruang aman antara dock atas dan bar bawah, tidak melewati
     * dock dan tidak full view dipaksa. Area di luar rasio tidak
     * ditampilkan, latar hitam saja. Buffer preview aspeknya aspek
     * rekam, jadi yang terlihat persis isi file tanpa gepeng.
     * Preview dan bar selalu tegak portrait. Hasil rekaman
     * mengikuti rotasi awal saat tombol rekam ditekan.
     */
    private fun applyPreviewTransform() {
        val preview = findViewById<TextureView>(R.id.preview)
        val main = findViewById<View>(R.id.mainLayout)
        if (main.width == 0 || main.height == 0) return
        // Jangan hitung frame dari dock yang belum ter-layout.
        // Nilai basi di sini pernah mengunci preview ke persegi
        // yang salah sampai layout berikutnya yang mungkin tidak
        // pernah datang, tampil sebagai preview lonjong tiba-tiba.
        val topDockEarly = findViewById<LinearLayout>(R.id.topDock)
        val bottomDockEarly = findViewById<LinearLayout>(R.id.bottomDock)
        if (topDockEarly.height <= 0 || bottomDockEarly.height <= 0 ||
            topDockEarly.bottom <= 0
        ) {
            main.post { applyPreviewTransform() }
            return
        }
        val density = resources.displayMetrics.density
        val gap = 10f * density
        val topDock = findViewById<LinearLayout>(R.id.topDock)
        val bottomDock = findViewById<LinearLayout>(R.id.bottomDock)
        frameSafeTopPx = if (topDock.height > 0) {
            topDock.bottom + gap
        } else {
            0f
        }
        frameSafeBottomPx = if (bottomDock.height > 0) {
            main.height - bottomDock.height - gap
        } else {
            0f
        }
        syncFrameOverlay()
        syncMonitorOverlay(main.width, main.height)

        val recordAspect = recordDisplayAspect()
        settings.previewDisplayAspect = recordAspect
        // Buffer preview aspek sensor exact sama dengan ukuran
        // encoder exact. Tidak ada aspek turunan layar atau
        // ukuran HAL terdekat yang bisa menarik subjek.
        settings.previewSize =
            capabilities.choosePreviewSize(settings.videoSize)

        val frame = FrameGeometry.activeRect(
            main.width, main.height, recordAspect,
            frameSafeTopPx, frameSafeBottomPx
        )
        val params = preview.layoutParams as FrameLayout.LayoutParams
        val targetW = frame.width().roundToInt().coerceAtLeast(2)
        val targetH = frame.height().roundToInt().coerceAtLeast(2)
        val targetLeft = frame.left.roundToInt()
        val targetTop = frame.top.roundToInt()
        if (params.width != targetW || params.height != targetH ||
            params.leftMargin != targetLeft || params.topMargin != targetTop
        ) {
            params.width = targetW
            params.height = targetH
            params.leftMargin = targetLeft
            params.topMargin = targetTop
            params.gravity = android.view.Gravity.TOP or
                android.view.Gravity.START
            preview.layoutParams = params
            // Ukuran view baru berlaku sesudah layout berikutnya.
            // Sesudah itu tegaskan buffer kamera dan hitung ulang
            // matrix dari ukuran view aktual, bukan target yang
            // belum tentu sudah terpasang saat fungsi ini jalan.
            preview.post {
                if (::engine.isInitialized) engine.reassertPreviewBuffer()
                applyPreviewTransform()
            }
        }
        // Buffer dan frame sama-sama aspek rekam exact. Bila
        // ukuran view aktual sesaat berbeda karena layout belum
        // selesai, matrix mengoreksi dengan crop tengah seragam:
        // satu sumbu diperbesar dan kelebihannya terpotong di
        // pinggir view, subjek tidak pernah ditarik gepeng.
        val bufferSize = settings.previewSize!!
        val shownAspect = if (capabilities.sensorOrientation == 90 ||
            capabilities.sensorOrientation == 270
        ) bufferSize.height.toDouble() / bufferSize.width
        else bufferSize.width.toDouble() / bufferSize.height
        val matrix = Matrix()
        val pivotW = if (preview.width > 0) preview.width else targetW
        val pivotH = if (preview.height > 0) preview.height else targetH
        val viewAspect = pivotW.toDouble() / pivotH.coerceAtLeast(1)
        previewTransformScaleX = 1f
        previewTransformScaleY = 1f
        if (shownAspect > viewAspect) {
            previewTransformScaleX =
                (shownAspect / viewAspect).toFloat()
            matrix.setScale(
                previewTransformScaleX, 1f,
                pivotW / 2f, pivotH / 2f
            )
        } else if (shownAspect < viewAspect) {
            previewTransformScaleY =
                (viewAspect / shownAspect).toFloat()
            matrix.setScale(
                1f, previewTransformScaleY,
                pivotW / 2f, pivotH / 2f
            )
        }
        preview.setTransform(matrix)
        // Skala berubah berarti posisi marker tap ikut dikalibrasi.
        syncFrameOverlay()
    }

    /**
     * Batas pinggir area rekam mengikuti rasio aktif dan ruang
     * aman yang sama persis, hanya overlay preview. Batas frame
     * selalu utuh di antara dock atas dan bar bawah, di semua
     * rasio. The 3x3 grid is always on in the preview and
     * is overlay only, so it is never recorded.
     */
    private fun syncFrameOverlay() {
        val aspect = recordDisplayAspect()
        val frameOverlay = findViewById<RecordFrameOverlayView>(R.id.recordFrameOverlay)
        frameOverlay.previewAspect = aspect
        frameOverlay.safeTopPx = frameSafeTopPx
        frameOverlay.safeBottomPx = frameSafeBottomPx
        val gridOverlay = findViewById<GridOverlayView>(R.id.gridOverlay)
        gridOverlay.gridEnabled = true
        gridOverlay.previewAspect = aspect
        gridOverlay.safeTopPx = frameSafeTopPx
        gridOverlay.safeBottomPx = frameSafeBottomPx
        val monitorOverlay = findViewById<MonitorOverlayView>(R.id.monitorOverlay)
        monitorOverlay.previewAspect = aspect
        monitorOverlay.safeTopPx = frameSafeTopPx
        monitorOverlay.safeBottomPx = frameSafeBottomPx
        val focusMarker = tapDisplayPoint(
            settings.tapFocusU, settings.tapFocusV
        )
        monitorOverlay.tapFocusU = focusMarker.first
        monitorOverlay.tapFocusV = focusMarker.second
        val exposureMarker = tapDisplayPoint(
            settings.tapExposureU, settings.tapExposureV
        )
        monitorOverlay.tapExposureU = exposureMarker.first
        monitorOverlay.tapExposureV = exposureMarker.second
        monitorOverlay.invalidate()
    }

    /**
     * Posisi histogram, menu Monitor, menu stabilizer, menu
     * rasio, dan info rekam mengikuti dock atas yang sebenarnya.
     * Histogram di sudut dalam garis rasio, menu Monitor, menu
     * stabilizer, dan menu rasio tepat di bawah dock atas, info
     * rekam di bawah dock.
     * Frame rasio sendiri tidak berubah oleh monitoring.
     */
    private fun syncMonitorOverlay(mainWidth: Int, mainHeight: Int) {
        if (mainWidth <= 0 || mainHeight <= 0) return
        val density = resources.displayMetrics.density
        val gap = (10f * density).roundToInt()
        val topDock = findViewById<LinearLayout>(R.id.topDock)
        val menu = findViewById<LinearLayout>(R.id.monitorMenu)
        if (topDock.height > 0) {
            val menuParams = menu.layoutParams as FrameLayout.LayoutParams
            val desired = topDock.bottom + gap
            if (menuParams.topMargin != desired) {
                menuParams.topMargin = desired
                menu.layoutParams = menuParams
            }
            val histogram =
                findViewById<FrameLayout>(R.id.histogramBox)
            val histParams =
                histogram.layoutParams as FrameLayout.LayoutParams
            if (histParams.topMargin != desired) {
                histParams.topMargin = desired
                histogram.layoutParams = histParams
            }
            // Menu stabilizer menempel tepat di bawah dock atas,
            // sejajar kanan, kompak, dan tidak pernah rotate.
            val stabMenu = findViewById<LinearLayout>(R.id.stabMenu)
            val stabParams = stabMenu.layoutParams as FrameLayout.LayoutParams
            if (stabParams.topMargin != desired) {
                stabParams.topMargin = desired
                stabMenu.layoutParams = stabParams
            }
            stabMenu.rotation = 0f
            // Menu rasio menempel tepat di bawah dock atas seperti
            // menu stabilizer, full kiri kanan, dan tidak rotate.
            val ratioMenu = findViewById<LinearLayout>(R.id.ratioMenu)
            val ratioParams = ratioMenu.layoutParams as FrameLayout.LayoutParams
            if (ratioParams.topMargin != desired) {
                ratioParams.topMargin = desired
                ratioMenu.layoutParams = ratioParams
            }
            ratioMenu.rotation = 0f
            if (menu.visibility == View.VISIBLE && monitorMenuOpen) {
                fitMonitorMenuRotation(currentMenuRotation(), animate = false)
            }
        }
        findViewById<FrameLayout>(R.id.histogramBox).visibility =
            if (settings.histogramEnabled) View.VISIBLE
            else View.GONE
    }

    /** Tombol preset WB beserta presetnya, satu daftar untuk semua. */
    private fun wbPresetButtons(): List<Pair<Button, WbPreset>> = listOf(
        findViewById<Button>(R.id.btnWbAuto) to WbPreset.AUTO,
        findViewById<Button>(R.id.btnWbDaylight) to WbPreset.DAYLIGHT,
        findViewById<Button>(R.id.btnWbCloudy) to WbPreset.CLOUDY,
        findViewById<Button>(R.id.btnWbShade) to WbPreset.SHADE,
        findViewById<Button>(R.id.btnWbTungsten) to WbPreset.TUNGSTEN,
        findViewById<Button>(R.id.btnWbFluorescent) to WbPreset.FLUORESCENT
    )

    /**
     * Satu tempat untuk tampilan WB: teks tombol, nilai, tanda preset
     * aktif, dan posisi slider Kelvin. Nilai yang diterapkan engine
     * tetap wbAuto dan wbKelvin, jadi jalur LOG tidak berubah: LOG
     * menyala memakai gains Kelvin preset/slider bila manual, atau
     * gains AWB auto terakhir bila Auto.
     */
    private fun syncWbUi(updateSlider: Boolean = true) {
        val preset = settings.wbPreset
        // The WB row opener is Presets, never a second AUTO:
        // AUTO lives only as a preset inside the list.
        findViewById<Button>(R.id.btnWbPreset).text = "Presets \u25be"
        findViewById<TextView>(R.id.valueWb).text =
            if (settings.wbAuto) "AUTO" else "${settings.wbKelvin}K"
        wbPresetButtons().forEach { (button, p) -> button.isSelected = p == preset }
        if (updateSlider) {
            // Kebalikan pemetaan RustCore.wbKelvin: 2500K sampai 8000K.
            findViewById<SeekBar>(R.id.seekWb).progress =
                ((settings.wbKelvin - 2500) * 1000 / 5500).coerceIn(0, 1000)
        }
    }

    private fun syncSlidersFromSettings() {
        val r = engine.manualRanges().let {
            // Karakteristik engine belum tentu terbuka saat aplikasi
            // baru dibuka; rentang dari probe kemampuan lebih bisa
            // dipercaya untuk posisi slider default ISO 50 dan 1/48.
            CameraEngine.ManualRanges(
                isoMin = capabilities.isoMin,
                isoMax = capabilities.isoMax,
                exposureMinNs = capabilities.exposureMinNs,
                exposureMaxNs = capabilities.exposureMaxNs,
                maxFocusDiopters = it.maxFocusDiopters
            )
        }
        // Slider fokus ikut disinkronkan, dulu tidak: sesudah Reset atau
        // panel dibuka lagi posisi thumb tidak mewakili dioptri yang
        // dipakai, dan Kunci membaca nilai yang tidak terlihat user.
        val focusMax = r.maxFocusDiopters.takeIf { it > 0f }
            ?: capabilities.maxFocusDiopters
        if (focusMax > 0f) {
            findViewById<SeekBar>(R.id.seekFocus).progress =
                FocusSliderLogic.progress(
                    settings.focusDiopters, focusMax
                )
        }
        findViewById<SeekBar>(R.id.seekIso).progress =
            RustCore.logProgress(settings.iso.toDouble(), r.isoMin.toDouble(), r.isoMax.toDouble())
        findViewById<SeekBar>(R.id.seekShutter).progress =
            RustCore.logProgress(settings.exposureTimeNs.toDouble(), r.exposureMinNs.toDouble(), r.exposureMaxNs.toDouble())
        val denom = ShutterMath.denominator(settings.exposureTimeNs)
        findViewById<TextView>(R.id.valueShutter).text =
            if (capabilities.manualSensor && !settings.shutterAuto) "1/$denom" else "auto"
        findViewById<TextView>(R.id.valueIso).text =
            if (capabilities.manualSensor && !settings.isoAuto) "${settings.iso}" else "auto"
        findViewById<TextView>(R.id.valueFocus).text = when {
            settings.landscapeFocus -> "\u221e"
            settings.focusLocked -> "%.2f".format(settings.lockedFocusDiopters)
            settings.focusControl == FocusControl.MANUAL -> "%.2f".format(settings.focusDiopters)
            else -> "TAP"
        }
    }

    private fun slider(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            // Slider ikut sentuhan apa adanya, tidak dibatasi.
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {
            LensSettingsStore.save(this@MainActivity, settings)
        }
    }


    // ------------------------------------------------------------ Orientasi

    private fun watchOrientation() {
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                // Preview dan dock atas tidak berputar dan
                // posisinya tetap. Menu popup dan panel bawah
                // (ADJUST/FOCUS/WB) terkunci ke langkah tegak
                // 0/90/180/270 mengikuti orientasi perangkat
                // supaya teksnya terbaca saat landscape, tidak
                // pernah berputar bebas mengikuti sudut HP.
                // Nilai ini juga
                // dibaca sekali saat rekam dimulai untuk orientasi
                // file, memutar HP sesudahnya tidak mengubah file.
                val next = when {
                    orientation in 45..134 -> 270
                    orientation in 135..224 -> 180
                    orientation in 225..314 -> 90
                    else -> 0
                }
                if (next != deviceOrientation) {
                    deviceOrientation = next
                    applyMenuRotation()
                }
            }
        }.also { it.enable() }
    }

    /**
     * Putar hanya menu popup dan panel bawah (ADJUST, FOCUS,
     * WB) ke langkah tegak mengikuti orientasi perangkat
     * supaya terbaca saat landscape. Rotasi panel FOCUS
     * terkunci di sini sama seperti panel lain: hanya
     * 0/+90/180/-90 dari deviceOrientation, tidak bebas.
     *
     * Tanda rotasi dibalik dari 0.1.3: tes perangkat membuktikan
     * menu berputar berlawanan arah putaran HP. Sekarang landscape
     * satu sisi memberi +90 dan sisi sebaliknya -90, jadi teks menu
     * searah pandangan di kedua landscape.
     *
     * Bar bawah dekat tombol record tidak ikut rotate sama sekali:
     * modeBar dikeluarkan dari daftar, dan dock atas, dock bawah
     * (bar mode, record, thumbnail), serta preview dipaksa
     * rotation 0 eksplisit supaya sisa animasi versi lama tidak
     * pernah tertinggal miring.
     */
    private fun applyMenuRotation() {
        val rotation = when (deviceOrientation) {
            90 -> 90f
            270 -> -90f
            180 -> 180f
            else -> 0f
        }
        // Menu stabilizer dan menu rasio sengaja tidak ikut rotate,
        // sama seperti bar stabilizer, dipaksa 0 di daftar bawah.
        fitMonitorMenuRotation(rotation, animate = true)
        // ADJUST fixed rotation too, like FOCUS/WB:
        // always upright portrait above the bottom dock.
        fitAdjustPanelRotation(0f)
        // FOCUS nempel sedikit di atas dock bawah: gap 6dp,
        // lebih rapat dari ADJUST/WB, aturan rotasi sama.
        // FOCUS/WB tidak ikut rotasi: selalu tegak portrait
        // menempel di atas dock bawah, apa pun orientasi HP.
        fitBottomPanelRotation(
            findViewById(R.id.focusPanel), focusPanelOpen,
            0f, gapDp = 6f
        )
        fitBottomPanelRotation(
            findViewById(R.id.wbPanel), wbPanelOpen, 0f
        )
        fitNoticeRotation(rotation)
        fitCameraSettingsRotation(rotation)
        for (id in intArrayOf(
            R.id.topDock, R.id.bottomDock,
            R.id.preview, R.id.stabMenu, R.id.ratioMenu
        )) {
            val view = findViewById<View>(id)
            view.animate().cancel()
            view.rotation = 0f
        }
    }

    private fun currentMenuRotation(): Float = when (deviceOrientation) {
        90 -> 90f
        270 -> -90f
        180 -> 180f
        else -> 0f
    }

    /**
     * Menu Monitor seperti panel ADJUST, tetapi menempel dock
     * atas. Bounds hasil rotasi dihitung utuh, diskalakan seperlunya,
     * lalu tepi atasnya berhenti satu gap di bawah dock atas.
     * Ini mencegah menu landscape keluar layar/tercrop.
     */
    /**
     * Settings readout, always visible and fixed at the
     * right edge, one horizontal row rotated vertical,
     * never shifting when panels open or status text
     * changes. Portrait and landscape alike: it must not
     * disappear in portrait.
     *
     * The view is anchored top|start in the layout, so its
     * laid-out left/top are deterministic (0,0); placement
     * is pure translation against fixed references only:
     * the main layout's right edge and the bottom dock's
     * absolute top (bottomContainer.top + bottomDock.top,
     * which does not move when a panel opens above the
     * dock). The row is rotated vertical on the right
     * edge (90 degrees in portrait, upright for the held
     * side in landscape), centred between the top dock
     * and the bottom dock, scaled to fit that length.
     * The view is sized
     * to the measured text first, because the row is wider
     * than the portrait screen and wrap_content would clip
     * it before scaling/rotation.
     */
    private fun fitCameraSettingsRotation(
        rotation: Float = currentMenuRotation()
    ) {
        val view = findViewById<TextView>(R.id.txtCameraSettings)
        // Always visible, portrait included. Portrait (and
        // upside-down) keeps the same vertical right-edge
        // strip as landscape: rotated 90 degrees, reading
        // top to bottom. Landscape keeps the upright step
        // for the side the phone is held on.
        val effectiveRotation =
            if (kotlin.math.abs(rotation) == 90f) rotation else 90f
        view.visibility = View.VISIBLE
        val main = findViewById<View>(R.id.mainLayout)
        if (main.width <= 0 || main.height <= 0) {
            view.post { fitCameraSettingsRotation(rotation) }
            return
        }
        val textWidth = kotlin.math.ceil(
            view.paint.measureText(view.text.toString()).toDouble()
        ).toInt() + view.paddingLeft + view.paddingRight
        if (view.layoutParams.width != textWidth) {
            view.layoutParams = view.layoutParams.apply {
                width = textWidth
            }
            view.post { fitCameraSettingsRotation(rotation) }
            return
        }
        if (view.width <= 0 || view.height <= 0) {
            view.post { fitCameraSettingsRotation(rotation) }
            return
        }
        val density = resources.displayMetrics.density
        val margin = 10f * density
        val gap = 8f * density
        val bottomContainer = findViewById<LinearLayout>(
            R.id.bottomContainer
        )
        val bottomDock = findViewById<LinearLayout>(
            R.id.bottomDock
        )
        // Absolute top of the bottom dock: fixed whether or
        // not a panel is open above it.
        val dockTop = bottomContainer.top + bottomDock.top
        view.animate().cancel()
        val topDock = findViewById<LinearLayout>(R.id.topDock)
        val safeTop = topDock.bottom + gap
        val safeBottom = dockTop - gap
        val safeLength = (safeBottom - safeTop).coerceAtLeast(1f)
        // Rotated, the row length runs along the portrait
        // height; scale so it fits between the docks.
        val scale = minOf(1f, safeLength / view.width)
            .coerceIn(0.25f, 1f)
        val boundsW = view.height * scale
        val baseCenterX = view.left + view.width / 2f
        val baseCenterY = view.top + view.height / 2f
        val targetCenterX = main.width - boundsW / 2f - margin
        val targetCenterY = (safeTop + safeBottom) / 2f
        view.pivotX = view.width / 2f
        view.pivotY = view.height / 2f
        view.rotation = effectiveRotation
        view.scaleX = scale
        view.scaleY = scale
        view.translationX = targetCenterX - baseCenterX
        view.translationY = targetCenterY - baseCenterY
    }

    private fun fitMonitorMenuRotation(rotation: Float, animate: Boolean) {
        val menu = findViewById<LinearLayout>(R.id.monitorMenu)
        if (menu.visibility != View.VISIBLE || !monitorMenuOpen) {
            menu.animate().cancel()
            menu.rotation = rotation
            menu.scaleX = 1f
            menu.scaleY = 1f
            menu.translationX = 0f
            menu.translationY = 0f
            return
        }
        val main = findViewById<View>(R.id.mainLayout)
        val topDock = findViewById<LinearLayout>(R.id.topDock)
        val bottomContainer = findViewById<LinearLayout>(R.id.bottomContainer)
        val bottomDock = findViewById<LinearLayout>(R.id.bottomDock)
        if (main.width <= 0 || main.height <= 0 || menu.width <= 0 || menu.height <= 0) {
            menu.post { fitMonitorMenuRotation(rotation, animate) }
            return
        }
        val density = resources.displayMetrics.density
        val margin = 14f * density
        val gap = 10f * density
        val safeTop = topDock.bottom + gap
        val safeBottom = bottomContainer.top + bottomDock.top - gap
        val safeHeight = (safeBottom - safeTop).coerceAtLeast(1f)
        val landscape = kotlin.math.abs(rotation) == 90f
        if (!landscape) {
            // Portrait sudah aman, pertahankan perilaku lama persis:
            // nempel dock atas, skala turun hanya di layar pendek,
            // pivot tepi atas, tanpa translation.
            val fit = minOf(1f, safeHeight / menu.height)
            menu.pivotX = menu.width / 2f
            menu.pivotY = 0f
            menu.animate().cancel()
            menu.rotation = rotation
            menu.scaleX = fit
            menu.scaleY = fit
            menu.translationX = 0f
            menu.translationY = 0f
            return
        }
        val boundsWidth = menu.height
        val boundsHeight = menu.width
        val scale = minOf(
            1f,
            (main.width - margin * 2f) / boundsWidth,
            safeHeight / boundsHeight
        ).coerceIn(0.2f, 1f)
        val baseCenterX = menu.left + menu.width / 2f
        val baseCenterY = menu.top + menu.height / 2f
        val targetCenterX = main.width / 2f
        val targetCenterY = safeTop + boundsHeight * scale / 2f
        menu.pivotX = menu.width / 2f
        menu.pivotY = menu.height / 2f
        menu.animate().cancel()
        if (animate) {
            menu.animate().alpha(1f).rotation(rotation)
                .scaleX(scale).scaleY(scale)
                .translationX(targetCenterX - baseCenterX)
                .translationY(targetCenterY - baseCenterY)
                .setDuration(180).start()
        } else {
            menu.rotation = rotation
            menu.scaleX = scale
            menu.scaleY = scale
            menu.translationX = targetCenterX - baseCenterX
            menu.translationY = targetCenterY - baseCenterY
        }
    }

    /**
     * Panel ADJUST diputar mengikuti landscape dan ditempelkan
     * tepat di atas dock bawah: tepi bawah bounds hasil rotasi
     * berhenti satu gap di atas dock, tidak melayang di tengah
     * ruang aman. Skala diturunkan seperlunya supaya seluruh
     * bounds muat di antara dock atas dan dock bawah, dan parent
     * tidak meng-clip anak (clipChildren=false di layout), jadi
     * panel utuh di kedua landscape. Portrait kembali persis
     * posisi dan skala semula.
     */
    private fun fitAdjustPanelRotation(rotation: Float) {
        fitBottomPanelRotation(
            findViewById(R.id.adjustPanel), adjustPanelOpen, rotation
        )
    }

    /**
     * Panel bawah (ADJUST, FOCUS dan WB) diputar dan
     * ditempelkan dengan aturan yang sama persis: satu
     * fungsi, tiga panel, rotasi terkunci ke langkah tegak
     * dari applyMenuRotation, tidak ada perilaku rotasi
     * yang beda antar panel. [gapDp] hanya jarak tepi bawah
     * panel ke dock bawah (FOCUS lebih rapat, 6dp).
     */
    private fun fitBottomPanelRotation(
        panel: LinearLayout,
        panelOpen: Boolean,
        rotation: Float,
        gapDp: Float = 10f
    ) {
        if (panel.visibility != View.VISIBLE || !panelOpen) {
            panel.animate().cancel()
            // Panel tertutup yang fade-out-nya dibatalkan
            // rotasi tidak boleh tertinggal visible sebagai
            // ghost di atas dock; akhiri di GONE.
            if (!panelOpen) panel.visibility = View.GONE
            panel.rotation = rotation
            panel.scaleX = 1f
            panel.scaleY = 1f
            panel.translationX = 0f
            panel.translationY = 0f
            return
        }
        val main = findViewById<View>(R.id.mainLayout)
        val bottomContainer = findViewById<LinearLayout>(R.id.bottomContainer)
        val topDock = findViewById<LinearLayout>(R.id.topDock)
        val bottomDock = findViewById<LinearLayout>(R.id.bottomDock)
        if (main.width <= 0 || main.height <= 0 ||
            panel.width <= 0 || panel.height <= 0
        ) {
            panel.post {
                fitBottomPanelRotation(
                    panel, panelOpen, rotation, gapDp
                )
            }
            return
        }
        val density = resources.displayMetrics.density
        val margin = 14f * density
        val gap = gapDp * density
        val safeTop = topDock.bottom + 10f * density
        val safeBottom = bottomContainer.top + bottomDock.top - gap
        // Ruang aman sebenarnya tiap layar, tanpa lantai buatan:
        // di layar pendek panel diskalakan turun sampai muat,
        // tidak pernah dipaksa lebih besar dari ruang yang ada.
        val safeHeight = (safeBottom - safeTop).coerceAtLeast(1f)
        val landscape = kotlin.math.abs(rotation) == 90f
        val boundsWidth = if (landscape) panel.height else panel.width
        val boundsHeight = if (landscape) panel.width else panel.height
        val scale = minOf(
            1f,
            (main.width - margin * 2f) / boundsWidth,
            safeHeight / boundsHeight
        ).coerceIn(0.2f, 1f)
        // Pusat layout tanpa translation, relatif mainLayout.
        val baseCenterX = bottomContainer.left + panel.left + panel.width / 2f
        val baseCenterY = bottomContainer.top + panel.top + panel.height / 2f
        val targetCenterX = if (landscape) main.width / 2f else baseCenterX
        // Nempel dock bawah: pusat digeser supaya tepi bawah
        // bounds hasil rotasi persis di safeBottom (satu gap di
        // atas dock bawah). Skala di atas menjamin tepi atasnya
        // tidak melewati safeTop, jadi tidak tercrop.
        val targetCenterY = safeBottom - boundsHeight * scale / 2f
        panel.pivotX = panel.width / 2f
        panel.pivotY = panel.height / 2f
        panel.animate().cancel()
        panel.animate()
            .alpha(1f)
            .rotation(rotation)
            .scaleX(scale)
            .scaleY(scale)
            .translationX(targetCenterX - baseCenterX)
            .translationY(targetCenterY - baseCenterY)
            .setDuration(180)
            .start()
    }

    /**
     * Hint rotasi file dari rotasi fisik saat tombol rekam ditekan.
     * Encoder kanonis landscape: mulai rekam portrait menghasilkan
     * hint 90/270 dan file portrait, mulai landscape hint 0/180
     * dan file landscape. Nilai ini dikunci ke MediaRecorder saat
     * rekaman dimulai, memutar HP sesudahnya tidak mengubah file.
     * Preview tidak ikut berputar dan komposisinya sama, hanya
     * orientasi tampil file yang mengikuti posisi awal HP.
     */
    private fun recordingOrientationDegrees(): Int =
        (capabilities.sensorOrientation - deviceOrientation + 360) % 360


    // --------------------------------------------------------------- Izin

    private fun hasPermissions(): Boolean =
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED

    private fun mediaPermission(): String = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            Manifest.permission.READ_MEDIA_VIDEO
        else -> Manifest.permission.READ_EXTERNAL_STORAGE
    }

    private fun hasMediaPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, mediaPermission()
        ) == PackageManager.PERMISSION_GRANTED ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                ContextCompat.checkSelfPermission(
                    this, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                ) == PackageManager.PERMISSION_GRANTED)

    private fun requestPermissions() {
        // Diminta langsung saat aplikasi dibuka, termasuk izin
        // galeri/media supaya thumbnail hasil terakhir bisa masuk
        // walau belum merekam di sesi ini.
        val wanted = mutableListOf<String>()
        if (!hasPermissions()) wanted.add(Manifest.permission.CAMERA)
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) wanted.add(Manifest.permission.RECORD_AUDIO)
        if (!hasMediaPermission()) {
            wanted.add(mediaPermission())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                wanted.add(Manifest.permission.READ_MEDIA_IMAGES)
            }
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) wanted.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (wanted.isNotEmpty()) {
            ActivityCompat.requestPermissions(
                this, wanted.toTypedArray(), REQUEST_PERMISSIONS
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSIONS) return
        if (hasMediaPermission()) loadLastRecordingThumbnail()
        if (hasPermissions()) {
            engine.start()
        } else {
            toast("Camera permission is required; microphone is optional for audio")
        }
    }

    /**
     * Gallery shortcut like a stock camera: the thumbnail
     * left of record opens the browsable gallery so earlier
     * files can be reached by swiping back, not only the
     * latest item. Falls back to the system media picker
     * when no gallery app handles the collection intent.
     * Placeholder is the Aether logo until a thumbnail loads.
     */
    private fun openGallery() {
        // Open a browsable gallery grid, never a player.
        // ACTION_VIEW on the MediaStore *video* collection
        // is treated as a playable item by some gallery /
        // player apps ("Couldn't play this video"), so it
        // is deliberately not used here. Try the system
        // gallery category first, then image-collection
        // directory intents that gallery apps render as a
        // grid the user can scroll back through.
        val attempts = listOf(
            Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_GALLERY)
            },
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "vnd.android.cursor.dir/image"
                )
            },
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    android.net.Uri.parse("content://media/external/images/media"),
                    "vnd.android.cursor.dir/image"
                )
            },
            Intent(Intent.ACTION_PICK).apply {
                setDataAndType(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "image/*"
                )
            }
        )
        for (intent in attempts) {
            try {
                startActivity(intent)
                return
            } catch (e: Exception) {
                // Try the next gallery route, then picker.
            }
        }
        try {
            startActivity(
                Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "*/*"
                    putExtra(
                        Intent.EXTRA_MIME_TYPES,
                        arrayOf("image/*", "video/*")
                    )
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
            )
        } catch (e: Exception) {
            toast("Gallery cannot be opened on this device")
        }
    }

    /** Latest photo/video in MediaStore with its real MIME
        type, first row of each collection only. */
    private fun queryLatestMedia(): Pair<Uri, String>? {
        var best: Pair<Uri, String>? = null
        var bestDate = -1L
        for (collection in listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        )) {
            try {
                contentResolver.query(
                    collection,
                    arrayOf(
                        MediaStore.MediaColumns._ID,
                        MediaStore.MediaColumns.DATE_ADDED,
                        MediaStore.MediaColumns.MIME_TYPE
                    ),
                    null, null,
                    "${MediaStore.MediaColumns.DATE_ADDED} DESC, " +
                        "${MediaStore.MediaColumns._ID} DESC"
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val date = cursor.getLong(1)
                        if (date > bestDate) {
                            bestDate = date
                            val uri = Uri.withAppendedPath(
                                collection, cursor.getLong(0).toString()
                            )
                            val mime = cursor.getString(2)
                                ?.takeIf { it.isNotBlank() }
                                ?: if (collection ==
                                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                                ) "video/*" else "image/*"
                            best = uri to mime
                        }
                    }
                }
            } catch (e: Exception) {
                // Collection without permission is skipped.
            }
        }
        return best
    }

    /** Thumbnail of the latest gallery media, loaded off the
        UI thread; failure keeps the logo placeholder and the
        tap still opens the gallery. */
    private fun loadLastRecordingThumbnail() {
        Thread {
            try {
                queryLatestMedia()?.let { (uri, _) ->
                    lastRecordingUri = uri
                    loadGalleryThumbnail(uri)
                }
            } catch (e: Exception) {
                // No media permission: placeholder stays.
            }
        }.start()
    }

    private fun loadGalleryThumbnail(uri: Uri) {
        Thread {
            try {
                val bitmap = if (Build.VERSION.SDK_INT >=
                    Build.VERSION_CODES.Q
                ) {
                    contentResolver.loadThumbnail(
                        uri, Size(256, 256), null
                    )
                } else {
                    @Suppress("DEPRECATION")
                    MediaStore.Video.Thumbnails.getThumbnail(
                        contentResolver,
                        uri.lastPathSegment?.toLongOrNull() ?: 0L,
                        MediaStore.Video.Thumbnails.MINI_KIND,
                        null
                    )
                }
                if (bitmap != null) {
                    runOnUiThread {
                        if (!isDestroyed) {
                            findViewById<ImageView>(R.id.btnGallery)
                                .setImageBitmap(bitmap)
                        }
                    }
                }
            } catch (e: Exception) {
                // Placeholder stays; tap still opens gallery.
            }
        }.start()
    }

    /**
     * In-app notice with the full status text, wrapped,
     * never truncated. A vertical popup strip fixed at
     * the left edge, mirroring the settings readout on
     * the right, same strip length and same small text
     * size, in portrait and landscape alike, always
     * outside the preview frame. Name toast
     * kept for the call sites; no system toast.
     */
    private fun toast(message: String) {
        DebugLog.log(message)
        if (isDestroyed) return
        // UI wording is LOG only, whatever the engine status
        // line calls the pipeline internally. The debug log
        // above keeps the original text.
        val shown = message
            .replace("DIRECT LOG VIDEO", "LOG")
            .replace("DIRECT LOG", "LOG")
            .replace("Direct Log Video", "LOG")
            .replace("Direct Log", "LOG")
            .replace("direct log", "LOG")
        // Popup hanya untuk tap fokus dan sejenisnya
        // (lock/unlock sesaat). Status lain masuk keterangan
        // kamera fixed, tidak melompat sebagai popup.
        val popupWorthy = listOf(
            "focus", "tap", "locked", "lock released",
            "manual wb waiting", "manual wb active"
        ).any { shown.lowercase().contains(it) }
        if (!popupWorthy) {
            val important = listOf(
                "fail", "error", "fallback", "unavailable",
                "approximate", "rejected", "stopped", "saved",
                "recording", "cannot", "not applied"
            ).any { shown.lowercase().contains(it) }
            fixedStatusText = if (important) {
                shown.take(56)
            } else {
                null
            }
            syncPanelReadouts()
            return
        }
        val notice = findViewById<TextView>(R.id.noticeText)
        noticeHideRunnable?.let { noticeHandler.removeCallbacks(it) }
        notice.animate().cancel()
        notice.text = shown
        notice.alpha = 0f
        notice.visibility = View.VISIBLE
        notice.post {
            fitNoticeRotation()
            notice.alpha = 0f
            notice.animate().alpha(1f).setDuration(150).start()
        }
        val hide = Runnable {
            notice.animate().alpha(0f).setDuration(250)
                .withEndAction { notice.visibility = View.GONE }
                .start()
        }
        noticeHideRunnable = hide
        noticeHandler.postDelayed(
            hide, if (shown.length > 70) 5200L else 3200L
        )
    }

    /**
     * Notice placement. The popup mirrors the settings
     * readout: a vertical strip fixed at the LEFT edge,
     * the same length as the readout strip on the right,
     * in portrait and landscape alike. Its text is the
     * same size as the readout text: same 11sp in the
     * layout and the same fit scale the readout uses, so
     * the popup never renders bigger than the small
     * right-side readout. Long text wraps inside the
     * strip length instead of running off screen; no
     * ellipsize, no maxLines, full text always shows.
     */
    private fun fitNoticeRotation(
        rotation: Float = currentMenuRotation()
    ) {
        val notice = findViewById<TextView>(R.id.noticeText)
        if (notice.visibility != View.VISIBLE) return
        val main = findViewById<View>(R.id.mainLayout)
        if (main.width <= 0 || main.height <= 0) {
            notice.post { fitNoticeRotation(rotation) }
            return
        }
        val density = resources.displayMetrics.density
        val gap = 8f * density
        val margin = 10f * density
        val topDock = findViewById<LinearLayout>(R.id.topDock)
        val bottomContainer =
            findViewById<LinearLayout>(R.id.bottomContainer)
        val bottomDock = findViewById<LinearLayout>(R.id.bottomDock)
        val safeTop = topDock.bottom + gap
        val safeBottom = bottomContainer.top + bottomDock.top - gap
        val safeLength = (safeBottom - safeTop).coerceAtLeast(1f)
        val readout = findViewById<TextView>(R.id.txtCameraSettings)
        // Same effective text size as the readout: reuse
        // its fit scale. Before the readout is placed its
        // scale is still 1, so fall back to fitting the
        // notice strip into the safe length directly.
        val readoutScale = readout.scaleX
            .takeIf { it in 0.05f..1f } ?: 1f
        // Same strip length as the readout: notice width
        // equals the readout row width when known, capped
        // so the scaled strip fits between the docks.
        val textWidth = kotlin.math.ceil(
            notice.paint.measureText(notice.text.toString())
        ).toInt() + notice.paddingLeft + notice.paddingRight
        val stripWidth = if (readout.width > 0) {
            readout.width
        } else {
            textWidth
        }
        val desiredWidth = minOf(
            maxOf(stripWidth, minOf(textWidth, stripWidth)),
            (safeLength / readoutScale).toInt()
        ).coerceAtLeast(1)
        if (notice.layoutParams.width != desiredWidth) {
            notice.layoutParams = notice.layoutParams.apply {
                width = desiredWidth
            }
            notice.post { fitNoticeRotation(rotation) }
            return
        }
        if (notice.width <= 0 || notice.height <= 0) {
            notice.post { fitNoticeRotation(rotation) }
            return
        }
        // Never inside the preview: the strip must end
        // before the preview frame's left edge (same
        // FrameGeometry rect the frame/grid use), so its
        // thickness is capped by the black margin left of
        // the frame, however wide the wrapped text is.
        val frameLeft = FrameGeometry.activeRect(
            main.width, main.height, recordDisplayAspect(),
            frameSafeTopPx, frameSafeBottomPx
        ).left
        val maxThickness = (frameLeft - margin - gap)
            .coerceAtLeast(1f)
        // Scale: readout scale for equal text size, lowered
        // only if the wrapped block would enter the
        // preview frame or run past the safe length.
        val scale = minOf(
            readoutScale,
            maxThickness / notice.height,
            safeLength / notice.width
        ).coerceIn(0.05f, 1f)
        val boundsW = notice.height * scale
        val baseCenterX = notice.left + notice.width / 2f
        val baseCenterY = notice.top + notice.height / 2f
        // Fixed at the left edge, mirroring the readout
        // strip on the right, centred between the docks.
        val targetCenterX = margin + boundsW / 2f
        val targetCenterY = (safeTop + safeBottom) / 2f
        // Same vertical direction as the readout: 90
        // degrees in portrait, upright step in landscape.
        val effectiveRotation =
            if (kotlin.math.abs(rotation) == 90f) rotation else 90f
        notice.pivotX = notice.width / 2f
        notice.pivotY = notice.height / 2f
        notice.animate().cancel()
        notice.rotation = effectiveRotation
        notice.scaleX = scale
        notice.scaleY = scale
        notice.translationX = targetCenterX - baseCenterX
        notice.translationY = targetCenterY - baseCenterY
        notice.alpha = 1f
    }

    /**
     * Fokus eksklusif, pilih salah satu: manual dipilih berarti
     * tap mati dan titiknya dibersihkan, tap dipilih berarti
     * manual dan kunci manual mati. Tidak pernah dua-duanya.
     */
    private fun selectManualFocus() {
        val hadTap = settings.tapFocusEnabled ||
            settings.tapFocusU >= 0f || settings.tapFocusV >= 0f
        settings.tapFocusEnabled = false
        settings.tapFocusU = -1f
        settings.tapFocusV = -1f
        settings.tapExposureU = -1f
        settings.tapExposureV = -1f
        if (hadTap) {
            syncFrameOverlay()
            engine.clearTapFocus()
        }
    }

    private fun selectTapFocus() {
        settings.focusControl = FocusControl.TAP
        settings.focusLocked = false
        settings.landscapeFocus = false
        findViewById<TextView>(R.id.valueFocus).text = "%.2f".format(settings.focusDiopters)
    }

    companion object {
        private const val REQUEST_PERMISSIONS = 1001
    }
}
