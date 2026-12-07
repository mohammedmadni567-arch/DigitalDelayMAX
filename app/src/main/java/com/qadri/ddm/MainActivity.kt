package com.qadri.ddm

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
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
        private const val REQ_MIC = 101
        val MODE_LABELS = arrayOf("50", "200", "800", "3.2s", "ANLG", "TAPE", "MOD", "WARM")
        val MODE_DISPLAY = arrayOf("50ms", "200ms", "800ms", "3.2s", "ANLG", "TAPE", "MOD", "WARM")
    }

    private external fun nativeInit(sampleRate: Float)
    private external fun nativeStartAudio(): Boolean
    private external fun nativeStopAudio()
    private external fun nativeGetSampleRate(): Int
    private external fun nativeSetParams(
        echoLevel: Float, feedback: Float, delayMs: Float,
        reverbMix: Float, reverbDecay: Float, reverbDamp: Float,
        micGain: Float, gateThresh: Float, masterGain: Float,
        shortMs: Float, shortMix: Float,
        eqLowDb: Float, eqMidDb: Float, eqHighDb: Float,
        pingPong: Boolean, hold: Boolean, pakistaniMode: Boolean,
        autoBeat: Boolean, bypass: Boolean
    )
    private external fun nativeClearTails()
    private external fun nativeGetInMeter(): Float
    private external fun nativeGetOutMeter(): Float
    private external fun nativeGetDetectedDelayMs(): Float
    private external fun nativeSetRecording(enabled: Boolean)
    private external fun nativeDrainRecording(): ShortArray

    // DSP Parameters
    private var echoLevel = 0.55f
    private var feedback = 0.48f
    private var delayMs = 380f
    private var reverbMix = 0.32f
    private var reverbDecay = 0.82f
    private var reverbDamp = 0.35f
    private var micGain = 2.2f
    private var gateThresh = 0.0035f
    private var masterGain = 1.0f
    private var shortMs = 115f
    private var shortMix = 0.38f
    private var eqLowDb = -2.0f   // Halki aawaz (cuts heavy boominess)
    private var eqMidDb = 3.0f    // Mithaas / Surili sweetness
    private var eqHighDb = 1.5f   // Soft studio air / clarity
    private var pingPong = true
    private var hold = false
    private var pakistaniMode = false
    private var autoBeat = false
    private var bypass = false
    private var screenAlwaysOn = false
    private var modeIdx = 2

    private var isAudioRunning = false
    @Volatile private var isRecording = false
    private var recDrainThread: Thread? = null
    private var wavBuffer = ByteArrayOutputStream()

    // UI References
    private lateinit var inLeds: List<View>
    private lateinit var outLeds: List<View>
    private lateinit var checkLed: View
    private lateinit var knobLevel: RotaryKnobView
    private lateinit var knobFeedback: RotaryKnobView
    private lateinit var knobTime: RotaryKnobView
    private lateinit var knobMode: ModeRingKnobView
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
    private lateinit var tabBossDd: TextView
    private lateinit var tabPakEcho: TextView
    private lateinit var btnScreenOn: TextView
    private lateinit var btnTapTempo: TextView
    private lateinit var btnPakTapTempo: TextView
    private lateinit var btnAutoBeat: TextView
    private lateinit var drawerContainer: FrameLayout
    private lateinit var drawerHome: LinearLayout
    private lateinit var drawerPakistani: LinearLayout
    private lateinit var drawerReverb: LinearLayout
    private lateinit var drawerPresets: LinearLayout
    private lateinit var drawerEq: LinearLayout
    private lateinit var drawerSettings: LinearLayout

    private var lastTapTime = 0L
    private var currentDrawer: View? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private val meterTicker = object : Runnable {
        override fun run() {
            val inV = if (isAudioRunning) nativeGetInMeter() else 0f
            val outV = if (isAudioRunning) nativeGetOutMeter() else 0f
            updateLedRow(inLeds, inV)
            updateLedRow(outLeds, outV)
            if (isAudioRunning && pakistaniMode && autoBeat) {
                val detMs = nativeGetDetectedDelayMs().toInt().coerceIn(280, 600)
                val bpm = 60000 / detMs
                txtTime.text = "${detMs}ms"
                btnAutoBeat.text = "AUTO: ON ($bpm BPM)"
            }
            uiHandler.postDelayed(this, 45)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0B0F17")
        window.navigationBarColor = Color.parseColor("#0B0F17")
        nativeInit(48000f)
        buildUI()
        applyMode(2)
        uiHandler.post(meterTicker)
    }

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacks(meterTicker)
        stopRecordingIfActive()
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
            micGain, gateThresh, masterGain,
            shortMs, shortMix,
            eqLowDb, eqMidDb, eqHighDb,
            pingPong, hold, pakistaniMode,
            autoBeat, bypass
        )
    }

    private fun toggleScreenAlwaysOn() {
        screenAlwaysOn = !screenAlwaysOn
        if (screenAlwaysOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            btnScreenOn.text = "Keep Screen ON: ON"
            btnScreenOn.background = roundBg("#10B981", 10)
            btnScreenOn.setTextColor(Color.WHITE)
            Toast.makeText(this, "Screen Always ON Enabled", Toast.LENGTH_SHORT).show()
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            btnScreenOn.text = "Keep Screen ON: OFF"
            btnScreenOn.background = roundBg("#334155", 10)
            btnScreenOn.setTextColor(Color.parseColor("#E2E8F0"))
            Toast.makeText(this, "Screen Always ON Disabled", Toast.LENGTH_SHORT).show()
        }
    }

    private fun applyMode(idx: Int) {
        modeIdx = idx.coerceIn(0, 7)
        knobMode.setModeIndex(modeIdx)
        txtMode.text = MODE_DISPLAY[modeIdx]
        when (modeIdx) {
            0 -> { delayMs = 50f; reverbMix = 0.20f }
            1 -> { delayMs = 200f; reverbMix = 0.26f }
            2 -> { delayMs = 380f; reverbMix = 0.32f }
            3 -> { delayMs = 850f; reverbMix = 0.42f }
            4 -> { delayMs = 340f; reverbDamp = 0.50f }
            5 -> { delayMs = 420f; reverbDamp = 0.55f; feedback = 0.54f }
            6 -> { delayMs = 390f; reverbMix = 0.40f }
            7 -> { delayMs = 460f; reverbMix = 0.44f }
        }
        syncTimeDisplays()
        pushParams()
    }

    private fun applyS100Preset(eLvl: Float, fb: Float, longMs: Float, sMs: Float, sMix: Float, revM: Float, revD: Float) {
        echoLevel = eLvl; feedback = fb; delayMs = longMs
        shortMs = sMs; shortMix = sMix; reverbMix = revM; reverbDecay = revD
        knobLevel.setNormalized(echoLevel)
        knobFeedback.setNormalized(feedback / 0.88f)
        txtLevel.text = "${(echoLevel * 100).toInt()}%"
        txtFeedback.text = "${(feedback * 100).toInt()}%"
        syncTimeDisplays()
        setEchoEngineTab(true)
    }

    private fun syncTimeDisplays() {
        knobTime.setNormalized(((delayMs - 50f) / 1150f).coerceIn(0f, 1f))
        txtTime.text = "${delayMs.toInt()}ms"
        val bpm = (60000f / delayMs).toInt()
        btnTapTempo.text = "●  TAP TEMPO ($bpm BPM)"
        btnPakTapTempo.text = "● TAP TEMPO ($bpm)"
    }

    private fun setEchoEngineTab(isPak: Boolean) {
        pakistaniMode = isPak
        tabBossDd.background = if (!isPak) roundBg("#2563EB", 15) else null
        tabBossDd.setTextColor(if (!isPak) Color.WHITE else Color.parseColor("#1E293B"))
        tabPakEcho.background = if (isPak) roundBg("#2563EB", 15) else null
        tabPakEcho.setTextColor(if (isPak) Color.WHITE else Color.parseColor("#1E293B"))
        showDrawer(if (isPak) drawerPakistani else drawerHome)
        pushParams()
    }

    private fun buildUI() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B0F17"))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg("#F3EFE2", 24, "#1E2530", 3)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        // --- TOP DSP HEAD ---
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg("#161E29", 18)
            setPadding(dp(10), dp(10), dp(10), dp(12))
        }
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val metersCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f)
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
            text = "CHECK"; textSize = 10f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#CBD5E1"))
        })
        checkLed = View(this).apply {
            background = roundBg("#451A1A", 10, "#1E293B", 1)
            layoutParams = LinearLayout.LayoutParams(dp(13), dp(13)).apply { topMargin = dp(4) }
        }
        checkCol.addView(checkLed)
        topRow.addView(checkCol)

        topRow.addView(TextView(this).apply {
            text = "8-MODE PRO\nBOSS DSP"
            textSize = 10f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.END
            setTextColor(Color.parseColor("#5CC8F8"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f)
        })
        head.addView(topRow)

        // ALL 4 KNOBS EXACT SAME 54dp SIZE
        val knobsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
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
            delayMs = 50f + norm * 1150f
            syncTimeDisplays()
            pushParams()
        }
        knobTime = k3.first; txtTime = k3.second
        knobsRow.addView(k3.third)

        val modeCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.25f)
        }
        modeCol.addView(TextView(this).apply {
            text = "MODE"; textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E2E8F0"))
        })
        knobMode = ModeRingKnobView(this, dp(54).toFloat()) { idx -> applyMode(idx) }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(92))
        }
        txtMode = TextView(this).apply {
            text = "800ms"; textSize = 11.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#5CC8F8"))
        }
        modeCol.addView(knobMode); modeCol.addView(txtMode)
        knobsRow.addView(modeCol)
        head.addView(knobsRow)
        shell.addView(head)

        // --- MIDDLE BUTTONS MATRIX ---
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(12), dp(2), dp(5))
        }
        val recLbl = makeSideLabel("RECORD", "WAV Studio", false)
        txtRecSub = recLbl.second
        row1.addView(recLbl.first)

        btnRec = makePillBtn("• REC", "#2563EB") { toggleRecording() }
        row1.addView(btnRec)

        btnStereo = makePillBtn("L ↔ R", "#2563EB") {
            pingPong = !pingPong
            btnStereo.text = if (pingPong) "L ↔ R" else "MONO"
            btnStereo.background = roundBg(if (pingPong) "#2563EB" else "#475569", 10)
            pushParams()
        }
        row1.addView(btnStereo)
        row1.addView(makeSideLabel("PING-PONG", "Stereo", true).first)
        shell.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(5), dp(2), dp(10))
        }
        val micLbl = makeSideLabel("LIVE MIC", "Status: OFF", false)
        txtMicSub = micLbl.second
        row2.addView(micLbl.first)

        btnMic = makePillBtn("MIC OFF", "#475569") { toggleMic() }
        row2.addView(btnMic)

        btnHold = makePillBtn("HOLD", "#2563EB") {
            hold = !hold
            btnHold.background = roundBg(if (hold) "#D97706" else "#2563EB", 10)
            pushParams()
        }
        row2.addView(btnHold)
        row2.addView(makeSideLabel("HOLD", "Echo Loop", true).first)
        shell.addView(row2)

        // --- ENGINE TABS: BOSS DD vs S100 PAKISTANI ECHO ---
        val mixBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg("#E4DEC9", 18)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        tabBossDd = TextView(this).apply {
            text = "BOSS DD ECHO"; textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(dp(6), dp(9), dp(6), dp(9))
            setTextColor(Color.WHITE); background = roundBg("#2563EB", 15)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { setEchoEngineTab(false) }
        }
        tabPakEcho = TextView(this).apply {
            text = "S100 PAKISTANI"; textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(dp(6), dp(9), dp(6), dp(9))
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { setEchoEngineTab(true) }
        }
        mixBar.addView(tabBossDd); mixBar.addView(tabPakEcho)
        shell.addView(mixBar)

        // --- CLEAN BRANDING HEADER ---
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(10))
            setOnClickListener { showDrawer(if (pakistaniMode) drawerPakistani else drawerHome) }
        }
        titleCol.addView(TextView(this).apply {
            text = "Digital Delay MAX"; textSize = 24f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#1E3A8A")); gravity = Gravity.CENTER
        })
        titleCol.addView(TextView(this).apply {
            text = "@madni • PRO DSP ENGINE"; textSize = 11f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#475569")); gravity = Gravity.CENTER
        })
        shell.addView(titleCol)

        // --- LOWER PEDAL PAD / DRAWERS ---
        drawerContainer = FrameLayout(this).apply {
            background = roundBg("#222B38", 18)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        // Drawer 1: BOSS DD Home Pad (Tap anywhere on black pad for Tap Tempo)
        drawerHome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { handleTapTempo() }
        }
        val ddmSpacer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        ddmSpacer.addView(TextView(this).apply {
            text = "DDM"; textSize = 38f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#5594A3B8")); gravity = Gravity.CENTER
        })
        ddmSpacer.addView(TextView(this).apply {
            text = "DIGITAL DELAY MAX"; textSize = 14f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#7794A3B8")); gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, 0)
        })
        drawerHome.addView(ddmSpacer)

        btnTapTempo = TextView(this).apply {
            text = "●  TAP TEMPO (158 BPM)"; textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = roundBg("#131922", 18, "#334155", 1)
            setPadding(dp(12), dp(13), dp(12), dp(13))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            setOnClickListener { handleTapTempo() }
        }
        drawerHome.addView(btnTapTempo)

        // Drawer 2: S100 PAKISTANI ECHO
        drawerPakistani = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        drawerPakistani.addView(TextView(this).apply {
            text = "S100 DUAL ECHO (SHORT BODY + LONG TAIL)"
            textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#5CC8F8")); gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        })
        addSlider(drawerPakistani, "S100 Short Echo Time (Body)", 41, 100) { p ->
            shortMs = 70f + (p / 100f) * 110f
            pushParams()
            "${shortMs.toInt()}ms"
        }
        addSlider(drawerPakistani, "S100 Short Echo Mix", 48, 100) { p ->
            shortMix = (p / 100f) * 0.80f
            pushParams()
            "$p%"
        }

        val pakTempoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        btnPakTapTempo = TextView(this).apply {
            text = "● TAP TEMPO (158)"; textSize = 11f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = roundBg("#131922", 12, "#334155", 1)
            setPadding(dp(6), dp(12), dp(6), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(4)
            }
            setOnClickListener {
                if (autoBeat) {
                    autoBeat = false
                    btnAutoBeat.background = roundBg("#334155", 12)
                    btnAutoBeat.setTextColor(Color.parseColor("#E2E8F0"))
                    btnAutoBeat.text = "AUTO: OFF"
                }
                handleTapTempo()
            }
        }
        btnAutoBeat = TextView(this).apply {
            text = "AUTO: OFF"; textSize = 11f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E2E8F0")); gravity = Gravity.CENTER
            background = roundBg("#334155", 12)
            setPadding(dp(6), dp(12), dp(6), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(4)
            }
            setOnClickListener {
                autoBeat = !autoBeat
                if (autoBeat) {
                    background = roundBg("#10B981", 12)
                    setTextColor(Color.WHITE)
                    text = "AUTO: ON"
                } else {
                    background = roundBg("#334155", 12)
                    setTextColor(Color.parseColor("#E2E8F0"))
                    text = "AUTO: OFF"
                }
                pushParams()
            }
        }
        pakTempoRow.addView(btnPakTapTempo)
        pakTempoRow.addView(btnAutoBeat)
        drawerPakistani.addView(pakTempoRow)

        // Drawer 3: Reverb
        drawerReverb = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        addSlider(drawerReverb, "Studio Hall Reverb Mix", 32, 85) { p ->
            reverbMix = p / 100f; pushParams(); "$p%"
        }
        addSlider(drawerReverb, "Reverb Decay", 82, 91) { p ->
            reverbDecay = (45 + p * 0.46f) / 100f; pushParams(); "$p%"
        }
        addSlider(drawerReverb, "Warm HF Damping", 35, 70) { p ->
            reverbDamp = p / 100f; pushParams(); "$p%"
        }

        // Drawer 4: Presets
        drawerPresets = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        addPresetBtn(drawerPresets, "S100 MAHFIL DEEP", "Warm 115ms Short + 460ms Long + Hall") {
            applyS100Preset(0.60f, 0.56f, 460f, 115f, 0.40f, 0.42f, 0.87f)
        }
        addPresetBtn(drawerPresets, "S100 STUDIO CLEAN", "Tight 95ms Short + 370ms Long + Studio Room") {
            applyS100Preset(0.54f, 0.48f, 370f, 95f, 0.34f, 0.32f, 0.81f)
        }
        addPresetBtn(drawerPresets, "S100 WIDE SOULFUL", "Lush 130ms Short + 500ms Long + Deep Hall") {
            applyS100Preset(0.62f, 0.58f, 500f, 130f, 0.42f, 0.45f, 0.88f)
        }

        // Drawer 5: Vocal EQ (Mithaas + Light Weight + Clarity)
        drawerEq = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        addSlider(drawerEq, "Bass / Bhaari-pan (280Hz)", 33, 100) { p ->
            eqLowDb = -6.0f + (p / 100f) * 12.0f // -6dB to +6dB (default -2.0dB light)
            pushParams()
            String.format("%+.1f dB", eqLowDb)
        }
        addSlider(drawerEq, "Mithaas / Surili (3.5kHz)", 75, 100) { p ->
            eqMidDb = -6.0f + (p / 100f) * 12.0f // -6dB to +6dB (default +3.0dB sweet)
            pushParams()
            String.format("%+.1f dB", eqMidDb)
        }
        addSlider(drawerEq, "Air / Saaf Clarity (7.2kHz)", 62, 100) { p ->
            eqHighDb = -6.0f + (p / 100f) * 12.0f // -6dB to +6dB (default +1.5dB crisp)
            pushParams()
            String.format("%+.1f dB", eqHighDb)
        }

        // Drawer 6: Settings
        drawerSettings = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        btnScreenOn = TextView(this).apply {
            text = "Keep Screen ON: OFF"; textSize = 11.5f; typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setTextColor(Color.parseColor("#E2E8F0"))
            background = roundBg("#334155", 10); setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            setOnClickListener { toggleScreenAlwaysOn() }
        }
        drawerSettings.addView(btnScreenOn)

        addSlider(drawerSettings, "Dynamic Mic Gain (Loudness)", 35, 100) { p ->
            micGain = 0.8f + (p / 100f) * 5.2f
            pushParams()
            String.format("%.1fx", micGain)
        }
        addSlider(drawerSettings, "Hiss / Noise Reducer", 30, 100) { p ->
            gateThresh = p * 0.00022f
            pushParams()
            "$p%"
        }
        addSlider(drawerSettings, "Master Output Gain", 100, 140) { p ->
            masterGain = p / 100f; pushParams(); "$p%"
        }

        drawerContainer.addView(drawerHome)
        drawerContainer.addView(drawerPakistani)
        drawerContainer.addView(drawerReverb)
        drawerContainer.addView(drawerPresets)
        drawerContainer.addView(drawerEq)
        drawerContainer.addView(drawerSettings)
        currentDrawer = drawerHome
        shell.addView(drawerContainer)

        root.addView(shell)

        // --- BOTTOM DOCK (CLEAR replaced with EQ) ---
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundBg("#131922", 14)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        lateinit var bypassBtn: TextView
        bypassBtn = makeDockBtn("⚡\nBYPASS") {
            bypass = !bypass
            bypassBtn.background = roundBg(if (bypass) "#7F1D1D" else "#1E2633", 10)
            pushParams()
        }
        dock.addView(bypassBtn)
        dock.addView(makeDockBtn("🌊\nREVERB") { toggleDrawer(drawerReverb) })
        dock.addView(makeDockBtn("⭐\nPRESETS") { toggleDrawer(drawerPresets) })
        dock.addView(makeDockBtn("🎚️\nEQ") { toggleDrawer(drawerEq) })
        dock.addView(makeDockBtn("⚙\nSETTINGS") { toggleDrawer(drawerSettings) })
        root.addView(dock)

        setContentView(root)
    }

    private fun toggleDrawer(target: View) {
        val defaultDrawer = if (pakistaniMode) drawerPakistani else drawerHome
        if (currentDrawer == target) showDrawer(defaultDrawer) else showDrawer(target)
    }

    private fun showDrawer(target: View) {
        currentDrawer = target
        listOf(drawerHome, drawerPakistani, drawerReverb, drawerPresets, drawerEq, drawerSettings).forEach {
            it.visibility = if (it == target) View.VISIBLE else View.GONE
        }
    }

    private fun handleTapTempo() {
        drawerContainer.background = roundBg("#2A3546", 18, "#5CC8F8", 2)
        uiHandler.postDelayed({
            drawerContainer.background = roundBg("#222B38", 18)
        }, 90)

        val now = SystemClock.elapsedRealtime()
        if (lastTapTime > 0) {
            val diff = now - lastTapTime
            if (diff in 120..1200) {
                delayMs = diff.toFloat()
                syncTimeDisplays()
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
        val ok = nativeStartAudio()
        if (!ok) {
            Toast.makeText(this, "Oboe Ultra-Low Latency start failed", Toast.LENGTH_SHORT).show()
            return
        }
        isAudioRunning = true
        pushParams()
        val fsKhz = nativeGetSampleRate() / 1000
        btnMic.text = "MIC LIVE"
        btnMic.background = roundBg("#10B981", 10)
        txtMicSub.text = "LIVE (${fsKhz}kHz)"
        checkLed.background = roundBg("#EF4444", 10, "#1E293B", 1)
    }

    private fun stopAudioEngine() {
        if (!isAudioRunning) return
        stopRecordingIfActive()
        nativeStopAudio()
        isAudioRunning = false
        btnMic.text = "MIC OFF"
        btnMic.background = roundBg("#475569", 10)
        txtMicSub.text = "Status: OFF"
        checkLed.background = roundBg("#451A1A", 10, "#1E293B", 1)
    }

    private fun toggleRecording() {
        if (!isRecording) {
            if (!isAudioRunning) startAudioEngine()
            if (!isAudioRunning) return
            wavBuffer = ByteArrayOutputStream()
            isRecording = true
            nativeSetRecording(true)
            btnRec.text = "■ STOP"
            btnRec.background = roundBg("#EF4444", 10)
            txtRecSub.text = "Recording..."
            recDrainThread = Thread {
                while (isRecording) {
                    val chunk = nativeDrainRecording()
                    if (chunk.isNotEmpty()) {
                        for (s in chunk) {
                            val v = s.toInt()
                            wavBuffer.write(v and 0xFF)
                            wavBuffer.write((v shr 8) and 0xFF)
                        }
                    }
                    try { Thread.sleep(50) } catch (_: Exception) {}
                }
            }.apply { start() }
        } else {
            stopRecordingIfActive()
            saveWavToMusic()
        }
    }

    private fun stopRecordingIfActive() {
        if (!isRecording) return
        isRecording = false
        nativeSetRecording(false)
        try { recDrainThread?.join(300) } catch (_: Exception) {}
        val tail = nativeDrainRecording()
        for (s in tail) {
            val v = s.toInt()
            wavBuffer.write(v and 0xFF)
            wavBuffer.write((v shr 8) and 0xFF)
        }
        recDrainThread = null
        btnRec.text = "• REC"
        btnRec.background = roundBg("#2563EB", 10)
        txtRecSub.text = "WAV Studio"
    }

    private fun saveWavToMusic() {
        val pcmData = wavBuffer.toByteArray()
        if (pcmData.isEmpty()) return
        val fs = nativeGetSampleRate().coerceAtLeast(44100)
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
                val byteRate = fs * 2 * 2
                dos.writeBytes("RIFF")
                dos.writeInt(Integer.reverseBytes(totalDataLen))
                dos.writeBytes("WAVEfmt ")
                dos.writeInt(Integer.reverseBytes(16))
                dos.writeShort(java.lang.Short.reverseBytes(1.toShort()).toInt())
                dos.writeShort(java.lang.Short.reverseBytes(2.toShort()).toInt())
                dos.writeInt(Integer.reverseBytes(fs))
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

    private fun addMeterRow(parent: LinearLayout, label: String): List<View> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        row.addView(TextView(this).apply {
            text = label; textSize = 10f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(dp(26), LinearLayout.LayoutParams.WRAP_CONTENT)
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
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.95f)
        }
        col.addView(TextView(this).apply {
            text = title; textSize = 10.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, 0, 0, dp(16))
        })
        val knob = RotaryKnobView(this, onChange).apply {
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(54))
        }
        val valTxt = TextView(this).apply {
            text = initVal; textSize = 11.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#5CC8F8"))
            setPadding(0, dp(22), 0, 0)
        }
        col.addView(knob); col.addView(valTxt)
        return Triple(knob, valTxt, col)
    }

    private fun makeSideLabel(title: String, sub: String, right: Boolean): Pair<LinearLayout, TextView> {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (right) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.95f)
        }
        col.addView(TextView(this).apply {
            text = title; textSize = 11.5f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#1E293B"))
        })
        val subTv = TextView(this).apply {
            text = sub; textSize = 10f; setTextColor(Color.parseColor("#64748B"))
        }
        col.addView(subTv)
        return Pair(col, subTv)
    }

    private fun makePillBtn(label: String, bgHex: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label; textSize = 12f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = roundBg(bgHex, 10)
            setPadding(dp(4), dp(11), dp(4), dp(11))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f).apply {
                leftMargin = dp(4); rightMargin = dp(4)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeDockBtn(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label; textSize = 10f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#CBD5E1")); gravity = Gravity.CENTER
            background = roundBg("#1E2633", 10)
            setPadding(dp(2), dp(8), dp(2), dp(8))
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
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener { onClick() }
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

    class RotaryKnobView(ctx: Context, private val onChange: (Float) -> Unit) : View(ctx) {
        private var norm = 0.5f
        private var startY = 0f
        private var startNorm = 0.5f
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#243040") }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#5CC8F8") }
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
            canvas.drawCircle(cx, cy, r * 0.86f, fillPaint)
            val angleDeg = -225f + norm * 270f
            val rad = Math.toRadians(angleDeg.toDouble())
            val x1 = cx + (r * 0.25f) * cos(rad).toFloat()
            val y1 = cy + (r * 0.25f) * sin(rad).toFloat()
            val x2 = cx + (r * 0.78f) * cos(rad).toFloat()
            val y2 = cy + (r * 0.78f) * sin(rad).toFloat()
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

    class ModeRingKnobView(ctx: Context, private val knobDiameterPx: Float, private val onModeSelected: (Int) -> Unit) : View(ctx) {
        private var modeIndex = 2
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#243040") }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#5CC8F8") }
        private val ptrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A"); strokeWidth = 6.5f; strokeCap = Paint.Cap.ROUND
        }
        private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val angles = floatArrayOf(135f, 180f, 218f, 250f, 290f, 322f, 0f, 45f)

        fun setModeIndex(idx: Int) {
            modeIndex = idx.coerceIn(0, 7)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f + 2f
            val knobR = (knobDiameterPx / 2f) - 2f
            val labelR = knobR + (knobDiameterPx * 0.34f)

            txtPaint.textSize = knobDiameterPx * 0.165f
            for (i in 0 until 8) {
                val rad = Math.toRadians(angles[i].toDouble())
                val lx = cx + labelR * cos(rad).toFloat()
                val ly = cy + labelR * sin(rad).toFloat() + (txtPaint.textSize * 0.35f)
                txtPaint.color = if (i == modeIndex) Color.parseColor("#5CC8F8") else Color.parseColor("#94A3B8")
                canvas.drawText(MODE_LABELS[i], lx, ly, txtPaint)
            }

            canvas.drawCircle(cx, cy, knobR, ringPaint)
            canvas.drawCircle(cx, cy, knobR * 0.86f, fillPaint)
            val rad = Math.toRadians(angles[modeIndex].toDouble())
            val x1 = cx + (knobR * 0.25f) * cos(rad).toFloat()
            val y1 = cy + (knobR * 0.25f) * sin(rad).toFloat()
            val x2 = cx + (knobR * 0.78f) * cos(rad).toFloat()
            val y2 = cy + (knobR * 0.78f) * sin(rad).toFloat()
            canvas.drawLine(x1, y1, x2, y2, ptrPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.action == MotionEvent.ACTION_DOWN) {
                modeIndex = (modeIndex + 1) % 8
                invalidate()
                onModeSelected(modeIndex)
                return true
            }
            return super.onTouchEvent(event)
        }
    }
}
