package com.leunami.aetherlens

import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * RAW video: a real RAW_SENSOR stream written as a DNG
 * sequence (frame_000001.dng ...) plus a manifest, the open
 * interchange form of RAW video. No container is invented and
 * no JPEG is renamed: every frame is the sensor readout the
 * HAL delivered, written with DngCreator and the capture
 * result of that same frame (paired by sensor timestamp).
 *
 * The writer queue is bounded. When storage cannot keep up,
 * frames are dropped by the Rust queue verdict and counted;
 * the final status reports written/dropped and the measured
 * frame rate, never the requested one.
 */
class RawVideoRecorder(
    private val context: Context,
    private val characteristics: CameraCharacteristics,
    val size: Size,
    private val orientationExif: Int,
    private val freeStorageMb: () -> Long,
    private val onStatus: (String) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val reader: ImageReader = ImageReader.newInstance(
        size.width, size.height, ImageFormat.RAW_SENSOR, MAX_IMAGES
    )
    val surface get() = reader.surface

    private data class Job(val image: Image, val queuedAtMs: Long)
    private val queue = ArrayBlockingQueue<Job>(MAX_QUEUE)
    private val results = HashMap<Long, TotalCaptureResult>()
    private val resultsLock = Object()
    private val running = AtomicBoolean(false)
    private var writerThread: HandlerThread? = null
    private var writerHandler: Handler? = null

    val framesWritten = AtomicLong(0)
    val framesDropped = AtomicLong(0)
    @Volatile private var firstTimestampNs = 0L
    @Volatile private var lastTimestampNs = 0L
    private val manifestLines = mutableListOf<String>()

    private val stamp = SimpleDateFormat(
        "yyyyMMdd_HHmmss", Locale.US
    ).format(Date())
    val folderName = "RAW_$stamp"
    private var legacyDir: File? = null

    /** Capture results arrive on the camera thread. */
    fun onResult(result: TotalCaptureResult) {
        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        synchronized(resultsLock) {
            results[ts] = result
            // Bound the pairing map; stale results are useless.
            if (results.size > 64) {
                val oldest = results.keys.minOrNull()
                if (oldest != null && oldest != ts) {
                    results.remove(oldest)
                }
            }
        }
    }

    fun start() {
        running.set(true)
        writerThread = HandlerThread("aether-raw-writer").apply {
            start()
        }
        writerHandler = Handler(writerThread!!.looper)
        reader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireNextImage()
            } catch (e: Exception) {
                null
            } ?: return@setOnImageAvailableListener
            val verdict = RustCore.rawQueueVerdict(
                queue.size, MAX_QUEUE, freeStorageMb()
            )
            if (verdict != 0 || !queue.offer(
                    Job(image, System.currentTimeMillis())
                )
            ) {
                framesDropped.incrementAndGet()
                image.close()
                return@setOnImageAvailableListener
            }
            writerHandler?.post { drainOne() }
        }, writerHandler)
        onLog(
            "RAW video stream ${size.width}x${size.height} " +
                "RAW_SENSOR to Movies/Aether/$folderName, " +
                "about ${"%.0f".format(
                    RawVideoMath.rawMegabytesPerSecond(
                        size.width, size.height, 30.0
                    )
                )} MB/s at 30 fps before DNG overhead"
        )
    }

    private fun drainOne() {
        val job = queue.poll() ?: return
        val image = job.image
        try {
            val ts = image.timestamp
            // Wait briefly for the paired capture result; DNG
            // metadata without it would be guesswork.
            var result: TotalCaptureResult? = null
            val deadline = System.currentTimeMillis() + 500
            while (System.currentTimeMillis() < deadline) {
                synchronized(resultsLock) {
                    result = results.remove(ts)
                }
                if (result != null) break
                Thread.sleep(5)
            }
            if (result == null) {
                framesDropped.incrementAndGet()
                onLog(
                    "RAW frame dropped: no capture result " +
                        "paired with timestamp $ts"
                )
                return
            }
            if (firstTimestampNs == 0L) firstTimestampNs = ts
            lastTimestampNs = ts
            val index = (framesWritten.get() + 1).toInt()
            val name = RawVideoMath.frameFileName(index)
            val written = writeDng(image, result!!, name)
            if (written) {
                framesWritten.incrementAndGet()
                val iso = result!!.get(
                    CaptureResult.SENSOR_SENSITIVITY
                )
                val exposure = result!!.get(
                    CaptureResult.SENSOR_EXPOSURE_TIME
                )
                synchronized(manifestLines) {
                    manifestLines.add(
                        "$name timestampNs=$ts iso=$iso " +
                            "exposureNs=$exposure"
                    )
                }
            } else {
                framesDropped.incrementAndGet()
            }
        } catch (e: Exception) {
            framesDropped.incrementAndGet()
            onLog("RAW frame write failed: ${e.message}")
        } finally {
            image.close()
            if (queue.isNotEmpty()) {
                writerHandler?.post { drainOne() }
            }
        }
    }

    private fun writeDng(
        image: Image, result: TotalCaptureResult, name: String
    ): Boolean {
        val creator = DngCreator(characteristics, result).apply {
            setOrientation(orientationExif)
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(
                        MediaStore.MediaColumns.MIME_TYPE,
                        "image/x-adobe-dng"
                    )
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        "Movies/Aether/$folderName"
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(
                    MediaStore.Files.getContentUri("external"),
                    values
                ) ?: return false
                val out = context.contentResolver
                    .openOutputStream(uri) ?: return false
                out.use { creator.writeImage(it, image) }
                val done = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, done, null, null)
                true
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_MOVIES
                    ), "Aether/$folderName"
                )
                if (!dir.exists()) dir.mkdirs()
                legacyDir = dir
                File(dir, name).outputStream().use {
                    creator.writeImage(it, image)
                }
                true
            }
        } catch (e: Exception) {
            onLog("DNG write failed for $name: ${e.message}")
            false
        } finally {
            creator.close()
        }
    }

    /** Measured frames per second from sensor timestamps. */
    fun measuredFps(): Double {
        val frames = framesWritten.get()
        if (frames < 2 || lastTimestampNs <= firstTimestampNs) {
            return 0.0
        }
        val seconds =
            (lastTimestampNs - firstTimestampNs) / 1_000_000_000.0
        return (frames - 1) / seconds
    }

    /**
     * Stop acquiring, drain the bounded queue, write the
     * manifest, and report written/dropped/measured fps.
     * Returns the first frame URI when known, for the gallery
     * thumbnail; the sequence itself lives in the folder.
     */
    fun stop(): Boolean {
        running.set(false)
        try {
            reader.setOnImageAvailableListener(null, null)
        } catch (e: Exception) { }
        // Drain what is already queued, bounded by time so stop
        // never hangs the UI thread that calls it via handler.
        val deadline = System.currentTimeMillis() + 10_000
        while (queue.isNotEmpty() &&
            System.currentTimeMillis() < deadline
        ) {
            drainOne()
        }
        var leftover = queue.poll()
        while (leftover != null) {
            framesDropped.incrementAndGet()
            leftover.image.close()
            leftover = queue.poll()
        }
        writeManifest()
        try { reader.close() } catch (e: Exception) { }
        writerThread?.quitSafely()
        val written = framesWritten.get()
        val dropped = framesDropped.get()
        onStatus(
            "RAW video saved: $written DNG frames" +
                (if (dropped > 0) ", $dropped dropped" else "") +
                " at measured ${"%.1f".format(measuredFps())} fps " +
                "to Movies/Aether/$folderName"
        )
        return written > 0
    }

    private fun writeManifest() {
        val text = buildString {
            appendLine("Aether Lens Pro RAW video DNG sequence")
            appendLine("size=${size.width}x${size.height}")
            appendLine("framesWritten=${framesWritten.get()}")
            appendLine("framesDropped=${framesDropped.get()}")
            appendLine(
                "measuredFps=${"%.2f".format(measuredFps())}"
            )
            synchronized(manifestLines) {
                manifestLines.forEach { appendLine(it) }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        "manifest.txt"
                    )
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        "Movies/Aether/$folderName"
                    )
                }
                val uri: Uri? = context.contentResolver.insert(
                    MediaStore.Files.getContentUri("external"),
                    values
                )
                uri?.let {
                    context.contentResolver.openOutputStream(it)
                        ?.use { out ->
                            out.write(text.toByteArray())
                        }
                }
            } else {
                legacyDir?.let {
                    File(it, "manifest.txt").writeText(text)
                }
            }
        } catch (e: Exception) {
            onLog("RAW manifest write failed: ${e.message}")
        }
    }

    companion object {
        private const val MAX_IMAGES = 8
        private const val MAX_QUEUE = 4
    }
}
