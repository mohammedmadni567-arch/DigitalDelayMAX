package com.qadri.ddm

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.media.*
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : AppCompatActivity() {

    companion object {
        init {
            System.loadLibrary("native-lib")
        }
        private const val SAMPLE_RATE = 48000
        private const val REQ_MIC = 101
    }

    private external fun nativeInit(sampleRate: Float)
    private external fun nativeProcess(inMono: FloatArray, outStereo: FloatArray, frames: Int)
    private external fun nativeSetParams(
        echoLevel: Float, feedback: Float, delayMs: Float,
        reverbMix: Float, reverbDecay: Float, reverbDamp: Float,
        eqLowDb: Float, eqPresDb: Float, deEssAmt: Float,
        gateThresh: Float, masterGain: Float,
        pingPong: Boolean, hold: Boolean, onlyEcho: Boolean, bypass: Boolean
    )
    private external fun nativeClearTails()
    private external fun nativeGetInMeter(): Float
    private external fun nativeGetOutMeter(): Float

    // DSP Parameters
    private var echoLevel = 0.55f
    private var feedback = 0.48f
    private var delayMs = 380f
    private var reverbMix = 0.32f
    private var reverbDecay = 0.82f
    private var reverbDamp = 0.35f
    private var eqLowDb = 2.0f
    private var eqPresDb = 3.5f
    private var deEssAmt = 0.65f
    private var gateThresh = 0.0025f
    private var masterGain = 1.0f
    private var pingPong = true
    private var hold = false
    private var onlyEcho = false
    private var bypass = false
    private var screenAlwaysOn = false
    private var presetIdx = 1

    // Audio Thread & Recording
    @Volatile private var isAudioRunning = false
    @Volatile private var isRecording = false
    private var audioThread: Thread? = null
    private val pcmLock = Any()
    private var wavBuffer = ByteArrayOutputStream()

    // UI References
    private lateinit var inLeds: List<View>
    private lateinit var outLeds: List<View>
    private lateinit var checkLed: View
    private lateinit var knobLevel: RotaryKnobView
    private lateinit var knobFeedback: RotaryKnobView
    private lateinit var knobTime: RotaryKnobView
    private lateinit var knobMode: RotaryKnobView
    private lateinit var txtLevel: TextView
    private lateinit var txtFeedback: TextView
    private lateinit var txtTime: TextView
    private lateinit var txtMode: TextView
    private lateinit var btnMic: TextView
    private lateinit var txtMicSub: TextView
    private lateinit var btnRec: TextView
    private lateinit var txtRecSub: TextView
    private lateinit var btnStereo: TextView
    private lateinit var btnHold: TextView
    private lateinit var tabDryEcho: TextView
    private lateinit var tabOnlyEcho: TextView
    private lateinit var btnScreenOn: TextView
    private lateinit var txtPresetLabel: TextView
    private lateinit var btnTapTempo: TextView
    private lateinit var drawerContainer: FrameLayout
    private lateinit var drawerHome: LinearLayout
    private lateinit var drawerReverb: LinearLayout
    private lateinit var drawerPresets: LinearLayout
    private lateinit var drawerEq: LinearLayout
    private lateinit var drawerSettings: LinearLayout

    private var lastTapTime = 0L
    private val uiHandler = Handler(Looper.getMainLooper())
    private val meterTicker = object : Runnable {
        override fun run() {
            val inV = if (isAudioRunning) nativeGetInMeter() else 0f
            val outV = if (isAudioRunning) nativeGetOutMeter() else 0f
            updateLedRow(inLeds, inV)
            updateLedRow(outLeds, outV)
            uiHandler.postDelayed(this, 45)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0B0F17")
        window.navigationBarColor = Color.parseColor("#0B0F17")
        nativeInit(SAMPLE_RATE.toFloat())
        buildUI()
        applyNaatPreset(1)
        uiHandler.post(meterTicker)
    }

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacks(meterTicker)
        stopAudioEngine()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundBg(fill: String, radiusDp: Int, stroke: String? = null, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fill))
            cornerRadius = dp(radiusDp).toFloat()
            if (stroke != null) setStroke(dp(strokeDp), Color.parseColor(stroke))
        }
    }

    private fun pushParams() {
        nativeSetParams(
            echoLevel, feedback, delayMs,
            reverbMix, reverbDecay, reverbDamp,
            eqLowDb, eqPresDb, deEssAmt,
            gateThresh, masterGain,
            pingPong, hold, onlyEcho, bypass
        )
    }

    private fun toggleScreenAlwaysOn() {
        screenAlwaysOn = !screenAlwaysOn
        if (screenAlwaysOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            btnScreenOn.text = "☀ SCREEN\nALWAYS ON"
            btnScreenOn.background = roundBg("#FEF3C7", 10, "#F59E0B", 2)
            btnScreenOn.setTextColor(Color.parseColor("#92400E"))
            Toast.makeText(this, "Screen Always ON Enabled", Toast.LENGTH_SHORT).show()
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            btnScreenOn.text = "☀ SCREEN\nAUTO OFF"
            btnScreenOn.background = roundBg("#FFFFFF", 10, "#CBD5E1", 1)
            btnScreenOn.setTextColor(Color.parseColor("#1E293B"))
        }
    }

    private fun applyNaatPreset(index: Int) {
        presetIdx = index
        when (index) {
            0 -> { // SOFT NAAT
                echoLevel = 0.42f; feedback = 0.36f; delayMs = 310f
                reverbMix = 0.24f; reverbDecay = 0.76f; eqLowDb = 2.5f; eqPresDb = 2.5f
                txtMode.text = "SOFT NAAT"
                txtPresetLabel.text = "PRESET 1 • SOFT NAAT"
            }
            1 -> { // STUDIO NAAT PRO
                echoLevel = 0.55f; feedback = 0.48f; delayMs = 380f
                reverbMix = 0.32f; reverbDecay = 0.82f; eqLowDb = 2.0f; eqPresDb = 3.5f
                txtMode.text = "STUDIO PRO"
                txtPresetLabel.text = "PRESET 2 • STUDIO NAAT PRO"
            }
            else -> { // GRAND MAHFIL
                echoLevel = 0.66f; feedback = 0.58f; delayMs = 490f
                reverbMix = 0.46f; reverbDecay = 0.88f; eqLowDb = 3.0f; eqPresDb = 4.0f
                txtMode.text = "MAHFIL"
                txtPresetLabel.text = "PRESET 3 • GRAND MAHFIL"
            }
        }
        knobLevel.setNormalized(echoLevel)
        knobFeedback.setNormalized(feedback / 0.88f)
        knobTime.setNormalized((delayMs - 80f) / 1120f)
        knobMode.setNormalized(index / 2f)
        txtLevel.text = "${(echoLevel * 100).toInt()}%"
        txtFeedback.text = "${(feedback * 100).toInt()}%"
        txtTime.text = "${delayMs.toInt()}ms"
        val bpm = (60000f / delayMs).toInt()
        btnTapTempo.text = "● TAP TEMPO ($bpm BPM • ${delayMs.toInt()}ms)"
        pushParams()
    }

    private fun buildUI() {
        val outer = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F17"))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg("#F3EFE2", 24, "#1E2530", 3)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }

        // --- TOP DSP HEAD ---
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg("#161E29", 16)
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val metersCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f)
        }
        inLeds = addMeterRow(metersCol, "IN ")
        outLeds = addMeterRow(metersCol, "OUT")
        topRow.addView(metersCol)

        val checkCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f)
        }
        checkCol.addView(TextView(this).apply {
            text = "CHECK"; textSize = 9.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#CBD5E1"))
        })
        checkLed = View(this).apply {
            background = roundBg("#451A1A", 10, "#1E293B", 1)
            layoutParams = LinearLayout.LayoutParams(dp(13), dp(13)).apply { topMargin = dp(4) }
        }
        checkCol.addView(checkLed)
        topRow.addView(checkCol)

        topRow.addView(TextView(this).apply {
            text = "ULTIMATE NAAT\n32-BIT • 48kHz"
            textSize = 9.5f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.END
            setTextColor(Color.parseColor("#5CC8F8"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f)
        })
        head.addView(topRow)

        // 4 Knobs Row
        val knobsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val k1 = makeKnobCol("E. LEVEL", "55%") { norm ->
            echoLevel = norm
            txtLevel.text = "${(echoLevel * 100).toInt()}%"
            pushParams()
        }
        knobLevel = k1.first; txtLevel = k1.second
        knobsRow.addView(k1.third)

        val k2 = makeKnobCol("FEEDBACK", "48%") { norm ->
            feedback = norm * 0.88f
            txtFeedback.text = "${(feedback * 100).toInt()}%"
            pushParams()
        }
        knobFeedback = k2.first; txtFeedback = k2.second
        knobsRow.addView(k2.third)

        val k3 = makeKnobCol("TIME", "380ms") { norm ->
            delayMs = 80f + norm * 1120f
            txtTime.text = "${delayMs.toInt()}ms"
            val bpm = (60000f / delayMs).toInt()
            btnTapTempo.text = "● TAP TEMPO ($bpm BPM • ${delayMs.toInt()}ms)"
            pushParams()
        }
        knobTime = k3.first; txtTime = k3.second
        knobsRow.addView(k3.third)

        val k4 = makeKnobCol("MODE", "STUDIO PRO") { norm ->
            val idx = when {
                norm < 0.33f -> 0
                norm < 0.66f -> 1
                else -> 2
            }
            if (idx != presetIdx) applyNaatPreset(idx)
        }
        knobMode = k4.first; txtMode = k4.second
        knobsRow.addView(k4.third)
        head.addView(knobsRow)
        shell.addView(head)

        // --- MIDDLE BUTTONS MATRIX ---
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(10), dp(2), dp(4))
        }
        val recLbl = makeSideLabel("RECORD", "WAV 48kHz", false)
        txtRecSub = recLbl.second
        row1.addView(recLbl.first)

        btnRec = makePillBtn("● REC", "#2563EB") { toggleRecording() }
        row1.addView(btnRec)

        btnStereo = makePillBtn("L ↔ R", "#2563EB") {
            pingPong = !pingPong
            btnStereo.text = if (pingPong) "L ↔ R" else "MONO"
            btnStereo.background = roundBg(if (pingPong) "#2563EB" else "#475569", 9)
            pushParams()
        }
        row1.addView(btnStereo)
        row1.addView(makeSideLabel("PING-PONG", "Stereo", true).first)
        shell.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(8))
        }
        val micLbl = makeSideLabel("LIVE MIC", "Status: OFF", false)
        txtMicSub = micLbl.second
        row2.addView(micLbl.first)

        btnMic = makePillBtn("MIC OFF", "#475569") { toggleMic() }
        row2.addView(btnMic)

        btnHold = makePillBtn("HOLD", "#2563EB") {
            hold = !hold
            btnHold.background = roundBg(if (hold) "#D97706" else "#2563EB", 9)
            pushParams()
        }
        row2.addView(btnHold)
        row2.addView(makeSideLabel("HOLD", "Echo Loop", true).first)
        shell.addView(row2)

        // --- MIX TABS ---
        val mixBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg("#E4DEC9", 14)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        tabDryEcho = TextView(this).apply {
            text = "LIVE MIX (DRY + ECHO)"; textSize = 10f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(dp(6), dp(8), dp(6), dp(8))
            setTextColor(Color.WHITE); background = roundBg("#2563EB", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { setOnlyEchoMode(false) }
        }
        tabOnlyEcho = TextView(this).apply {
            text = "0ms MIXER (ONLY ECHO)"; textSize = 10f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(dp(6), dp(8), dp(6), dp(8))
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { setOnlyEchoMode(true) }
        }
        mixBar.addView(tabDryEcho); mixBar.addView(tabOnlyEcho)
        shell.addView(mixBar)

        // --- BRAND ROW + SCREEN ALWAYS ON BUTTON ---
        val brandRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(8))
        }
        btnScreenOn = TextView(this).apply {
            text = "☀ SCREEN\nAUTO OFF"; textSize = 9f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(dp(8), dp(6), dp(8), dp(6))
            setTextColor(Color.parseColor("#1E293B"))
            background = roundBg("#FFFFFF", 10, "#CBD5E1", 1)
            setOnClickListener { toggleScreenAlwaysOn() }
        }
        brandRow.addView(btnScreenOn)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "Digital Delay MAX"; textSize = 19f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#1E3A8A")); gravity = Gravity.CENTER
        })
        titleCol.addView(TextView(this).apply {
            text = "@madni • NAAT VOCAL DSP"; textSize = 9.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#475569")); gravity = Gravity.CENTER
        })
        brandRow.addView(titleCol)

        val btnClear = TextView(this).apply {
            text = "✦ TAIL\nCLEAN"; textSize = 9f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(dp(10), dp(6), dp(10), dp(6))
            setTextColor(Color.parseColor("#1E293B"))
            background = roundBg("#FFFFFF", 10, "#CBD5E1", 1)
            setOnClickListener {
                nativeClearTails()
                Toast.makeText(this@MainActivity, "Echo tail cleared", Toast.LENGTH_SHORT).show()
            }
        }
        brandRow.addView(btnClear)
        shell.addView(brandRow)

        // --- LOWER PEDAL PAD / DRAWERS ---
        drawerContainer = FrameLayout(this).apply {
            background = roundBg("#222B38", 18)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(185)
            )
        }

        // Drawer 1: Home Pedal Pad
        drawerHome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        }
        drawerHome.addView(TextView(this).apply {
            text = "DDM"; textSize = 30f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#5594A3B8")); gravity = Gravity.CENTER
        })
        txtPresetLabel = TextView(this).apply {
            text = "PRESET 2 • STUDIO NAAT PRO"; textSize = 11f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#5CC8F8")); gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(16))
        }
        drawerHome.addView(txtPresetLabel)
        btnTapTempo = TextView(this).apply {
            text = "● TAP TEMPO (158 BPM • 380ms)"; textSize = 12f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = roundBg("#131922", 12, "#334155", 1)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            setOnClickListener { handleTapTempo() }
        }
        drawerHome.addView(btnTapTempo)

        // Drawer 2: Reverb
        drawerReverb = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        addSlider(drawerReverb, "Studio Hall Reverb Mix", 32, 85) { p ->
            reverbMix = p / 100f; pushParams(); "$p%"
        }
        addSlider(drawerReverb, "Reverb Decay", 82, 91) { p ->
            reverbDecay = (45 + p * 0.46f) / 100f; pushParams(); "$p%"
        }
        addSlider(drawerReverb, "Warm HF Damping", 35, 75) { p ->
            reverbDamp = p / 100f; pushParams(); "$p%"
        }

        // Drawer 3: 3 Naat Presets
        drawerPresets = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        addPresetBtn(drawerPresets, "PRESET 1 – SOFT NAAT", "Gentle warm echo + subtle room") { applyNaatPreset(0) }
        addPresetBtn(drawerPresets, "PRESET 2 – STUDIO NAAT PRO", "Crystal presence + rich studio echo") { applyNaatPreset(1) }
        addPresetBtn(drawerPresets, "PRESET 3 – GRAND MAHFIL", "Deep hall reverb + spacious echo") { applyNaatPreset(2) }

        // Drawer 4: EQ & Clarity
        drawerEq = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        addSlider(drawerEq, "Vocal Warmth (240Hz)", 55, 100) { p ->
            eqLowDb = (p - 40) * 0.12f; pushParams(); String.format("%.1f dB", eqLowDb)
        }
        addSlider(drawerEq, "Crystal Presence (3.2kHz)", 65, 100) { p ->
            eqPresDb = (p - 30) * 0.12f; pushParams(); String.format("%.1f dB", eqPresDb)
        }
        addSlider(drawerEq, "Smooth De-Esser", 65, 100) { p ->
            deEssAmt = p / 100f; pushParams(); "$p%"
        }

        // Drawer 5: Settings
        drawerSettings = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        addSlider(drawerSettings, "Input Noise Gate", 25, 100) { p ->
            gateThresh = p * 0.00015f; pushParams(); "$p%"
        }
        addSlider(drawerSettings, "Master Output Gain", 100, 130) { p ->
            masterGain = p / 100f; pushParams(); "$p%"
        }

        drawerContainer.addView(drawerHome)
        drawerContainer.addView(drawerReverb)
        drawerContainer.addView(drawerPresets)
        drawerContainer.addView(drawerEq)
        drawerContainer.addView(drawerSettings)
        shell.addView(drawerContainer)

        // --- BOTTOM DOCK ---
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg("#131922", 14)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        lateinit var bypassBtn: TextView
        bypassBtn = makeDockBtn("⚡\nBYPASS") {
            bypass = !bypass
            bypassBtn.background = roundBg(if (bypass) "#7F1D1D" else "#1E2633", 10)
            pushParams()
        }
        dock.addView(bypassBtn)
        dock.addView(makeDockBtn("🌊\nREVERB") { showDrawer(drawerReverb) })
        dock.addView(makeDockBtn("⭐\nPRESETS") { showDrawer(drawerPresets) })
        dock.addView(makeDockBtn("🎚️\nEQ") { showDrawer(drawerEq) })
        dock.addView(makeDockBtn("⚙\nSETTINGS") { showDrawer(drawerSettings) })
        shell.addView(dock)

        // Tap DDM header to return to Home Pedal Pad
        titleCol.setOnClickListener { showDrawer(drawerHome) }

        root.addView(shell)
        outer.addView(root)
        setContentView(outer)
    }

    private fun showDrawer(target: View) {
        listOf(drawerHome, drawerReverb, drawerPresets, drawerEq, drawerSettings).forEach {
            it.visibility = if (it == target) View.VISIBLE else View.GONE
        }
    }

    private fun setOnlyEchoMode(only: Boolean) {
        onlyEcho = only
        tabDryEcho.background = if (!only) roundBg("#2563EB", 10) else null
        tabDryEcho.setTextColor(if (!only) Color.WHITE else Color.parseColor("#1E293B"))
        tabOnlyEcho.background = if (only) roundBg("#2563EB", 10) else null
        tabOnlyEcho.setTextColor(if (only) Color.WHITE else Color.parseColor("#1E293B"))
        pushParams()
    }

    private fun handleTapTempo() {
        val now = SystemClock.elapsedRealtime()
        if (lastTapTime > 0) {
            val diff = now - lastTapTime
            if (diff in 120..1200) {
                delayMs = diff.toFloat()
                knobTime.setNormalized((delayMs - 80f) / 1120f)
                txtTime.text = "${delayMs.toInt()}ms"
                val bpm = (60000f / delayMs).toInt()
                btnTapTempo.text = "● TAP TEMPO ($bpm BPM • ${delayMs.toInt()}ms)"
                pushParams()
            }
        }
        lastTapTime = now
    }

    private fun toggleMic() {
        if (!isAudioRunning) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
                return
            }
            startAudioEngine()
        } else {
            stopAudioEngine()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_MIC && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startAudioEngine()
        }
    }

    private fun startAudioEngine() {
        if (isAudioRunning) return
        isAudioRunning = true
        btnMic.text = "MIC LIVE"
        btnMic.background = roundBg("#10B981", 9)
        txtMicSub.text = "Status: LIVE"
        checkLed.background = roundBg("#EF4444", 10, "#1E293B", 1)

        audioThread = Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val frames = 256
            val minIn = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
            val minOut = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.UNPROCESSED,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
                maxOf(minIn, frames * 8)
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minOut, frames * 16))
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            val inBuf = FloatArray(frames)
            val outBuf = FloatArray(frames * 2)
            recorder.startRecording()
            track.play()

            while (isAudioRunning) {
                val read = recorder.read(inBuf, 0, frames, AudioRecord.READ_BLOCKING)
                if (read > 0) {
                    nativeProcess(inBuf, outBuf, read)
                    track.write(outBuf, 0, read * 2, AudioTrack.WRITE_BLOCKING)
                    if (isRecording) {
                        synchronized(pcmLock) {
                            for (i in 0 until read * 2) {
                                val s = (outBuf[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                                wavBuffer.write(s.toInt() and 0xFF)
                                wavBuffer.write((s.toInt() shr 8) and 0xFF)
                            }
                        }
                    }
                }
            }
            try { recorder.stop(); recorder.release() } catch (_: Exception) {}
            try { track.stop(); track.release() } catch (_: Exception) {}
        }.apply { start() }
    }

    private fun stopAudioEngine() {
        if (!isAudioRunning) return
        isAudioRunning = false
        try { audioThread?.join(500) } catch (_: Exception) {}
        audioThread = null
        btnMic.text = "MIC OFF"
        btnMic.background = roundBg("#475569", 9)
        txtMicSub.text = "Status: OFF"
        checkLed.background = roundBg("#451A1A", 10, "#1E293B", 1)
    }

    private fun toggleRecording() {
        if (!isRecording) {
            if (!isAudioRunning) toggleMic()
            synchronized(pcmLock) { wavBuffer = ByteArrayOutputStream() }
            isRecording = true
            btnRec.text = "■ STOP"
            btnRec.background = roundBg("#EF4444", 9)
            txtRecSub.text = "Recording..."
        } else {
            isRecording = false
            btnRec.text = "● REC"
            btnRec.background = roundBg("#2563EB", 9)
            txtRecSub.text = "Saved WAV"
            saveWavToMusic()
        }
    }

    private fun saveWavToMusic() {
        val pcmData: ByteArray
        synchronized(pcmLock) { pcmData = wavBuffer.toByteArray() }
        if (pcmData.isEmpty()) return
        val name = "Naat_Studio_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.wav"
        try {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, name)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/DigitalDelayMAX")
                }
            }
            val uri = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: return
            contentResolver.openOutputStream(uri)?.use { out ->
                val dos = DataOutputStream(out)
                val totalDataLen = pcmData.size + 36
                val byteRate = SAMPLE_RATE * 2 * 2
                dos.writeBytes("RIFF")
                dos.writeInt(Integer.reverseBytes(totalDataLen))
                dos.writeBytes("WAVEfmt ")
                dos.writeInt(Integer.reverseBytes(16))
                dos.writeShort(java.lang.Short.reverseBytes(1.toShort()).toInt())
                dos.writeShort(java.lang.Short.reverseBytes(2.toShort()).toInt())
                dos.writeInt(Integer.reverseBytes(SAMPLE_RATE))
                dos.writeInt(Integer.reverseBytes(byteRate))
                dos.writeShort(java.lang.Short.reverseBytes(4.toShort()).toInt())
                dos.writeShort(java.lang.Short.reverseBytes(16.toShort()).toInt())
                dos.writeBytes("data")
                dos.writeInt(Integer.reverseBytes(pcmData.size))
                dos.write(pcmData)
            }
            Toast.makeText(this, "Saved: Music/DigitalDelayMAX/$name", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {}
    }

    // --- UI HELPERS ---
    private fun addMeterRow(parent: LinearLayout, label: String): List<View> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        row.addView(TextView(this).apply {
            text = label; textSize = 9.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(dp(24), LinearLayout.LayoutParams.WRAP_CONTENT)
        })
        val leds = mutableListOf<View>()
        repeat(10) {
            val v = View(this).apply {
                background = roundBg("#273242", 2)
                layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { rightMargin = dp(3) }
            }
            leds.add(v); row.addView(v)
        }
        parent.addView(row)
        return leds
    }

    private fun updateLedRow(leds: List<View>, level: Float) {
        val lit = (level * 10).toInt().coerceIn(0, 10)
        for (i in leds.indices) {
            val col = when {
                i >= lit -> "#273242"
                i < 6 -> "#22C55E"
                i < 8 -> "#EAB308"
                else -> "#EF4444"
            }
            leds[i].background = roundBg(col, 2)
        }
    }

    private fun makeKnobCol(title: String, initVal: String, onChange: (Float) -> Unit): Triple<RotaryKnobView, TextView, LinearLayout> {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(this).apply {
            text = title; textSize = 9.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, 0, 0, dp(5))
        })
        val knob = RotaryKnobView(this, onChange).apply {
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        }
        val valTxt = TextView(this).apply {
            text = initVal; textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#5CC8F8"))
            setPadding(0, dp(5), 0, 0)
        }
        col.addView(knob); col.addView(valTxt)
        return Triple(knob, valTxt, col)
    }

    private fun makeSideLabel(title: String, sub: String, right: Boolean): Pair<LinearLayout, TextView> {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (right) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f)
        }
        col.addView(TextView(this).apply {
            text = title; textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#1E293B"))
        })
        val subTv = TextView(this).apply {
            text = sub; textSize = 9f; setTextColor(Color.parseColor("#64748B"))
        }
        col.addView(subTv)
        return Pair(col, subTv)
    }

    private fun makePillBtn(label: String, bgHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label; textSize = 11f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = roundBg(bgHex, 9)
            setPadding(dp(4), dp(10), dp(4), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f).apply {
                leftMargin = dp(4); rightMargin = dp(4)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeDockBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label; textSize = 9.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#CBD5E1")); gravity = Gravity.CENTER
            background = roundBg("#1E2633", 10)
            setPadding(dp(2), dp(7), dp(2), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(2); rightMargin = dp(2)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun addPresetBtn(parent: LinearLayout, title: String, sub: String, onClick: () -> Unit) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg("#151C26", 10, "#334155", 1)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
            setOnClickListener { onClick(); showDrawer(drawerHome) }
        }
        card.addView(TextView(this).apply { text = title; textSize = 11.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE) })
        card.addView(TextView(this).apply { text = sub; textSize = 9.5f; setTextColor(Color.parseColor("#94A3B8")) })
        parent.addView(card)
    }

    private fun addSlider(parent: LinearLayout, title: String, initVal: Int, maxVal: Int, onChange: (Int) -> String) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lbl = TextView(this).apply {
            text = title; textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valTv = TextView(this).apply {
            text = "$initVal%"; textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.parseColor("#5CC8F8"))
        }
        row.addView(lbl); row.addView(valTv)
        parent.addView(row)
        val sb = SeekBar(this).apply {
            max = maxVal; progress = initVal
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { valTv.text = onChange(p) }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        parent.addView(sb)
    }

    // Custom Cyan Rotary Knob
    class RotaryKnobView(ctx: Context, private val onChange: (Float) -> Unit) : View(ctx) {
        private var norm = 0.5f
        private var startY = 0f
        private var startNorm = 0.5f
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#243040") }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#47C1F7") }
        private val ptrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A"); strokeWidth = 7f; strokeCap = Paint.Cap.ROUND
        }

        fun setNormalized(v: Float) {
            norm = v.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f; val cy = height / 2f
            val r = minOf(cx, cy) - 2f
            canvas.drawCircle(cx, cy, r, ringPaint)
            canvas.drawCircle(cx, cy, r * 0.84f, fillPaint)
            val angleDeg = -225f + norm * 270f
            val rad = Math.toRadians(angleDeg.toDouble())
            val x1 = cx + (r * 0.28f) * cos(rad).toFloat()
            val y1 = cy + (r * 0.28f) * sin(rad).toFloat()
            val x2 = cx + (r * 0.74f) * cos(rad).toFloat()
            val y2 = cy + (r * 0.74f) * sin(rad).toFloat()
            canvas.drawLine(x1, y1, x2, y2, ptrPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    parent.requestDisallowInterceptTouchEvent(true)
                    startY = event.y; startNorm = norm
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val delta = (startY - event.y) / 260f
                    norm = (startNorm + delta).coerceIn(0f, 1f)
                    invalidate()
                    onChange(norm)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent.requestDisallowInterceptTouchEvent(false)
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
