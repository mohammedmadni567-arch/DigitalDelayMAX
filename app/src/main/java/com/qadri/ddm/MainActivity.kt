package com.qadri.ddm

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private var isRunning = false
    private var delayMs = 380f
    private var feedback = 0.45f
    private var mix = 0.55f
    private var masterGain = 1.4f
    private var wetOnly = false
    private var lastTapTime = 0L

    private lateinit var powerBtn: Button
    private lateinit var timeBar: SeekBar
    private lateinit var fbBar: SeekBar
    private lateinit var mixBar: SeekBar
    private lateinit var gainBar: SeekBar
    private lateinit var timeVal: TextView
    private lateinit var fbVal: TextView
    private lateinit var mixVal: TextView
    private lateinit var gainVal: TextView

    companion object {
        init {
            System.loadLibrary("ddm_audio")
        }
    }

    private external fun startEngine(): Boolean
    private external fun stopEngine()
    private external fun setParams(delayMs: Float, feedback: Float, mix: Float, masterGain: Float, wetOnly: Boolean)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#12141A"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 64)
        }
        scroll.addView(root)

        val title = TextView(this).apply {
            text = "DIGITAL DELAY MAX"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#F5F0E6"))
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "Native C++ Oboe Low-Latency Engine"
            textSize = 13f
            setTextColor(Color.parseColor("#00E5FF"))
            gravity = Gravity.CENTER
            setPadding(0, 6, 0, 36)
        }
        root.addView(title)
        root.addView(subtitle)

        powerBtn = Button(this).apply {
            text = "▶  START LIVE MIC"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#1B8A5A"))
            setPadding(0, 36, 0, 36)
            setOnClickListener { toggleEngine() }
        }
        root.addView(powerBtn)

        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 28, 0, 20)
        }
        val presets = listOf(
            Triple("MEHFIL", 380f, Pair(0.45f, 0.55f)),
            Triple("STUDIO", 290f, Pair(0.35f, 0.42f)),
            Triple("LONG ECHO", 540f, Pair(0.62f, 0.65f))
        )
        for (p in presets) {
            val b = Button(this).apply {
                text = p.first
                textSize = 12f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#2A2F3D"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(8, 0, 8, 0)
                }
                setOnClickListener {
                    delayMs = p.second
                    feedback = p.third.first
                    mix = p.third.second
                    syncUIAndEngine()
                }
            }
            presetRow.addView(b)
        }
        root.addView(presetRow)

        fun addSlider(label: String, max: Int, initProgress: Int, onChange: (Int) -> Unit): Pair<SeekBar, TextView> {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 24, 0, 8)
            }
            val lbl = TextView(this).apply {
                text = label
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#E0E0E0"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val valTxt = TextView(this).apply {
                textSize = 14f
                setTextColor(Color.parseColor("#00E5FF"))
            }
            row.addView(lbl)
            row.addView(valTxt)
            root.addView(row)

            val bar = SeekBar(this).apply {
                this.max = max
                this.progress = initProgress
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) onChange(progress)
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            root.addView(bar)
            return Pair(bar, valTxt)
        }

        val t = addSlider("DELAY TIME", 1150, (delayMs - 50).toInt()) { p ->
            delayMs = (p + 50).toFloat()
            syncUIAndEngine()
        }
        timeBar = t.first; timeVal = t.second

        val f = addSlider("FEEDBACK (ECHO)", 85, (feedback * 100).toInt()) { p ->
            feedback = p / 100f
            syncUIAndEngine()
        }
        fbBar = f.first; fbVal = f.second

        val m = addSlider("ECHO LEVEL (MIX)", 100, (mix * 100).toInt()) { p ->
            mix = p / 100f
            syncUIAndEngine()
        }
        mixBar = m.first; mixVal = m.second

        val g = addSlider("MASTER LOUDNESS", 200, ((masterGain - 0.5f) * 100).toInt()) { p ->
            masterGain = 0.5f + (p / 100f)
            syncUIAndEngine()
        }
        gainBar = g.first; gainVal = g.second

        val wetSwitch = Switch(this).apply {
            text = "⚡ 0ms Mixer Mode (Sirf Echo / Dry Mute)"
            textSize = 15f
            setTextColor(Color.parseColor("#FFD54F"))
            setPadding(0, 36, 0, 24)
            setOnCheckedChangeListener { _, checked ->
                wetOnly = checked
                syncUIAndEngine()
            }
        }
        root.addView(wetSwitch)

        val tapBtn = Button(this).apply {
            text = "TAP TEMPO"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#3949AB"))
            setPadding(0, 32, 0, 32)
            setOnClickListener {
                val now = System.currentTimeMillis()
                val diff = now - lastTapTime
                lastTapTime = now
                if (diff in 120..1200) {
                    delayMs = diff.toFloat()
                    syncUIAndEngine()
                }
            }
        }
        root.addView(tapBtn)

        setContentView(scroll)
        syncUIAndEngine()
    }

    private fun syncUIAndEngine() {
        timeBar.progress = (delayMs - 50).toInt().coerceIn(0, 1150)
        fbBar.progress = (feedback * 100).toInt().coerceIn(0, 85)
        mixBar.progress = (mix * 100).toInt().coerceIn(0, 100)
        gainBar.progress = ((masterGain - 0.5f) * 100).toInt().coerceIn(0, 200)

        timeVal.text = "${delayMs.toInt()} ms"
        fbVal.text = "${(feedback * 100).toInt()}%"
        mixVal.text = "${(mix * 100).toInt()}%"
        gainVal.text = "${(masterGain * 100).toInt()}%"

        setParams(delayMs, feedback, mix, masterGain, wetOnly)
    }

    private fun toggleEngine() {
        if (!isRunning) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
                return
            }
            if (startEngine()) {
                isRunning = true
                syncUIAndEngine()
                powerBtn.text = "■  STOP LIVE MIC"
                powerBtn.setBackgroundColor(Color.parseColor("#C62828"))
            } else {
                Toast.makeText(this, "Audio Engine start nahi hua", Toast.LENGTH_SHORT).show()
            }
        } else {
            stopEngine()
            isRunning = false
            powerBtn.text = "▶  START LIVE MIC"
            powerBtn.setBackgroundColor(Color.parseColor("#1B8A5A"))
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopEngine()
    }
}
