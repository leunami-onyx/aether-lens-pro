package com.leunami.aetherlens

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES30
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * Prosesor RAW Bayer di GPU, GLES 3.0, shader clean-room sendiri.
 *
 * Alur per frame: buffer RAW16 (uint16 little-endian per piksel)
 * diunggah sebagai tekstur R16UI, fragment shader melakukan
 * demosaic bilinear menurut pola CFA, normalisasi black/white
 * level, gain white balance, matriks warna 3x3, lalu kurva
 * transfer terpilih (13 kurva Direct Log, formula terpublikasi
 * yang sama persis dengan ColorPipeline.transfer di CPU, jadi
 * preview dan file memakai kurva yang sama; sumber per kurva
 * di docs/LOG_AUDIT.md). Hasil dirender ke FBO RGBA16F
 * seukuran output dan dibaca balik sebagai half float RGBA.
 *
 * Konvensi data:
 * - Input: satu sampel uint16 little-endian per piksel sensor,
 *   baris pertama adalah baris atas sensor. [rowStride] dalam
 *   byte, boleh lebih besar dari rawWidth * 2 bila ada padding
 *   baris dari plane kamera. Data dibaca mulai dari
 *   buffer.position() dan buffer pemanggil tidak diubah.
 * - blackLevel dan whiteLevel dalam satuan kode yang sama
 *   dengan isi buffer (misalnya black 64, white 1023 untuk
 *   sensor 10-bit di kontainer RAW16). Bila pola black level
 *   per kanal berbeda, pemanggil merata-ratakannya dulu.
 * - gains: FloatArray 4 elemen urutan Camera2
 *   RggbChannelVector (R, G baris genap, G baris ganjil, B),
 *   atau 3 elemen (R, G, B) yang diperluas otomatis. Gain
 *   diterapkan per tap sebelum demosaic, jadi hijau genap dan
 *   ganjil benar-benar terpisah.
 * - matrix: FloatArray 9 elemen row-major, diterapkan sesudah
 *   WB sebagai rgb' = M * rgb.
 * - Output [process]: ByteBuffer direct berisi half float
 *   RGBA (8 byte per piksel, alpha 1.0), tanpa padding baris,
 *   baris pertama adalah baris atas gambar. Buffer ini milik
 *   prosesor dan dipakai ulang: isinya hanya valid sampai
 *   panggilan [process] berikutnya atau [release]. Salin dulu
 *   bila frame perlu disimpan lebih lama.
 *
 * Demosaic bilinear murni: piksel output dipetakan ke piksel
 * raw terdekat lalu tetangga 3x3 dirata-ratakan per kanal.
 * Bila ukuran output lebih kecil dari raw, ini bukan filter
 * downscale yang benar dan akan aliasing; pemanggil yang
 * butuh downscale bersih harus melakukannya di tahap lain.
 * Tepi gambar memakai cermin (mirror) supaya paritas CFA
 * tetangga tetap benar.
 *
 * Tekstur integer R16UI adalah inti GLES 3.0 dan jalur utama.
 * Bila unggah atau kelengkapan FBO probe R16UI gagal di suatu
 * driver, prosesor jatuh ke tekstur R16F: tiap kode uint16
 * dikonversi CPU menjadi half float ternormalisasi kode/65535
 * lalu shader mengembalikannya ke satuan kode. Jalur cadangan
 * ini lebih lambat (loop CPU per frame) dan kehilangan bit
 * rendah di atas sekitar 11 bit mantissa half float.
 *
 * RGBA16F hanya bisa dirender bila perangkat membuka
 * EXT_color_buffer_float atau EXT_color_buffer_half_float.
 * Tanpa keduanya [create] gagal jujur lewat onError, bukan
 * diam-diam turun ke 8-bit.
 *
 * Threading: konteks EGL terikat thread. [create], [process],
 * [renderToPreview], dan [release] wajib dipanggil dari thread
 * yang sama, dan kelas ini tidak thread-safe. Panggilan dari
 * thread lain dilaporkan lewat onError dan tidak dikerjakan.
 *
 * Semua kegagalan dilaporkan lewat onError dan nilai balik
 * null atau false. Tidak ada hasil palsu.
 */
