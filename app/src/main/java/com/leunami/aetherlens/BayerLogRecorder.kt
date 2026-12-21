package com.leunami.aetherlens

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * MotionCam-class Direct Log pipeline, clean-room:
 * RAW_SENSOR Bayer stream -> GLES3 demosaic (fp16) with WB
 * gains and the gamut matrix (1.3.12 restores the exact
 * 1.3.7 pipeline: gains from the timestamp-matched
 * CaptureResult as reported, unity gains when there is no
 * match or no gains, sensor RGB treated as BT.709, no HAL
 * CCM/DNG composition and no colour error status) -> chosen
 * transfer curve -> P010
 * -> HEVC Main10 hardware encoder -> MP4 with AAC audio.
 * The matrix stage runs once, in GLES, before the transfer
 * curve; the CPU P010 conversion applies only the
 * transfer curve and BT.2020 YCbCr to the corrected linear
 * RGB, never the matrix a second time.
 * The same GPU shader renders the preview surface, so
 * preview and file share the demosaic and gamut; the exact
 * transfer curve is applied in the P010 conversion and the
 * preview uses the shader LOG approximation, stated in the
 * status line, not hidden.
 *
 * Bounded queue with a Rust frame verdict: when GPU, CPU
 * conversion, or the encoder cannot keep up, frames are
 * dropped and counted, never queued without limit and
 * never reported as the requested frame rate.
 */
