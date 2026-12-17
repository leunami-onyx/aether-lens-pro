package com.leunami.aetherlens

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 10-bit LOG recorder: own MediaCodec pipeline, not
 * MediaRecorder (which cannot request an HEVC Main10 profile).
 * The camera writes an HLG10 dynamic-range stream directly
 * into the encoder surface; the encoder is chosen by name from
 * encoders that declare HEVCProfileMain10, configured BT.2020
 * HLG limited range, and the output format profile is verified
 * when the codec reports it. If the output is not Main10 the
 * recording is aborted honestly instead of shipping an 8-bit
 * file labelled 10-bit. Audio is AAC from AudioRecord, muxed
 * with MediaMuxer into the same MP4.
 */
class TenBitRecorder(
    private val onError: (String) -> Unit,
    private val onLog: (String) -> Unit
) {
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    @Volatile private var muxerStarted = false
    private val running = AtomicBoolean(false)
    private var videoThread: Thread? = null
    private var audioThread: Thread? = null
    private var hasAudio = false
    private var firstVideoPtsUs = -1L
    @Volatile var outputProfileVerified: Boolean = false
        private set
    @Volatile var framesWritten: Long = 0
        private set

    private data class Pending(
        val track: Int, val data: ByteArray,
        val ptsUs: Long, val flags: Int
    )
    private val pending = ArrayDeque<Pending>()
    private val muxerLock = Object()

    /** Encoder that declares HEVC Main10, by name, or null. */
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
            if (caps.profileLevels.any {
                    it.profile == MediaCodecInfo
                        .CodecProfileLevel.HEVCProfileMain10
                }) return info.name
        }
        return null
    }

    /**
     * Configure encoder + muxer. Returns the encoder input
     * surface for the camera session, or null with onError
     * already reported. Nothing is labelled 10-bit unless the
     * Main10 encoder accepted this exact configuration.
     */
    @SuppressLint("MissingPermission")
    fun prepare(
        width: Int, height: Int, fps: Int, bitrateBps: Int,
        orientationDegrees: Int, withAudio: Boolean,
        pfd: ParcelFileDescriptor
    ): Surface? {
        val encoderName = main10EncoderName() ?: run {
            onError(
                "LOG 10-bit unavailable: no HEVC Main10 " +
                    "encoder on this device"
            )
            return null
        }
        return try {
            hasAudio = withAudio
            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_HEVC, width, height
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities
                        .COLOR_FormatSurface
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
                // BT.2020 primaries, HLG transfer, limited range:
                // the colour description of the HLG10 stream the
                // HAL delivers into this surface.
                setInteger(
                    MediaFormat.KEY_COLOR_STANDARD,
                    MediaFormat.COLOR_STANDARD_BT2020
                )
                setInteger(
                    MediaFormat.KEY_COLOR_TRANSFER,
                    MediaFormat.COLOR_TRANSFER_HLG
                )
                setInteger(
                    MediaFormat.KEY_COLOR_RANGE,
                    MediaFormat.COLOR_RANGE_LIMITED
                )
                if (Build.VERSION.SDK_INT >= 30) {
                    setInteger(MediaFormat.KEY_LATENCY, 1)
                }
            }
            val codec = MediaCodec.createByCodecName(encoderName)
            codec.configure(
                format, null, null,
                MediaCodec.CONFIGURE_FLAG_ENCODE
            )
            val surface = codec.createInputSurface()
            videoCodec = codec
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
                "LOG 10-bit encoder $encoderName Main10 " +
                    "${width}x$height $fps fps " +
                    "${bitrateBps / 1_000_000} Mbps BT.2020 HLG"
            )
            surface
        } catch (e: Exception) {
            onError(
                "LOG 10-bit encoder rejected the configuration: " +
                    "${e.message}. Direct Log stays 8-bit"
            )
            releaseAll()
            null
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
        videoThread = Thread({ drainVideo() }, "aether-10bit-video")
            .apply { start() }
        if (hasAudio) {
            audioCodec?.start()
            audioRecord?.startRecording()
            audioThread = Thread(
                { pumpAudio() }, "aether-10bit-audio"
            ).apply { start() }
        }
        Thread({
            Thread.sleep(4000)
            if (running.get() && framesWritten == 0L) {
                onError(
                    "LOG 10-bit encoder received no " +
                        "frames from the HAL"
                )
            }
        }, "aether-10bit-watchdog").apply {
            isDaemon = true
            start()
        }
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
        val buffer = ByteBuffer.wrap(data)
        val info = MediaCodec.BufferInfo().apply {
            set(0, data.size, ptsUs.coerceAtLeast(0), flags)
        }
        try {
            muxer?.writeSampleData(track, buffer, info)
        } catch (e: Exception) {
            Log.w("AetherTenBit", "mux write failed", e)
        }
    }

    private fun emit(
        track: Int, data: ByteArray, ptsUs: Long, flags: Int
    ) {
        synchronized(muxerLock) {
            if (!muxerStarted) {
                if (pending.size < 600) {
                    pending.addLast(Pending(track, data, ptsUs, flags))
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
            while (running.get()) {
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val out = codec.outputFormat
                        val profile = if (out.containsKey(
                                MediaFormat.KEY_PROFILE
                            )) out.getInteger(MediaFormat.KEY_PROFILE)
                            else -1
                        onLog(
                            "LOG 10-bit output format: $out " +
                                "profile=$profile"
                        )
                        if (profile != -1 && profile !=
                            MediaCodecInfo.CodecProfileLevel
                                .HEVCProfileMain10
                        ) {
                            onError(
                                "Encoder output is not HEVC " +
                                    "Main10 (profile $profile); " +
                                    "10-bit recording aborted " +
                                    "instead of faking it"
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
                                firstVideoPtsUs = info.presentationTimeUs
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
                            framesWritten++
                        }
                        val eos = info.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(index, false)
                        if (eos) break
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                onError("LOG 10-bit encoder error: ${e.message}")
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
                        val input = codec.getInputBuffer(inIndex)
                        input?.clear()
                        input?.put(pcm, 0, read)
                        val ptsUs = samplesWritten * 1_000_000L /
                            (48_000L * 2L * 2L)
                        codec.queueInputBuffer(
                            inIndex, 0, read, ptsUs, 0
                        )
                        samplesWritten += read
                    }
                }
                var outIndex = codec.dequeueOutputBuffer(info, 0)
                while (outIndex >= 0 ||
                    outIndex ==
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                ) {
                    if (outIndex ==
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                    ) {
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
                onLog("LOG 10-bit audio error: ${e.message}")
            }
        }
    }

    /** Stop, drain, finalize. True when a file was written. */
    fun stop(): Boolean {
        var ok = framesWritten > 0 && muxerStarted
        try {
            videoCodec?.signalEndOfInputStream()
        } catch (e: Exception) { }
        // Give the drain thread a moment to flush EOS frames,
        // then stop the loops.
        videoThread?.join(1500)
        running.set(false)
        videoThread?.join(1000)
        audioThread?.join(1000)
        try { audioRecord?.stop() } catch (e: Exception) { }
        synchronized(muxerLock) {
            if (muxerStarted) {
                try { muxer?.stop() } catch (e: Exception) {
                    ok = false
                }
            } else {
                ok = false
            }
        }
        releaseAll()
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
}
