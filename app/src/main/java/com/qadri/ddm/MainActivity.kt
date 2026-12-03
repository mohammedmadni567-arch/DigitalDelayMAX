package com.qadri.ddm

import android.Manifest
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class MainActivity : AppCompatActivity() {

    private var isRunning = false
    private var isRecording = false
    private var currentRecFile: File? = null

    // Delay state
    private var delayMs = 380f
    private var feedback = 0.48f
    private var echoMix = 0.55f
    private var delayMode = 2 // 0=50ms, 1=200ms, 2=800ms, 3=3200ms, 4=ANLG, 5=TAPE, 6=MOD, 7=WARM
    private var pingPong = true
    private var holdLoop = false
    private var bypass = false
    private var lastTapTime = 0L
    private var bpm = 158

    // Reverb state (0=Off, 1=Room, 2=Hall, 3=Plate, 4=Masjid)
    private var revType = 2
    private var revSize = 0.55f
    private var revMix = 0.20f

    // 3-Band EQ state (-12..+12 dB)
    private var eqLow = 1.8f
    private var eqMid = 1.0f
    private var eqHigh = 0.5f

    // I/O & Vocal Body
    private var inGain = 0.95f
    private var outGain = 1.10f
    private var noiseGate = 0.0f
    private var vocalBoost = 0.50f
    private var wetOnly = false

    // UI references
    private lateinit var inMeter: LedMeterView
    private lateinit var outMeter: LedMeterView
    private lateinit var checkLed: View
    private lateinit var tapLed: View
    private lateinit var tapPedalText: TextView

    private lateinit var knobLevel: RotaryKnobView
    private lateinit var knobFeedback: RotaryKnobView
    private lateinit var knobTime: RotaryKnobView
    private lateinit var knobMode: ModeDialView

    private lateinit var valLevel: TextView
    private lateinit var valFeedback: TextView
    private lateinit var valTime: TextView
    private lateinit var valMode: TextView

    private lateinit var btnRec: Button
    private lateinit var btnPingPong: Button
    private lateinit var btnPower: Button
    private lateinit var btnHold: Button
    private lateinit var txtPowerSub: TextView
    private lateinit var btnSingle: TextView
    private lateinit var btnDual: TextView
    private lateinit var navBypassBtn: Button

    private val modeNames = arrayOf("50ms", "200ms", "800ms", "3200ms", "ANALOG", "TAPE", "MOD", "WARM")
    private val revNames = arrayOf("OFF", "ROOM", "HALL", "PLATE", "MASJID")

    private val handler = Handler(Looper.getMainLooper())
    private val meterRunnable = object : Runnable {
        override fun run() {
            if (isRunning) {
                val lv = getLevels()
                if (lv.size >= 2) {
                    inMeter.setLevel(lv[0])
                    outMeter.setLevel(lv[1])
                }
            } else {
                inMeter.setLevel(0f)
                outMeter.setLevel(0f)
            }
            handler.postDelayed(this, 45)
        }
    }

    companion object {
        private const val REQ_AUDIO_PERM = 1001
        init {
            System.loadLibrary("ddm_audio")
        }
    }

    private external fun startEngine(): Boolean
    private external fun stopEngine()
    private external fun setDelayParams(delayMs: Float, feedback: Float, mix: Float, mode: Int, pingPong: Boolean, hold: Boolean, bypass: Boolean)
    private external fun setReverbParams(type: Int, size: Float, mix: Float)
    private external fun setEqParams(lowDb: Float, midDb: Float, highDb: Float)
    private external fun setIoParams(inGain: Float, outGain: Float, noiseGate: Float, wetOnly: Boolean)
    private external fun setVocalBoost(boost: Float)
    private external fun getLevels(): FloatArray
    private external fun startRecording(path: String): Boolean
    private external fun stopRecording()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(colorHex: String, radiusDp: Int, strokeColor: String? = null, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(strokeDp), Color.parseColor(strokeColor))
        }
    }

    private fun getModeRange(mode: Int): Pair<Float, Float> {
        return when (mode) {
            0 -> Pair(10f, 50f)
            1 -> Pair(50f, 200f)
            2 -> Pair(200f, 800f)
            3 -> Pair(800f, 3200f)
            else -> Pair(50f, 1200f)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0F14"))
        }

        val pedalWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            setPadding(dp(10), dp(10), dp(10), dp(8))
        }

        // ================= CREAM PEDAL BODY =================
        val pedalBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT)
            background = roundedBg("#F2EBD9", 24, "#D7CEB8", 2)
            setPadding(dp(12), dp(12), dp(12), dp(14))
        }
        pedalWrap.addView(pedalBody)

        // ---------- TOP DARK CONTROL PANEL ----------
        val topPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#191C22", 16, "#2C313C", 1)
            setPadding(dp(8), dp(10), dp(8), dp(12))
        }
        pedalBody.addView(topPanel)

        val topHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(8))
        }

        val meterCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f)
        }
        inMeter = LedMeterView(this)
        outMeter = LedMeterView(this)
        meterCol.addView(makeMeterRow("IN", inMeter))
        meterCol.addView(makeMeterRow("OUT", outMeter))
        topHeader.addView(meterCol)

        val ledCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f)
        }
        ledCol.addView(TextView(this).apply {
            text = "CHECK"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#CFD8DC"))
            gravity = Gravity.CENTER
        })
        checkLed = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { topMargin = dp(3) }
            background = roundedBg("#4A1515", 8, "#222222", 1)
        }
        ledCol.addView(checkLed)
        topHeader.addView(ledCol)

        val modeHint = TextView(this).apply {
            text = "8-MODE PRO\nSTEREO DSP"
            textSize = 9f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#80DEEA"))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topHeader.addView(modeHint)
        topPanel.addView(topHeader)

        // 4 Equal-Size Real DD Knobs Row
        val knobRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val k1 = makeKnobColumn("E. LEVEL", echoMix) { v ->
            echoMix = v
            syncAll(updateKnobs = false)
        }
        knobLevel = k1.first; valLevel = k1.second

        val k2 = makeKnobColumn("FEEDBACK", feedback / 0.90f) { v ->
            feedback = v * 0.90f
            syncAll(updateKnobs = false)
        }
        knobFeedback = k2.first; valFeedback = k2.second

        val k3 = makeKnobColumn("TIME", 0.3f) { v ->
            val (minMs, maxMs) = getModeRange(delayMode)
            delayMs = minMs + v * (maxMs - minMs)
            bpm = (60000f / delayMs.coerceAtLeast(60f)).toInt()
            syncAll(updateKnobs = false)
        }
        knobTime = k3.first; valTime = k3.second

        val modeCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        modeCol.addView(TextView(this).apply {
            text = "MODE"
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#ECEFF1"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(2))
        })
        knobMode = ModeDialView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(82), dp(82))
            setMode(delayMode)
            onModeChanged = { newMode ->
                delayMode = newMode
                val (minMs, maxMs) = getModeRange(delayMode)
                if (delayMs < minMs || delayMs > maxMs) {
                    delayMs = (minMs + maxMs) * 0.45f
                }
                bpm = (60000f / delayMs.coerceAtLeast(60f)).toInt()
                syncAll(updateKnobs = true)
            }
        }
        valMode = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#4FC3F7"))
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, 0)
        }
        modeCol.addView(knobMode)
        modeCol.addView(valMode)

        knobRow.addView(k1.third)
        knobRow.addView(k2.third)
        knobRow.addView(k3.third)
        knobRow.addView(modeCol)
        topPanel.addView(knobRow)

        // ---------- MIDDLE CREAM CONTROLS ----------
        val midGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(14), dp(4), dp(8))
        }
        pedalBody.addView(midGrid)

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val recLbl = makeSideLabel("RECORD", "WAV Studio", Gravity.START)
        btnRec = makeBlueButton("● REC") { toggleRecording() }
        btnPingPong = makeBlueButton("L ↔ R") {
            pingPong = !pingPong
            syncAll(updateKnobs = false)
        }
        val ppLbl = makeSideLabel("PING-PONG", "Stereo", Gravity.END)
        row1.addView(recLbl); row1.addView(btnRec); row1.addView(btnPingPong); row1.addView(ppLbl)
        midGrid.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val pwrLblWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        pwrLblWrap.addView(TextView(this).apply {
            text = "LIVE MIC"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#1D3557"))
        })
        txtPowerSub = TextView(this).apply {
            text = "Status: OFF"
            textSize = 10f
            setTextColor(Color.parseColor("#457B9D"))
        }
        pwrLblWrap.addView(txtPowerSub)

        btnPower = makeBlueButton("ON / OFF") { toggleEngine() }
        btnHold = makeBlueButton("HOLD") {
            holdLoop = !holdLoop
            syncAll(updateKnobs = false)
        }
        val holdLbl = makeSideLabel("HOLD", "Echo Loop", Gravity.END)
        row2.addView(pwrLblWrap); row2.addView(btnPower); row2.addView(btnHold); row2.addView(holdLbl)
        midGrid.addView(row2)

        val pillWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg("#DDD5C2", 20)
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        btnSingle = TextView(this).apply {
            text = "LIVE MIX (DRY + ECHO)"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { wetOnly = false; syncAll(updateKnobs = false) }
        }
        btnDual = TextView(this).apply {
            text = "0ms MIXER (ONLY ECHO)"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { wetOnly = true; syncAll(updateKnobs = false) }
        }
        pillWrap.addView(btnSingle)
        pillWrap.addView(btnDual)
        midGrid.addView(pillWrap)

        pedalBody.addView(TextView(this).apply {
            text = "Digital Delay MAX"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#1D4E89"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
        })
        pedalBody.addView(TextView(this).apply {
            text = "@madni  •  PRO STEREO DSP"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#4A6FA5"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        })

        // ---------- BOTTOM DDM TAP TEMPO FOOTSWITCH ----------
        val footPedal = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            background = roundedBg("#22252C", 16, "#111318", 2)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            setOnClickListener { handleTapTempo() }
            setOnLongClickListener {
                if (isRunning) {
                    bypass = !bypass
                    syncAll(updateKnobs = false)
                    Toast.makeText(context, if (bypass) "Bypass ON" else "Effect Active", Toast.LENGTH_SHORT).show()
                }
                true
            }
        }
        footPedal.addView(TextView(this).apply {
            text = "DDM"
            textSize = 42f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#3B404C"))
            gravity = Gravity.CENTER
        })
        footPedal.addView(TextView(this).apply {
            text = "DIGITAL DELAY MAX"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#5C6370"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(16))
        })

        val tapPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = roundedBg("#15171C", 20, "#333842", 1)
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        tapLed = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).apply { rightMargin = dp(8) }
            background = roundedBg("#2979FF", 6)
        }
        tapPedalText = TextView(this).apply {
            text = "TAP TEMPO  ($bpm BPM)"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E0E0E0"))
        }
        tapPill.addView(tapLed)
        tapPill.addView(tapPedalText)
        footPedal.addView(tapPill)
        pedalBody.addView(footPedal)

        outer.addView(pedalWrap)

        // ================= BOTTOM NAVIGATION BAR (BYPASS + 1 COMBINED SETTINGS + SPACE FOR FUTURE) =================
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 5f
            background = roundedBg("#12161F", 0, "#242B38", 1)
            setPadding(dp(6), dp(8), dp(6), dp(10))
        }

        navBypassBtn = makeNavBtn("⚡\nBYPASS") {
            if (!isRunning) {
                toggleEngine()
            } else {
                bypass = !bypass
                syncAll(updateKnobs = false)
            }
        }
        val navAllSettings = makeNavBtn("⚙\nSETTINGS", isAccent = true) { showAllInOneSettingsDialog() }

        // Empty space on the right (3 slots) reserved for future controls
        val futureSpace = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 3f)
        }

        navBar.addView(navBypassBtn)
        navBar.addView(navAllSettings)
        navBar.addView(futureSpace)
        outer.addView(navBar)

        setContentView(outer)
        syncAll(updateKnobs = true)
        handler.post(meterRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(meterRunnable)
        if (isRecording) {
            stopRecording()
            isRecording = false
        }
        if (isRunning) {
            stopEngine()
            isRunning = false
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO_PERM && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            toggleEngine()
        } else {
            Toast.makeText(this, "Mic permission zaroori hai", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleEngine() {
        if (!isRunning) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_PERM)
                return
            }
            val ok = startEngine()
            if (ok) {
                isRunning = true
                syncAll(updateKnobs = false)
                Toast.makeText(this, "Live Studio Engine ON", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Audio engine start nahi ho saka", Toast.LENGTH_SHORT).show()
            }
        } else {
            if (isRecording) toggleRecording()
            stopEngine()
            isRunning = false
            syncAll(updateKnobs = false)
            Toast.makeText(this, "Engine OFF", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleRecording() {
        if (!isRunning) {
            Toast.makeText(this, "Pehle LIVE MIC ON karein", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isRecording) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
