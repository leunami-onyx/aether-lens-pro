package com.leunami.aetherlens

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * Jembatan GPU khusus rekaman LOG.
 *
 * Bukti perangkat: satu repeating request yang sama menargetkan
 * preview dan permukaan encoder MediaRecorder, kurva tonemap LOG
 * tampil flat di preview, tetapi file hasil normal. HAL vendor
 * menerapkan tonemap ke stream preview dan melewatkannya di stream
 * encoder. Jadi saat LOG merekam, kamera tidak lagi menargetkan
 * permukaan encoder langsung. Kamera menargetkan SurfaceTexture
 * (stream kelas preview, jalur yang terbukti menerima kurva flat),
 * lalu jembatan ini meneruskan frame yang sudah flat itu ke
 * permukaan encoder. Preview dan file menerima hasil tonemap yang
 * sama persis dari request yang sama.
 *
 * Rekaman tanpa LOG tidak memakai jembatan ini sama sekali.
 */
class LogEncoderBridge(
    private val outputSurface: Surface,
    // Ukuran stream kamera ke SurfaceTexture. Ini stream kelas
    // preview, jadi ukurannya dibatasi kelas preview HAL oleh
    // pemanggil, bukan ukuran encoder penuh: stream preview 4K
    // hampir selalu ditolak HAL walau encoder sanggup 4K.
    private val inputSize: Size,
    // Ukuran permukaan encoder, viewport GL. Bila lebih besar
    // dari input, GPU menaikkan skala frame flat ke ukuran file.
    private val outputSize: Size,
    private val onFirstFrame: () -> Unit,
    private val onError: (String) -> Unit,
    private val onGeometry: (String) -> Unit = {}
) {
    private val thread = HandlerThread("AetherLensLogBridge")
    private lateinit var handler: Handler

    @Volatile var inputSurface: Surface? = null
        private set
    @Volatile private var enabled = false
    private val released = AtomicBoolean(false)
    private val errorNoted = AtomicBoolean(false)
    // Satu draw menunggu saja. Tanpa ini, frame yang datang saat
    // eglSwapBuffers menunggu encoder menumpuk antrean handler,
    // lalu tiap antrean menggambar ulang tekstur yang sama dengan
    // timestamp yang sama ke encoder. PTS duplikat/mundur bisa
    // membuat muxer membuang frame atau file rusak, dan antrean
    // yang menumpuk menggeser sinkron audio.
    private val framePending = AtomicBoolean(false)
    private var lastForwardedTs = 0L
    private var firstInputTs = 0L
    private var outputBaseTs = 0L
    private var lastOutputTs = 0L
    val framesForwarded = AtomicLong(0)
    val framesSkipped = AtomicLong(0)

    private var eglDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface = EGL14.EGL_NO_SURFACE
    private var textureId = 0
    private var program = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val transformMatrix = FloatArray(16)
    private val correctedMatrix = FloatArray(16)
    private var geometryNoted = false
    private var firstFrameNoted = false

    private val quad: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD); position(0) }

    /** Buat EGL dan permukaan input. True bila siap dipakai sesi. */
    fun create(): Boolean {
        thread.start()
        handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        var ok = false
        handler.post {
            try {
                initGl()
                ok = inputSurface != null
            } catch (e: Exception) {
                onError("LOG bridge creation failed: ${e.message}")
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(3, TimeUnit.SECONDS) || !ok) {
            release()
            return false
        }
        return true
    }

    fun setEnabled(value: Boolean) {
        if (value && !enabled) {
            // Basis output adalah clock monotonic yang sama dengan
            // audio MediaRecorder. Timestamp SurfaceTexture bisa
            // berasal dari clock sensor HAL yang berbeda; meneruskan
            // nilai mentahnya membuat muxer melihat offset raksasa
            // dan durasi file menjadi mustahil. Selisih antarframe
            // dipertahankan, titik nolnya dipindah ke saat rekam.
            firstInputTs = 0L
            lastForwardedTs = 0L
            lastOutputTs = 0L
            outputBaseTs = SystemClock.uptimeMillis() * 1_000_000L
        }
        enabled = value
    }

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "EGL display unavailable" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            "eglInitialize failed"
        }
        val config = chooseConfig(recordable = true)
            ?: chooseConfig(recordable = false)
            ?: error("EGL configuration not found")
        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(
            eglDisplay, config, EGL14.EGL_NO_CONTEXT,
            contextAttribs, 0
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "EGL context failed" }
        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, config, outputSurface, surfaceAttribs, 0
        )
        check(eglSurface != EGL14.EGL_NO_SURFACE) {
            "Encoder EGL window surface failed"
        }
        check(
            EGL14.eglMakeCurrent(
                eglDisplay, eglSurface, eglSurface, eglContext
            )
        ) { "eglMakeCurrent failed" }
        EGL14.eglSwapInterval(eglDisplay, 0)

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )

        program = buildProgram()
        check(program != 0) { "LOG bridge shader program failed" }

        val st = SurfaceTexture(textureId)
        st.setDefaultBufferSize(inputSize.width, inputSize.height)
        st.setOnFrameAvailableListener({
            // Coalesce: updateTexImage selalu mengambil frame
            // terbaru, jadi frame antara yang terlewat saat GL
            // atau encoder sibuk memang dibuang, bukan diantrekan
            // jadi duplikat bertimestamp sama.
            if (framePending.compareAndSet(false, true)) {
                handler.post {
                    framePending.set(false)
                    drawFrame()
                }
            }
        }, handler)
        surfaceTexture = st
        inputSurface = Surface(st)
    }

    private fun chooseConfig(recordable: Boolean): android.opengl.EGLConfig? {
        val attribs = mutableListOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT
        )
        if (recordable) {
            // Wajib di sebagian perangkat supaya permukaan encoder
            // menerima frame GL dengan format yang benar.
            attribs += EGL_RECORDABLE_ANDROID
            attribs += 1
        }
        attribs += EGL14.EGL_NONE
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        val ok = EGL14.eglChooseConfig(
            eglDisplay, attribs.toIntArray(), 0,
            configs, 0, 1, count, 0
        )
        return if (ok && count[0] > 0) configs[0] else null
    }

    /** Gagal sekali saja: matikan aliran, laporkan satu kali. */
    private fun fail(message: String) {
        enabled = false
        if (errorNoted.compareAndSet(false, true)) onError(message)
    }

    /**
     * SurfaceTexture.getTransformMatrix memutar frame kamera ke
     * orientasi natural perangkat (portrait), persis yang dilakukan
     * TextureView untuk preview. Encoder di sini kanonis landscape
     * di sisi sensor dan orientasi file diatur hint MediaRecorder,
     * jadi memakai matrix itu apa adanya menggambar konten portrait
     * full ke viewport landscape: subjek stretch horizontal saat
     * rekam landscape dan stretch vertikal sesudah hint portrait.
     * Bukti screenshot perangkat: preview benar, file gepeng.
     *
     * Koreksinya menetralkan hanya komponen rotasi 90/270 degrees
     * dari matrix, di sekitar tengah UV. Flip, crop, dan skala
     * bawaan HAL tetap dipertahankan. Hasilnya frame sensor
     * landscape exact-aspect masuk encoder tanpa stretch, sama
     * seperti stream encoder langsung di mode Video normal.
     *
     * Tanda koreksi mengikuti sudut transform di koordinat
     * sampling UV, bukan dibalik. Bukti perangkat 1.0: tanda
     * terbalik memang menghilangkan gepeng, tetapi frame masuk
     * encoder terputar 180 degrees sehingga hasil kebalik kaki
     * di atas. Selisih +90 dan -90 tepat 180, jadi membalik tanda
     * ini memperbaiki orientasi tanpa mengubah aspek sama sekali.
     * Hint MediaRecorder tidak diubah: portrait dan kedua
     * landscape Video normal sudah memakai hint yang benar, dan
     * LOG harus menghasilkan frame encoder yang sama
     * orientasinya dengan stream langsung itu.
     */
    private fun correctedTransformMatrix(): FloatArray {
        // Matrix column-major: kolom pertama (m[0], m[1]).
        val angleDeg = Math.toDegrees(
            atan2(transformMatrix[1].toDouble(), transformMatrix[0].toDouble())
        )
        val quarterTurns = (angleDeg / 90.0).roundToInt()
        val snapped = quarterTurns * 90.0
        val isQuarterTurn = abs(angleDeg - snapped) < 20.0 &&
            abs(quarterTurns % 2) == 1
        if (!isQuarterTurn) {
            transformMatrix.copyInto(correctedMatrix)
            return correctedMatrix
        }
        val correction = FloatArray(16)
        Matrix.setIdentityM(correction, 0)
        Matrix.translateM(correction, 0, 0.5f, 0.5f, 0f)
        Matrix.rotateM(correction, 0, snapped.toFloat(), 0f, 0f, 1f)
        Matrix.translateM(correction, 0, -0.5f, -0.5f, 0f)
        Matrix.multiplyMM(
            correctedMatrix, 0, transformMatrix, 0, correction, 0
        )
        return correctedMatrix
    }

    private fun drawFrame() {
        val st = surfaceTexture ?: return
        if (released.get()) return
        try {
            st.updateTexImage()
            if (!enabled) return
            val ts = st.timestamp
            if (ts > 0L && ts <= lastForwardedTs) {
                framesSkipped.incrementAndGet()
                return
            }
            if (firstInputTs == 0L) {
                firstInputTs = if (ts > 0L) ts else SystemClock.uptimeMillis() * 1_000_000L
                if (outputBaseTs == 0L) outputBaseTs = firstInputTs
            }
            val inputTs = if (ts > 0L) ts else firstInputTs +
                (SystemClock.uptimeMillis() * 1_000_000L - outputBaseTs)
            var outputTs = outputBaseTs + (inputTs - firstInputTs).coerceAtLeast(0L)
            if (outputTs <= lastOutputTs) outputTs = lastOutputTs + 1L
            st.getTransformMatrix(transformMatrix)
            val samplingMatrix = correctedTransformMatrix()
            // Viewport mengikuti ukuran EGL surface aktual, bukan
            // asumsi outputSize, dan selalu menjaga aspek encoder:
            // bila surface aktual berbeda aspek, frame dimuat utuh
            // di tengah (letterbox), tidak pernah ditarik stretch.
            val actualW = IntArray(1)
            val actualH = IntArray(1)
            EGL14.eglQuerySurface(
                eglDisplay, eglSurface, EGL14.EGL_WIDTH, actualW, 0
            )
            EGL14.eglQuerySurface(
                eglDisplay, eglSurface, EGL14.EGL_HEIGHT, actualH, 0
            )
            val surfaceW = actualW[0].takeIf { it > 0 } ?: outputSize.width
            val surfaceH = actualH[0].takeIf { it > 0 } ?: outputSize.height
            val scale = minOf(
                surfaceW.toDouble() / outputSize.width,
                surfaceH.toDouble() / outputSize.height
            )
            val viewportW = (outputSize.width * scale).roundToInt()
                .coerceAtLeast(2)
            val viewportH = (outputSize.height * scale).roundToInt()
                .coerceAtLeast(2)
            GLES20.glViewport(
                (surfaceW - viewportW) / 2,
                (surfaceH - viewportH) / 2,
                viewportW,
                viewportH
            )
            if (!geometryNoted) {
                geometryNoted = true
                val angleDeg = Math.toDegrees(
                    atan2(
                        transformMatrix[1].toDouble(),
                        transformMatrix[0].toDouble()
                    )
                )
                onGeometry(
                    "LOG bridge geometry: input=" +
                        "${inputSize.width}x${inputSize.height} " +
                        "encoder=${outputSize.width}x${outputSize.height} " +
                        "eglSurface=${surfaceW}x$surfaceH " +
                        "viewport=${viewportW}x$viewportH " +
                        "transformRotation=%.1f degrees".format(angleDeg) +
                        " uvCorrection=${(angleDeg / 90.0).roundToInt() * 90} " +
                        "degrees, natural rotation neutralized so the " +
                        "file is neither stretched nor flipped"
                )
            }
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
            val texLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
            val matLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
            val samplerLoc = GLES20.glGetUniformLocation(program, "uTexture")
            quad.position(0)
            GLES20.glVertexAttribPointer(
                posLoc, 2, GLES20.GL_FLOAT, false, 16, quad
            )
            GLES20.glEnableVertexAttribArray(posLoc)
            quad.position(2)
            GLES20.glVertexAttribPointer(
                texLoc, 2, GLES20.GL_FLOAT, false, 16, quad
            )
            GLES20.glEnableVertexAttribArray(texLoc)
            GLES20.glUniformMatrix4fv(matLoc, 1, false, samplingMatrix, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId
            )
            GLES20.glUniform1i(samplerLoc, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(posLoc)
            GLES20.glDisableVertexAttribArray(texLoc)
            EGLExt.eglPresentationTimeANDROID(
                eglDisplay, eglSurface, outputTs
            )
            if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                fail(
                    "LOG bridge failed to send a frame to the encoder " +
                        "(eglSwapBuffers)"
                )
                return
            }
            if (ts > 0L) lastForwardedTs = ts
            lastOutputTs = outputTs
            framesForwarded.incrementAndGet()
            if (!firstFrameNoted) {
                firstFrameNoted = true
                onFirstFrame()
            }
        } catch (e: Exception) {
            fail("LOG bridge failed to draw a frame: ${e.message}")
        }
    }

    private fun buildProgram(): Int {
        fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, source)
            GLES20.glCompileShader(id)
            val status = IntArray(1)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                GLES20.glDeleteShader(id)
                return 0
            }
            return id
        }
        val vertex = shader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        if (vertex == 0 || fragment == 0) return 0
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, vertex)
        GLES20.glAttachShader(id, fragment)
        GLES20.glLinkProgram(id)
        val status = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        if (status[0] == 0) {
            GLES20.glDeleteProgram(id)
            return 0
        }
        return id
    }

    private fun cleanupGl() {
        try {
            surfaceTexture?.setOnFrameAvailableListener(null)
            inputSurface?.release()
            inputSurface = null
            surfaceTexture?.release()
            surfaceTexture = null
            if (program != 0) GLES20.glDeleteProgram(program)
            program = 0
            if (textureId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
                textureId = 0
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    eglSurface = EGL14.EGL_NO_SURFACE
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
                EGL14.eglTerminate(eglDisplay)
                eglDisplay = EGL14.EGL_NO_DISPLAY
            }
        } catch (e: Exception) {
        }
    }

    /**
     * Lepas semua sumber daya. Aman dipanggil berkali-kali dan
     * dari thread mana pun, termasuk thread jembatan sendiri
     * (jalur error), tanpa menunggu latch yang tidak akan pernah
     * terpenuhi karena antreannya sendiri yang ditunggu.
     */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        enabled = false
        if (!::handler.isInitialized) {
            try { thread.quitSafely() } catch (e: Exception) { }
            return
        }
        if (Thread.currentThread() === thread) {
            cleanupGl()
            thread.quitSafely()
            return
        }
        val latch = CountDownLatch(1)
        handler.post {
            try {
                cleanupGl()
            } finally {
                latch.countDown()
            }
        }
        latch.await(2, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        // Posisi x,y lalu koordinat tekstur u,v per titik.
        private val QUAD = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f
        )
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """
        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}