class BayerGpuProcessor(
    private val onError: (String) -> Unit = {}
) {
    private var ownerThread: Thread? = null
    private var created = false

    private var rawWidth = 0
    private var rawHeight = 0
    private var outputWidth = 0
    private var outputHeight = 0

    private var eglDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface = EGL14.EGL_NO_SURFACE
    private var windowSurface = EGL14.EGL_NO_SURFACE
    private var windowSurfaceOwner: Surface? = null

    private var program = 0
    private var vertexArray = 0
    private var rawTexture = 0
    private var outputTexture = 0
    private var outputFbo = 0

    /** True bila jalur utama R16UI dipakai, false bila cadangan R16F. */
    var rawTextureIsInteger: Boolean = true
        private set

    val isCreated: Boolean
        get() = created

    // Lokasi uniform, diisi sekali sesudah program ter-link.
    private var locRawSize = -1
    private var locCfa = -1
    private var locBlack = -1
    private var locInvRange = -1
    private var locRawScale = -1
    private var locGains = -1
    private var locMatrixRow0 = -1
    private var locMatrixRow1 = -1
    private var locMatrixRow2 = -1
    private var locApplyLog = -1
    private var locTransferCurve = -1
    private var locFlipY = -1
    private var locCropRect = -1
    private var locApplyLut = -1
    private var locLutSize = -1
    private var lutTexture = 0
    private var lutSize = 0

    private var outputBuffer: ByteBuffer? = null
    private var floatReadback: FloatBuffer? = null
    private var fallbackUpload: ByteBuffer? = null
    private var readbackType = GLES30.GL_HALF_FLOAT

    /**
     * Buat konteks EGL pbuffer GLES 3.0, program shader, tekstur
     * raw, dan FBO RGBA16F. True bila siap memproses. Memanggil
     * create lagi melepaskan sumber daya lama lebih dulu.
     */
    fun create(
        rawWidth: Int,
        rawHeight: Int,
        outputWidth: Int,
        outputHeight: Int
    ): Boolean {
        if (created) release()
        if (rawWidth < 2 || rawHeight < 2 ||
            outputWidth < 1 || outputHeight < 1
        ) {
            onError(
                "Bayer GPU: ukuran tidak valid raw=" +
                    "${rawWidth}x$rawHeight output=" +
                    "${outputWidth}x$outputHeight"
            )
            return false
        }
        ownerThread = Thread.currentThread()
        this.rawWidth = rawWidth
        this.rawHeight = rawHeight
        this.outputWidth = outputWidth
        this.outputHeight = outputHeight
        return try {
            initEgl()
            checkExtensions()
            checkTextureSizeLimits()
            rawTextureIsInteger = probeIntegerTexture()
            program = buildProgram(rawTextureIsInteger)
            cacheUniformLocations()
            createRawTexture()
            createOutputFbo()
            val vao = IntArray(1)
            GLES30.glGenVertexArrays(1, vao, 0)
            vertexArray = vao[0]
            GLES30.glBindVertexArray(vertexArray)
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            checkGlError("setup akhir")
            outputBuffer = ByteBuffer
                .allocateDirect(outputWidth * outputHeight * 8)
                .order(ByteOrder.nativeOrder())
            created = true
            true
        } catch (e: Exception) {
            onError("Bayer GPU create gagal: ${e.message}")
            releaseInternal()
            false
        }
    }

    /**
     * Proses satu frame RAW16 menjadi half float RGBA seukuran
     * output. Null bila gagal, alasannya lewat onError.
     * [cfa] memakai nilai Camera2
     * SENSOR_INFO_COLOR_FILTER_ARRANGEMENT: 0 RGGB, 1 GRBG,
     * 2 GBRG, 3 BGGR. [applyLog] false menghasilkan linear
     * apa adanya (tidak dipotong 0..1: headroom di atas 1.0
     * dari gain WB dan nilai negatif dari matriks gamut
     * lebar dipertahankan di fp16 untuk kurva CPU sesudahnya),
     * bukan gamma. [applyLog] true menerapkan
     * [transferCurve] yang sama dengan jalur file.
     */
    fun process(
        buffer: ByteBuffer,
        rowStride: Int,
        cfa: Int,
        blackLevel: Float,
        whiteLevel: Float,
        gains: FloatArray,
        matrix: FloatArray,
        applyLog: Boolean = true,
        transferCurve: LogTransferCurve = LogTransferCurve.SLOG3,
        crop: BayerCropMath.Rect? = null
    ): ByteBuffer? {
        if (!checkReady("process")) return null
        return try {
            validateFrame(buffer, rowStride, cfa, blackLevel, whiteLevel, gains, matrix)
            ensurePbufferCurrent()
            uploadRaw(buffer, rowStride)
            draw(
                targetFbo = outputFbo,
                width = outputWidth,
                height = outputHeight,
                flipY = false,
                cfa = cfa,
                blackLevel = blackLevel,
                whiteLevel = whiteLevel,
                gains = gains,
                matrix = matrix,
                applyLog = applyLog,
                transferCurve = transferCurve,
                crop = crop
            )
            readback()
        } catch (e: Exception) {
            onError("Bayer GPU process gagal: ${e.message}")
            null
        }
    }

    /**
     * Render frame yang sama dengan shader yang sama ke
     * [surface] preview lewat EGL window surface, lalu swap.
     * Viewport memenuhi seluruh surface tanpa letterbox;
     * pemanggil mengatur ukuran surface agar aspeknya benar.
     * [flipY] true (bawaan) menaruh baris atas sensor di atas
     * layar; matikan bila surface adalah encoder yang
     * mengharapkan orientasi framebuffer GL apa adanya.
     * Tiap panggilan mengunggah ulang buffer raw, jadi
     * memanggil [process] lalu renderToPreview untuk frame
     * yang sama berarti dua kali unggah. [transferCurve]
     * wajib kurva yang sama dengan yang dipakai jalur file
     * (ColorPipeline.transfer) supaya preview = file;
     * bawaan SLOG3 hanya menjaga perilaku pemanggil lama.
     */
    fun renderToPreview(
        surface: Surface,
        buffer: ByteBuffer,
        rowStride: Int,
        cfa: Int,
        blackLevel: Float,
        whiteLevel: Float,
        gains: FloatArray,
        matrix: FloatArray,
        applyLog: Boolean = true,
        flipY: Boolean = true,
        transferCurve: LogTransferCurve = LogTransferCurve.SLOG3,
        crop: BayerCropMath.Rect? = null,
        applyPreviewLut: Boolean = false
    ): Boolean {
        if (!checkReady("renderToPreview")) return false
        return try {
            validateFrame(buffer, rowStride, cfa, blackLevel, whiteLevel, gains, matrix)
            ensureWindowCurrent(surface)
            val width = querySurfaceSize(EGL14.EGL_WIDTH)
            val height = querySurfaceSize(EGL14.EGL_HEIGHT)
            check(width > 0 && height > 0) {
                "ukuran window surface tidak terbaca: ${width}x$height"
            }
            uploadRaw(buffer, rowStride)
            draw(
                targetFbo = 0,
                width = width,
                height = height,
                flipY = flipY,
                cfa = cfa,
                blackLevel = blackLevel,
                whiteLevel = whiteLevel,
                gains = gains,
                matrix = matrix,
                applyLog = applyLog,
                transferCurve = transferCurve,
                crop = crop,
                applyLut = applyPreviewLut
            )
            check(EGL14.eglSwapBuffers(eglDisplay, windowSurface)) {
                "eglSwapBuffers preview gagal, eglError=" +
                    "0x${EGL14.eglGetError().toString(16)}"
            }
            // Kembalikan pbuffer sebagai surface aktif supaya
            // process berikutnya mulai dari keadaan yang sama.
            ensurePbufferCurrent()
            true
        } catch (e: Exception) {
            onError("Bayer GPU renderToPreview gagal: ${e.message}")
            false
        }
    }

    /**
     * Upload a normalization LUT for preview only. The
     * recorded file path (process) never applies it.
     * Call on the owner thread after create.
     */
    fun setPreviewLut(lut: LutCube.Lut?): Boolean {
        if (!checkReady("setPreviewLut")) return false
        if (lut == null) {
            lutSize = 0
            return false
        }
        return try {
            ensurePbufferCurrent()
            if (lutTexture == 0) {
                val ids = IntArray(1)
                GLES30.glGenTextures(1, ids, 0)
                lutTexture = ids[0]
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexture)
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_3D,
                GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_3D,
                GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR
            )
            for (wrap in intArrayOf(
                GLES30.GL_TEXTURE_WRAP_S,
                GLES30.GL_TEXTURE_WRAP_T,
                GLES30.GL_TEXTURE_WRAP_R
            )) {
                GLES30.glTexParameteri(
                    GLES30.GL_TEXTURE_3D, wrap,
                    GLES30.GL_CLAMP_TO_EDGE
                )
            }
            val data = java.nio.FloatBuffer.wrap(lut.rgb)
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F,
                lut.size, lut.size, lut.size, 0,
                GLES30.GL_RGB, GLES30.GL_FLOAT, data
            )
            checkGlError("unggah LUT preview")
            lutSize = lut.size
            true
        } catch (e: Exception) {
            onError("Bayer GPU LUT preview gagal: ${e.message}")
            lutSize = 0
            false
        }
    }

    /**
     * Lepas semua sumber daya GL dan EGL. Aman dipanggil
     * berkali-kali dan sesudah create yang gagal. Sesudah
     * release, create boleh dipanggil lagi.
     */
    fun release() {
        releaseInternal()
    }

    // ---------------------------------------------------------
    // Validasi dan keadaan
    // ---------------------------------------------------------

    private fun checkReady(operation: String): Boolean {
        if (!created) {
            onError("Bayer GPU $operation dipanggil sebelum create berhasil")
            return false
        }
        if (Thread.currentThread() !== ownerThread) {
            onError(
                "Bayer GPU $operation dari thread lain; konteks " +
                    "EGL terikat thread pembuatnya"
            )
            return false
        }
        return true
    }

    private fun validateFrame(
        buffer: ByteBuffer,
        rowStride: Int,
        cfa: Int,
        blackLevel: Float,
        whiteLevel: Float,
        gains: FloatArray,
        matrix: FloatArray
    ) {
        check(cfa in CFA_RGGB..CFA_BGGR) { "cfa tidak dikenal: $cfa" }
        check(rowStride >= rawWidth * 2 && rowStride % 2 == 0) {
            "rowStride $rowStride lebih kecil dari rawWidth*2 " +
                "atau ganjil"
        }
        val needed = rowStride.toLong() * (rawHeight - 1) +
            rawWidth.toLong() * 2
        check(buffer.remaining().toLong() >= needed) {
            "buffer raw kurang: sisa ${buffer.remaining()} byte, " +
                "perlu $needed"
        }
        check(blackLevel.isFinite() && whiteLevel.isFinite() &&
            whiteLevel > blackLevel) {
            "black/white level tidak valid: $blackLevel/$whiteLevel"
        }
        check(gains.size == 3 || gains.size == 4) {
            "gains harus 3 atau 4 elemen, dapat ${gains.size}"
        }
        check(gains.all { it.isFinite() }) { "gains mengandung NaN/Inf" }
        check(matrix.size == 9) {
            "matrix harus 9 elemen, dapat ${matrix.size}"
        }
        check(matrix.all { it.isFinite() }) {
            "matrix mengandung NaN/Inf"
        }
    }

    // ---------------------------------------------------------
    // EGL
    // ---------------------------------------------------------

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) {
            "eglGetDisplay gagal"
        }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            "eglInitialize gagal, eglError=" +
                "0x${EGL14.eglGetError().toString(16)}"
        }
        // Config yang sama dipakai pbuffer dan window preview.
        // Bila tidak ada config gabungan, pbuffer saja tetap
        // dipakai dan renderToPreview akan gagal jujur nanti.
        // Persis 1.3.7: hanya dua langkah, alpha 8.
        eglConfig = chooseConfig(
            EGL14.EGL_PBUFFER_BIT or EGL14.EGL_WINDOW_BIT
        ) ?: chooseConfig(EGL14.EGL_PBUFFER_BIT)
            ?: error("config EGL GLES 3.0 tidak ditemukan")
        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(
            eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
            contextAttribs, 0
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) {
            "eglCreateContext GLES 3.0 gagal, eglError=" +
                "0x${EGL14.eglGetError().toString(16)}"
        }
        val pbufferAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        pbufferSurface = EGL14.eglCreatePbufferSurface(
            eglDisplay, eglConfig, pbufferAttribs, 0
        )
        check(pbufferSurface != EGL14.EGL_NO_SURFACE) {
            "eglCreatePbufferSurface gagal, eglError=" +
                "0x${EGL14.eglGetError().toString(16)}"
        }
        ensurePbufferCurrent()
    }

    private fun chooseConfig(surfaceType: Int): EGLConfig? {
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE,
            EGL_OPENGL_ES3_BIT,
            EGL14.EGL_SURFACE_TYPE, surfaceType,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val ok = EGL14.eglChooseConfig(
            eglDisplay, attribs, 0, configs, 0, 1, count, 0
        )
        return if (ok && count[0] > 0) configs[0] else null
    }

    private fun ensurePbufferCurrent() {
        if (EGL14.eglGetCurrentContext() == eglContext &&
            EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) == pbufferSurface
        ) {
            return
        }
        check(
            EGL14.eglMakeCurrent(
                eglDisplay, pbufferSurface, pbufferSurface, eglContext
            )
        ) {
            "eglMakeCurrent pbuffer gagal, eglError=" +
                "0x${EGL14.eglGetError().toString(16)}"
        }
    }

    private fun ensureWindowCurrent(surface: Surface) {
        if (windowSurfaceOwner !== surface ||
            windowSurface == EGL14.EGL_NO_SURFACE
        ) {
            if (windowSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, windowSurface)
                windowSurface = EGL14.EGL_NO_SURFACE
                windowSurfaceOwner = null
            }
            val attribs = intArrayOf(EGL14.EGL_NONE)
            windowSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, eglConfig, surface, attribs, 0
            )
            check(windowSurface != EGL14.EGL_NO_SURFACE) {
                "eglCreateWindowSurface preview gagal, eglError=" +
                    "0x${EGL14.eglGetError().toString(16)}"
            }
            windowSurfaceOwner = surface
        }
        check(
            EGL14.eglMakeCurrent(
                eglDisplay, windowSurface, windowSurface, eglContext
            )
        ) {
            "eglMakeCurrent preview gagal, eglError=" +
                "0x${EGL14.eglGetError().toString(16)}"
        }
        // Preview tidak boleh menahan pipeline menunggu vsync.
        EGL14.eglSwapInterval(eglDisplay, 0)
    }

    private fun querySurfaceSize(attribute: Int): Int {
        val value = IntArray(1)
        return if (EGL14.eglQuerySurface(
                eglDisplay, windowSurface, attribute, value, 0
            )
        ) value[0] else 0
    }

    private fun checkExtensions() {
        val extensions = HashSet<String>()
        val count = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_NUM_EXTENSIONS, count, 0)
        for (i in 0 until count[0]) {
            GLES30.glGetStringi(GLES30.GL_EXTENSIONS, i)
                ?.let { extensions.add(it) }
        }
        if (extensions.isEmpty()) {
            GLES30.glGetString(GLES30.GL_EXTENSIONS)
                ?.split(' ')
                ?.let { extensions.addAll(it) }
        }
        if ("GL_EXT_color_buffer_float" !in extensions &&
            "GL_EXT_color_buffer_half_float" !in extensions
        ) {
            // Fatal, exactly as in 1.3.7.
            error(
                "RGBA16F tidak bisa dirender di perangkat " +
                    "ini (EXT_color_buffer_float/" +
                    "half_float tidak ada)"
            )
        }
    }

    private fun checkTextureSizeLimits() {
        val max = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, max, 0)
        check(rawWidth <= max[0] && rawHeight <= max[0]) {
            "raw ${rawWidth}x$rawHeight melebihi " +
                "GL_MAX_TEXTURE_SIZE ${max[0]}"
        }
        check(outputWidth <= max[0] && outputHeight <= max[0]) {
            "output ${outputWidth}x$outputHeight melebihi " +
                "GL_MAX_TEXTURE_SIZE ${max[0]}"
        }
    }

    // ---------------------------------------------------------
    // Tekstur, FBO, program
    // ---------------------------------------------------------

    /**
     * Probe R16UI: alokasi tekstur kecil dan pasang ke FBO
     * sementara. R16UI adalah format color-renderable inti
     * GLES 3.0, jadi FBO lengkap membuktikan driver benar-benar
     * mendukungnya. Gagal berarti pakai cadangan R16F.
     */
    private fun probeIntegerTexture(): Boolean {
        val textures = IntArray(1)
        val fbos = IntArray(1)
        return try {
            GLES30.glGenTextures(1, textures, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textures[0])
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D,
                GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D,
                GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST
            )
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI,
                2, 2, 0,
                GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT,
                null
            )
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                return false
            }
            GLES30.glGenFramebuffers(1, fbos, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[0])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, textures[0], 0
            )
            val complete = GLES30.glCheckFramebufferStatus(
                GLES30.GL_FRAMEBUFFER
            ) == GLES30.GL_FRAMEBUFFER_COMPLETE
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            complete
        } finally {
            if (fbos[0] != 0) GLES30.glDeleteFramebuffers(1, fbos, 0)
            if (textures[0] != 0) GLES30.glDeleteTextures(1, textures, 0)
            // Bersihkan error probe supaya tidak terbawa ke
            // pemeriksaan berikutnya.
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) {
                // kosong, hanya menguras antrean error
            }
        }
    }

    private fun createRawTexture() {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        rawTexture = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexture)
        // Integer tidak bisa difilter; demosaic membaca texel
        // persis lewat texelFetch.
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE
        )
        if (rawTextureIsInteger) {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI,
                rawWidth, rawHeight, 0,
                GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT,
                null
            )
        } else {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16F,
                rawWidth, rawHeight, 0,
                GLES30.GL_RED, GLES30.GL_HALF_FLOAT,
                null
            )
        }
        checkGlError("alokasi tekstur raw")
    }

    private fun createOutputFbo() {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        outputTexture = textures[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outputTexture)
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES30.GL_TEXTURE_2D,
            GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
            outputWidth, outputHeight, 0,
            GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT,
            null
        )
        checkGlError("alokasi tekstur output RGBA16F")

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        outputFbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, outputFbo)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D, outputTexture, 0
        )
        val status = GLES30.glCheckFramebufferStatus(
            GLES30.GL_FRAMEBUFFER
        )
        check(status == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            "FBO RGBA16F tidak lengkap, status=0x" +
                status.toString(16)
        }
        // Tipe baca balik pilihan implementasi: half float
        // langsung, atau float yang dikonversi CPU ke half.
        val type = IntArray(1)
        GLES30.glGetIntegerv(
            GLES30.GL_IMPLEMENTATION_COLOR_READ_TYPE, type, 0
        )
        readbackType = type[0]
        check(
            readbackType == GLES30.GL_HALF_FLOAT ||
                readbackType == GLES30.GL_FLOAT
        ) {
            "tipe glReadPixels RGBA16F tidak didukung: 0x" +
                readbackType.toString(16)
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun buildProgram(integerTexture: Boolean): Int {
        val fragmentSource = if (integerTexture) {
            FRAGMENT_SHADER.replace(
                "// RAW_TEXTURE_DEFINE", "#define RAW_INTEGER 1"
            )
        } else {
            FRAGMENT_SHADER.replace("// RAW_TEXTURE_DEFINE", "")
        }
        val vertex = compileShader(GLES30.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compileShader(
            GLES30.GL_FRAGMENT_SHADER, fragmentSource
        )
        val id = GLES30.glCreateProgram()
        check(id != 0) { "glCreateProgram gagal" }
        GLES30.glAttachShader(id, vertex)
        GLES30.glAttachShader(id, fragment)
        GLES30.glLinkProgram(id)
        val status = IntArray(1)
        GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, status, 0)
        val log = GLES30.glGetProgramInfoLog(id)
        GLES30.glDeleteShader(vertex)
        GLES30.glDeleteShader(fragment)
        check(status[0] != 0) { "link shader Bayer gagal: $log" }
        return id
    }

    private fun compileShader(type: Int, source: String): Int {
        val id = GLES30.glCreateShader(type)
        check(id != 0) { "glCreateShader gagal" }
        GLES30.glShaderSource(id, source)
        GLES30.glCompileShader(id)
        val status = IntArray(1)
        GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, status, 0)
        check(status[0] != 0) {
            val log = GLES30.glGetShaderInfoLog(id)
            GLES30.glDeleteShader(id)
            "compile shader Bayer gagal: $log"
        }
        return id
    }

    private fun cacheUniformLocations() {
        fun location(name: String): Int {
            val loc = GLES30.glGetUniformLocation(program, name)
            check(loc >= 0) { "uniform $name tidak ditemukan di shader" }
            return loc
        }
        locRawSize = location("uRawSize")
        locCfa = location("uCfa")
        locBlack = location("uBlack")
        locInvRange = location("uInvRange")
        locRawScale = location("uRawScale")
        locGains = location("uGains")
        locMatrixRow0 = location("uMatrixRow0")
        locMatrixRow1 = location("uMatrixRow1")
        locMatrixRow2 = location("uMatrixRow2")
        locApplyLog = location("uApplyLog")
        locTransferCurve = location("uTransferCurve")
        locFlipY = location("uFlipY")
        locCropRect = location("uCropRect")
        locApplyLut = location("uApplyLut")
        locLutSize = location("uLutSize")
        GLES30.glUseProgram(program)
        GLES30.glUniform1i(location("uRaw"), 0)
        GLES30.glUniform1i(location("uLut"), 1)
    }

    // ---------------------------------------------------------
    // Unggah, gambar, baca balik
    // ---------------------------------------------------------

    private fun uploadRaw(buffer: ByteBuffer, rowStride: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexture)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        try {
            if (rawTextureIsInteger) {
                val source = buffer.duplicate()
                GLES30.glPixelStorei(
                    GLES30.GL_UNPACK_ROW_LENGTH, rowStride / 2
                )
                GLES30.glTexSubImage2D(
                    GLES30.GL_TEXTURE_2D, 0, 0, 0,
                    rawWidth, rawHeight,
                    GLES30.GL_RED_INTEGER,
                    GLES30.GL_UNSIGNED_SHORT,
                    source
                )
            } else {
                val converted = convertToHalfNormalized(
                    buffer, rowStride
                )
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
                GLES30.glTexSubImage2D(
                    GLES30.GL_TEXTURE_2D, 0, 0, 0,
                    rawWidth, rawHeight,
                    GLES30.GL_RED, GLES30.GL_HALF_FLOAT,
                    converted
                )
            }
        } finally {
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        }
        checkGlError("unggah tekstur raw")
    }

    /**
     * Jalur cadangan R16F: kode uint16 menjadi half float
     * ternormalisasi kode/65535. Shader mengalikan balik
     * 65535 lewat uRawScale supaya black/white tetap dalam
     * satuan kode.
     */
    private fun convertToHalfNormalized(
        buffer: ByteBuffer,
        rowStride: Int
    ): ByteBuffer {
        val scratch = fallbackUpload?.takeIf {
            it.capacity() >= rawWidth * rawHeight * 2
        } ?: ByteBuffer
            .allocateDirect(rawWidth * rawHeight * 2)
            .order(ByteOrder.nativeOrder())
            .also { fallbackUpload = it }
        val source = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val shorts: ShortBuffer = scratch.asShortBuffer()
        shorts.position(0)
        val row = ShortArray(rawWidth)
        for (y in 0 until rawHeight) {
            source.position(buffer.position() + y * rowStride)
            source.asShortBuffer().get(row)
            for (x in 0 until rawWidth) {
                val code = row[x].toInt() and 0xFFFF
                shorts.put(floatToHalfBits(code / 65535f))
            }
        }
        scratch.position(0)
        scratch.limit(rawWidth * rawHeight * 2)
        return scratch
    }

    private fun draw(
        targetFbo: Int,
        width: Int,
        height: Int,
        flipY: Boolean,
        cfa: Int,
        blackLevel: Float,
        whiteLevel: Float,
        gains: FloatArray,
        matrix: FloatArray,
        applyLog: Boolean,
        transferCurve: LogTransferCurve,
        crop: BayerCropMath.Rect? = null,
        applyLut: Boolean = false
    ) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFbo)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glUseProgram(program)
        GLES30.glBindVertexArray(vertexArray)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexture)

        val channels = CFA_CHANNELS[cfa]
        GLES30.glUniform2i(locRawSize, rawWidth, rawHeight)
        GLES30.glUniform4i(
            locCfa, channels[0], channels[1], channels[2], channels[3]
        )
        GLES30.glUniform1f(locBlack, blackLevel)
        GLES30.glUniform1f(locInvRange, 1f / (whiteLevel - blackLevel))
        GLES30.glUniform1f(
            locRawScale,
            if (rawTextureIsInteger) 1f else 65535f
        )
        if (gains.size == 4) {
            GLES30.glUniform4f(
                locGains, gains[0], gains[1], gains[2], gains[3]
            )
        } else {
            GLES30.glUniform4f(
                locGains, gains[0], gains[1], gains[1], gains[2]
            )
        }
        GLES30.glUniform3f(
            locMatrixRow0, matrix[0], matrix[1], matrix[2]
        )
        GLES30.glUniform3f(
            locMatrixRow1, matrix[3], matrix[4], matrix[5]
        )
        GLES30.glUniform3f(
            locMatrixRow2, matrix[6], matrix[7], matrix[8]
        )
        GLES30.glUniform1f(locApplyLog, if (applyLog) 1f else 0f)
        GLES30.glUniform1i(locTransferCurve, transferCurve.ordinal)
        GLES30.glUniform1f(locFlipY, if (flipY) 1f else 0f)
        // Zoom/Rust EIS crop inside the full-sensor RAW
        // texture; null means the whole frame, exactly the
        // pre-1.3.27 mapping.
        val c = crop ?: BayerCropMath.Rect(
            0, 0, rawWidth, rawHeight
        )
        check(
            c.left >= 0 && c.top >= 0 && c.width >= 2 &&
                c.height >= 2 &&
                c.left + c.width <= rawWidth &&
                c.top + c.height <= rawHeight
        ) { "crop Bayer di luar raw: $c raw=${rawWidth}x$rawHeight" }
        GLES30.glUniform4i(
            locCropRect, c.left, c.top, c.width, c.height
        )
        // Preview normalization LUT only; the file draw
        // (process, applyLog=false) never sets this.
        val useLut = applyLut && applyLog &&
            lutTexture != 0 && lutSize >= 2
        GLES30.glUniform1f(locApplyLut, if (useLut) 1f else 0f)
        GLES30.glUniform1f(
            locLutSize, if (lutSize >= 2) lutSize.toFloat() else 2f
        )
        if (useLut) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(
                GLES30.GL_TEXTURE_3D, lutTexture
            )
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        }

        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        checkGlError("draw demosaic")
    }

    private fun readback(): ByteBuffer {
        val out = outputBuffer
            ?: error("buffer output belum dialokasi")
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, outputFbo)
        GLES30.glReadBuffer(GLES30.GL_COLOR_ATTACHMENT0)
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        out.clear()
        if (readbackType == GLES30.GL_HALF_FLOAT) {
            GLES30.glReadPixels(
                0, 0, outputWidth, outputHeight,
                GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, out
            )
            checkGlError("glReadPixels half float")
        } else {
            val floats = floatReadback?.takeIf {
                it.capacity() >= outputWidth * outputHeight * 4
            } ?: ByteBuffer
                .allocateDirect(outputWidth * outputHeight * 16)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .also { floatReadback = it }
            floats.position(0)
            GLES30.glReadPixels(
                0, 0, outputWidth, outputHeight,
                GLES30.GL_RGBA, GLES30.GL_FLOAT, floats
            )
            checkGlError("glReadPixels float")
            val shorts = out.asShortBuffer()
            shorts.position(0)
            floats.position(0)
            val total = outputWidth * outputHeight * 4
            for (i in 0 until total) {
                shorts.put(floatToHalfBits(floats.get(i)))
            }
        }
        out.position(0)
        out.limit(outputWidth * outputHeight * 8)
        return out
    }

    // ---------------------------------------------------------
    // Lepas sumber daya
    // ---------------------------------------------------------

    private fun releaseInternal() {
        created = false
        try {
            if (eglDisplay != EGL14.EGL_NO_DISPLAY &&
                eglContext != EGL14.EGL_NO_CONTEXT
            ) {
                // Objek GL hanya bisa dihapus bila konteks
                // berhasil dibuat aktif di thread ini. Bila
                // konteks masih aktif di thread lain, handle
                // EGL tetap dihancurkan di bawah dan driver
                // membersihkan sisanya saat konteks mati.
                val current = EGL14.eglMakeCurrent(
                    eglDisplay, pbufferSurface, pbufferSurface,
                    eglContext
                )
                if (current) {
                    if (program != 0) GLES30.glDeleteProgram(program)
                    if (vertexArray != 0) {
                        GLES30.glDeleteVertexArrays(
                            1, intArrayOf(vertexArray), 0
                        )
                    }
                    if (rawTexture != 0) {
                        GLES30.glDeleteTextures(
                            1, intArrayOf(rawTexture), 0
                        )
                    }
                    if (lutTexture != 0) {
                        GLES30.glDeleteTextures(
                            1, intArrayOf(lutTexture), 0
                        )
                    }
                    if (outputTexture != 0) {
                        GLES30.glDeleteTextures(
                            1, intArrayOf(outputTexture), 0
                        )
                    }
                    if (outputFbo != 0) {
                        GLES30.glDeleteFramebuffers(
                            1, intArrayOf(outputFbo), 0
                        )
                    }
                    EGL14.eglMakeCurrent(
                        eglDisplay, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                    )
                }
            }
        } catch (e: Exception) {
            // Release tidak boleh melempar; kegagalan di sini
            // tidak bisa diperbaiki pemanggil.
        } finally {
            program = 0
            vertexArray = 0
            rawTexture = 0
            lutTexture = 0
            lutSize = 0
            outputTexture = 0
            outputFbo = 0
            outputBuffer = null
            floatReadback = null
            fallbackUpload = null
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                if (windowSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, windowSurface)
                }
                if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                }
                EGL14.eglTerminate(eglDisplay)
            }
            windowSurface = EGL14.EGL_NO_SURFACE
            windowSurfaceOwner = null
            pbufferSurface = EGL14.EGL_NO_SURFACE
            eglContext = EGL14.EGL_NO_CONTEXT
            eglConfig = null
            eglDisplay = EGL14.EGL_NO_DISPLAY
            ownerThread = null
        }
    }

    private fun checkGlError(operation: String) {
        val error = GLES30.glGetError()
        check(error == GLES30.GL_NO_ERROR) {
            "$operation: glError=0x${error.toString(16)}"
        }
    }

    companion object {
        // Nilai Camera2 SENSOR_INFO_COLOR_FILTER_ARRANGEMENT.
        const val CFA_RGGB = 0
        const val CFA_GRBG = 1
        const val CFA_GBRG = 2
        const val CFA_BGGR = 3

        // EGL_OPENGL_ES3_BIT. Ditulis literal supaya tidak
        // bergantung pada ketersediaan konstanta di binding.
        private const val EGL_OPENGL_ES3_BIT = 0x0040

        // Kanal per posisi (x&1) + (y&1)*2, 0=R 1=G 2=B.
        private val CFA_CHANNELS = arrayOf(
            intArrayOf(0, 1, 1, 2), // RGGB
            intArrayOf(1, 0, 2, 1), // GRBG
            intArrayOf(1, 2, 0, 1), // GBRG
            intArrayOf(2, 1, 1, 0)  // BGGR
        )

        // Segitiga fullscreen dari gl_VertexID, tanpa VBO.
        // vUv 0..1 melintasi viewport; uFlipY membalik sumbu Y
        // untuk window surface yang baris atasnya adalah
        // framebuffer paling atas, sedangkan jalur FBO
        // membiarkan glReadPixels mengembalikan baris atas
        // sensor lebih dulu.
        private const val VERTEX_SHADER = """#version 300 es
uniform float uFlipY;
out vec2 vUv;
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2),
                  float(gl_VertexID & 2));
    vUv = vec2(p.x, mix(p.y, 1.0 - p.y, uFlipY));
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""

        private const val FRAGMENT_SHADER = """#version 300 es
// RAW_TEXTURE_DEFINE
precision highp float;
precision highp int;
#ifdef RAW_INTEGER
uniform highp usampler2D uRaw;
#else
uniform sampler2D uRaw;
#endif
uniform ivec2 uRawSize;
uniform ivec4 uCfa;
uniform float uBlack;
uniform float uInvRange;
uniform float uRawScale;
uniform vec4 uGains;
uniform vec3 uMatrixRow0;
uniform vec3 uMatrixRow1;
uniform vec3 uMatrixRow2;
uniform float uApplyLog;
uniform int uTransferCurve;
uniform ivec4 uCropRect;
uniform sampler3D uLut;
uniform float uApplyLut;
uniform float uLutSize;
in vec2 vUv;
out vec4 fragColor;

int channelAt(ivec2 p) {
    int idx = (p.x & 1) + (p.y & 1) * 2;
    if (idx == 0) return uCfa.x;
    if (idx == 1) return uCfa.y;
    if (idx == 2) return uCfa.z;
    return uCfa.w;
}

float gainAt(ivec2 p, int channel) {
    if (channel == 0) return uGains.x;
    if (channel == 2) return uGains.w;
    return (p.y & 1) == 0 ? uGains.y : uGains.z;
}

// Cermin satu langkah di tepi supaya paritas CFA tetangga
// tetap berlawanan dengan piksel tengah.
ivec2 mirror(ivec2 p) {
    ivec2 q = abs(p);
    if (q.x >= uRawSize.x) q.x = 2 * uRawSize.x - 2 - q.x;
    if (q.y >= uRawSize.y) q.y = 2 * uRawSize.y - 2 - q.y;
    return q;
}

// Satu tap: kode raw, normalisasi black/white, gain WB
// kanal tap itu sendiri.
float tap(ivec2 p) {
    ivec2 q = mirror(p);
#ifdef RAW_INTEGER
    float code = float(texelFetch(uRaw, q, 0).r);
#else
    float code = texelFetch(uRaw, q, 0).r * uRawScale;
#endif
    float v = clamp((code - uBlack) * uInvRange, 0.0, 1.0);
    return v * gainAt(q, channelAt(q));
}

// Kurva transfer Direct Log, cermin GLSL persis dari
// ColorPipeline.transfer (CPU, jalur file): konstanta dan
// cabang yang sama, hasil dipotong 0..1. Ordinal mengikuti
// enum LogTransferCurve. Sumber formula per kurva ada di
// docs/LOG_AUDIT.md. Jaga keduanya tetap sinkron.
float log10f(float x) { return log(x) / log(10.0); }

float pqEncode(float nits) {
    float xp = pow(clamp(nits / 10000.0, 0.0, 1.0),
        2610.0 / 16384.0);
    float c1 = 3424.0 / 4096.0;
    float c2 = 2413.0 / 4096.0 * 32.0;
    float c3 = 2392.0 / 4096.0 * 32.0;
    return pow((c1 + c2 * xp) / (1.0 + c3 * xp),
        2523.0 / 4096.0 * 128.0);
}

float transferOne(float x) {
    float y;
    if (uTransferCurve == 0) {
        // Cineon Log
        float blackOffset = pow(10.0, (95.0 - 685.0) / 300.0);
        float arg = x * (1.0 - blackOffset) + blackOffset;
        y = arg <= 0.0 ? 0.0
            : (685.0 + 300.0 * log10f(arg)) / 1023.0;
    } else if (uTransferCurve == 1) {
        // REC.2020 HLG HDR, skala referensi BT.2408
        float e = max(x * 0.26496255978640015, 0.0);
        y = e <= 1.0 / 12.0 ? sqrt(3.0 * e)
            : 0.17883277 * log(12.0 * e - 0.28466892)
                + 0.55991073;
    } else if (uTransferCurve == 2) {
        // ST2084 PQ HDR, x=1 adalah 203 cd/m2
        y = pqEncode(max(x, 0.0) * 203.0);
    } else if (uTransferCurve == 3) {
        // BT.709
        float v = max(x, 0.0);
        y = v < 0.018 ? 4.5 * v
            : 1.099 * pow(v, 0.45) - 0.099;
    } else if (uTransferCurve == 4) {
        // sRGB
        float v = max(x, 0.0);
        y = v <= 0.0031308 ? 12.92 * v
            : 1.055 * pow(v, 1.0 / 2.4) - 0.055;
    } else if (uTransferCurve == 5) {
        // Panasonic V-Log
        y = x < 0.01 ? 5.6 * x + 0.125
            : 0.241514 * log10f(x + 0.00873) + 0.598206;
    } else if (uTransferCurve == 6) {
        // DaVinci Intermediate
        y = x <= 0.00262409 ? 10.44426855 * x
            : (log2(x + 0.0075) + 7.0) * 0.07329248;
    } else if (uTransferCurve == 7) {
        // ACES CCT (ACEScct)
        y = x <= 0.0078125
            ? 10.5402377416545 * x + 0.0729055341958355
            : (log2(x) + 9.72) / 17.52;
    } else if (uTransferCurve == 8) {
        // Canon Log 3, koordinat Canon = refleksi / 0.9
        float v = x / 0.9;
        if (v < -0.014) {
            y = -0.36726845 * log10f(1.0 - 14.98325 * v)
                + 0.12783901;
        } else if (v <= 0.014) {
            y = 1.9754798 * v + 0.12512219;
        } else {
            y = 0.36726845 * log10f(1.0 + 14.98325 * v)
                + 0.12240537;
        }
    } else if (uTransferCurve == 9) {
        // Sony S-Log3
        y = x >= 0.01125
            ? (420.0 + 261.5 * log10f((x + 0.01) / 0.19))
                / 1023.0
            : (x * (171.2102946929 - 95.0) / 0.01125 + 95.0)
                / 1023.0;
    } else if (uTransferCurve == 10) {
        // Apple Log
        float r0 = -0.05641088;
        if (x <= r0) {
            y = 0.0;
        } else if (x < 0.01) {
            y = 47.28711236 * (x - r0) * (x - r0);
        } else {
            y = 0.08550479 * log2(x + 0.00964052)
                + 0.69336945;
        }
    } else if (uTransferCurve == 11) {
        // ARRI LogC3 EI 800
        y = x > 0.010591
            ? 0.247190 * log10f(5.555556 * x + 0.052272)
                + 0.385537
            : 5.367655 * x + 0.092809;
    } else if (uTransferCurve == 12) {
        // Samsung Log
        y = x < 0.01
            ? -0.20942 * log10f(0.016904 - x)
                - 0.245973605190997
            : 0.258984868 * log10f(x + 0.0003645)
                + 0.720504856;
    } else if (uTransferCurve == 13) {
        // Fujifilm F-Log
        y = x >= 0.00089
            ? 0.344676 * log10f(0.555556 * x + 0.009468)
                + 0.790453
            : 8.735631 * x + 0.092864;
    } else {
        // Linear
        y = x;
    }
    return clamp(y, 0.0, 1.0);
}

vec3 transferCurve(vec3 x) {
    return vec3(transferOne(x.r), transferOne(x.g),
        transferOne(x.b));
}

void main() {
    // Output maps onto the crop window (zoom / Rust EIS)
    // inside the full RAW frame; CFA parity below uses the
    // absolute sensor position, so it stays correct.
    vec2 rawPos = vec2(uCropRect.xy)
        + vUv * vec2(uCropRect.zw) - 0.5;
    ivec2 p = ivec2(floor(rawPos + 0.5));
    p = clamp(p, ivec2(0), uRawSize - 1);
    int channel = channelAt(p);
    float center = tap(p);
    float horiz = 0.5 * (tap(p + ivec2(1, 0))
        + tap(p - ivec2(1, 0)));
    float vert = 0.5 * (tap(p + ivec2(0, 1))
        + tap(p - ivec2(0, 1)));
    float crossAvg = 0.5 * (horiz + vert);
    float diagAvg = 0.25 * (tap(p + ivec2(1, 1))
        + tap(p + ivec2(-1, 1))
        + tap(p + ivec2(1, -1))
        + tap(p - ivec2(1, 1)));
    vec3 rgb;
    if (channel == 1) {
        // Hijau: R dan B ada di sumbu horizontal dan vertikal,
        // urutannya tergantung pola CFA.
        int horizChannel = channelAt(p + ivec2(1, 0));
        float r = horizChannel == 0 ? horiz : vert;
        float b = horizChannel == 0 ? vert : horiz;
        rgb = vec3(r, center, b);
    } else if (channel == 0) {
        rgb = vec3(center, crossAvg, diagAvg);
    } else {
        rgb = vec3(diagAvg, crossAvg, center);
    }
    vec3 corrected = vec3(
        dot(uMatrixRow0, rgb),
        dot(uMatrixRow1, rgb),
        dot(uMatrixRow2, rgb)
    );
    // applyLog: kurva terpilih, sama dengan jalur file,
    // hasil sudah dipotong 0..1 di transferOne. Tanpa log:
    // linear apa adanya ke fp16, headroom di atas 1.0 dan
    // nilai negatif gamut lebar tidak dibuang di sini;
    // pemotongan terjadi sekali di kurva/kuantisasi akhir.
    vec3 result = uApplyLog > 0.5
        ? transferCurve(corrected)
        : corrected;
    if (uApplyLut > 0.5) {
        // Preview-only normalization to Rec.709. The
        // recorded file never takes this branch.
        vec3 coord = (clamp(result, 0.0, 1.0)
            * (uLutSize - 1.0) + 0.5) / uLutSize;
        result = texture(uLut, coord).rgb;
    }
    fragColor = vec4(result, 1.0);
}
"""

        /** Konversi float ke bit half float IEEE 754. */
        private fun floatToHalfBits(value: Float): Short {
            val bits = java.lang.Float.floatToRawIntBits(value)
            val sign = (bits ushr 16) and 0x8000
            var exponent = ((bits ushr 23) and 0xFF) - 112
            var mantissa = bits and 0x7FFFFF
            if (exponent >= 31) {
                // Inf atau overflow menjadi inf half; NaN tetap NaN.
                return (sign or 0x7C00 or
                    if (mantissa != 0) 0x0200 else 0).toShort()
            }
            if (exponent <= 0) {
                if (exponent < -10) return sign.toShort()
                mantissa = mantissa or 0x800000
                val shift = 14 - exponent
                var halfMantissa = mantissa ushr shift
                // Round to nearest even.
                val remainder = mantissa and ((1 shl shift) - 1)
                val halfway = 1 shl (shift - 1)
                if (remainder > halfway ||
                    (remainder == halfway && (halfMantissa and 1) == 1)
                ) {
                    halfMantissa++
                }
                return (sign or halfMantissa).toShort()
            }
            // Round to nearest even pada mantissa 10 bit.
            var half = sign or (exponent shl 10) or (mantissa ushr 13)
            val remainder = mantissa and 0x1FFF
            if (remainder > 0x1000 ||
                (remainder == 0x1000 && (half and 1) == 1)
            ) {
                half++
            }
            return half.toShort()
        }
    }
}
