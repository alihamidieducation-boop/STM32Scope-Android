package com.stm32scope.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.max
import kotlin.math.min

class ScopeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class DisplayMode { TIME, SPLIT, FFT }

    var displayMode: DisplayMode = DisplayMode.TIME
        set(value) {
            field = value
            invalidate()
        }

    var voltsPerDiv: Float = 0.5f
        set(value) {
            field = value.coerceIn(0.05f, 50f)
            invalidate()
        }

    var verticalOffsetVolts: Float = 1.65f
        set(value) {
            field = value.coerceIn(-50f, 50f)
            invalidate()
        }

    var timeZoom: Float = 1.0f
        set(value) {
            field = value.coerceIn(0.5f, 16f)
            invalidate()
        }

    var probeMultiplier: Float = 1f
        set(value) {
            field = value
            invalidate()
        }

    var triggerLevelVolts: Float = 1.65f
        set(value) {
            field = value
            invalidate()
        }

    var triggerEdge: TriggerEdge = TriggerEdge.RISING
    var onScaleChanged: (() -> Unit)? = null
    var onTriggerLevelDragged: ((Float) -> Unit)? = null

    private var ch1Data: FloatArray = FloatArray(0)
    private var ch2Data: FloatArray? = null
    private var fftDb: FloatArray = FloatArray(0)
    private var sampleRateHz: Int = 200_000
    private var triggerIndex: Int = 0
    private var isTriggered: Boolean = false
    private var panSamples: Float = 0f

    // Reusable paths & paints (zero allocation inside onDraw for steady 120 FPS)
    private val ch1Path = Path()
    private val ch2Path = Path()
    private val fftPath = Path()

    private val bgPaint = Paint().apply { color = Color.parseColor("#0A0E14") }
    private val gridPaint = Paint().apply {
        color = Color.parseColor("#182432")
        strokeWidth = 1.2f
        style = Paint.Style.STROKE
    }
    private val axisPaint = Paint().apply {
        color = Color.parseColor("#2A3F55")
        strokeWidth = 2.0f
        style = Paint.Style.STROKE
    }
    private val ch1GlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#4400E5FF")
        strokeWidth = 7f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val ch1Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF")
        strokeWidth = 2.6f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val ch2Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFB300")
        strokeWidth = 2.2f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val fftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#69F0AE")
        strokeWidth = 2.2f
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val trigLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#AAFFB300")
        strokeWidth = 2f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val trigBadgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFB300")
        style = Paint.Style.FILL
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B0101822")
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CFE4F7")
        textSize = 24f
        typeface = android.graphics.Typeface.MONOSPACE
    }
    private val smallTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88A4BE")
        textSize = 20f
        typeface = android.graphics.Typeface.MONOSPACE
    }

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                timeZoom = (timeZoom * detector.scaleFactor).coerceIn(0.5f, 16f)
                onScaleChanged?.invoke()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onScroll(
                e1: MotionEvent?,
                e2: MotionEvent,
                distanceX: Float,
                distanceY: Float
            ): Boolean {
                val h = height.coerceAtLeast(1).toFloat()
                // If dragging near right edge (trigger zone), adjust trigger level
                if (e1 != null && e1.x > width * 0.85f) {
                    val deltaV = (distanceY / (h / 8f)) * voltsPerDiv
                    triggerLevelVolts = (triggerLevelVolts + deltaV).coerceIn(0f, 3.3f * probeMultiplier)
                    onTriggerLevelDragged?.invoke(triggerLevelVolts)
                    return true
                }
                // Horizontal pan & vertical offset
                panSamples += distanceX * 0.5f
                val deltaV = -(distanceY / (h / 8f)) * voltsPerDiv
                verticalOffsetVolts += deltaV
                invalidate()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                panSamples = 0f
                timeZoom = 1f
                verticalOffsetVolts = 1.65f * probeMultiplier
                onScaleChanged?.invoke()
                invalidate()
                return true
            }
        }
    )

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }

    fun updateFrame(
        ch1: FloatArray,
        ch2: FloatArray?,
        sampleRateHz: Int,
        trigIndex: Int,
        triggered: Boolean,
        fftMagnitudeDb: FloatArray
    ) {
        this.ch1Data = ch1
        this.ch2Data = ch2
        this.sampleRateHz = sampleRateHz
        this.triggerIndex = trigIndex
        this.isTriggered = triggered
        this.fftDb = fftMagnitudeDb
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawRect(0f, 0f, w, h, bgPaint)

        when (displayMode) {
            DisplayMode.TIME -> drawTimeDomain(canvas, 0f, 0f, w, h)
            DisplayMode.FFT -> drawFftDomain(canvas, 0f, 0f, w, h)
            DisplayMode.SPLIT -> {
                val mid = h * 0.55f
                drawTimeDomain(canvas, 0f, 0f, w, mid - 2f)
                canvas.drawLine(0f, mid, w, mid, axisPaint)
                drawFftDomain(canvas, 0f, mid + 2f, w, h - mid - 2f)
            }
        }
    }

    private fun drawGrid(canvas: Canvas, left: Float, top: Float, w: Float, h: Float, cols: Int = 10, rows: Int = 8) {
        val dx = w / cols
        val dy = h / rows
        for (c in 1 until cols) {
            val x = left + c * dx
            canvas.drawLine(x, top, x, top + h, if (c == cols / 2) axisPaint else gridPaint)
        }
        for (r in 1 until rows) {
            val y = top + r * dy
            canvas.drawLine(left, y, left + w, y, if (r == rows / 2) axisPaint else gridPaint)
        }
        // Center axis minor ticks
        val cx = left + w / 2f
        val cy = top + h / 2f
        val subX = dx / 5f
        val subY = dy / 5f
        for (i in 0..(cols * 5)) {
            val x = left + i * subX
            canvas.drawLine(x, cy - 4f, x, cy + 4f, axisPaint)
        }
        for (i in 0..(rows * 5)) {
            val y = top + i * subY
            canvas.drawLine(cx - 4f, y, cx + 4f, y, axisPaint)
        }
    }

    private fun drawTimeDomain(canvas: Canvas, left: Float, top: Float, w: Float, h: Float) {
        drawGrid(canvas, left, top, w, h)

        val rows = 8f
        val pxPerVolt = (h / rows) / voltsPerDiv
        val midY = top + h / 2f

        fun voltToY(v: Float): Float {
            return midY - (v - verticalOffsetVolts) * pxPerVolt
        }

        // Trigger horizontal dashed line + right-side handle
        val trigY = voltToY(triggerLevelVolts).coerceIn(top + 6f, top + h - 6f)
        canvas.drawLine(left, trigY, left + w - 26f, trigY, trigLinePaint)
        canvas.drawCircle(left + w - 16f, trigY, 12f, trigBadgePaint)
        val arrowChar = if (triggerEdge == TriggerEdge.RISING) "↑" else "↓"
        val darkText = Paint(smallTextPaint).apply {
            color = Color.BLACK
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        canvas.drawText(arrowChar, left + w - 16f, trigY + 7f, darkText)

        // Draw waveforms
        val n = ch1Data.size
        if (n >= 2) {
            val visibleSamples = (n / timeZoom).toInt().coerceIn(32, n)
            // Anchor trigger at 20% from left edge
            val trigAnchor = (visibleSamples * 0.2f).toInt()
            val startIdx = (triggerIndex - trigAnchor + panSamples.toInt())
                .coerceIn(0, (n - visibleSamples).coerceAtLeast(0))
            val endIdx = (startIdx + visibleSamples).coerceAtMost(n)
            val count = (endIdx - startIdx).coerceAtLeast(2)
            val xStep = w / (count - 1).toFloat()

            // CH2 (drawn first, behind CH1)
            val ch2 = ch2Data
            if (ch2 != null && ch2.size >= endIdx) {
                ch2Path.reset()
                for (i in 0 until count) {
                    val x = left + i * xStep
                    val y = voltToY(ch2[startIdx + i] * probeMultiplier)
                    if (i == 0) ch2Path.moveTo(x, y) else ch2Path.lineTo(x, y)
                }
                canvas.drawPath(ch2Path, ch2Paint)
            }

            // CH1 with phosphor glow
            ch1Path.reset()
            for (i in 0 until count) {
                val x = left + i * xStep
                val y = voltToY(ch1Data[startIdx + i] * probeMultiplier)
                if (i == 0) ch1Path.moveTo(x, y) else ch1Path.lineTo(x, y)
            }
            canvas.drawPath(ch1Path, ch1GlowPaint)
            canvas.drawPath(ch1Path, ch1Paint)

            // Bottom-left scale HUD badge
            val totalTimeSec = count.toFloat() / sampleRateHz.coerceAtLeast(1)
            val timePerDiv = totalTimeSec / 10f
            val timeStr = when {
                timePerDiv < 1e-3f -> String.format("%.1f µs/div", timePerDiv * 1e6f)
                timePerDiv < 1f -> String.format("%.2f ms/div", timePerDiv * 1e3f)
                else -> String.format("%.2f s/div", timePerDiv)
            }
            val trigState = if (isTriggered) "TRIG'D" else "AUTO"
            val hud = "CH1: ${String.format("%.2f", voltsPerDiv)}V/div  |  $timeStr  |  ${SignalProcessor.formatSampleRate(sampleRateHz)}  |  $trigState"
            val pad = 12f
            val textW = textPaint.measureText(hud)
            canvas.drawRoundRect(left + 10f, top + h - 42f, left + 10f + textW + pad * 2, top + h - 8f, 8f, 8f, badgeBgPaint)
            canvas.drawText(hud, left + 10f + pad, top + h - 18f, textPaint)
        }
    }

    private fun drawFftDomain(canvas: Canvas, left: Float, top: Float, w: Float, h: Float) {
        drawGrid(canvas, left, top, w, h, cols = 10, rows = 4)
        val bins = fftDb.size
        if (bins < 4) return

        val nyquistHz = sampleRateHz / 2f
        val xStep = w / (bins - 1).toFloat()

        fftPath.reset()
        var peakBin = 1
        var peakDb = -100f

        for (i in 0 until bins) {
            val db = fftDb[i]
            if (i >= 1 && db > peakDb) {
                peakDb = db
                peakBin = i
            }
            val norm = ((db + 80f) / 90f).coerceIn(0f, 1f)
            val x = left + i * xStep
            val y = top + h - norm * (h - 28f) - 10f
            if (i == 0) fftPath.moveTo(x, y) else fftPath.lineTo(x, y)
        }
        canvas.drawPath(fftPath, fftPaint)

        val peakFreq = (peakBin.toFloat() / bins) * nyquistHz
        val peakX = left + peakBin * xStep
        val peakNorm = ((peakDb + 80f) / 90f).coerceIn(0f, 1f)
        val peakY = top + h - peakNorm * (h - 28f) - 10f
        canvas.drawCircle(peakX, peakY, 6f, trigBadgePaint)

        val label = "FFT  |  Peak: ${SignalProcessor.formatFreq(peakFreq)} (${String.format("%.1f", peakDb)} dB)  |  Span: 0 - ${SignalProcessor.formatFreq(nyquistHz)}"
        val tw = textPaint.measureText(label)
        canvas.drawRoundRect(left + 10f, top + 8f, left + 30f + tw, top + 40f, 8f, 8f, badgeBgPaint)
        canvas.drawText(label, left + 20f, top + 31f, textPaint)
    }
}
