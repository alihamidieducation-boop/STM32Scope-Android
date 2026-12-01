package com.stm32scope.app

import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var scopeView: ScopeView
    private lateinit var tvStatus: TextView
    private lateinit var tvMeasurements: TextView
    private lateinit var tvFps: TextView
    private lateinit var tvVdivLabel: TextView
    private lateinit var tvTdivLabel: TextView
    private lateinit var tvTrigLabel: TextView
    private lateinit var seekTrigger: SeekBar

    private lateinit var btnConnect: MaterialButton
    private lateinit var btnRunHold: MaterialButton
    private lateinit var btnSingle: MaterialButton
    private lateinit var btnAuto: MaterialButton
    private lateinit var btnViewMode: MaterialButton
    private lateinit var btnTrigMode: MaterialButton
    private lateinit var btnTrigEdge: MaterialButton
    private lateinit var btnProtocol: MaterialButton
    private lateinit var btnProbe: MaterialButton
    private lateinit var btnDemoWave: MaterialButton
    private lateinit var btnExportCsv: MaterialButton

    private lateinit var usbHelper: UsbSerialHelper
    private lateinit var parser: FrameParser

    private val uiHandler = Handler(Looper.getMainLooper())
    private val vDivSteps = floatArrayOf(0.05f, 0.1f, 0.2f, 0.5f, 1.0f, 2.0f, 5.0f, 10.0f)
    private var vDivIndex = 3 // 0.5 V/div

    private var isRunning = true
    private var singleArmed = false
    private var triggerMode = TriggerMode.AUTO
    private var triggerEdge = TriggerEdge.RISING
    private var demoEnabled = true
    private var demoWave = DemoWaveform.SINE
    private var demoPhase = 0.0
    private var probeMult = 1f

    @Volatile private var latestFrame: ScopeFrame? = null
    private var frameCounter = 0
    private var lastFpsTime = System.currentTimeMillis()
    private var lastHudUpdate = 0L

    private val demoRunnable = object : Runnable {
        override fun run() {
            if (demoEnabled && isRunning && !usbHelper.isConnected) {
                demoPhase += 0.18
                val frame = SignalProcessor.generateDemoFrame(demoWave, demoPhase)
                processIncomingFrame(frame)
            }
            uiHandler.postDelayed(this, 16L) // ~60 Hz demo refresh
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        enableImmersiveFullscreen()

        bindViews()
        setupParserAndUsb()
        setupControls()
        updateControlLabels()

        usbHelper.register()
        uiHandler.post(demoRunnable)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            usbHelper.connect()
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(demoRunnable)
        usbHelper.unregister()
        super.onDestroy()
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun bindViews() {
        scopeView = findViewById(R.id.scopeView)
        tvStatus = findViewById(R.id.tvStatus)
        tvMeasurements = findViewById(R.id.tvMeasurements)
        tvFps = findViewById(R.id.tvFps)
        tvVdivLabel = findViewById(R.id.tvVdivLabel)
        tvTdivLabel = findViewById(R.id.tvTdivLabel)
        tvTrigLabel = findViewById(R.id.tvTrigLabel)
        seekTrigger = findViewById(R.id.seekTrigger)

        btnConnect = findViewById(R.id.btnConnect)
        btnRunHold = findViewById(R.id.btnRunHold)
        btnSingle = findViewById(R.id.btnSingle)
        btnAuto = findViewById(R.id.btnAuto)
        btnViewMode = findViewById(R.id.btnViewMode)
        btnTrigMode = findViewById(R.id.btnTrigMode)
        btnTrigEdge = findViewById(R.id.btnTrigEdge)
        btnProtocol = findViewById(R.id.btnProtocol)
        btnProbe = findViewById(R.id.btnProbe)
        btnDemoWave = findViewById(R.id.btnDemoWave)
        btnExportCsv = findViewById(R.id.btnExportCsv)
    }

    private fun setupParserAndUsb() {
        parser = FrameParser { frame ->
            if (!demoEnabled || usbHelper.isConnected) {
                processIncomingFrame(frame)
            }
        }

        usbHelper = UsbSerialHelper(
            context = this,
            onDataReceived = { bytes -> parser.feed(bytes) },
            onStatusChanged = { connected, message ->
                runOnUiThread {
                    if (connected) {
                        demoEnabled = false
                        parser.reset()
                        tvStatus.text = message
                        tvStatus.setTextColor(Color.parseColor("#69F0AE"))
                        tvStatus.setBackgroundColor(Color.parseColor("#1B3B2B"))
                        btnConnect.text = "DISCONNECT"
                        btnConnect.setBackgroundColor(ContextCompat.getColor(this, R.color.btn_hold))
                    } else {
                        tvStatus.text = if (demoEnabled) "DEMO" else message
                        tvStatus.setTextColor(Color.parseColor("#FFB300"))
                        tvStatus.setBackgroundColor(Color.parseColor("#332914"))
                        btnConnect.text = "USB CONNECT"
                        btnConnect.setBackgroundColor(ContextCompat.getColor(this, R.color.btn_connect))
                        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }

    private fun setupControls() {
        scopeView.onScaleChanged = {
            runOnUiThread { updateControlLabels() }
        }
        scopeView.onTriggerLevelDragged = { newLevel ->
            runOnUiThread {
                val maxV = 3.3f * probeMult
                seekTrigger.progress = ((newLevel / maxV) * 1000f).toInt().coerceIn(0, 1000)
                tvTrigLabel.text = String.format("TRIG: %.2fV", newLevel)
            }
        }

        btnConnect.setOnClickListener {
            if (usbHelper.isConnected) {
                usbHelper.disconnect()
                demoEnabled = true
                tvStatus.text = "DEMO"
                tvStatus.setTextColor(Color.parseColor("#69F0AE"))
                btnConnect.text = "USB CONNECT"
                btnConnect.setBackgroundColor(ContextCompat.getColor(this, R.color.btn_connect))
            } else {
                usbHelper.connect()
            }
        }

        btnRunHold.setOnClickListener {
            isRunning = !isRunning
            singleArmed = false
            updateRunButton()
        }

        btnSingle.setOnClickListener {
            triggerMode = TriggerMode.SINGLE
            singleArmed = true
            isRunning = true
            btnTrigMode.text = "SNGL"
            updateRunButton()
            Toast.makeText(this, "Single-shot armed", Toast.LENGTH_SHORT).show()
        }

        btnAuto.setOnClickListener {
            val frame = latestFrame ?: return@setOnClickListener
            val m = SignalProcessor.measure(frame.ch1, frame.sampleRateHz, true)
            val scaledVpp = (m.vpp * probeMult).coerceAtLeast(0.1f)
            val idealVdiv = scaledVpp / 5f
            vDivIndex = vDivSteps.indexOfFirst { it >= idealVdiv }.takeIf { it >= 0 } ?: (vDivSteps.size - 1)
            scopeView.voltsPerDiv = vDivSteps[vDivIndex]
            val midV = ((m.vmax + m.vmin) * 0.5f) * probeMult
            scopeView.verticalOffsetVolts = midV
            scopeView.triggerLevelVolts = midV
            scopeView.timeZoom = 1f
            seekTrigger.progress = ((midV / (3.3f * probeMult)) * 1000f).toInt().coerceIn(0, 1000)
            updateControlLabels()
        }

        btnViewMode.setOnClickListener {
            scopeView.displayMode = when (scopeView.displayMode) {
                ScopeView.DisplayMode.TIME -> ScopeView.DisplayMode.SPLIT
                ScopeView.DisplayMode.SPLIT -> ScopeView.DisplayMode.FFT
                ScopeView.DisplayMode.FFT -> ScopeView.DisplayMode.TIME
            }
            btnViewMode.text = scopeView.displayMode.name
        }

        findViewById<MaterialButton>(R.id.btnVdivMinus).setOnClickListener {
            vDivIndex = (vDivIndex - 1).coerceAtLeast(0)
            scopeView.voltsPerDiv = vDivSteps[vDivIndex]
            updateControlLabels()
        }

        findViewById<MaterialButton>(R.id.btnVdivPlus).setOnClickListener {
            vDivIndex = (vDivIndex + 1).coerceAtMost(vDivSteps.size - 1)
            scopeView.voltsPerDiv = vDivSteps[vDivIndex]
            updateControlLabels()
        }

        findViewById<MaterialButton>(R.id.btnTdivMinus).setOnClickListener {
            scopeView.timeZoom = (scopeView.timeZoom * 1.4f).coerceAtMost(16f)
            updateControlLabels()
        }

        findViewById<MaterialButton>(R.id.btnTdivPlus).setOnClickListener {
            scopeView.timeZoom = (scopeView.timeZoom / 1.4f).coerceAtLeast(0.5f)
            updateControlLabels()
        }

        seekTrigger.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val level = (progress / 1000f) * (3.3f * probeMult)
                    scopeView.triggerLevelVolts = level
                    tvTrigLabel.text = String.format("TRIG: %.2fV", level)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnTrigMode.setOnClickListener {
            triggerMode = when (triggerMode) {
                TriggerMode.AUTO -> TriggerMode.NORMAL
                TriggerMode.NORMAL -> TriggerMode.AUTO
                TriggerMode.SINGLE -> TriggerMode.AUTO
            }
            singleArmed = false
            btnTrigMode.text = if (triggerMode == TriggerMode.AUTO) "AUTO" else "NORM"
        }

        btnTrigEdge.setOnClickListener {
            triggerEdge = if (triggerEdge == TriggerEdge.RISING) TriggerEdge.FALLING else TriggerEdge.RISING
            scopeView.triggerEdge = triggerEdge
            btnTrigEdge.text = if (triggerEdge == TriggerEdge.RISING) "RISE" else "FALL"
        }

        btnProtocol.setOnClickListener {
            parser.protocol = if (parser.protocol == FrameParser.Protocol.BINARY) {
                FrameParser.Protocol.ASCII
            } else {
                FrameParser.Protocol.BINARY
            }
            parser.reset()
            btnProtocol.text = if (parser.protocol == FrameParser.Protocol.BINARY) "BIN" else "ASCII"
            Toast.makeText(this, "Parser: ${parser.protocol.name}", Toast.LENGTH_SHORT).show()
        }

        btnProbe.setOnClickListener {
            probeMult = if (probeMult == 1f) 10f else 1f
            scopeView.probeMultiplier = probeMult
            scopeView.voltsPerDiv = if (probeMult == 10f) 5f else 0.5f
            scopeView.verticalOffsetVolts = 1.65f * probeMult
            scopeView.triggerLevelVolts = 1.65f * probeMult
            btnProbe.text = if (probeMult == 1f) "1X" else "10X"
            updateControlLabels()
        }

        btnDemoWave.setOnClickListener {
            demoEnabled = true
            if (usbHelper.isConnected) {
                usbHelper.disconnect()
                btnConnect.text = "USB CONNECT"
                btnConnect.setBackgroundColor(ContextCompat.getColor(this, R.color.btn_connect))
            }
            val values = DemoWaveform.values()
            demoWave = values[(demoWave.ordinal + 1) % values.size]
            btnDemoWave.text = "DEMO: ${demoWave.name.take(4)}"
            tvStatus.text = "DEMO"
            tvStatus.setTextColor(Color.parseColor("#69F0AE"))
        }

        btnExportCsv.setOnClickListener {
            exportLatestFrameToCsv()
        }
    }

    private fun updateRunButton() {
        if (isRunning) {
            btnRunHold.text = "RUN"
            btnRunHold.setBackgroundColor(ContextCompat.getColor(this, R.color.btn_active))
        } else {
            btnRunHold.text = "HOLD"
            btnRunHold.setBackgroundColor(ContextCompat.getColor(this, R.color.btn_hold))
        }
    }

    private fun updateControlLabels() {
        tvVdivLabel.text = String.format("V/DIV: %.2fV", scopeView.voltsPerDiv)
        tvTdivLabel.text = String.format("ZOOM: %.1fx", scopeView.timeZoom)
        tvTrigLabel.text = String.format("TRIG: %.2fV", scopeView.triggerLevelVolts)
    }

    private fun processIncomingFrame(frame: ScopeFrame) {
        if (!isRunning) return

        val rawTrigLevel = scopeView.triggerLevelVolts / probeMult
        val trig = SignalProcessor.findTrigger(frame.ch1, rawTrigLevel, triggerEdge)

        if (triggerMode == TriggerMode.NORMAL && !trig.triggered) {
            return
        }
        if (triggerMode == TriggerMode.SINGLE) {
            if (!singleArmed || !trig.triggered) return
            singleArmed = false
            isRunning = false
            runOnUiThread { updateRunButton() }
        }

        latestFrame = frame
        val fft = if (scopeView.displayMode != ScopeView.DisplayMode.TIME) {
            SignalProcessor.computeFftDb(frame.ch1)
        } else {
            FloatArray(0)
        }

        scopeView.updateFrame(
            ch1 = frame.ch1,
            ch2 = frame.ch2,
            sampleRateHz = frame.sampleRateHz,
            trigIndex = trig.triggerIndex,
            triggered = trig.triggered,
            fftMagnitudeDb = fft
        )

        frameCounter++
        val now = System.currentTimeMillis()
        if (now - lastHudUpdate >= 120L) {
            lastHudUpdate = now
            val m = SignalProcessor.measure(frame.ch1, frame.sampleRateHz, trig.triggered)
            val fps = if (now - lastFpsTime >= 1000L) {
                val f = (frameCounter * 1000L / (now - lastFpsTime).coerceAtLeast(1)).toInt()
                frameCounter = 0
                lastFpsTime = now
                f
            } else -1

            runOnUiThread {
                tvMeasurements.text = String.format(
                    Locale.US,
                    "Vpp:%.2fV  Vmax:%.2fV  Vmin:%.2fV  Vrms:%.2fV  f:%s",
                    m.vpp * probeMult,
                    m.vmax * probeMult,
                    m.vmin * probeMult,
                    m.vrms * probeMult,
                    SignalProcessor.formatFreq(m.freqHz)
                )
                if (fps >= 0) {
                    tvFps.text = "$fps FPS"
                }
            }
        }
    }

    private fun exportLatestFrameToCsv() {
        val frame = latestFrame ?: run {
            Toast.makeText(this, "No waveform captured yet", Toast.LENGTH_SHORT).show()
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "STM32Scope_$stamp.csv"
        val sb = StringBuilder(frame.ch1.size * 24)
        sb.append("sample_idx,time_us,ch1_volts")
        if (frame.ch2 != null) sb.append(",ch2_volts")
        sb.append("\n")

        val dtUs = 1_000_000.0 / frame.sampleRateHz.coerceAtLeast(1)
        for (i in frame.ch1.indices) {
            sb.append(i).append(',')
                .append(String.format(Locale.US, "%.3f", i * dtUs)).append(',')
                .append(String.format(Locale.US, "%.4f", frame.ch1[i] * probeMult))
            if (frame.ch2 != null && i < frame.ch2.size) {
                sb.append(',').append(String.format(Locale.US, "%.4f", frame.ch2[i] * probeMult))
            }
            sb.append("\n")
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, filename)
                    put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore insert returned null")
                contentResolver.openOutputStream(uri)?.use { it.write(sb.toString().toByteArray()) }
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir
                FileOutputStream(File(dir, filename)).use { it.write(sb.toString().toByteArray()) }
            }
            Toast.makeText(this, "Saved Downloads/$filename", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
