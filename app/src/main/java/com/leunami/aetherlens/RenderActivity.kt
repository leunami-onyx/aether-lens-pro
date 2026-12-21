package com.leunami.aetherlens

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.Executors

/**
 * Render menu: pick a recorded LOG file, choose the
 * preset it was recorded with, apply the bundled
 * normalization LUT, and write a Rec.709 file.
 * Default output HEVC Main10 10-bit; 8-bit H.264 is the
 * upload-ready option. Source file is never modified.
 */
class RenderActivity : AppCompatActivity() {

    private var source: Uri? = null
    private var preset: LogPreset = LogPreset.S_LOG3
    private var tenBit = true
    private var engine: RenderEngine? = null
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var fileLabel: TextView
    private lateinit var statusLabel: TextView
    private lateinit var progress: ProgressBar
    private lateinit var renderButton: Button
    private lateinit var cancelButton: Button
    private val presetButtons = mutableListOf<Pair<Button, LogPreset>>()
    private lateinit var tenBitButton: Button
    private lateinit var eightBitButton: Button

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt()

    private fun bg(fill: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(fill)
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun text(
        value: String, size: Float,
        color: Int = Color.WHITE, bold: Boolean = false
    ): TextView = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun actionButton(label: String): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            background = bg(0xFF1A1A1A.toInt(), 0xFF333333.toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settings = LensSettings()
        LensSettingsStore.load(this, settings)
        preset = settings.logPreset

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        root.addView(text("RENDER", 22f, Color.WHITE, true))
        root.addView(text(
            "Apply the normalization LUT to a recorded LOG " +
                "file and write a Rec.709 file. The LOG " +
                "source is not modified.",
            14f, 0xFFCCCCCC.toInt()
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })

        val pick = actionButton("Pick LOG video")
        pick.setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "video/*"
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_PICK)
        }
        root.addView(pick)
        fileLabel = text("No file selected", 14f, 0xFFAAAAAA.toInt())
        root.addView(fileLabel)

        root.addView(text(
            "Recorded with preset", 13f, 0xFFFFD60A.toInt(), true
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        })
        val presetBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        for (p in LogPreset.values()) {
            val b = actionButton(p.rowLabel)
            b.textSize = 13f
            b.setOnClickListener {
                preset = p
                refreshSelection()
            }
            presetButtons.add(b to p)
            presetBox.addView(b)
        }
        root.addView(ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(220)
            )
            addView(presetBox)
        })

        root.addView(text(
            "Output", 13f, 0xFFFFD60A.toInt(), true
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        })
        tenBitButton = actionButton(
            "10-bit HEVC Rec.709 (default)"
        )
        tenBitButton.setOnClickListener {
            tenBit = true; refreshSelection()
        }
        root.addView(tenBitButton)
        eightBitButton = actionButton(
            "8-bit H.264 Rec.709 (upload-ready)"
        )
        eightBitButton.setOnClickListener {
            tenBit = false; refreshSelection()
        }
        root.addView(eightBitButton)

        renderButton = actionButton("Render")
        renderButton.setOnClickListener { startRender() }
        root.addView(renderButton)
        cancelButton = actionButton("Cancel render")
        cancelButton.isEnabled = false
        cancelButton.setOnClickListener {
            engine?.cancelled?.set(true)
            statusLabel.text = "Cancelling..."
        }
        root.addView(cancelButton)

        progress = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        root.addView(progress)
        statusLabel = text("", 14f, 0xFFCCCCCC.toInt())
        root.addView(statusLabel)

        setContentView(ScrollView(this).apply { addView(root) })
        refreshSelection()
    }

    private fun refreshSelection() {
        for ((b, p) in presetButtons) {
            b.background = if (p == preset)
                bg(0xFF333333.toInt(), Color.WHITE)
            else bg(0xFF1A1A1A.toInt(), 0xFF333333.toInt())
        }
        tenBitButton.background = if (tenBit)
            bg(0xFF333333.toInt(), Color.WHITE)
        else bg(0xFF1A1A1A.toInt(), 0xFF333333.toInt())
        eightBitButton.background = if (!tenBit)
            bg(0xFF333333.toInt(), Color.WHITE)
        else bg(0xFF1A1A1A.toInt(), 0xFF333333.toInt())
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(
        requestCode: Int, resultCode: Int, data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICK || resultCode != RESULT_OK) {
            return
        }
        source = data?.data
        fileLabel.text = source?.let { displayName(it) }
            ?: "No file selected"
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME),
            null, null, null
        )?.use { c ->
            if (c.moveToFirst()) {
                return c.getString(0) ?: uri.toString()
            }
        }
        return uri.toString()
    }

    private fun startRender() {
        val uri = source
        if (uri == null) {
            statusLabel.text = "Pick a LOG video first"
            return
        }
        renderButton.isEnabled = false
        cancelButton.isEnabled = true
        progress.progress = 0
        statusLabel.text = "Rendering ${preset.label}..."
        val eng = RenderEngine(
            this, uri, preset, tenBit,
            onProgress = { p ->
                runOnUiThread { progress.progress = p }
            },
            onStatus = { s ->
                runOnUiThread { statusLabel.text = s }
            }
        )
        engine = eng
        executor.execute {
            try {
                val name = eng.render()
                runOnUiThread {
                    statusLabel.text =
                        "Done: Movies/Aether/$name"
                    progress.progress = 100
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusLabel.text =
                        "Render failed: ${e.message}"
                }
            } finally {
                runOnUiThread {
                    renderButton.isEnabled = true
                    cancelButton.isEnabled = false
                }
                engine = null
            }
        }
    }

    override fun onDestroy() {
        engine?.cancelled?.set(true)
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_PICK = 4101
    }
}
