package com.qadri.ddm

import android.Manifest
import android.app.AlertDialog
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
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : AppCompatActivity() {

    private var isRunning = false
    private var isRecording = false
    private var currentRecFile: File? = null

    // Delay state
    private var delayMs = 380f
    private var feedback = 0.48f
    private var echoMix = 0.55f
    private var delayMode = 1 // 0=50ms, 1=200ms, 2=800ms, 3=Analog, 4=Modulate
    private var pingPong = true
    private var holdLoop = false
    private var bypass = false
    private var lastTapTime = 0L
    private var bpm = 146

    // Reverb state (0=Off, 1=Room, 2=Hall, 3=Plate, 4=Masjid)
    private var revType = 2
    private var revSize = 0.55f
    private var revMix = 0.25f

    // 3-Band EQ state (-12..+12 dB)
    private var eqLow = 0.0f
    private var eqMid = 1.5f
    private var eqHigh = 2.0f

    // I/O & Noise Gate
    private var inGain = 1.2f
    private var outGain = 1.4f
    private var noiseGate = 0.012f
    private var wetOnly = false

    // UI references
    private lateinit var inMeter: LedMeterView
    private lateinit var outMeter: LedMeterView
    private lateinit var checkLed: View
    private lateinit var bypassLed: View
    private lateinit var bypassText: TextView

    private lateinit var knobLevel: RotaryKnobView
    private lateinit var knobFeedback: RotaryKnobView
    private lateinit var knobTime: RotaryKnobView
    private lateinit var knobMode: RotaryKnobView

    private lateinit var valLevel: TextView
    private lateinit var valFeedback: TextView
    private lateinit var valTime: TextView
    private lateinit var valMode: TextView

    private lateinit var btnRec: Button
    private lateinit var btnPingPong: Button
    private lateinit var btnTap: Button
    private lateinit var btnHold: Button
    private lateinit var txtBpm: TextView
    private lateinit var btnSingle: TextView
    private lateinit var btnDual: TextView
    private lateinit var navMicBtn: Button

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0F14"))
        }

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            isFillViewport = true
        }

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(14), dp(12), dp(14))
        }
        scroll.addView(page)

        // ================= CREAM PEDAL BODY =================
        val pedalBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#F2EBD9", 24, "#D7CEB8", 2)
            setPadding(dp(12), dp(12), dp(12), dp(16))
        }
        page.addView(pedalBody)

        // ---------- TOP DARK CONTROL PANEL ----------
        val topPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#191C22", 16, "#2C313C", 1)
            setPadding(dp(12), dp(12), dp(12), dp(14))
        }
        pedalBody.addView(topPanel)

        // Meters + Check LED row
        val topHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }

        val meterCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f)
        }
        inMeter = LedMeterView(this)
        outMeter = LedMeterView(this)
        meterCol.addView(makeMeterRow("IN", inMeter))
        meterCol.addView(makeMeterRow("OUT", outMeter))
        topHeader.addView(meterCol)

        val ledCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f)
        }
        val checkTxt = TextView(this).apply {
            text = "CHECK"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#CFD8DC"))
            gravity = Gravity.CENTER
        }
        checkLed = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { topMargin = dp(4) }
            background = roundedBg("#4A1515", 8, "#222222", 1)
        }
        ledCol.addView(checkTxt)
        ledCol.addView(checkLed)
        topHeader.addView(ledCol)

        val modeHint = TextView(this).apply {
            text = "ANALOG / MOD\nPRO DSP"
            textSize = 9f
            setTextColor(Color.parseColor("#80DEEA"))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topHeader.addView(modeHint)
        topPanel.addView(topHeader)

        // 4 Blue Knobs Row
        val knobRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        val k1 = makeKnobColumn("ECHO LEVEL", echoMix) { v ->
            echoMix = v
            syncAll()
        }
        knobLevel = k1.first; valLevel = k1.second

        val k2 = makeKnobColumn("FEEDBACK", feedback / 0.90f) { v ->
            feedback = v * 0.90f
            syncAll()
        }
        knobFeedback = k2.first; valFeedback = k2.second

        val k3 = makeKnobColumn("TIME", (delayMs - 50f) / 1450f) { v ->
            delayMs = 50f + v * 1450f
            bpm = (60000f / delayMs.coerceAtLeast(100f)).toInt()
            syncAll()
        }
        knobTime = k3.first; valTime = k3.second

        val k4 = makeKnobColumn("MODE", delayMode / 4f) { v ->
            delayMode = (v * 4f + 0.5f).toInt().coerceIn(0, 4)
            when (delayMode) {
                0 -> delayMs = 120f
                1 -> delayMs = 340f
                2 -> delayMs = 680f
            }
            syncAll()
        }
        knobMode = k4.first; valMode = k4.second

        knobRow.addView(k1.third)
        knobRow.addView(k2.third)
        knobRow.addView(k3.third)
        knobRow.addView(k4.third)
        topPanel.addView(knobRow)

        // ---------- MIDDLE CREAM CONTROLS ----------
        val midGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(14), dp(4), dp(10))
        }
        pedalBody.addView(midGrid)

        // Row 1: Record & Ping-Pong
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val recLbl = makeSideLabel("RECORD", "WAV Studio", Gravity.START)
        btnRec = makeBlueButton("● REC") { toggleRecording() }
        btnPingPong = makeBlueButton("L ↔ R") {
            pingPong = !pingPong
            syncAll()
        }
        val ppLbl = makeSideLabel("PING-PONG", "Stereo", Gravity.END)
        row1.addView(recLbl); row1.addView(btnRec); row1.addView(btnPingPong); row1.addView(ppLbl)
        midGrid.addView(row1)

        // Row 2: Tap Tempo & Hold Loop
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val tapLblWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tapLblWrap.addView(TextView(this).apply {
            text = "TAP TEMPO"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#1D3557"))
        })
        txtBpm = TextView(this).apply {
            text = "($bpm BPM)"
            textSize = 10f
            setTextColor(Color.parseColor("#457B9D"))
        }
        tapLblWrap.addView(txtBpm)

        btnTap = makeBlueButton("TAP") {
            val now = System.currentTimeMillis()
            val diff = now - lastTapTime
            lastTapTime = now
            if (diff in 120..1500) {
                delayMs = diff.toFloat()
                bpm = (60000f / delayMs).toInt()
                syncAll()
            }
        }
        btnHold = makeBlueButton("HOLD") {
            holdLoop = !holdLoop
            syncAll()
        }
        val holdLbl = makeSideLabel("HOLD", "Echo Loop", Gravity.END)
        row2.addView(tapLblWrap); row2.addView(btnTap); row2.addView(btnHold); row2.addView(holdLbl)
        midGrid.addView(row2)

        // Single / Dual (0ms Mixer) pill bar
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
            setOnClickListener { wetOnly = false; syncAll() }
        }
        btnDual = TextView(this).apply {
            text = "0ms MIXER (ONLY ECHO)"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { wetOnly = true; syncAll() }
        }
        pillWrap.addView(btnSingle)
        pillWrap.addView(btnDual)
        midGrid.addView(pillWrap)

        // Brand Title
        val titleTxt = TextView(this).apply {
            text = "Digital Delay MAX"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#1D4E89"))
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(2))
        }
        val signTxt = TextView(this).apply {
            text = "@madni  •  PRO DSP ENGINE"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#4A6FA5"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        }
        pedalBody.addView(titleTxt)
        pedalBody.addView(signTxt)

        // ---------- BOTTOM DDM FOOTSWITCH PEDAL ----------
        val footPedal = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundedBg("#22252C", 16, "#111318", 2)
            setPadding(dp(16), dp(22), dp(16), dp(18))
            setOnClickListener {
                if (!isRunning) {
                    toggleEngine()
                } else {
                    bypass = !bypass
                    syncAll()
                }
            }
        }
        footPedal.addView(TextView(this).apply {
            text = "DDM"
            textSize = 36f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#3B404C"))
            gravity = Gravity.CENTER
        })
        footPedal.addView(TextView(this).apply {
            text = "DIGITAL DELAY MAX"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#5C6370"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14))
        })

        val bypassPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = roundedBg("#15171C", 20, "#333842", 1)
            setPadding(dp(16), dp(6), dp(16), dp(6))
        }
        bypassLed = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).apply { rightMargin = dp(8) }
            background = roundedBg("#4A1515", 6)
        }
        bypassText = TextView(this).apply {
            text = "TAP TO START MIC"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#E0E0E0"))
        }
        bypassPill.addView(bypassLed)
        bypassPill.addView(bypassText)
        footPedal.addView(bypassPill)
        pedalBody.addView(footPedal)

        outer.addView(scroll)

        // ================= BOTTOM NAVIGATION BAR =================
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#14171F"))
            setPadding(dp(6), dp(8), dp(6), dp(10))
        }

        navMicBtn = makeNavBtn("🎙\nMIC OFF") { toggleEngine() }
        val navRev = makeNavBtn("🌊\nREVERB") { showReverbDialog() }
        val navPreset = makeNavBtn("⭐\nPRESETS") { showPresetsDialog() }
        val navEq = makeNavBtn("🎚\nEQ") { showEqDialog() }
        val navSet = makeNavBtn("⚙\nSETTINGS") { showSettingsDialog() }

        navBar.addView(navMicBtn)
        navBar.addView(navRev)
        navBar.addView(navPreset)
        navBar.addView(navEq)
        navBar.addView(navSet)
        outer.addView(navBar)

        setContentView(outer)
        syncAll()
        handler.post(meterRunnable)
    }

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
            meter.layoutParams = LinearLayout.LayoutParams(0, dp(12), 1f)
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
            setPadding(0, 0, 0, dp(4))
        })
        val knob = RotaryKnobView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            setValue(initVal)
            onValueChanged = onChange
        }
        val valTxt = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#4FC3F7"))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }
        col.addView(knob)
        col.addView(valTxt)
        return Triple(knob, valTxt, col)
    }

    private fun makeSideLabel(top: String, sub: String, grav: Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = grav
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(context).apply {
                text = top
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
            background = roundedBg("#2B59C3", 10, "#1A3A8A", 1)
            layoutParams = LinearLayout.LayoutParams(dp(74), dp(38)).apply {
                setMargins(dp(4), 0, dp(4), 0)
            }
            setPadding(0, 0, 0, 0)
            setOnClickListener { onClick() }
        }
    }

    private fun makeNavBtn(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#CFD8DC"))
            background = roundedBg("#222633", 10, "#32384A", 1)
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
            setPadding(0, dp(2), 0, dp(2))
            setOnClickListener { onClick() }
        }
    }

    private fun syncAll() {
        knobLevel.setValue(echoMix)
        knobFeedback.setValue((feedback / 0.90f).coerceIn(0f, 1f))
        knobTime.setValue(((delayMs - 50f) / 1450f).coerceIn(0f, 1f))
        knobMode.setValue((delayMode / 4f).coerceIn(0f, 1f))

        valLevel.text = "${(echoMix * 100).toInt()}%"
        valFeedback.text = "${(feedback * 100).toInt()}%"
        valTime.text = "${delayMs.toInt()}ms"
        val modeNames = arrayOf("50ms", "200ms", "800ms", "ANALOG", "MOD")
        valMode.text = modeNames[delayMode.coerceIn(0, 4)]
        txtBpm.text = "($bpm BPM)"

        btnPingPong.background = roundedBg(if (pingPong) "#1E88E5" else "#546E7A", 10)
        btnHold.background = roundedBg(if (holdLoop) "#E65100" else "#2B59C3", 10)
        btnRec.background = roundedBg(if (isRecording) "#D32F2F" else "#2B59C3", 10)
        btnRec.text = if (isRecording) "■ STOP" else "● REC"

        btnSingle.background = roundedBg(if (!wetOnly) "#2B59C3" else "#DDD5C2", 18)
        btnSingle.setTextColor(if (!wetOnly) Color.WHITE else Color.parseColor("#333333"))
        btnDual.background = roundedBg(if (wetOnly) "#2B59C3" else "#DDD5C2", 18)
        btnDual.setTextColor(if (wetOnly) Color.WHITE else Color.parseColor("#333333"))

        if (!isRunning) {
            checkLed.background = roundedBg("#4A1515", 8)
            bypassLed.background = roundedBg("#4A1515", 6)
            bypassText.text = "TAP TO START MIC"
            navMicBtn.text = "🎙\nMIC OFF"
            navMicBtn.background = roundedBg("#222633", 10, "#32384A", 1)
        } else if (bypass) {
            checkLed.background = roundedBg("#FF8F00", 8)
            bypassLed.background = roundedBg("#FF8F00", 6)
            bypassText.text = "BYPASS: ON (ECHO OFF)"
            navMicBtn.text = "🎙\nLIVE ON"
            navMicBtn.background = roundedBg("#1B5E20", 10, "#4CAF50", 1)
        } else {
            checkLed.background = roundedBg("#FF1744", 8)
            bypassLed.background = roundedBg("#00E676", 6)
            bypassText.text = "EFFECT ACTIVE (LIVE)"
            navMicBtn.text = "🎙\nLIVE ON"
            navMicBtn.background = roundedBg("#1B5E20", 10, "#4CAF50", 1)
        }

        setDelayParams(delayMs, feedback, echoMix, delayMode, pingPong, holdLoop, bypass)
        setReverbParams(revType, revSize, revMix)
        setEqParams(eqLow, eqMid, eqHigh)
        setIoParams(inGain, outGain, noiseGate, wetOnly)
    }

    private fun toggleEngine() {
        if (!isRunning) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
                return
            }
            if (startEngine()) {
                isRunning = true
                bypass = false
                syncAll()
            } else {
                Toast.makeText(this, "Audio Engine start nahi hua", Toast.LENGTH_SHORT).show()
            }
        } else {
            if (isRecording) toggleRecording()
            stopEngine()
            isRunning = false
            syncAll()
        }
    }

    private fun toggleRecording() {
        if (!isRunning) {
            Toast.makeText(this, "Pehle LIVE MIC start karein", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isRecording) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: filesDir
            val f = File(dir, "DDM_Pro_$stamp.wav")
            currentRecFile = f
            if (startRecording(f.absolutePath)) {
                isRecording = true
                syncAll()
                Toast.makeText(this, "Studio WAV Recording Started!", Toast.LENGTH_SHORT).show()
            }
        } else {
            stopRecording()
            isRecording = false
            syncAll()
            val src = currentRecFile
            if (src != null && src.exists()) {
                exportWavToMusic(src)
            }
        }
    }

    private fun exportWavToMusic(src: File) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, src.name)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/DigitalDelayMAX")
                }
            }
            val uri = contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(src).use { inp -> inp.copyTo(out) }
                }
                Toast.makeText(this, "Saved: Music/DigitalDelayMAX/${src.name}", Toast.LENGTH_LONG).show()
                return
            }
        } catch (_: Exception) {}
        Toast.makeText(this, "Saved: ${src.absolutePath}", Toast.LENGTH_LONG).show()
    }

    // ================= REVERB DIALOG =================
    private fun showReverbDialog() {
        val box = makeDialogBox()
        val types = arrayOf("OFF", "ROOM", "HALL", "PLATE", "MASJID / CATHEDRAL")
        val typeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btns = mutableListOf<Button>()

        fun refreshTypes() {
            for (i in btns.indices) {
                btns[i].background = roundedBg(if (revType == i) "#00ACC1" else "#2A2F3D", 8)
            }
        }

        for (i in types.indices) {
            val b = Button(this).apply {
                text = if (i == 4) "MASJID" else types[i]
                textSize = 9.5f
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { setMargins(dp(2), 0, dp(2), 0) }
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    revType = i
                    refreshTypes()
                    syncAll()
                }
            }
            btns.add(b)
            typeRow.addView(b)
        }
        refreshTypes()
        box.addView(typeRow)

        addDialogSlider(box, "REVERB SIZE / DECAY", 100, (revSize * 100).toInt(), { "$it%" }) { p ->
            revSize = (p / 100f).coerceIn(0.1f, 0.95f)
            syncAll()
        }
        addDialogSlider(box, "REVERB LEVEL (MIX)", 85, (revMix * 100).toInt(), { "$it%" }) { p ->
            revMix = p / 100f
            syncAll()
        }

        AlertDialog.Builder(this).setTitle("PRO REVERB ENGINE").setView(box).setPositiveButton("DONE", null).show()
    }

    // ================= 3-BAND EQ DIALOG =================
    private fun showEqDialog() {
        val box = makeDialogBox()
        addDialogSlider(box, "BASS (LOW 130Hz)", 24, (eqLow + 12).toInt(), { "${it - 12} dB" }) { p ->
            eqLow = (p - 12).toFloat()
            syncAll()
        }
        addDialogSlider(box, "VOCAL (MID 1.1kHz)", 24, (eqMid + 12).toInt(), { "${it - 12} dB" }) { p ->
            eqMid = (p - 12).toFloat()
            syncAll()
        }
        addDialogSlider(box, "CLARITY (TREBLE 4.8kHz)", 24, (eqHigh + 12).toInt(), { "${it - 12} dB" }) { p ->
            eqHigh = (p - 12).toFloat()
            syncAll()
        }

        AlertDialog.Builder(this)
            .setTitle("STUDIO 3-BAND EQ")
            .setView(box)
            .setNeutralButton("RESET EQ") { _, _ ->
                eqLow = 0f; eqMid = 0f; eqHigh = 0f
                syncAll()
            }
            .setPositiveButton("DONE", null)
            .show()
    }

    // ================= PRESETS DIALOG =================
    private fun showPresetsDialog() {
        val names = arrayOf(
            "1. MEHFIL PRO (BOSS DD-8 Warm)",
            "2. NAAT HALL (Deep Hall + Clear Vocal)",
            "3. MASJID ECHO (Wide Cathedral)",
            "4. STUDIO RECORDING (Clean & Tight)",
            "5. LONG STAGE ECHO (Big PA Sound)"
        )
        AlertDialog.Builder(this)
            .setTitle("SELECT PRO PRESET")
            .setItems(names) { _, which ->
                when (which) {
                    0 -> { delayMs = 380f; feedback = 0.48f; echoMix = 0.55f; delayMode = 3; pingPong = true; revType = 2; revSize = 0.55f; revMix = 0.25f; eqLow = 0f; eqMid = 2f; eqHigh = 2.5f }
                    1 -> { delayMs = 430f; feedback = 0.54f; echoMix = 0.58f; delayMode = 1; pingPong = true; revType = 2; revSize = 0.72f; revMix = 0.38f; eqLow = -1f; eqMid = 2f; eqHigh = 3f }
                    2 -> { delayMs = 520f; feedback = 0.62f; echoMix = 0.65f; delayMode = 4; pingPong = true; revType = 4; revSize = 0.85f; revMix = 0.45f; eqLow = -2f; eqMid = 1.5f; eqHigh = 2f }
                    3 -> { delayMs = 260f; feedback = 0.32f; echoMix = 0.35f; delayMode = 1; pingPong = false; revType = 1; revSize = 0.35f; revMix = 0.18f; eqLow = 1f; eqMid = 1.5f; eqHigh = 2f }
                    4 -> { delayMs = 620f; feedback = 0.66f; echoMix = 0.62f; delayMode = 3; pingPong = true; revType = 3; revSize = 0.65f; revMix = 0.30f; eqLow = -1f; eqMid = 2.5f; eqHigh = 3f }
                }
                bpm = (60000f / delayMs).toInt()
                syncAll()
                Toast.makeText(this, "Preset Loaded!", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // ================= SETTINGS (I/O + NOISE GATE) =================
    private fun showSettingsDialog() {
        val box = makeDialogBox()
        addDialogSlider(box, "INPUT MIC VOLUME", 250, (inGain * 100).toInt(), { "$it%" }) { p ->
            inGain = (p / 100f).coerceAtLeast(0.1f)
            syncAll()
        }
        addDialogSlider(box, "OUTPUT MASTER VOLUME", 250, (outGain * 100).toInt(), { "$it%" }) { p ->
            outGain = (p / 100f).coerceAtLeast(0.1f)
            syncAll()
        }
        addDialogSlider(box, "NOISE GATE (0% HISS)", 100, (noiseGate * 1000).toInt(), { if (it == 0) "OFF" else "Level $it" }) { p ->
            noiseGate = p / 1000f
            syncAll()
        }

        val info = TextView(this).apply {
            text = "Tip: Big PA Sound / Mixer me chalane ke liye '0ms MIXER' chalu rakhein aur Noise Gate 10-25 par rakhein."
            textSize = 12f
            setTextColor(Color.parseColor("#90A4AE"))
            setPadding(0, dp(12), 0, 0)
        }
        box.addView(info)

        AlertDialog.Builder(this).setTitle("INPUT / OUTPUT & NOISE GATE").setView(box).setPositiveButton("DONE", null).show()
    }

    private fun makeDialogBox(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#161922"))
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }
    }

    private fun addDialogSlider(parent: LinearLayout, title: String, max: Int, init: Int, fmt: (Int) -> String, onChange: (Int) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, dp(4))
        }
        val lbl = TextView(this).apply {
            text = title
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val vTxt = TextView(this).apply {
            text = fmt(init)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#4FC3F7"))
        }
        row.addView(lbl); row.addView(vTxt)
        parent.addView(row)

        val bar = SeekBar(this).apply {
            this.max = max
            this.progress = init.coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    vTxt.text = fmt(p)
                    if (fromUser) onChange(p)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        parent.addView(bar)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(meterRunnable)
        stopEngine()
    }
}

// ================= CUSTOM BOSS BLUE ROTARY KNOB =================
class RotaryKnobView(context: Context) : View(context) {
    private var value = 0.5f
    private var lastY = 0f
    var onValueChanged: ((Float) -> Unit)? = null

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0D1015") }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#64D2FF") }
    private val pointerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#11151C")
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
    }

    fun setValue(v: Float) {
        value = v.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastY = event.y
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
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = (minOf(width, height) / 2f) - 4f

        canvas.drawCircle(cx, cy, r, ringPaint)

        bodyPaint.shader = LinearGradient(
            cx - r, cy - r, cx + r, cy + r,
            Color.parseColor("#4FC3F7"), Color.parseColor("#0277BD"), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r * 0.86f, bodyPaint)
        canvas.drawCircle(cx, cy, r * 0.72f, capPaint)

        val angleDeg = -135f + value * 270f
        val rad = Math.toRadians((angleDeg - 90f).toDouble())
        val startR = r * 0.15f
        val endR = r * 0.74f
        canvas.drawLine(
            cx + (cos(rad) * startR).toFloat(),
            cy + (sin(rad) * startR).toFloat(),
            cx + (cos(rad) * endR).toFloat(),
            cy + (sin(rad) * endR).toFloat(),
            pointerPaint
        )
    }
}

// ================= CUSTOM LIVE LED LEVEL METER =================
class LedMeterView(context: Context) : View(context) {
    private var level = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setLevel(v: Float) {
        val target = (v * 1.4f).coerceIn(0f, 1f)
        level = if (target > level) target else level * 0.82f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val bars = 10
        val gap = 4f
        val bw = (width - gap * (bars - 1)) / bars
        val activeCount = (level * bars).toInt()

        for (i in 0 until bars) {
            paint.color = when {
                i >= activeCount -> Color.parseColor("#2A2E38")
                i >= 8 -> Color.parseColor("#FF1744")
                i >= 6 -> Color.parseColor("#FFD600")
                else -> Color.parseColor("#00E676")
            }
            val left = i * (bw + gap)
            canvas.drawRoundRect(left, 2f, left + bw, height - 2f, 3f, 3f, paint)
        }
    }
}