class BayerLogRecorder(
    private val characteristics: CameraCharacteristics,
    val rawSize: Size,
    private val outSize: Size,
    private val fps: Int,
    private val bitrateBps: Int,
    private val previewSurface: Surface?,
    private val gamut: LogGamut,
    private val transfer: LogTransferCurve,
    // Zoom / Rust EIS crop inside the full RAW frame,
    // read per frame so zoom animation and gyro
    // correction apply to the file and the preview.
    private val cropProvider: () -> BayerCropMath.Rect =
        { BayerCropMath.Rect(0, 0, rawSize.width, rawSize.height) },
    // Normalization LUT for the recording preview only;
    // the file stays clean LOG, never baked.
    private val previewLut: LutCube.Lut? = null,
    private val freeStorageMb: () -> Long,
    private val onStatus: (String) -> Unit,
    private val onLog: (String) -> Unit,
    private val onError: (String) -> Unit
) {
    private val reader: ImageReader = ImageReader.newInstance(
        rawSize.width, rawSize.height,
        ImageFormat.RAW_SENSOR, MAX_IMAGES
    )
    val surface: Surface get() = reader.surface

    private val queue = ArrayBlockingQueue<Image>(MAX_QUEUE)
    private val results = HashMap<Long, TotalCaptureResult>()
    private val resultsLock = Object()
    private val running = AtomicBoolean(false)
    private var processThread: Thread? = null
    private var drainThread: Thread? = null
    private var audioThread: Thread? = null

    val framesWritten = AtomicLong(0)
    val framesReceived = AtomicLong(0)
    val framesDropped = AtomicLong(0)
    @Volatile private var firstTsNs = 0L
    @Volatile private var lastTsNs = 0L
    @Volatile var outputProfileVerified = false
        private set
    private var lastCropWidth = -1
    private var lastCropHeight = -1

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    @Volatile private var muxerStarted = false
    private var hasAudio = false
    private val muxerLock = Object()
    private data class Pending(
        val track: Int, val data: ByteArray,
        val ptsUs: Long, val flags: Int
    )
    private val pending = ArrayDeque<Pending>()
    private var firstVideoPtsUs = -1L

    // Missing CFA is -1, never a guessed RGGB: guessing made
    // every frame throw in demosaic while the watchdog saw
    // frames arriving and let an empty file record.
    private val cfa: Int =
        characteristics.get(
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT
        ) ?: -1
    // onError fires at most once per recording; the caller
    // falls back (zero frames written) or finalizes the
    // partial file, and a second error must not re-enter it.
    private val errorNotified = AtomicBoolean(false)
    private val consecutiveFrameErrors =
        java.util.concurrent.atomic.AtomicInteger(0)

    private fun notifyError(message: String) {
        if (errorNotified.compareAndSet(false, true)) {
            onError(message)
        } else {
            onLog("Bayer error after first: $message")
        }
    }

    /** Count one failed frame; abort before the first
        written frame once the threshold proves this
        pipeline cannot produce a file. */
    private fun noteFrameError(reason: String) {
        val errors = consecutiveFrameErrors.incrementAndGet()
        if (BayerWatchdogMath.shouldAbortBeforeFirstFrame(
                framesWritten.get(), errors
            )
        ) {
            notifyError(
                "Bayer Direct Log frame processing failed " +
                    "$errors times with no frame written " +
                    "($reason); falling back instead of " +
                    "recording an empty file"
            )
        }
    }
    private val blackLevel: Float =
        characteristics.get(
            CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN
        )?.let { p ->
            (0..3).map { p.getOffsetForIndex(it % 2, it / 2) }
                .average().toFloat()
        } ?: 64f
    private val whiteLevel: Float =
        characteristics.get(
            CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL
        )?.toFloat() ?: 1023f

    fun onResult(result: TotalCaptureResult) {
        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
            ?: return
        synchronized(resultsLock) {
            results[ts] = result
            if (results.size > 64) {
                results.keys.minOrNull()?.let {
                    if (it != ts) results.remove(it)
                }
            }
        }
    }

    private fun main10EncoderName(): String? {
        for (info in MediaCodecList(
            MediaCodecList.REGULAR_CODECS
        ).codecInfos) {
            if (!info.isEncoder) continue
            if (MediaFormat.MIMETYPE_VIDEO_HEVC !in
                info.supportedTypes) continue
            val caps = try {
                info.getCapabilitiesForType(
                    MediaFormat.MIMETYPE_VIDEO_HEVC
                )
            } catch (e: Exception) { continue }
            val main10 = caps.profileLevels.any {
                it.profile == MediaCodecInfo.CodecProfileLevel
                    .HEVCProfileMain10
            }
            val p010 = MediaCodecInfo.CodecCapabilities
                .COLOR_FormatYUVP010 in caps.colorFormats
            if (main10 && p010) return info.name
        }
        return null
    }

    /** True when encoder+muxer are ready for the session. */
    @SuppressLint("MissingPermission")
    fun prepare(
        orientationDegrees: Int, withAudio: Boolean,
        pfd: ParcelFileDescriptor
    ): Boolean {
        if (!BayerWatchdogMath.cfaSupported(cfa)) {
            notifyError(
                "Bayer Direct Log unavailable: sensor CFA " +
                    "arrangement $cfa is not a Bayer mosaic " +
                    "(RGGB/GRBG/GBRG/BGGR)"
            )
            return false
        }
        val encoderName = main10EncoderName() ?: run {
            notifyError(
                "Bayer Direct Log unavailable: no HEVC Main10 " +
                    "encoder with P010 input on this device"
            )
            return false
        }
        return try {
            hasAudio = withAudio
            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_HEVC,
                outSize.width, outSize.height
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities
                        .COLOR_FormatYUVP010
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= 29) {
                    setInteger(
                        MediaFormat.KEY_PROFILE,
                        MediaCodecInfo.CodecProfileLevel
                            .HEVCProfileMain10
                    )
                }
                setInteger(
                    MediaFormat.KEY_COLOR_STANDARD,
                    MediaFormat.COLOR_STANDARD_BT2020
                )
                // Log curves have no standard transfer code.
                // LINEAR made the encoder/muxer write an HLG
                // tag, so galleries read log files as HDR
                // and ramped brightness on playback. SDR
                // video transfer keeps BT.2020 primaries
                // without claiming HDR; HLG/PQ presets keep
                // their real tags.
                setInteger(
                    MediaFormat.KEY_COLOR_TRANSFER,
                    if (transfer == LogTransferCurve.HLG)
                        MediaFormat.COLOR_TRANSFER_HLG
                    else if (transfer == LogTransferCurve.PQ)
                        MediaFormat.COLOR_TRANSFER_ST2084
                    else MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                )
                setInteger(
                    MediaFormat.KEY_COLOR_RANGE,
                    MediaFormat.COLOR_RANGE_LIMITED
                )
            }
            videoCodec = MediaCodec.createByCodecName(encoderName)
                .apply {
                    configure(
                        format, null, null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE
                    )
                }
            muxer = MediaMuxer(
                pfd.fileDescriptor,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            ).apply {
                if (orientationDegrees in listOf(0, 90, 180, 270)) {
                    setOrientationHint(orientationDegrees)
                }
            }
            if (withAudio) prepareAudio()
            onLog(
                "Bayer Direct Log encoder $encoderName Main10 P010 " +
                    "${outSize.width}x${outSize.height} $fps fps " +
                    "$bitrateBps bps requested gamut=" +
                    "${gamut.label} transfer=${transfer.label} " +
                    "raw=${rawSize.width}x${rawSize.height} " +
                    "cfa=$cfa black=$blackLevel white=$whiteLevel"
            )
            true
        } catch (e: Exception) {
            notifyError(
                "Bayer Direct Log encoder rejected P010 Main10: " +
                    "${e.message}"
            )
            releaseAll()
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun prepareAudio() {
        val sampleRate = 48_000
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC, sampleRate,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer, sampleRate)
        )
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2
        ).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(
                MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC
            )
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        audioCodec = MediaCodec.createEncoderByType(
            MediaFormat.MIMETYPE_AUDIO_AAC
        ).apply {
            configure(
                format, null, null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )
        }
    }

    fun start() {
        running.set(true)
        videoCodec?.start()
        drainThread = Thread({ drainVideo() }, "aether-bayer-drain")
            .apply { start() }
        if (hasAudio) {
            audioCodec?.start()
            audioRecord?.startRecording()
            audioThread = Thread(
                { pumpAudio() }, "aether-bayer-audio"
            ).apply { start() }
        }
        processThread = Thread(
            { processLoop() }, "aether-bayer-gpu"
        ).apply { start() }
        reader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireNextImage()
            } catch (e: Exception) { null }
                ?: return@setOnImageAvailableListener
            framesReceived.incrementAndGet()
            val frameBytes = rawSize.width.toLong() *
                rawSize.height.toLong() * 2L
            val verdict = RustCore.bayerFrameVerdict(
                queue.size, MAX_QUEUE, frameBytes,
                BUDGET_BYTES, freeStorageMb()
            )
            if (verdict != 0 || !queue.offer(image)) {
                framesDropped.incrementAndGet()
                image.close()
            }
        }, null)
        // Watchdogs: a configured RAW session that never
        // delivers a frame (HAL stream starvation), and one
        // whose frames all fail or stall before the encoder
        // (unsupported CFA, GPU null, encoder never accepts),
        // must both fail loudly while zero frames are
        // written so the caller falls back to the next
        // labelled pipeline instead of saving an empty file.
        Thread({
            val startedAt = System.currentTimeMillis()
            Thread.sleep(4000)
            if (running.get() && framesReceived.get() == 0L) {
                notifyError(
                    "Bayer Direct Log received no RAW " +
                        "frames from the HAL"
                )
                return@Thread
            }
            Thread.sleep(4000)
            val elapsed = System.currentTimeMillis() - startedAt
            if (running.get() &&
                BayerWatchdogMath.writtenWatchdogExpired(
                    framesWritten.get(), elapsed,
                    WRITTEN_WATCHDOG_MS
                )
            ) {
                notifyError(
                    "Bayer Direct Log wrote no frame in " +
                        "${WRITTEN_WATCHDOG_MS / 1000}s " +
                        "(received=${framesReceived.get()} " +
                        "dropped=${framesDropped.get()} " +
                        "frameErrors=" +
                        "${consecutiveFrameErrors.get()}); " +
                        "falling back instead of recording " +
                        "an empty file"
                )
            }
        }, "aether-bayer-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    private fun processLoop() {
        var gpuError: String? = null
        val gpu = BayerGpuProcessor(
            onError = { gpuError = it; onLog(it) }
        )
        val created = gpu.create(
            rawSize.width, rawSize.height,
            outSize.width, outSize.height
        )
        if (!created) {
            notifyError(
                "Bayer GPU demosaic unavailable on this " +
                    "device; Direct Log Bayer pipeline " +
                    "cannot run"
            )
            running.set(false)
            return
        }
        if (previewLut != null) {
            val ok = gpu.setPreviewLut(previewLut)
            onLog(
                "Bayer preview LUT " +
                    if (ok) "on (preview only, file clean LOG)"
                    else "unavailable, preview stays LOG"
            )
        }
        val gamutMatrix = ColorPipeline.gamutMatrix(gamut)
        try {
            while (running.get() || queue.isNotEmpty()) {
                val image = queue.poll(
                    100, java.util.concurrent.TimeUnit.MILLISECONDS
                ) ?: continue
                try {
                    if (processFrame(gpu, image, gamutMatrix)) {
                        consecutiveFrameErrors.set(0)
                    }
                } catch (e: Exception) {
                    framesDropped.incrementAndGet()
                    onLog("Bayer frame dropped: ${e.message}")
                    noteFrameError(e.message ?: "frame error")
                } finally {
                    image.close()
                }
            }
        } finally {
            gpu.release()
        }
    }

    /** True when the frame reached the encoder queue. */
    private fun processFrame(
        gpu: BayerGpuProcessor, image: Image,
        gamutMatrix: FloatArray
    ): Boolean {
        val ts = image.timestamp
        // Pair metadata by sensor timestamp, nearest within
        // half a frame interval; unmatched frames still record
        // with unity gains, exactly as in 1.3.7.
        var result: TotalCaptureResult? = null
        val deadline = System.currentTimeMillis() + 120
        while (result == null &&
            System.currentTimeMillis() < deadline) {
            synchronized(resultsLock) {
                val nearest = results.keys.minByOrNull {
                    kotlin.math.abs(it - ts)
                }
                if (nearest != null &&
                    RustCore.bayerMetadataMatch(
                        ts, nearest, 20_000_000L
                    ) == 0
                ) {
                    result = results.remove(nearest)
                }
            }
            if (result == null) Thread.sleep(2)
        }
        // Colour, exact 1.3.7 behaviour: WB gains from the
        // timestamp-matched CaptureResult as reported, with
        // no usability check; no match or no gains means
        // unity gains. The matrix is the gamut matrix
        // computed once in processLoop. No HAL CCM/DNG
        // composition, no reuse of earlier gains, and no
        // colour status or error in the UI.
        val gains = result?.get(
            CaptureResult.COLOR_CORRECTION_GAINS
        )?.let {
            floatArrayOf(
                it.red, it.greenEven, it.greenOdd, it.blue
            )
        } ?: floatArrayOf(1f, 1f, 1f, 1f)
        val plane = image.planes[0]
        val buffer = plane.buffer
        val crop = cropProvider()
        if (crop.width != lastCropWidth ||
            crop.height != lastCropHeight
        ) {
            lastCropWidth = crop.width
            lastCropHeight = crop.height
            onLog(
                "Bayer crop ${crop.width}x${crop.height} " +
                    "at ${crop.left},${crop.top} inside raw " +
                    "${rawSize.width}x${rawSize.height}"
            )
        }
        // Linear fp16 out of the GPU; transfer curve applied
        // exactly in the P010 conversion below.
        val half = gpu.process(
            buffer, plane.rowStride, cfa,
            blackLevel, whiteLevel, gains, gamutMatrix,
            applyLog = false,
            crop = crop
        ) ?: run {
            framesDropped.incrementAndGet()
            noteFrameError("GPU demosaic returned no frame")
            return false
        }
        previewSurface?.let { surface ->
            gpu.renderToPreview(
                surface, buffer, plane.rowStride, cfa,
                blackLevel, whiteLevel, gains, gamutMatrix,
                applyLog = true,
                transferCurve = transfer,
                crop = crop,
                applyPreviewLut = previewLut != null
            )
        }
        if (firstTsNs == 0L) firstTsNs = ts
        lastTsNs = ts
        val ptsUs = (ts - firstTsNs) / 1000L
        val p010 = halfRgbaToP010(half)
        if (!queueToEncoder(p010, ptsUs)) {
            framesDropped.incrementAndGet()
            noteFrameError("encoder did not accept the frame")
            return false
        }
        return true
    }

    /** Half-float RGBA linear -> P010 BT.2020 limited. */
    private fun halfRgbaToP010(half: ByteBuffer): ByteArray {
        val w = outSize.width; val h = outSize.height
        val layout = BayerPipelineMath.p010Layout(w, h)
        val out = ByteArray(layout.totalBytes.toInt())
        val src = half.duplicate().order(ByteOrder.nativeOrder())
        val yPlane = ByteBuffer.wrap(out, 0, layout.yPlaneBytes.toInt())
            .order(ByteOrder.LITTLE_ENDIAN)
        val uvPlane = ByteBuffer.wrap(
            out, layout.yPlaneBytes.toInt(), layout.uvPlaneBytes.toInt()
        ).order(ByteOrder.LITTLE_ENDIAN)
        // Chroma accumulators per 2x2 block.
        val cbAcc = DoubleArray((w / 2) * (h / 2))
        val crAcc = DoubleArray((w / 2) * (h / 2))
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = (y * w + x) * 8
                val r = halfToFloat(src.getShort(i))
                val g = halfToFloat(src.getShort(i + 2))
                val b = halfToFloat(src.getShort(i + 4))
                val er = ColorPipeline.transfer(transfer, r)
                val eg = ColorPipeline.transfer(transfer, g)
                val eb = ColorPipeline.transfer(transfer, b)
                val ycbcr = ColorPipeline.rgbToYcbcr2020(er, eg, eb)
                val yCode = (64 + ycbcr[0] * 876).toInt()
                    .coerceIn(64, 940)
                yPlane.putShort(
                    (y * layout.yStrideBytes + x * 2),
                    (yCode shl 6).toShort()
                )
                val ci = (y / 2) * (w / 2) + (x / 2)
                cbAcc[ci] += ycbcr[1] / 4.0
                crAcc[ci] += ycbcr[2] / 4.0
            }
        }
        for (cy in 0 until h / 2) {
            for (cx in 0 until w / 2) {
                val ci = cy * (w / 2) + cx
                val cb = (64 + cbAcc[ci] * 896).toInt()
                    .coerceIn(64, 960)
                val cr = (64 + crAcc[ci] * 896).toInt()
                    .coerceIn(64, 960)
                val off = cy * layout.uvStrideBytes + cx * 4
                uvPlane.putShort(off, (cb shl 6).toShort())
                uvPlane.putShort(off + 2, (cr shl 6).toShort())
            }
        }
        return out
    }

    private fun halfToFloat(h: Short): Double {
        val bits = h.toInt() and 0xFFFF
        val sign = (bits shr 15) and 1
        val exp = (bits shr 10) and 0x1F
        val frac = bits and 0x3FF
        val v = when {
            exp == 0 -> frac / 1024.0 * Math.pow(2.0, -14.0)
            exp == 31 -> if (frac == 0) 1.0 else 0.0
            else -> (1.0 + frac / 1024.0) *
                Math.pow(2.0, (exp - 15).toDouble())
        }
        return if (sign == 1) -v else v
    }

    private fun queueToEncoder(
        p010: ByteArray, ptsUs: Long
    ): Boolean {
        val codec = videoCodec ?: return false
        val index = codec.dequeueInputBuffer(50_000)
        if (index < 0) return false
        val input = codec.getInputBuffer(index) ?: return false
        if (input.capacity() < p010.size) {
            onLog(
                "P010 frame ${p010.size} exceeds encoder input " +
                    "capacity ${input.capacity()}"
            )
            codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
            return false
        }
        input.clear()
        input.put(p010)
        codec.queueInputBuffer(index, 0, p010.size, ptsUs, 0)
        return true
    }

    private fun maybeStartMuxer() {
        synchronized(muxerLock) {
            if (muxerStarted || videoTrack < 0) return
            if (hasAudio && audioTrack < 0) return
            muxer?.start()
            muxerStarted = true
            while (pending.isNotEmpty()) {
                val p = pending.removeFirst()
                writeSample(p.track, p.data, p.ptsUs, p.flags)
            }
        }
    }

    private fun writeSample(
        track: Int, data: ByteArray, ptsUs: Long, flags: Int
    ) {
        val info = MediaCodec.BufferInfo().apply {
            set(0, data.size, ptsUs.coerceAtLeast(0), flags)
        }
        try {
            muxer?.writeSampleData(
                track, ByteBuffer.wrap(data), info
            )
        } catch (e: Exception) {
            Log.w("AetherBayer", "mux write failed", e)
        }
    }

    private fun emit(
        track: Int, data: ByteArray, ptsUs: Long, flags: Int
    ) {
        synchronized(muxerLock) {
            if (!muxerStarted) {
                if (pending.size < 600) {
                    pending.addLast(
                        Pending(track, data, ptsUs, flags)
                    )
                }
                return
            }
            writeSample(track, data, ptsUs, flags)
        }
    }

    private fun drainVideo() {
        val codec = videoCodec ?: return
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get() || framesWritten.get() == 0L) {
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index ==
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val out = codec.outputFormat
                        val profile = if (out.containsKey(
                                MediaFormat.KEY_PROFILE
                            )) out.getInteger(
                                MediaFormat.KEY_PROFILE
                            ) else -1
                        onLog(
                            "Bayer Direct Log output profile=$profile"
                        )
                        if (profile != -1 && profile !=
                            MediaCodecInfo.CodecProfileLevel
                                .HEVCProfileMain10
                        ) {
                            notifyError(
                                "Encoder output is not HEVC " +
                                    "Main10; recording aborted " +
                                    "instead of faking 10-bit"
                            )
                            running.set(false)
                            break
                        }
                        outputProfileVerified = profile ==
                            MediaCodecInfo.CodecProfileLevel
                                .HEVCProfileMain10
                        synchronized(muxerLock) {
                            if (videoTrack < 0) {
                                videoTrack =
                                    muxer?.addTrack(out) ?: -1
                            }
                        }
                        maybeStartMuxer()
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 &&
                            info.flags and
                            MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            if (firstVideoPtsUs < 0) {
                                firstVideoPtsUs =
                                    info.presentationTimeUs
                            }
                            val data = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            buffer.get(data)
                            emit(
                                videoTrack, data,
                                info.presentationTimeUs -
                                    firstVideoPtsUs,
                                info.flags
                            )
                            framesWritten.incrementAndGet()
                        }
                        val eos = info.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(index, false)
                        if (eos) break
                    }
                    !running.get() -> break
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                notifyError("Bayer encoder error: ${e.message}")
            }
        }
    }

    private fun pumpAudio() {
        val record = audioRecord ?: return
        val codec = audioCodec ?: return
        val pcm = ByteArray(4096)
        var samplesWritten = 0L
        val info = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                val read = record.read(pcm, 0, pcm.size)
                if (read > 0) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        codec.getInputBuffer(inIndex)?.apply {
                            clear(); put(pcm, 0, read)
                        }
                        val ptsUs = samplesWritten * 1_000_000L /
                            (48_000L * 2L * 2L)
                        codec.queueInputBuffer(
                            inIndex, 0, read, ptsUs, 0
                        )
                        samplesWritten += read
                    }
                }
                var outIndex = codec.dequeueOutputBuffer(info, 0)
                while (outIndex >= 0 || outIndex ==
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (outIndex ==
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(muxerLock) {
                            if (audioTrack < 0) {
                                audioTrack = muxer?.addTrack(
                                    codec.outputFormat
                                ) ?: -1
                            }
                        }
                        maybeStartMuxer()
                    } else {
                        val buffer = codec.getOutputBuffer(outIndex)
                        if (buffer != null && info.size > 0 &&
                            info.flags and
                            MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            val data = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            buffer.get(data)
                            emit(
                                audioTrack, data,
                                info.presentationTimeUs, info.flags
                            )
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                    outIndex = codec.dequeueOutputBuffer(info, 0)
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                onLog("Bayer audio error: ${e.message}")
            }
        }
    }

    /** Stop, drain queue, finalize. True when a file exists. */
    fun stop(): Boolean {
        running.set(false)
        try {
            reader.setOnImageAvailableListener(null, null)
        } catch (e: Exception) { }
        // Let queued frames finish into the encoder.
        processThread?.join(4000)
        // Byte-buffer input: signalEndOfInputStream is only
        // for surface input and throws here, leaving the
        // encoder tail unflushed. Queue a real EOS buffer.
        try {
            val codec = videoCodec
            if (codec != null) {
                val index = codec.dequeueInputBuffer(500_000)
                if (index >= 0) {
                    codec.queueInputBuffer(
                        index, 0, 0,
                        if (lastTsNs > firstTsNs &&
                            firstTsNs > 0
                        ) (lastTsNs - firstTsNs) / 1000L
                        else 0L,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                }
            }
        } catch (e: Exception) { }
        drainThread?.join(3000)
        audioThread?.join(1000)
        try { audioRecord?.stop() } catch (e: Exception) { }
        var ok = framesWritten.get() > 0 && muxerStarted
        synchronized(muxerLock) {
            if (muxerStarted) {
                try { muxer?.stop() } catch (e: Exception) {
                    ok = false
                }
            } else ok = false
        }
        val seconds = if (lastTsNs > firstTsNs && firstTsNs > 0)
            (lastTsNs - firstTsNs) / 1e9 else 0.0
        val measuredFps = if (seconds > 0)
            framesWritten.get() / seconds else 0.0
        onLog(
            "Bayer Direct Log stopped: written=" +
                "${framesWritten.get()} dropped=" +
                "${framesDropped.get()} measuredFps=" +
                "%.2f".format(measuredFps) +
                " profileVerified=$outputProfileVerified"
        )
        releaseAll()
        try { reader.close() } catch (e: Exception) { }
        return ok
    }

    private fun releaseAll() {
        try { videoCodec?.stop() } catch (e: Exception) { }
        try { videoCodec?.release() } catch (e: Exception) { }
        videoCodec = null
        try { audioCodec?.stop() } catch (e: Exception) { }
        try { audioCodec?.release() } catch (e: Exception) { }
        audioCodec = null
        try { audioRecord?.release() } catch (e: Exception) { }
        audioRecord = null
        try { muxer?.release() } catch (e: Exception) { }
        muxer = null
    }

    companion object {
        private const val WRITTEN_WATCHDOG_MS = 8_000L
        private const val MAX_IMAGES = 8
        private const val MAX_QUEUE = 3
        private const val BUDGET_BYTES = 256L * 1024 * 1024
    }
}

