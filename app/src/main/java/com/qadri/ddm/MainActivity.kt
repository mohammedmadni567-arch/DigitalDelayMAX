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
    private var delayMode = 2 // 0=50ms, 1=200ms, 2=800ms, 3=3200ms, 4=ANLG, 5=TAPE, 6=MOD, 7=WARM
    private var pingPong = true
    private var holdLoop = false
    private var bypass = false
    private var lastTapTime = 0L
    private var bpm = 158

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

    private fun getModeRange(mode: Int): Pair<Float, Float> {
        return when (mode) {
            0 -> Pair(10f, 50f)
            1 -> Pair(50f, 200f)
            2 -> Pair(200f, 800f)
            3 -> Pair(800f, 3200f)
            else -> Pair(50f, 1200f) // ANALOG, TAPE, MOD, WARM
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0F14"))
        }

        // Full-Screen Pedal Container (no empty black gap at bottom)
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
            setPadding(dp(10), dp(10), dp(10), dp(12))
        }
        pedalBody.addView(topPanel)

        // Meters + Check LED row
        val topHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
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
            text = "8-MODE PRO\nBOSS DSP"
            textSize = 9f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#80DEEA"))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topHeader.addView(modeHint)
        topPanel.addView(topHeader)

        // 4 Blue Knobs Row (3 standard + 1 labeled 8-Mode Dial)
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

        // Mode Dial Column (wider so 8 labels fit cleanly around knob)
        val modeCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.35f)
        }
        modeCol.addView(TextView(this).apply {
            text = "MODE"
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#ECEFF1"))
            gravity = Gravity.CENTER
        })
        knobMode = ModeDialView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96))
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
            syncAll(updateKnobs = false)
        }
        val ppLbl = makeSideLabel("PING-PONG", "Stereo", Gravity.END)
        row1.addView(recLbl); row1.addView(btnRec); row1.addView(btnPingPong); row1.addView(ppLbl)
        midGrid.addView(row1)

        // Row 2: POWER (ON/OFF) & HOLD LOOP (Swapped as requested!)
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

        // Brand Title
        pedalBody.addView(TextView(this).apply {
            text = "Digital Delay MAX"
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#1D4E89"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
        })
        pedalBody.addView(TextView(this).apply {
            text = "@madni  •  PRO DSP ENGINE"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#4A6FA5"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(10))
        })

        // ---------- BOTTOM DDM TAP TEMPO FOOTSWITCH (Fills remaining screen!) ----------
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

        // ================= BOTTOM NAVIGATION BAR =================
        val navBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#14171F"))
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
        val navRev = makeNavBtn("🌊\nREVERB") { showReverbDialog() }
        val navPreset = makeNavBtn("⭐\nPRESETS") { showPresetsDialog() }
        val navEq = makeNavBtn("🎚\nEQ") { showEqDialog() }
        val navSet = makeNavBtn("⚙\nSETTINGS") { showSettingsDialog() }

        navBar.addView(navBypassBtn)
        navBar.addView(navRev)
        navBar.addView(navPreset)
        navBar.addView(navEq)
        navBar.addView(navSet)
        outer.addView(navBar)

        setContentView(outer)
        syncAll(updateKnobs = true)
        handler.post(meterRunnable)
    }

    private fun handleTapTempo() {
        val now = System.currentTimeMillis()
        val diff = now - lastTapTime
        lastTapTime = now

        // Flash tap LED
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
            setPadding(0, 0, 0, dp(6))
        })
        val knob = RotaryKnobView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(60), dp(60))
            setValue(initVal)
            onValueChanged = onChange
        }
        val valTxt = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#4FC3F7"))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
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
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(38)).apply {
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

    private fun syncAll(updateKnobs: Boolean) {
        if (updateKnobs) {
            knobLevel.setValue(echoMix)
            knobFeedback.setValue((feedback / 0.90f).coerceIn(0f, 1f))
            val (minMs, maxMs) = getModeRange(delayMode)
            val normTime = ((delayMs - minMs) / (maxMs - minMs)).coerceIn(0f, 1f)
            knobTime.setValue(normTime)
            knobMode.setMode(delayMode)
        }

        valLevel.text = "${(echoMix * 100).toInt()}%"
        valFeedback.text = "${(feedback * 100).toInt()}%"
        valTime.text = "${delayMs.toInt()}ms"
        valMode.text = modeNames[delayMode.coerceIn(0, 7)]
        tapPedalText.text = "TAP TEMPO  ($bpm BPM)"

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
            tapLed.background = roundedBg("#2979FF", 6)
            btnPower.text = "MIC OFF"
            btnPower.background = roundedBg("#455A64", 10)
            txtPowerSub.text = "Status: OFF"
            navBypassBtn.text = "⚡\nBYPASS"
            navBypassBtn.background = roundedBg("#222633", 10, "#32384A", 1)
        } else if (bypass) {
            checkLed.background = roundedBg("#FF8F00", 8)
            tapLed.background = roundedBg("#FF8F00", 6)
            btnPower.text = "LIVE ON"
            btnPower.background = roundedBg("#2E7D32", 10)
            txtPowerSub.text = "Bypass: ON"
            navBypassBtn.text = "⚡\nBYPASS ON"
            navBypassBtn.background = roundedBg("#E65100", 10, "#FFB74D", 1)
        } else {
            checkLed.background = roundedBg("#FF1744", 8)
            tapLed.background = roundedBg("#00E676", 6)
            btnPower.text = "LIVE ON"
            btnPower.background = roundedBg("#2E7D32", 10)
            txtPowerSub.text = "Status: LIVE"
            navBypassBtn.text = "⚡\nACTIVE"
            navBypassBtn.background = roundedBg("#1B5E20", 10, "#4CAF50", 1)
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
                syncAll(updateKnobs = false)
            } else {
                Toast.makeText(this, "Audio Engine start nahi hua", Toast.LENGTH_SHORT).show()
            }
        } else {
            if (isRecording) toggleRecording()
            stopEngine()
            isRunning = false
            syncAll(updateKnobs = false)
        }
    }

    private fun toggleRecording() {
        if (!isRunning) {
            Toast.makeText(this, "Pehle LIVE MIC ON karein", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isRecording) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: filesDir
            val f = File(dir, "DDM_Pro_$stamp.wav")
            currentRecFile = f
            if (startRecording(f.absolutePath)) {
                isRecording = true
                syncAll(updateKnobs = false)
                Toast.makeText(this, "Studio WAV Recording Started!", Toast.LENGTH_SHORT).show()
            }
        } else {
            stopRecording()
            isRecording = false
            syncAll(updateKnobs = false)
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
        val types = arrayOf("OFF", "ROOM", "HALL", "PLATE", "MASJID")
        val typeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btns = mutableListOf<Button>()

        fun refreshTypes() {
            for (i in btns.indices) {
                btns[i].background = roundedBg(if (revType == i) "#00ACC1" else "#2A2F3D", 8)
            }
        }

        for (i in types.indices) {
            val b = Button(this).apply {
                text = types[i]
                textSize = 9.5f
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { setMargins(dp(2), 0, dp(2), 0) }
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    revType = i
                    refreshTypes()
                    syncAll(updateKnobs = false)
                }
            }
            btns.add(b)
            typeRow.addView(b)
        }
        refreshTypes()
        box.addView(typeRow)

        addDialogSlider(box, "REVERB SIZE / DECAY", 100, (revSize * 100).toInt(), { "$it%" }) { p ->
            revSize = (p / 100f).coerceIn(0.1f, 0.95f)
            syncAll(updateKnobs = false)
        }
        addDialogSlider(box, "REVERB LEVEL (MIX)", 85, (revMix * 100).toInt(), { "$it%" }) { p ->
            revMix = p / 100f
            syncAll(updateKnobs = false)
        }

        AlertDialog.Builder(this).setTitle("PRO REVERB ENGINE").setView(box).setPositiveButton("DONE", null).show()
    }

    // ================= 3-BAND EQ DIALOG =================
    private fun showEqDialog() {
        val box = makeDialogBox()
        addDialogSlider(box, "BASS (LOW 130Hz)", 24, (eqLow + 12).toInt(), { "${it - 12} dB" }) { p ->
            eqLow = (p - 12).toFloat()
            syncAll(updateKnobs = false)
        }
        addDialogSlider(box, "VOCAL (MID 1.1kHz)", 24, (eqMid + 12).toInt(), { "${it - 12} dB" }) { p ->
            eqMid = (p - 12).toFloat()
            syncAll(updateKnobs = false)
        }
        addDialogSlider(box, "CLARITY (TREBLE 4.8kHz)", 24, (eqHigh + 12).toInt(), { "${it - 12} dB" }) { p ->
            eqHigh = (p - 12).toFloat()
            syncAll(updateKnobs = false)
        }

        AlertDialog.Builder(this)
            .setTitle("STUDIO 3-BAND EQ")
            .setView(box)
            .setNeutralButton("RESET EQ") { _, _ ->
                eqLow = 0f; eqMid = 0f; eqHigh = 0f
                syncAll(updateKnobs = false)
            }
            .setPositiveButton("DONE", null)
            .show()
    }

    // ================= PRESETS DIALOG =================
    private fun showPresetsDialog() {
        val names = arrayOf(
            "1. MEHFIL PRO (BOSS DD-8 Analog)",
            "2. NAAT HALL (Deep Hall + Clear Vocal)",
            "3. MASJID ECHO (Wide Cathedral + Mod)",
            "4. VINTAGE TAPE (Space Echo Warmth)",
            "5. BIG STAGE PA (Dual-Tap Warm Echo)"
        )
        AlertDialog.Builder(this)
            .setTitle("SELECT PRO PRESET")
            .setItems(names) { _, which ->
                when (which) {
                    0 -> { delayMode = 4; delayMs = 380f; feedback = 0.48f; echoMix = 0.55f; pingPong = true; revType = 2; revSize = 0.55f; revMix = 0.25f; eqLow = 0f; eqMid = 2f; eqHigh = 2.5f }
                    1 -> { delayMode = 2; delayMs = 430f; feedback = 0.54f; echoMix = 0.58f; pingPong = true; revType = 2; revSize = 0.72f; revMix = 0.38f; eqLow = -1f; eqMid = 2f; eqHigh = 3f }
                    2 -> { delayMode = 6; delayMs = 520f; feedback = 0.62f; echoMix = 0.65f; pingPong = true; revType = 4; revSize = 0.85f; revMix = 0.45f; eqLow = -2f; eqMid = 1.5f; eqHigh = 2f }
                    3 -> { delayMode = 5; delayMs = 360f; feedback = 0.50f; echoMix = 0.52f; pingPong = true; revType = 3; revSize = 0.50f; revMix = 0.22f; eqLow = 1f; eqMid = 1.5f; eqHigh = 2f }
                    4 -> { delayMode = 7; delayMs = 600f; feedback = 0.64f; echoMix = 0.60f; pingPong = true; revType = 3; revSize = 0.65f; revMix = 0.30f; eqLow = -1f; eqMid = 2.5f; eqHigh = 3f }
                }
                bpm = (60000f / delayMs).toInt()
                syncAll(updateKnobs = true)
                Toast.makeText(this, "Preset Loaded!", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    // ================= SETTINGS (I/O + NOISE GATE) =================
    private fun showSettingsDialog() {
        val box = makeDialogBox()
        addDialogSlider(box, "INPUT MIC VOLUME", 250, (inGain * 100).toInt(), { "$it%" }) { p ->
            inGain = (p / 100f).coerceAtLeast(0.1f)
            syncAll(updateKnobs = false)
        }
        addDialogSlider(box, "OUTPUT MASTER VOLUME", 250, (outGain * 100).toInt(), { "$it%" }) { p ->
            outGain = (p / 100f).coerceAtLeast(0.1f)
            syncAll(updateKnobs = false)
        }
        addDialogSlider(box, "NOISE GATE (0% HISS)", 100, (noiseGate * 1000).toInt(), { if (it == 0) "OFF" else "Level $it" }) { p ->
            noiseGate = p / 1000f
            syncAll(updateKnobs = false)
        }

        box.addView(TextView(this).apply {
            text = "Tip: YouTube Live ke liye PRISM Live me 'Internal Audio' ON rakhein. Big PA Mixer ke liye '0ms MIXER' chalu rakhein."
            textSize = 12f
            setTextColor(Color.parseColor("#90A4AE"))
            setPadding(0, dp(12), 0, 0)
        })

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
                value = (value + dy / 200f).coerceIn(0f, 1f)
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
        canvas.drawLine(
            cx + (cos(rad) * r * 0.15f).toFloat(),
            cy + (sin(rad) * r * 0.15f).toFloat(),
            cx + (cos(rad) * r * 0.74f).toFloat(),
            cy + (sin(rad) * r * 0.74f).toFloat(),
            pointerPaint
        )
    }
}

// ================= CUSTOM 8-MODE LABELED BOSS DIAL =================
class ModeDialView(context: Context) : View(context) {
    private var mode = 2
    private var dragAccum = 0f
    private var lastY = 0f
    private var moved = false
    var onModeChanged: ((Int) -> Unit)? = null

    private val shortLabels = arrayOf("50", "200", "800", "3.2s", "ANLG", "TAPE", "MOD", "WARM")

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0D1015") }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#64D2FF") }
    private val pointerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#11151C")
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.5f
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    fun setMode(m: Int) {
        mode = m.coerceIn(0, 7)
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastY = event.y
                dragAccum = 0f
                moved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = lastY - event.y
                lastY = event.y
                dragAccum += dy
                if (kotlin.math.abs(dragAccum) > 28f) {
                    moved = true
                    val step = if (dragAccum > 0) 1 else -1
                    dragAccum = 0f
                    val next = (mode + step).coerceIn(0, 7)
                    if (next != mode) {
                        mode = next
                        onModeChanged?.invoke(mode)
                        invalidate()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (!moved) {
                    mode = (mode + 1) % 8
                    onModeChanged?.invoke(mode)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(width, height) / 2f
        val knobR = maxR * 0.56f

        textPaint.textSize = maxR * 0.165f

        // Draw 8 radial ticks + labels around knob
        for (i in 0 until 8) {
            val angleDeg = -135f + (i / 7f) * 270f
            val rad = Math.toRadians((angleDeg - 90f).toDouble())
            val active = (i == mode)

            tickPaint.color = if (active) Color.parseColor("#4FC3F7") else Color.parseColor("#607D8B")
            canvas.drawLine(
                cx + (cos(rad) * (knobR + 3f)).toFloat(),
                cy + (sin(rad) * (knobR + 3f)).toFloat(),
                cx + (cos(rad) * (knobR + 8f)).toFloat(),
                cy + (sin(rad) * (knobR + 8f)).toFloat(),
                tickPaint
            )

            textPaint.color = if (active) Color.parseColor("#4FC3F7") else Color.parseColor("#B0BEC5")
            val lblR = maxR * 0.84f
            val tx = cx + (cos(rad) * lblR).toFloat()
            val ty = cy + (sin(rad) * lblR).toFloat() + (textPaint.textSize * 0.35f)
            canvas.drawText(shortLabels[i], tx, ty, textPaint)
        }

        // Draw Blue Knob
        canvas.drawCircle(cx, cy, knobR, ringPaint)
        bodyPaint.shader = LinearGradient(
            cx - knobR, cy - knobR, cx + knobR, cy + knobR,
            Color.parseColor("#4FC3F7"), Color.parseColor("#0277BD"), Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, knobR * 0.86f, bodyPaint)
        canvas.drawCircle(cx, cy, knobR * 0.72f, capPaint)

        val curAngle = -135f + (mode / 7f) * 270f
        val curRad = Math.toRadians((curAngle - 90f).toDouble())
        canvas.drawLine(
            cx + (cos(curRad) * knobR * 0.15f).toFloat(),
            cy + (sin(curRad) * knobR * 0.15f).toFloat(),
            cx + (cos(curRad) * knobR * 0.74f).toFloat(),
            cy + (sin(curRad) * knobR * 0.74f).toFloat(),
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
