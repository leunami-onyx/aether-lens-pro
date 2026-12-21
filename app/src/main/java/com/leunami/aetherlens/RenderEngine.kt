package com.leunami.aetherlens

import android.content.ContentValues
import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES30
import android.os.Build
import android.provider.MediaStore
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-app render: recorded LOG file -> normalization LUT
 * for the chosen preset -> Rec.709 file. Default output
 * is HEVC Main10 10-bit Rec.709 (P010 end to end when the
 * source decodes as P010); the 8-bit option is H.264
 * NV12 Rec.709 for upload-ready files. Audio is copied
 * through untouched. The source LOG file is never
 * modified.
 */
class RenderEngine(
    private val context: Context,
    private val source: Uri,
    private val preset: LogPreset,
    private val tenBit: Boolean,
    private val onProgress: (Int) -> Unit,
    private val onStatus: (String) -> Unit
) {
    val cancelled = AtomicBoolean(false)

    private data class Pending(
        val track: Int, val data: ByteArray,
        val ptsUs: Long, val flags: Int
    )

    fun render(): String {
        val lut = LutCube.load(context, preset)
            ?: error("Normalization LUT for ${preset.label} unavailable")
        val extractor = MediaExtractor()
        extractor.setDataSource(context, source, null)
        var videoTrack = -1
        var audioTrack = -1
        var videoFormat: MediaFormat? = null
        var audioFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/") && videoTrack < 0) {
                videoTrack = i; videoFormat = f
            } else if (mime.startsWith("audio/") && audioTrack < 0) {
                audioTrack = i; audioFormat = f
            }
        }
        val vf = videoFormat ?: error("No video track in the selected file")
        extractor.selectTrack(videoTrack)
        val width = vf.getInteger(MediaFormat.KEY_WIDTH) / 2 * 2
        val height = vf.getInteger(MediaFormat.KEY_HEIGHT) / 2 * 2
        val fps = if (vf.containsKey(MediaFormat.KEY_FRAME_RATE))
            vf.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 120)
        else 30
        val durationUs = if (vf.containsKey(MediaFormat.KEY_DURATION))
            vf.getLong(MediaFormat.KEY_DURATION) else 0L
        val rotation = if (vf.containsKey(MediaFormat.KEY_ROTATION))
            vf.getInteger(MediaFormat.KEY_ROTATION) else 0
        val srcBitrate = if (vf.containsKey(MediaFormat.KEY_BIT_RATE))
            vf.getInteger(MediaFormat.KEY_BIT_RATE) else 0
        val bitrate = when {
            srcBitrate > 0 -> srcBitrate
            else -> (width.toLong() * height * fps / 8)
                .coerceIn(8_000_000L, 120_000_000L).toInt()
        }

        val name = "AETHER_RENDER_" + SimpleDateFormat(
            "yyyyMMdd_HHmmss", Locale.US
        ).format(Date()) + ".mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                RecordingPath.RELATIVE_PATH
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val outUri = context.contentResolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
        ) ?: error("MediaStore rejected the render file")
        var success = false
        try {
            val pfd = context.contentResolver
                .openFileDescriptor(outUri, "w")
                ?: error("Cannot open the render file")
            pfd.use { renderInto(
                extractor, vf, audioTrack, audioFormat,
                width, height, fps, durationUs, rotation,
                bitrate, lut, it.fileDescriptor
            ) }
            val done = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            context.contentResolver.update(outUri, done, null, null)
            success = true
            return name
        } finally {
            extractor.release()
            if (!success) {
                try {
                    context.contentResolver.delete(outUri, null, null)
                } catch (e: Exception) { }
            }
        }
    }

    private fun renderInto(
        extractor: MediaExtractor,
        vf: MediaFormat,
        audioTrack: Int,
        audioFormat: MediaFormat?,
        width: Int, height: Int, fps: Int,
        durationUs: Long, rotation: Int, bitrate: Int,
        lut: LutCube.Lut,
        fd: java.io.FileDescriptor
    ) {
        val mime = vf.getString(MediaFormat.KEY_MIME)!!
        val decoder = MediaCodec.createDecoderByType(mime)
        val decFormat = MediaFormat(vf)
        // Ask for P010 so a Main10 LOG source keeps its
        // 10 bits; decoders that cannot, fall back below
        // and the status line says so.
        decFormat.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
        )
        var p010Requested = true
        try {
            decoder.configure(decFormat, null, null, 0)
        } catch (e: Exception) {
            p010Requested = false
            // A failed configure can leave the codec in a
            // state that rejects the next configure; reset
            // returns it to the uninitialized state first.
            decoder.reset()
            val f2 = MediaFormat(vf)
            f2.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities
                    .COLOR_FormatYUV420Flexible
            )
            decoder.configure(f2, null, null, 0)
        }
        decoder.start()

        val encoder = createEncoder(width, height, fps, bitrate)
        encoder.start()
        val encInput = encoder.inputFormat
        // KEY_STRIDE is in bytes; pack() wants samples.
        val yStride = encoderStrideSamples(
            if (encInput.containsKey(MediaFormat.KEY_STRIDE))
                encInput.getInteger(MediaFormat.KEY_STRIDE)
            else null,
            width, tenBit
        )
        val sliceHeight =
            if (encInput.containsKey("slice-height"))
                encInput.getInteger("slice-height")
                    .coerceAtLeast(height)
            else height

        val muxer = MediaMuxer(
            fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        )
        if (rotation in listOf(0, 90, 180, 270)) {
            muxer.setOrientationHint(rotation)
        }
        var muxerStarted = false
        var outVideoTrack = -1
        var outAudioTrack = -1
        if (audioFormat != null) {
            outAudioTrack = muxer.addTrack(audioFormat)
        }
        val pending = ArrayDeque<Pending>()
        fun emit(track: Int, data: ByteArray, pts: Long, flags: Int) {
            if (track < 0) return
            if (!muxerStarted) {
                pending.addLast(Pending(track, data, pts, flags))
                return
            }
            val info = MediaCodec.BufferInfo().apply {
                set(0, data.size, pts.coerceAtLeast(0), flags)
            }
            muxer.writeSampleData(track, ByteBuffer.wrap(data), info)
        }
        fun maybeStartMuxer() {
            if (muxerStarted || outVideoTrack < 0) return
            muxer.start()
            muxerStarted = true
            while (pending.isNotEmpty()) {
                val p = pending.removeFirst()
                emit(p.track, p.data, p.ptsUs, p.flags)
            }
        }

        // Audio passthrough on its own extractor, written
        // in PTS order alongside the encoded video.
        val audioExtractor = if (audioTrack >= 0) {
            MediaExtractor().apply {
                setDataSource(context, source, null)
                selectTrack(audioTrack)
            }
        } else null
        val audioBuffer = ByteBuffer.allocate(1024 * 1024)
        var audioDone = audioExtractor == null
        fun pumpAudio(untilPtsUs: Long) {
            val ex = audioExtractor ?: return
            while (!audioDone) {
                val pts = ex.sampleTime
                if (pts < 0) { audioDone = true; break }
                if (pts > untilPtsUs) break
                audioBuffer.clear()
                val size = ex.readSampleData(audioBuffer, 0)
                if (size < 0) { audioDone = true; break }
                val data = ByteArray(size)
                audioBuffer.position(0)
                audioBuffer.get(data)
                val flags = if (
                    ex.sampleFlags and
                    MediaExtractor.SAMPLE_FLAG_SYNC != 0
                ) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                emit(outAudioTrack, data, pts, flags)
                if (!ex.advance()) audioDone = true
            }
        }

        val gpu = RenderGl(width, height, lut)
        var sourceTenBit: Boolean? = null
        var frames = 0L
        var inputDone = false
        var decoderDone = false
        var encoderDone = false
        var encoderEosPending = false
        val info = MediaCodec.BufferInfo()
        try {
            while (!encoderDone) {
                if (cancelled.get()) error("Render cancelled")
                if (!inputDone) {
                    val idx = decoder.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val buf = decoder.getInputBuffer(idx)!!
                        buf.clear()
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(
                                idx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(
                                idx, 0, size,
                                extractor.sampleTime, 0
                            )
                            extractor.advance()
                        }
                    }
                }
                if (!decoderDone) {
                    val idx = decoder.dequeueOutputBuffer(info, 10_000)
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = decoder.outputFormat
                            onStatus(
                                "Decoding ${width}x$height, " +
                                    "color-format=" +
                                    if (f.containsKey(
                                            MediaFormat.KEY_COLOR_FORMAT
                                        )
                                    ) f.getInteger(
                                        MediaFormat.KEY_COLOR_FORMAT
                                    ) else -1
                            )
                        }
                        idx >= 0 -> {
                            val eos = info.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            if (info.size > 0 || !eos) {
                                val image = decoder.getOutputImage(idx)
                                if (image != null) {
                                    if (sourceTenBit == null) {
                                        sourceTenBit =
                                            image.format == 54
                                        onStatus(
                                            if (sourceTenBit == true)
                                                "Source decoded as " +
                                                    "P010 10-bit"
                                            else
                                                "Source decoded as " +
                                                    "8-bit YUV" +
                                                    if (p010Requested)
                                                        " (decoder gave " +
                                                            "no P010)"
                                                    else ""
                                        )
                                    }
                                    val half = gpu.convert(image)
                                    image.close()
                                    val packed = pack(
                                        half, width, height,
                                        yStride, sliceHeight, tenBit
                                    )
                                    queueEncoder(
                                        encoder, packed,
                                        info.presentationTimeUs
                                    )
                                    frames++
                                    if (durationUs > 0) {
                                        onProgress(
                                            (info.presentationTimeUs *
                                                100 / durationUs)
                                                .toInt().coerceIn(0, 100)
                                        )
                                    }
                                }
                            }
                            decoder.releaseOutputBuffer(idx, false)
                            if (eos) {
                                decoderDone = true
                                encoderEosPending = true
                            }
                        }
                    }
                }
                if (encoderEosPending) {
                    val eIdx = encoder.dequeueInputBuffer(10_000)
                    if (eIdx >= 0) {
                        encoder.queueInputBuffer(
                            eIdx, 0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        encoderEosPending = false
                    }
                }
                // Drain encoder.
                var draining = true
                while (draining) {
                    val idx = encoder.dequeueOutputBuffer(info, 0)
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            outVideoTrack =
                                muxer.addTrack(encoder.outputFormat)
                            maybeStartMuxer()
                        }
                        idx >= 0 -> {
                            val eos = info.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            if (info.size > 0) {
                                val buf = encoder.getOutputBuffer(idx)!!
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                val data = ByteArray(info.size)
                                buf.get(data)
                                pumpAudio(info.presentationTimeUs)
                                emit(
                                    outVideoTrack, data,
                                    info.presentationTimeUs,
                                    info.flags and
                                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                                )
                            }
                            encoder.releaseOutputBuffer(idx, false)
                            if (eos) {
                                encoderDone = true
                                draining = false
                            }
                        }
                        else -> draining = false
                    }
                }
            }
            pumpAudio(Long.MAX_VALUE)
            if (frames == 0L) error("No frames decoded from the source")
            onProgress(100)
            onStatus(
                "Rendered $frames frames, " +
                    if (tenBit) "HEVC Main10 10-bit Rec.709"
                    else "H.264 8-bit Rec.709"
            )
        } finally {
            gpu.release()
            try { decoder.stop() } catch (e: Exception) { }
            decoder.release()
            try { encoder.stop() } catch (e: Exception) { }
            encoder.release()
            audioExtractor?.release()
            if (muxerStarted) {
                try { muxer.stop() } catch (e: Exception) { }
            }
            muxer.release()
        }
    }

    private fun createEncoder(
        width: Int, height: Int, fps: Int, bitrate: Int
    ): MediaCodec {
        if (tenBit) {
            var name: String? = null
            for (info in MediaCodecList(
                MediaCodecList.REGULAR_CODECS
            ).codecInfos) {
                if (!info.isEncoder) continue
                if (MediaFormat.MIMETYPE_VIDEO_HEVC !in
                    info.supportedTypes
                ) continue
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
                if (main10 && p010) { name = info.name; break }
            }
            val encoderName = name
                ?: error(
                    "No HEVC Main10 P010 encoder on this device; " +
                        "use the 8-bit output"
                )
            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_HEVC, width, height
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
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
                    MediaFormat.COLOR_STANDARD_BT709
                )
                setInteger(
                    MediaFormat.KEY_COLOR_TRANSFER,
                    MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                )
                setInteger(
                    MediaFormat.KEY_COLOR_RANGE,
                    MediaFormat.COLOR_RANGE_LIMITED
                )
            }
            return MediaCodec.createByCodecName(encoderName).apply {
                configure(
                    format, null, null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE
                )
            }
        }
        val format = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC, width, height
        ).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities
                    .COLOR_FormatYUV420SemiPlanar
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_COLOR_STANDARD,
                MediaFormat.COLOR_STANDARD_BT709
            )
            setInteger(
                MediaFormat.KEY_COLOR_TRANSFER,
                MediaFormat.COLOR_TRANSFER_SDR_VIDEO
            )
            setInteger(
                MediaFormat.KEY_COLOR_RANGE,
                MediaFormat.COLOR_RANGE_LIMITED
            )
        }
        return MediaCodec.createEncoderByType(
            MediaFormat.MIMETYPE_VIDEO_AVC
        ).apply {
            configure(
                format, null, null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )
        }
    }

    private fun queueEncoder(
        encoder: MediaCodec, data: ByteArray, ptsUs: Long
    ) {
        var idx = encoder.dequeueInputBuffer(50_000)
        var tries = 0
        while (idx < 0 && tries < 20) {
            if (cancelled.get()) error("Render cancelled")
            idx = encoder.dequeueInputBuffer(50_000)
            tries++
        }
        check(idx >= 0) { "Encoder did not accept a frame" }
        val buf = encoder.getInputBuffer(idx)
            ?: error("Encoder input buffer unavailable")
        check(buf.capacity() >= data.size) {
            "Encoder input ${buf.capacity()} < frame ${data.size}"
        }
        buf.clear()
        buf.put(data)
        encoder.queueInputBuffer(idx, 0, data.size, ptsUs, 0)
    }

    companion object {
    private val halfTable = FloatArray(65536) { bits ->
        val sign = (bits shr 15) and 1
        val exp = (bits shr 10) and 0x1F
        val frac = bits and 0x3FF
        val v = when {
            exp == 0 -> frac / 1024f * 0.00006103515625f
            exp == 31 -> if (frac == 0) 1f else 0f
            else -> (1f + frac / 1024f) *
                Math.pow(2.0, (exp - 15).toDouble()).toFloat()
        }
        if (sign == 1) -v else v
    }

    /**
     * Encoder KEY_STRIDE (bytes per row) -> stride in
     * samples per row, the unit pack() takes. P010 stores
     * each sample in 2 bytes, so a byte stride of
     * 2 * width is width samples; NV12 is 1 byte per
     * sample and passes through unchanged. Missing or
     * too-small strides fall back to width. Internal so
     * unit tests can pin the conversion.
     */
    internal fun encoderStrideSamples(
        strideBytes: Int?, width: Int, tenBit: Boolean
    ): Int {
        if (strideBytes == null) return width
        val samples = if (tenBit) (strideBytes + 1) / 2
            else strideBytes
        return samples.coerceAtLeast(width)
    }

    /**
     * Half RGB (Rec.709) -> P010 or NV12, BT.709 limited.
     * [yStride] is in samples per row for both paths
     * (pixels), never bytes: P010 writes 2 bytes per
     * sample, NV12 writes 1. Convert the encoder's byte
     * KEY_STRIDE with [encoderStrideSamples] first.
     * Internal so unit tests can pin the code values:
     * 10-bit chroma is centred on 512 (range 64..960),
     * 8-bit chroma on 128 (range 16..240).
     */
    internal fun pack(
        half: ByteBuffer, w: Int, h: Int,
        yStride: Int, sliceHeight: Int, tenBit: Boolean
    ): ByteArray {
        val src = half.duplicate().order(ByteOrder.nativeOrder())
            .asShortBuffer()
        if (tenBit) {
            val yBytes = yStride * sliceHeight * 2
            val uvStride = yStride
            val out = ByteArray(yBytes + uvStride * (sliceHeight / 2) * 2)
            val yBuf = ByteBuffer.wrap(out, 0, yBytes)
                .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val uvBuf = ByteBuffer.wrap(
                out, yBytes, out.size - yBytes
            ).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val cbAcc = FloatArray((w / 2) * (h / 2))
            val crAcc = FloatArray((w / 2) * (h / 2))
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val i = (y * w + x) * 4
                    val r = halfTable[src.get(i).toInt() and 0xFFFF]
                    val g = halfTable[src.get(i + 1).toInt() and 0xFFFF]
                    val b = halfTable[src.get(i + 2).toInt() and 0xFFFF]
                    val yy = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    val yCode = (64f + yy * 876f).toInt()
                        .coerceIn(64, 940)
                    yBuf.put(y * yStride + x, (yCode shl 6).toShort())
                    val ci = (y / 2) * (w / 2) + x / 2
                    cbAcc[ci] += (b - yy) / 1.8556f * 0.25f
                    crAcc[ci] += (r - yy) / 1.5748f * 0.25f
                }
            }
            for (cy in 0 until h / 2) {
                for (cx in 0 until w / 2) {
                    val ci = cy * (w / 2) + cx
                    val cb = (512f + cbAcc[ci] * 896f).toInt()
                        .coerceIn(64, 960)
                    val cr = (512f + crAcc[ci] * 896f).toInt()
                        .coerceIn(64, 960)
                    val off = cy * uvStride + cx * 2
                    uvBuf.put(off, (cb shl 6).toShort())
                    uvBuf.put(off + 1, (cr shl 6).toShort())
                }
            }
            return out
        }
        val yBytes = yStride * sliceHeight
        val out = ByteArray(yBytes + yStride * (sliceHeight / 2))
        val cbAcc = FloatArray((w / 2) * (h / 2))
        val crAcc = FloatArray((w / 2) * (h / 2))
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = (y * w + x) * 4
                val r = halfTable[src.get(i).toInt() and 0xFFFF]
                val g = halfTable[src.get(i + 1).toInt() and 0xFFFF]
                val b = halfTable[src.get(i + 2).toInt() and 0xFFFF]
                val yy = 0.2126f * r + 0.7152f * g + 0.0722f * b
                out[y * yStride + x] =
                    (16f + yy * 219f).toInt().coerceIn(16, 235).toByte()
                val ci = (y / 2) * (w / 2) + x / 2
                cbAcc[ci] += (b - yy) / 1.8556f * 0.25f
                crAcc[ci] += (r - yy) / 1.5748f * 0.25f
            }
        }
        for (cy in 0 until h / 2) {
            for (cx in 0 until w / 2) {
                val ci = cy * (w / 2) + cx
                val off = yBytes + cy * yStride + cx * 2
                out[off] = (128f + cbAcc[ci] * 224f).toInt()
                    .coerceIn(16, 240).toByte()
                out[off + 1] = (128f + crAcc[ci] * 224f).toInt()
                    .coerceIn(16, 240).toByte()
            }
        }
        return out
    }
    }

    /**
     * GLES: decoded YUV (BT.2020 limited LOG) -> RGB ->
     * normalization LUT -> Rec.709 half float readback.
     */
    private inner class RenderGl(
        private val w: Int,
        private val h: Int,
        lut: LutCube.Lut
    ) {
        private var display = EGL14.EGL_NO_DISPLAY
        private var eglContext = EGL14.EGL_NO_CONTEXT
        private var surface = EGL14.EGL_NO_SURFACE
        private var program = 0
        private var vao = 0
        private var yTex = 0
        private var uvTex = 0
        private var vTex = 0
        private var lutTex = 0
        private var fbo = 0
        private var outTex = 0
        private var locCrop = -1
        private var locCode = -1
        private var locPlanar = -1
        private var locLutSize = -1
        private var locOutSize = -1

        private val VERTEX = """#version 300 es
out vec2 vUv;
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2),
                  float(gl_VertexID & 2));
    vUv = p;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""
        private val FRAGMENT = """#version 300 es
precision highp float;
precision highp int;
uniform highp usampler2D uY;
uniform highp usampler2D uUv;
uniform highp usampler2D uV;
uniform sampler3D uLut;
uniform ivec2 uCrop;
uniform ivec2 uOutSize;
uniform vec4 uCode;
uniform float uPlanar;
uniform float uLutSize;
in vec2 vUv;
out vec4 fragColor;
void main() {
    ivec2 size = textureSize(uY, 0);
    ivec2 p = uCrop + ivec2(vUv * vec2(uOutSize));
    p = clamp(p, ivec2(0), size - 1);
    float yCode = float(texelFetch(uY, p, 0).r);
    ivec2 cp = p / 2;
    float cbCode;
    float crCode;
    if (uPlanar > 0.5) {
        cbCode = float(texelFetch(uUv, cp, 0).r);
        crCode = float(texelFetch(uV, cp, 0).r);
    } else {
        uvec2 uv = texelFetch(uUv, cp, 0).rg;
        cbCode = float(uv.r);
        crCode = float(uv.g);
    }
    float y = (yCode - uCode.x) / uCode.y;
    float cb = (cbCode - uCode.z) / uCode.w;
    float cr = (crCode - uCode.z) / uCode.w;
    // BT.2020 limited YCbCr to LOG RGB.
    vec3 rgb = vec3(
        y + 1.4746 * cr,
        y - 0.16455 * cb - 0.57135 * cr,
        y + 1.8814 * cb
    );
    vec3 coord = (clamp(rgb, 0.0, 1.0)
        * (uLutSize - 1.0) + 0.5) / uLutSize;
    fragColor = vec4(texture(uLut, coord).rgb, 1.0);
}
"""

        private val readback: ByteBuffer = ByteBuffer
            .allocateDirect(w * h * 8)
            .order(ByteOrder.nativeOrder())

        init {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(display != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay" }
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) {
                "eglInitialize"
            }
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, 0x0040,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(
                EGL14.eglChooseConfig(
                    display, attribs, 0, configs, 0, 1, count, 0
                ) && count[0] > 0
            ) { "eglChooseConfig" }
            eglContext = EGL14.eglCreateContext(
                display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3,
                    EGL14.EGL_NONE), 0
            )
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
            surface = EGL14.eglCreatePbufferSurface(
                display, configs[0],
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1,
                    EGL14.EGL_NONE), 0
            )
            check(
                EGL14.eglMakeCurrent(
                    display, surface, surface, eglContext
                )
            ) { "eglMakeCurrent" }
            program = buildProgram()
            locCrop = uniform("uCrop")
            locCode = uniform("uCode")
            locPlanar = uniform("uPlanar")
            locLutSize = uniform("uLutSize")
            locOutSize = uniform("uOutSize")
            GLES30.glUseProgram(program)
            GLES30.glUniform1i(uniform("uY"), 0)
            GLES30.glUniform1i(uniform("uUv"), 1)
            GLES30.glUniform1i(uniform("uV"), 2)
            GLES30.glUniform1i(uniform("uLut"), 3)
            GLES30.glUniform1f(locLutSize, lut.size.toFloat())
            val ids = IntArray(6)
            GLES30.glGenTextures(6, ids, 0)
            yTex = ids[0]; uvTex = ids[1]; vTex = ids[2]
            lutTex = ids[3]; outTex = ids[5]
            // LUT 3D texture.
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER,
                GLES30.GL_LINEAR
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER,
                GLES30.GL_LINEAR
            )
            for (wrap in intArrayOf(
                GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_TEXTURE_WRAP_T,
                GLES30.GL_TEXTURE_WRAP_R
            )) {
                GLES30.glTexParameteri(
                    GLES30.GL_TEXTURE_3D, wrap, GLES30.GL_CLAMP_TO_EDGE
                )
            }
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F,
                lut.size, lut.size, lut.size, 0,
                GLES30.GL_RGB, GLES30.GL_FLOAT,
                FloatBuffer.wrap(lut.rgb)
            )
            // Output FBO RGBA16F.
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex)
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER,
                GLES30.GL_NEAREST
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER,
                GLES30.GL_NEAREST
            )
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F,
                w, h, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, null
            )
            val fbos = IntArray(1)
            GLES30.glGenFramebuffers(1, fbos, 0)
            fbo = fbos[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, outTex, 0
            )
            check(
                GLES30.glCheckFramebufferStatus(
                    GLES30.GL_FRAMEBUFFER
                ) == GLES30.GL_FRAMEBUFFER_COMPLETE
            ) { "Render FBO incomplete (RGBA16F unsupported?)" }
            val vaos = IntArray(1)
            GLES30.glGenVertexArrays(1, vaos, 0)
            vao = vaos[0]
            checkGl("render GL setup")
        }

        private fun uniform(name: String): Int {
            val loc = GLES30.glGetUniformLocation(program, name)
            check(loc >= 0) { "uniform $name missing" }
            return loc
        }

        private fun checkGl(where: String) {
            val err = GLES30.glGetError()
            check(err == GLES30.GL_NO_ERROR) {
                "GL error 0x${err.toString(16)} at $where"
            }
        }

        private fun buildProgram(): Int {
            fun shader(type: Int, src: String): Int {
                val id = GLES30.glCreateShader(type)
                GLES30.glShaderSource(id, src)
                GLES30.glCompileShader(id)
                val st = IntArray(1)
                GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, st, 0)
                check(st[0] != 0) {
                    GLES30.glGetShaderInfoLog(id)
                }
                return id
            }
            val vs = shader(GLES30.GL_VERTEX_SHADER, VERTEX)
            val fs = shader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT)
            val id = GLES30.glCreateProgram()
            GLES30.glAttachShader(id, vs)
            GLES30.glAttachShader(id, fs)
            GLES30.glLinkProgram(id)
            val st = IntArray(1)
            GLES30.glGetProgramiv(id, GLES30.GL_LINK_STATUS, st, 0)
            check(st[0] != 0) { GLES30.glGetProgramInfoLog(id) }
            GLES30.glDeleteShader(vs)
            GLES30.glDeleteShader(fs)
            return id
        }

        fun convert(image: Image): ByteBuffer {
            val ten = image.format == 54
            val planes = image.planes
            check(planes.size >= 2) { "Decoder image has no UV plane" }
            val crop = image.cropRect
            // Y plane.
            uploadPlane(
                unit = 0, tex = yTex, plane = planes[0],
                texW = image.width, texH = image.height,
                channels = 1, ten = ten
            )
            val planar = planes[1].pixelStride == 1 &&
                planes.size >= 3
            uploadPlane(
                unit = 1, tex = uvTex, plane = planes[1],
                texW = if (planar) image.width / 2 else image.width / 2,
                texH = image.height / 2,
                channels = if (planar) 1 else 2, ten = ten
            )
            if (planar) {
                uploadPlane(
                    unit = 2, tex = vTex, plane = planes[2],
                    texW = image.width / 2,
                    texH = image.height / 2,
                    channels = 1, ten = ten
                )
            }
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glViewport(0, 0, w, h)
            GLES30.glUseProgram(program)
            GLES30.glBindVertexArray(vao)
            GLES30.glUniform2i(locCrop, crop.left, crop.top)
            GLES30.glUniform2i(locOutSize, w, h)
            // Code units: yBlack, yRange, cBlack, cRange.
            if (ten) {
                GLES30.glUniform4f(
                    locCode, 64f * 64f, 876f * 64f,
                    512f * 64f, 896f * 64f
                )
            } else {
                GLES30.glUniform4f(
                    locCode, 16f, 219f, 128f, 224f
                )
            }
            GLES30.glUniform1f(locPlanar, if (planar) 1f else 0f)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            checkGl("render draw")
            readback.clear()
            GLES30.glReadBuffer(GLES30.GL_COLOR_ATTACHMENT0)
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
            GLES30.glReadPixels(
                0, 0, w, h, GLES30.GL_RGBA,
                GLES30.GL_HALF_FLOAT, readback
            )
            checkGl("render readback")
            readback.position(0)
            return readback
        }

        private fun uploadPlane(
            unit: Int, tex: Int, plane: Image.Plane,
            texW: Int, texH: Int, channels: Int, ten: Boolean
        ) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER,
                GLES30.GL_NEAREST
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER,
                GLES30.GL_NEAREST
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S,
                GLES30.GL_CLAMP_TO_EDGE
            )
            GLES30.glTexParameteri(
                GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T,
                GLES30.GL_CLAMP_TO_EDGE
            )
            val bpp = if (ten) 2 else 1
            val rowTexels = plane.rowStride / (channels * bpp)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glPixelStorei(
                GLES30.GL_UNPACK_ROW_LENGTH, rowTexels
            )
            val internal = when {
                ten && channels == 2 -> GLES30.GL_RG16UI
                ten -> GLES30.GL_R16UI
                channels == 2 -> GLES30.GL_RG8UI
                else -> GLES30.GL_R8UI
            }
            val format = if (channels == 2) GLES30.GL_RG_INTEGER
                else GLES30.GL_RED_INTEGER
            val type = if (ten) GLES30.GL_UNSIGNED_SHORT
                else GLES30.GL_UNSIGNED_BYTE
            val buf = plane.buffer.duplicate()
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, internal,
                texW, texH, 0, format, type, buf
            )
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
            checkGl("render plane upload")
        }

        fun release() {
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(
                        display, surface, surface, eglContext
                    )
                    if (program != 0) GLES30.glDeleteProgram(program)
                    GLES30.glDeleteTextures(
                        4, intArrayOf(yTex, uvTex, vTex, lutTex), 0
                    )
                    GLES30.glDeleteTextures(1, intArrayOf(outTex), 0)
                    if (fbo != 0) {
                        GLES30.glDeleteFramebuffers(
                            1, intArrayOf(fbo), 0
                        )
                    }
                    EGL14.eglMakeCurrent(
                        display, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                    )
                    EGL14.eglDestroySurface(display, surface)
                    EGL14.eglDestroyContext(display, eglContext)
                    EGL14.eglTerminate(display)
                }
            } catch (e: Exception) { }
        }

    }
}
