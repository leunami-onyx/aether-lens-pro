package com.leunami.aetherlens

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

class AboutActivity : AppCompatActivity() {

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun roundedBackground(
        fill: Int,
        stroke: Int? = null,
        radiusDp: Int = 16
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(fill)
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun text(
        value: String,
        size: Float,
        color: Int = Color.WHITE,
        bold: Boolean = false,
        lineSpacing: Float = 1.35f
    ): TextView = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        setLineSpacing(0f, lineSpacing)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        includeFontPadding = true
    }

    private fun section(title: String, body: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBackground(0xFF111111.toInt(), 0xFF2A2A2A.toInt())
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }

            addView(text(title.uppercase(), 12f, 0xFFFFD60A.toInt(), true, 1.2f).apply {
                letterSpacing = 0.12f
            })
            addView(text(body, 15f, 0xFFE8E8E8.toInt()).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            })
        }

    private fun actionButton(label: String, primary: Boolean = false): Button =
        Button(this).apply {
            text = label.uppercase()
            isAllCaps = true
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(if (primary) Color.BLACK else Color.WHITE)
            background = roundedBackground(
                if (primary) 0xFFF5F0E8.toInt() else 0xFF1A1A1A.toInt(),
                if (primary) null else 0xFF333333.toInt(),
                14
            )
            minHeight = dp(52)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(52)
            ).apply { topMargin = dp(12) }
            stateListAnimator = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            "1.0"
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.BLACK)
        }

        content.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_foreground)
            contentDescription = "Aether Lens Pro logo"
            layoutParams = LinearLayout.LayoutParams(dp(104), dp(104))
        })

        content.addView(text("AETHER LENS PRO", 30f, Color.WHITE, true, 1.15f).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        })

        content.addView(text("VERSION $version", 13f, 0xFFFFD60A.toInt(), true, 1.2f).apply {
            gravity = Gravity.CENTER
            background = roundedBackground(0xFF1A1A1A.toInt(), 0xFF333333.toInt(), 999)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })

        content.addView(
            text(
                "LOG video only. Log presets, full manual control, clean preview. No Photo, normal Video, or RAW mode in this build.",
                16f,
                0xFFCFCFCF.toInt()
            ).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(16) }
            }
        )

        content.addView(
            section(
                "Highlights",
                "\u2022 PRESET picks the log, never the codec: S-Log, Apple Log, Apple Log 2, V-Log, Canon Log 3, ARRI LogC3, F-Log, Samsung Log, DaVinci Intermediate, ACEScct and Cineon Log, each with its native gamut, recorded HEVC Main10 10-bit from the RAW Bayer pipeline where the HAL exposes it\n" +
                    "\u2022 10-bit HEVC LOG recording is proven in a saved file (Main10, BT.2020 tagged), with labelled fallbacks only if that chain cannot run\n" +
                    "\u2022 Manual focus distance, ISO, shutter, white balance and EV; tap focus makes one correction, then locks exactly. No autofocus. With shutter Auto, a manual ISO value is sent to the HAL as a hint and may not be honoured exactly (1.3.7 pipeline behaviour)\n" +
                    "\u2022 Preview monitoring: histogram with real shadow/highlight clip percentages, zebra, focus peaking and false color, preview only\n" +
                    "\u2022 Stabilizer you choose: off, OIS, Rust EIS, or OIS + Rust EIS; HAL EIS is always requested off\n" +
                    "\u2022 Clean preview: 3x3 grid always on (preview only, never recorded), settings readout in one row fixed vertically at the right edge in portrait and landscape, gallery thumbnail and zoom toggle flank the record button"
            )
        )

        content.addView(
            section(
                "Known limitations",
                "Not proven yet, so not claimed: achieved file bitrate (requested bitrate is not a measured bitrate, check the saved file), absolute colour (WB gains are applied in the Bayer pipeline and sensor RGB is treated as BT.709 before the preset gamut; no HAL colour correction matrix is composed, so colour is approximate and exact colour is not claimed), and Rust EIS gyro correction on device (see diagnostics below). Curve and gamut definitions follow their published formulas, but only S-Log recording is proven on the test device so far; the other log presets share the same pipeline and are not yet device-proven. Fallbacks are always labelled in the status line: HLG10 HAL 10-bit, then 8-bit LOG, never relabelled 10-bit. Idle preview is a HAL tonemap of the selected log curve (gamut not applied), not identical to the file; while recording, preview and file share the selected curve and gamut. The container is tagged BT.2020, so the selected gamut/curve must be reinterpreted in grading. No LUT import and no Tone Curve editor. Highlights already clipped by the sensor cannot be recovered, and ISO, shutter, focus, stabilization, resolution and frame rate are limited by the device HAL."
            )
        )

        val caps = try {
            CameraCapabilities.probe(this)
        } catch (e: Exception) {
            null
        }
        // About never resets EIS. In 1.3.2 it called
        // eisReset() whenever eisNative was false, which
        // zeroed a running Kotlin-fallback correction.
        // eisNative is reported exactly as the engine left
        // it: true only after a Rust EIS entry point really
        // executed, with eisNativeCalls counting gyro
        // corrections only.
        val diagSettings = LensSettings()
        LensSettingsStore.load(this, diagSettings)
        content.addView(
            section(
                "Camera diagnostics",
                "AF modes=" + caps?.afModes +
                    " minFocusDiopters=" + caps?.maxFocusDiopters +
                    " OIS=" + caps?.oisPresent +
                    " lastCropSize=" +
                    (CameraEngine.lastCropSizeText ?: "none yet") +
                    " zoomRatio=1.0" +
                    " native=" + RustCore.nativeLoaded +
                    " focusVerdictNative=" +
                    RustCore.lastFocusVerdictNative +
                    " eisNative=" + RustCore.eisNative +
                    " (native EIS entry executed)" +
                    " eisNativeCalls=" + RustCore.eisNativeCalls +
                    " (gyro corrections)" +
                    " stabilizer=" + diagSettings.stabilizerMode +
                    " dngRaw=" + caps?.dngRawSupported +
                    " rawSize=" + caps?.largestRawSize +
                    " nativeError=" + RustCore.nativeError
            )
        )

        content.addView(
            section(
                "Credits and license",
                "Aether Lens Pro is an original concept by Imanuel, developed with the assistance of an AI agent and refined through hands-on testing on real devices. Every feature, constraint, and design decision comes from Imanuel.\n\nImanuel · Aether Studio\nMIT License. Copyright (c) 2026 Imanuel · Aether Studio"
            )
        )

        val calibStatus = text("", 14f, 0xFFCFCFCF.toInt()).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val calibSettings = LensSettings()
        LensSettingsStore.load(this, calibSettings)
        calibStatus.text = if (calibSettings.gyroCalibrated)
            "GYROSCOPE CALIBRATED" else "GYROSCOPE NOT CALIBRATED"
        content.addView(actionButton("Calibrate gyroscope").apply {
            setOnClickListener {
                isEnabled = false
                calibStatus.text = "KEEP THE PHONE STILL ON A TABLE..."
                calibrateGyroscope { ok, message ->
                    isEnabled = true
                    calibStatus.text = message
                }
            }
        })
        content.addView(calibStatus)

        content.addView(actionButton("GitHub repository").apply {
            setOnClickListener {
                startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/leunami-onyx/aether-lens")
                    )
                )
            }
        })

        content.addView(actionButton("Web profile").apply {
            setOnClickListener {
                startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse("https://is.gd/imnlvfx"))
                )
            }
        })

        content.addView(actionButton("Back to camera", primary = true).apply {
            setOnClickListener { finish() }
        })

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
            clipToPadding = false
            addView(
                content,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        // Inset aman: konten tidak mepet status bar, cutout, atau
        // navigation bar di perangkat mana pun.
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                bars.left + dp(20),
                bars.top + dp(24),
                bars.right + dp(20),
                bars.bottom + dp(24)
            )
            insets
        }

        setContentView(scroll)
        ViewCompat.requestApplyInsets(scroll)
    }

    /** 3 s still-phone gyro bias capture; movement rejects. */
    private fun calibrateGyroscope(done: (Boolean, String) -> Unit) {
        val sm = getSystemService(android.content.Context.SENSOR_SERVICE)
            as android.hardware.SensorManager
        val gyro = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE)
        if (gyro == null) { done(false, "NO GYROSCOPE ON THIS DEVICE"); return }
        val samples = mutableListOf<FloatArray>()
        val listener = object : android.hardware.SensorEventListener {
            override fun onSensorChanged(event: android.hardware.SensorEvent) {
                samples.add(event.values.copyOf(3))
            }
            override fun onAccuracyChanged(
                sensor: android.hardware.Sensor?, accuracy: Int
            ) {}
        }
        sm.registerListener(
            listener, gyro,
            android.hardware.SensorManager.SENSOR_DELAY_GAME
        )
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            sm.unregisterListener(listener)
            // Robust still-phone check: table noise and single spikes
            // pass, sustained movement rejects. A rejection never
            // overwrites a previously valid calibration.
            val bias = when (val result = RustCore.gyroCalibrate(samples)) {
                is GyroCalibration.Result.Ok -> result.bias
                GyroCalibration.Result.Moved -> {
                    done(false, "PHONE MOVED, CALIBRATION REJECTED")
                    return@postDelayed
                }
                GyroCalibration.Result.TooFewSamples -> {
                    done(false, "CALIBRATION FAILED, TRY AGAIN")
                    return@postDelayed
                }
            }
            val settings = LensSettings()
            LensSettingsStore.load(this, settings)
            settings.gyroBiasX = bias[0]
            settings.gyroBiasY = bias[1]
            settings.gyroBiasZ = bias[2]
            settings.gyroCalibrated = true
            // Synchronous: calibration must survive leaving
            // About (and the app) immediately afterwards.
            LensSettingsStore.saveNow(this, settings)
            done(true, "GYROSCOPE CALIBRATED")
        }, 3000L)
    }
}
