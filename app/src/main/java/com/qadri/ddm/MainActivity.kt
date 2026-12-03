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
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val f = File(cacheDir, "DDM_Studio_$stamp.wav")
            if (startRecording(f.absolutePath)) {
                currentRecFile = f
                isRecording = true
                syncAll(updateKnobs = false)
                Toast.makeText(this, "Studio WAV Recording Started", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Recording start nahi hui", Toast.LENGTH_SHORT).show()
            }
        } else {
            stopRecording()
            isRecording = false
            syncAll(updateKnobs = false)
            currentRecFile?.let { saveWavToMusic(it) }
        }
    }

    private fun saveWavToMusic(file: File) {
        if (!file.exists()) return
        try {
            val resolver = contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, file.name)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/DigitalDelayMAX")
                }
            }
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(file).use { input -> input.copyTo(out) }
                }
                Toast.makeText(this, "Saved: Music/DigitalDelayMAX/${file.name}", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Save error: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun syncAll(updateKnobs: Boolean) {
        setDelayParams(delayMs, feedback, echoMix, delayMode, pingPong, holdLoop, bypass)
        setReverbParams(revType, revSize, revMix)
        setEqParams(eqLow, eqMid, eqHigh)
        setIoParams(inGain, outGain, noiseGate, wetOnly)
        setVocalBoost(vocalBoost)

        valLevel.text = "${(echoMix * 100).roundToInt()}%"
        valFeedback.text = "${(feedback * 100).roundToInt()}%"
        valTime.text = "${delayMs.roundToInt()}ms"
        valMode.text = modeNames[delayMode.coerceIn(0, modeNames.lastIndex)]
        tapPedalText.text = "TAP TEMPO  ($bpm BPM)"

        if (updateKnobs) {
            knobLevel.setValue(echoMix)
            knobFeedback.setValue((feedback / 0.90f).coerceIn(0f, 1f))
            val (minMs, maxMs) = getModeRange(delayMode)
            val normTime = ((delayMs - minMs) / (maxMs - minMs).coerceAtLeast(1f)).coerceIn(0f, 1f)
            knobTime.setValue(normTime)
            knobMode.setMode(delayMode)
        }

        checkLed.background = roundedBg(
            when {
                !isRunning -> "#4A1515"
                bypass -> "#FFB300"
                else -> "#00E676"
            }, 8, "#222222", 1
        )
        tapLed.background = roundedBg(if (isRunning && !bypass) "#00E676" else "#2979FF", 6)

        txtPowerSub.text = if (isRunning) "Status: LIVE" else "Status: OFF"
        txtPowerSub.setTextColor(Color.parseColor(if (isRunning) "#2E7D32" else "#457B9D"))

        btnPower.background = roundedBg(if (isRunning) "#00C853" else "#1D4E89", 10, "#0D2B4E", 1)
        btnRec.background = roundedBg(if (isRecording) "#D50000" else "#1D4E89", 10, "#0D2B4E", 1)
        btnRec.text = if (isRecording) "■ STOP" else "● REC"
        btnPingPong.background = roundedBg(if (pingPong) "#00838F" else "#455A64", 10, "#0D2B4E", 1)
        btnHold.background = roundedBg(if (holdLoop) "#F57C00" else "#1D4E89", 10, "#0D2B4E", 1)

        btnSingle.background = if (!wetOnly) roundedBg("#1D4E89", 18) else null
        btnSingle.setTextColor(Color.parseColor(if (!wetOnly) "#FFFFFF" else "#4A5568"))
        btnDual.background = if (wetOnly) roundedBg("#1D4E89", 18) else null
        btnDual.setTextColor(Color.parseColor(if (wetOnly) "#FFFFFF" else "#4A5568"))

        navBypassBtn.setTextColor(Color.parseColor(if (isRunning && bypass) "#FFD54F" else "#CFD8DC"))
    }

    private fun handleTapTempo() {
        val now = System.currentTimeMillis()
        val diff = now - lastTapTime
        lastTapTime = now

        tapLed.background = roundedBg("#00E5FF", 6)
        handler.postDelayed({
            tapLed.background = roundedBg(if (isRunning && !bypass) "#00E676" else "#2979FF", 6)
        }, 120)

        if (diff in 120..2500) {
            delayMs = diff.toFloat().coerceIn(50f, 3200f)
            bpm = (60000f / delayMs).toInt()
            syncAll(updateKnobs = true)
        }
    }

    // ================= ALL-IN-ONE PRO STUDIO SETTINGS DIALOG =================

    private fun addSectionHeader(parent: LinearLayout, title: String) {
        parent.addView(TextView(this).apply {
            text = title
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#00E5FF"))
            setPadding(dp(2), dp(10), 0, dp(6))
        })
    }

    private fun addProSlider(
        parent: LinearLayout,
        label: String,
        minVal: Float,
        maxVal: Float,
        currentVal: Float,
        formatVal: (Float) -> String,
        onChange: (Float) -> Unit
    ) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#1A2130", 12, "#283347", 1)
            setPadding(dp(12), dp(9), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E3F2FD"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val badge = TextView(this).apply {
            text = formatVal(currentVal)
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#00E5FF"))
            background = roundedBg("#101722", 8, "#264059", 1)
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        row.addView(badge)
        card.addView(row)

        val seek = SeekBar(this).apply {
            max = 100
            progress = (((currentVal - minVal) / (maxVal - minVal)) * 100f).roundToInt().coerceIn(0, 100)
            progressTintList = ColorStateList.valueOf(Color.parseColor("#00B0FF"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#00E5FF"))
            setPadding(dp(6), dp(6), dp(6), dp(2))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = minVal + (p / 100f) * (maxVal - minVal)
                    badge.text = formatVal(v)
                    onChange(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        card.addView(seek)
        parent.addView(card)
    }

    private fun showAllInOneSettingsDialog() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#131822", 20, "#2A364B", 2)
            setPadding(dp(16), dp(16), dp(16), dp(14))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "⚙ ALL STUDIO SETTINGS"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        titleCol.addView(TextView(this).apply {
            text = "Studio Gain • Tone EQ • Reverb • Presets"
            textSize = 11f
            setTextColor(Color.parseColor("#64B5F6"))
        })
        header.addView(titleCol)

        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#B0BEC5"))
            gravity = Gravity.CENTER
            background = roundedBg("#1E2636", 14, "#324056", 1)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
        }
        header.addView(closeBtn)
        root.addView(header)

        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                bottomMargin = dp(8)
            }
            setBackgroundColor(Color.parseColor("#253043"))
        })

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(body) }
        root.addView(scroll)

        val dialog = AlertDialog.Builder(this).setView(root).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        closeBtn.setOnClickListener { dialog.dismiss() }

        // --- SECTION 1: STUDIO GAIN & VOCAL BODY ---
        addSectionHeader(body, "1. STUDIO GAIN & VOCAL BODY")
        addProSlider(body, "VOCAL BODY / BOOST (Bhari Aawaj)", 0f, 1f, vocalBoost, { "${(it * 100).roundToInt()}%" }) {
            vocalBoost = it; syncAll(updateKnobs = false)
        }
        addProSlider(body, "MIC INPUT GAIN", 0.2f, 2.2f, inGain, { String.format(Locale.US, "%.2fx", it) }) {
            inGain = it; syncAll(updateKnobs = false)
        }
        addProSlider(body, "SPEAKER OUTPUT GAIN", 0.2f, 2.2f, outGain, { String.format(Locale.US, "%.2fx", it) }) {
            outGain = it; syncAll(updateKnobs = false)
        }

        // --- SECTION 2: 3-BAND TONE EQ ---
        addSectionHeader(body, "2. TONE EQ (ORIGINAL CLARITY)")
        addProSlider(body, "LOW / BASS BODY (175 Hz)", -12f, 12f, eqLow, { String.format(Locale.US, "%+.1f dB", it) }) {
            eqLow = it; syncAll(updateKnobs = false)
        }
        addProSlider(body, "MID / CLARITY (1050 Hz)", -12f, 12f, eqMid, { String.format(Locale.US, "%+.1f dB", it) }) {
            eqMid = it; syncAll(updateKnobs = false)
        }
        addProSlider(body, "HIGH / AIR (4.2 kHz)", -12f, 12f, eqHigh, { String.format(Locale.US, "%+.1f dB", it) }) {
            eqHigh = it; syncAll(updateKnobs = false)
        }

        // --- SECTION 3: STUDIO REVERB ---
        addSectionHeader(body, "3. STUDIO REVERB")
        val revButtons = mutableListOf<TextView>()
        val typeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        revNames.forEachIndexed { idx, name ->
            val b = TextView(this).apply {
                text = name
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = roundedBg(if (revType == idx) "#00B0FF" else "#1E2636", 10, "#33425B", 1)
                setPadding(0, dp(9), 0, dp(9))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) leftMargin = dp(4)
                }
                setOnClickListener {
                    revType = idx
                    syncAll(updateKnobs = false)
                    revButtons.forEachIndexed { i, btn ->
                        btn.background = roundedBg(if (revType == i) "#00B0FF" else "#1E2636", 10, "#33425B", 1)
                    }
                }
            }
            revButtons.add(b)
            typeRow.addView(b)
        }
        body.addView(typeRow)

        addProSlider(body, "ROOM / HALL SIZE", 0.1f, 0.95f, revSize, { "${(it * 100).roundToInt()}%" }) {
            revSize = it; syncAll(updateKnobs = false)
        }
        addProSlider(body, "REVERB MIX", 0f, 0.85f, revMix, { "${(it * 100).roundToInt()}%" }) {
            revMix = it; syncAll(updateKnobs = false)
        }

        // --- SECTION 4: PRO PRESETS ---
        addSectionHeader(body, "4. PRO VOCAL PRESETS")
        val presets = listOf(
            Triple("Live Speaker Original", "Crystal clear voice + smooth echo", {
                delayMode = 2; delayMs = 360f; feedback = 0.45f; echoMix = 0.50f
                revType = 2; revSize = 0.50f; revMix = 0.18f
                eqLow = 1.8f; eqMid = 1.0f; eqHigh = 0.5f; vocalBoost = 0.50f
            }),
            Triple("Masjid / Mehfil Long", "Deep smooth hall tail", {
                delayMode = 2; delayMs = 520f; feedback = 0.56f; echoMix = 0.58f
                revType = 4; revSize = 0.72f; revMix = 0.26f
                eqLow = 2.0f; eqMid = 1.2f; eqHigh = 0.5f; vocalBoost = 0.55f
            }),
            Triple("Studio Recording Clean", "Detailed stereo clarity", {
                delayMode = 1; delayMs = 190f; feedback = 0.36f; echoMix = 0.38f
                revType = 3; revSize = 0.45f; revMix = 0.15f
                eqLow = 1.5f; eqMid = 1.2f; eqHigh = 0.8f; vocalBoost = 0.45f
            })
        )
        presets.forEach { (name, desc, applyFn) ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg("#1A2130", 12, "#2B3850", 1)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
                setOnClickListener {
                    applyFn()
                    bpm = (60000f / delayMs.coerceAtLeast(60f)).toInt()
                    syncAll(updateKnobs = true)
                    Toast.makeText(this@MainActivity, "Preset: $name", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }
            }
            item.addView(TextView(this).apply {
                text = name
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
            })
            item.addView(TextView(this).apply {
                text = desc
                textSize = 11f
                setTextColor(Color.parseColor("#80DEEA"))
            })
            body.addView(item)
        }

        // Reset Button
        val resetBtn = Button(this).apply {
            text = "RESET ALL TO STUDIO DEFAULT"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = roundedBg("#1565C0", 12, "#42A5F5", 1)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(6)
            }
            setOnClickListener {
                vocalBoost = 0.50f; inGain = 0.95f; outGain = 1.10f
                eqLow = 1.8f; eqMid = 1.0f; eqHigh = 0.5f
                revType = 2; revSize = 0.55f; revMix = 0.20f
                syncAll(updateKnobs = true)
                Toast.makeText(this@MainActivity, "Studio Default Applied", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }
        body.addView(resetBtn)

        dialog.show()
    }

    // ================= UI HELPER VIEWS =================

    private fun makeMeterRow(label: String, meter: LedMeterView): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
            addView(TextView(context).apply {
                text = label
                textSize = 9f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#B0BEC5"))
                layoutParams = LinearLayout.LayoutParams(dp(24), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            meter.layoutParams = LinearLayout.LayoutParams(0, dp(11), 1f)
            addView(meter)
        }
    }

    private fun makeKnobColumn(title: String, initVal: Float, onChange: (Float) -> Unit): Triple<RotaryKnobView, TextView, LinearLayout> {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = title
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#ECEFF1"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(2))
        })
        val knob = RotaryKnobView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(82), dp(82))
            setValue(initVal)
            onValueChanged = onChange
        }
        val valTxt = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#4FC3F7"))
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, 0)
        }
        col.addView(knob)
        col.addView(valTxt)
        return Triple(knob, valTxt, col)
    }

    private fun makeSideLabel(title: String, sub: String, grav: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = grav
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(context).apply {
                text = title
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#1D3557"))
                gravity = grav
            })
            addView(TextView(context).apply {
                text = sub
                textSize = 10f
                setTextColor(Color.parseColor("#457B9D"))
                gravity = grav
            })
        }
    }

    private fun makeBlueButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = roundedBg("#1D4E89", 10, "#0D2B4E", 1)
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(38)).apply {
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeNavBtn(label: String, isAccent: Boolean = false, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(if (isAccent) "#00E5FF" else "#CFD8DC"))
            background = roundedBg(if (isAccent) "#1A293D" else "#191E2A", 12, if (isAccent) "#00B0FF" else "#2A3242", 1)
            setPadding(0, dp(6), 0, dp(6))
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                leftMargin = dp(3)
                rightMargin = dp(3)
            }
            setOnClickListener { onClick() }
        }
    }

    // ================= CUSTOM VIEWS =================

    class LedMeterView(context: Context) : View(context) {
        private var level = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun setLevel(v: Float) {
            level = v.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val segs = 12
            val gap = 4f
            val w = (width - gap * (segs - 1)) / segs
            val lit = (level * segs).roundToInt()
            for (i in 0 until segs) {
                paint.color = when {
                    i >= lit -> Color.parseColor("#263238")
                    i >= 10 -> Color.parseColor("#FF1744")
                    i >= 7 -> Color.parseColor("#FFC400")
                    else -> Color.parseColor("#00E676")
                }
                val left = i * (w + gap)
                canvas.drawRoundRect(left, 1f, left + w, height - 1f, 3f, 3f, paint)
            }
        }
    }

    class RotaryKnobView(context: Context) : View(context) {
        private var value = 0.5f
        private var lastY = 0f
        var onValueChanged: ((Float) -> Unit)? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun setValue(v: Float) {
            value = v.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastY = event.y
                    parent.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = lastY - event.y
                    lastY = event.y
                    value = (value + dy / 220f).coerceIn(0f, 1f)
                    onValueChanged?.invoke(value)
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            // Exact same radius as ModeDialView so all 4 knobs match 100%
            val r = (minOf(width, height) / 2f) - 18f

            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#0A0C10")
            canvas.drawCircle(cx, cy + 3f, r, paint)

            paint.shader = LinearGradient(
                cx, cy - r, cx, cy + r,
                Color.parseColor("#3A404A"),
                Color.parseColor("#111418"),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, r, paint)

            val capR = r * 0.84f
            paint.shader = RadialGradient(
                cx - capR * 0.28f, cy - capR * 0.32f, capR * 1.35f,
                intArrayOf(
                    Color.parseColor("#8CE6FF"),
                    Color.parseColor("#33B5E5"),
                    Color.parseColor("#1982C4")
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, capR, paint)

            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.color = Color.parseColor("#80FFFFFF")
            canvas.drawCircle(cx, cy, capR - 1f, paint)

            val angleDeg = 135f + value * 270f
            val rad = Math.toRadians(angleDeg.toDouble())
            val xStart = cx + (capR * 0.22f * cos(rad)).toFloat()
            val yStart = cy + (capR * 0.22f * sin(rad)).toFloat()
            val xEnd = cx + (capR * 0.76f * cos(rad)).toFloat()
            val yEnd = cy + (capR * 0.76f * sin(rad)).toFloat()

            paint.strokeWidth = 5.5f
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = Color.parseColor("#0D1B2A")
            canvas.drawLine(xStart, yStart, xEnd, yEnd, paint)
        }
    }

    class ModeDialView(context: Context) : View(context) {
        private var mode = 2
        var onModeChanged: ((Int) -> Unit)? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B0BEC5")
            textSize = 18f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val labels = arrayOf("50", "200", "800", "3.2s", "ANL", "TAP", "MOD", "WRM")

        fun setMode(m: Int) {
            mode = m.coerceIn(0, 7)
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_DOWN || event.action == MotionEvent.ACTION_MOVE) {
                parent.requestDisallowInterceptTouchEvent(true)
                val cx = width / 2f
                val cy = height / 2f
                var deg = Math.toDegrees(atan2((event.y - cy).toDouble(), (event.x - cx).toDouble())).toFloat()
                if (deg < 0) deg += 360f
                val idx = (((deg + 22.5f) % 360f) / 45f).toInt().coerceIn(0, 7)
                if (idx != mode) {
                    mode = idx
                    onModeChanged?.invoke(mode)
                    invalidate()
                }
                return true
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            // Exact same radius as RotaryKnobView
            val r = (minOf(width, height) / 2f) - 18f

            for (i in 0..7) {
                val rad = Math.toRadians((i * 45.0))
                val tx = cx + ((r + 12f) * cos(rad)).toFloat()
                val ty = cy + ((r + 12f) * sin(rad)).toFloat() + 5f
                textPaint.color = if (i == mode) Color.parseColor("#4FC3F7") else Color.parseColor("#90A4AE")
                canvas.drawText(labels[i], tx, ty, textPaint)
            }

            paint.shader = null
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#0A0C10")
            canvas.drawCircle(cx, cy + 3f, r, paint)

            paint.shader = LinearGradient(
                cx, cy - r, cx, cy + r,
                Color.parseColor("#3A404A"),
                Color.parseColor("#111418"),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, r, paint)

            val capR = r * 0.84f
            paint.shader = RadialGradient(
                cx - capR * 0.28f, cy - capR * 0.32f, capR * 1.35f,
                intArrayOf(
                    Color.parseColor("#8CE6FF"),
                    Color.parseColor("#33B5E5"),
                    Color.parseColor("#1982C4")
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, capR, paint)

            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            paint.color = Color.parseColor("#80FFFFFF")
            canvas.drawCircle(cx, cy, capR - 1f, paint)

            val rad = Math.toRadians((mode * 45.0))
            val xStart = cx + (capR * 0.22f * cos(rad)).toFloat()
            val yStart = cy + (capR * 0.22f * sin(rad)).toFloat()
            val xEnd = cx + (capR * 0.76f * cos(rad)).toFloat()
            val yEnd = cy + (capR * 0.76f * sin(rad)).toFloat()

            paint.strokeWidth = 5.5f
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = Color.parseColor("#0D1B2A")
            canvas.drawLine(xStart, yStart, xEnd, yEnd, paint)
        }
    }
}
