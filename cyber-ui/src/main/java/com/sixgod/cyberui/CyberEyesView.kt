package com.sixgod.cyberui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

class CyberEyesView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var theme: EyeTheme = EyeTheme.GEMINI_CYAN
    private var eyeState: EyeState = EyeState.IDLE
    private var happyUntilMs: Long = 0L

    @Volatile private var targetAudioLevel: Float = 0f
    @Volatile private var targetMicLevel: Float = 0f
    @Volatile private var statusText: String? = null

    var onSingleTap: (() -> Unit)? = null
    var onDoubleTap: (() -> Unit)? = null
    var onLongPress: (() -> Unit)? = null

    // Animation state
    private var lastFrameMs: Long = SystemClock.uptimeMillis()
    private var animTime: Float = 0f
    private var smoothAudio: Float = 0f
    private var smoothMic: Float = 0f

    // Blink state
    private var nextBlinkAtMs: Long = SystemClock.uptimeMillis() + 2600L
    private var blinkProgress: Float = 0f // 0 = open, 1 = closed
    private var blinking: Boolean = false
    private var blinkElapsed: Float = 0f
    private val blinkDurationSec = 0.15f

    // Gaze / micro-saccade state
    private var gazeX: Float = 0f
    private var gazeY: Float = 0f
    private var targetGazeX: Float = 0f
    private var targetGazeY: Float = 0f
    private var nextGazeAtMs: Long = SystemClock.uptimeMillis() + 1800L

    // Smooth eye shape interpolation
    private var leftScaleY: Float = 1f
    private var rightScaleY: Float = 1f
    private var eyeScaleX: Float = 1f

    // Paints
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val happyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val scanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val eqPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
    }

    private val leftRect = RectF()
    private val rightRect = RectF()
    private val glowRect = RectF()
    private val barRect = RectF()
    private val happyPath = Path()

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onSingleTap?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            onDoubleTap?.invoke()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            onLongPress?.invoke()
        }
    })

    private val frameRunnable = object : Runnable {
        override fun run() {
            stepAnimation()
            invalidate()
            if (isAttachedToWindow) {
                postOnAnimation(this)
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrameMs = SystemClock.uptimeMillis()
        postOnAnimation(frameRunnable)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameRunnable)
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return gestureDetector.onTouchEvent(event) || super.onTouchEvent(event)
    }

    fun setTheme(newTheme: EyeTheme) {
        theme = newTheme
        postInvalidate()
    }

    fun setEyeState(state: EyeState) {
        eyeState = state
        if (state != EyeState.HAPPY) {
            happyUntilMs = 0L
        }
        postInvalidate()
    }

    fun setAudioLevel(level: Float) {
        targetAudioLevel = level.coerceIn(0f, 1f)
    }

    fun setMicLevel(level: Float) {
        targetMicLevel = level.coerceIn(0f, 1f)
    }

    fun setStatusText(text: String?) {
        statusText = text
        postInvalidate()
    }

    fun triggerHappyReaction() {
        happyUntilMs = SystemClock.uptimeMillis() + 1700L
        postInvalidate()
    }

    private fun effectiveState(nowMs: Long): EyeState {
        return if (happyUntilMs > nowMs) EyeState.HAPPY else eyeState
    }

    private fun stepAnimation() {
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrameMs).coerceIn(1L, 50L)) / 1000f
        lastFrameMs = now
        animTime += dt

        val state = effectiveState(now)

        // Smooth audio & mic levels
        smoothAudio += (targetAudioLevel - smoothAudio) * min(1f, dt * 18f)
        smoothMic += (targetMicLevel - smoothMic) * min(1f, dt * 15f)

        // Organic blink logic
        if (state == EyeState.IDLE || state == EyeState.LISTENING || state == EyeState.SPEAKING) {
            if (!blinking && now >= nextBlinkAtMs) {
                blinking = true
                blinkElapsed = 0f
            }
            if (blinking) {
                blinkElapsed += dt
                val t = blinkElapsed / blinkDurationSec
                if (t >= 1f) {
                    blinking = false
                    blinkProgress = 0f
                    val delayMs = if (Random.nextFloat() < 0.16f) {
                        Random.nextLong(220L, 420L) // occasional double-blink
                    } else {
                        Random.nextLong(2400L, 5400L)
                    }
                    nextBlinkAtMs = now + delayMs
                } else {
                    blinkProgress = sin(t * PI).toFloat().coerceIn(0f, 1f)
                }
            }
        } else {
            blinking = false
            blinkProgress = max(0f, blinkProgress - dt * 8f)
        }

        // Micro-saccade gaze logic
        when (state) {
            EyeState.IDLE -> {
                if (now >= nextGazeAtMs) {
                    targetGazeX = Random.nextFloat() * 2f - 1f
                    targetGazeY = (Random.nextFloat() * 2f - 1f) * 0.5f
                    if (Random.nextFloat() < 0.45f) {
                        targetGazeX = 0f
                        targetGazeY = 0f
                    }
                    nextGazeAtMs = now + Random.nextLong(1600L, 4200L)
                }
            }
            EyeState.THINKING -> {
                targetGazeX = 0.65f * sin(animTime * 1.4f)
                targetGazeY = -0.55f
            }
            EyeState.PAIRING -> {
                targetGazeX = 0f
                targetGazeY = 0f
            }
            else -> {
                targetGazeX = 0f
                targetGazeY = 0f
            }
        }
        gazeX += (targetGazeX - gazeX) * min(1f, dt * 6f)
        gazeY += (targetGazeY - gazeY) * min(1f, dt * 6f)

        // Target eye scales per state
        var tgtLeftY = 1.0f
        var tgtRightY = 1.0f
        var tgtScaleX = 1.0f
        when (state) {
            EyeState.IDLE -> {
                tgtLeftY = 0.94f
                tgtRightY = 0.94f
            }
            EyeState.WAKING -> {
                tgtLeftY = 1.18f
                tgtRightY = 1.18f
                tgtScaleX = 1.08f
            }
            EyeState.LISTENING -> {
                val pulse = smoothMic * 0.14f
                tgtLeftY = 1.10f + pulse
                tgtRightY = 1.10f + pulse
                tgtScaleX = 1.04f + pulse * 0.4f
            }
            EyeState.THINKING -> {
                tgtLeftY = 0.72f
                tgtRightY = 1.05f
                tgtScaleX = 0.96f
            }
            EyeState.SPEAKING -> {
                val bounce = smoothAudio * 0.18f
                tgtLeftY = 0.86f + bounce
                tgtRightY = 0.86f + bounce
                tgtScaleX = 1.05f
            }
            EyeState.PAIRING -> {
                val p = 0.92f + 0.10f * sin(animTime * 3.5f)
                tgtLeftY = p
                tgtRightY = p
            }
            EyeState.ERROR -> {
                tgtLeftY = 0.42f
                tgtRightY = 0.42f
                tgtScaleX = 1.08f
            }
            EyeState.HAPPY -> {
                tgtLeftY = 1.0f
                tgtRightY = 1.0f
            }
        }
        leftScaleY += (tgtLeftY - leftScaleY) * min(1f, dt * 10f)
        rightScaleY += (tgtRightY - rightScaleY) * min(1f, dt * 10f)
        eyeScaleX += (tgtScaleX - eyeScaleX) * min(1f, dt * 10f)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = SystemClock.uptimeMillis()
        val state = effectiveState(now)
        val minDim = min(w, h)

        val primaryColor = when (state) {
            EyeState.ERROR -> theme.errorColor
            EyeState.LISTENING -> blendColor(theme.primaryColor, theme.accentColor, 0.35f + smoothMic * 0.4f)
            EyeState.SPEAKING -> blendColor(theme.primaryColor, Color.WHITE, smoothAudio * 0.25f)
            EyeState.PAIRING -> blendColor(theme.primaryColor, theme.accentColor, 0.5f + 0.5f * sin(animTime * 3f))
            else -> theme.primaryColor
        }

        val cx = w * 0.5f
        val floatY = sin(animTime * 1.6f) * (minDim * 0.012f)
        val cy = h * 0.44f + floatY

        val baseEyeW = minDim * 0.25f * eyeScaleX
        val baseEyeH = minDim * 0.31f
        val eyeGap = minDim * 0.14f
        val gazeShiftX = gazeX * minDim * 0.055f
        val gazeShiftY = gazeY * minDim * 0.038f

        val leftCx = cx - eyeGap * 0.5f - baseEyeW * 0.5f + gazeShiftX
        val rightCx = cx + eyeGap * 0.5f + baseEyeW * 0.5f + gazeShiftX
        val eyeCy = cy + gazeShiftY

        // Pairing pulsing radar rings behind eyes
        if (state == EyeState.PAIRING) {
            drawPairingHalo(canvas, cx, cy, minDim, primaryColor)
        }

        if (state == EyeState.HAPPY) {
            drawHappyEyes(canvas, leftCx, rightCx, eyeCy, baseEyeW, baseEyeH * 0.55f, primaryColor)
        } else {
            val blinkMul = 1f - blinkProgress * 0.94f
            val lh = max(minDim * 0.022f, baseEyeH * leftScaleY * blinkMul)
            val rh = max(minDim * 0.022f, baseEyeH * rightScaleY * blinkMul)
            val radius = min(baseEyeW, max(lh, rh)) * 0.36f

            leftRect.set(leftCx - baseEyeW * 0.5f, eyeCy - lh * 0.5f, leftCx + baseEyeW * 0.5f, eyeCy + lh * 0.5f)
            rightRect.set(rightCx - baseEyeW * 0.5f, eyeCy - rh * 0.5f, rightCx + baseEyeW * 0.5f, eyeCy + rh * 0.5f)

            drawGlowingEye(canvas, leftRect, radius, primaryColor, state)
            drawGlowingEye(canvas, rightRect, radius, primaryColor, state)
        }

        // Voice equalizer mouth during SPEAKING or subtle mic wave during LISTENING
        if (state == EyeState.SPEAKING) {
            drawEqualizer(canvas, cx, h * 0.74f, minDim, primaryColor, smoothAudio)
        } else if (state == EyeState.LISTENING || state == EyeState.WAKING) {
            drawMicBar(canvas, cx, h * 0.75f, minDim, theme.accentColor, smoothMic, state == EyeState.WAKING)
        } else if (state == EyeState.THINKING) {
            drawThinkingDots(canvas, cx, h * 0.75f, minDim, theme.accentColor)
        }

        // Subtle status caption near bottom
        val caption = statusText
        if (!caption.isNullOrBlank()) {
            textPaint.textSize = (minDim * 0.042f).coerceIn(22f, 38f)
            textPaint.color = withAlpha(if (state == EyeState.ERROR) theme.errorColor else Color.WHITE, 165)
            val trimmed = if (caption.length > 56) caption.take(55) + "…" else caption
            canvas.drawText(trimmed, cx, h * 0.90f, textPaint)
        }
    }

    private fun drawGlowingEye(canvas: Canvas, rect: RectF, radius: Float, color: Int, state: EyeState) {
        val expand1 = rect.width() * 0.16f
        val expand2 = rect.width() * 0.08f

        // Layered hardware-safe neon halo
        glowPaint.color = withAlpha(color, 26)
        glowRect.set(rect.left - expand1, rect.top - expand1, rect.right + expand1, rect.bottom + expand1)
        canvas.drawRoundRect(glowRect, radius + expand1 * 0.7f, radius + expand1 * 0.7f, glowPaint)

        glowPaint.color = withAlpha(color, 58)
        glowRect.set(rect.left - expand2, rect.top - expand2, rect.right + expand2, rect.bottom + expand2)
        canvas.drawRoundRect(glowRect, radius + expand2 * 0.6f, radius + expand2 * 0.6f, glowPaint)

        // Core eye fill
        eyePaint.color = color
        canvas.drawRoundRect(rect, radius, radius, eyePaint)

        // Inner bright specular highlight
        val inset = rect.width() * 0.12f
        if (rect.height() > inset * 2.5f) {
            scanPaint.color = withAlpha(Color.WHITE, 52)
            glowRect.set(
                rect.left + inset,
                rect.top + inset * 0.7f,
                rect.right - inset,
                rect.top + inset * 0.7f + rect.height() * 0.22f
            )
            canvas.drawRoundRect(glowRect, radius * 0.5f, radius * 0.5f, scanPaint)
        }

        // Scanning highlight sweep when THINKING
        if (state == EyeState.THINKING && rect.height() > 20f) {
            val sweepFrac = (sin(animTime * 4.5f) * 0.5f + 0.5f)
            val bandH = rect.height() * 0.18f
            val yTop = rect.top + (rect.height() - bandH) * sweepFrac
            scanPaint.color = withAlpha(Color.WHITE, 120)
            glowRect.set(rect.left + 6f, yTop, rect.right - 6f, yTop + bandH)
            canvas.drawRoundRect(glowRect, bandH * 0.5f, bandH * 0.5f, scanPaint)
        }
    }

    private fun drawHappyEyes(
        canvas: Canvas,
        leftCx: Float,
        rightCx: Float,
        cy: Float,
        eyeW: Float,
        arcH: Float,
        color: Int
    ) {
        val stroke = eyeW * 0.18f
        for (layer in 0..2) {
            happyPaint.strokeWidth = when (layer) {
                0 -> stroke * 2.1f
                1 -> stroke * 1.45f
                else -> stroke
            }
            happyPaint.color = when (layer) {
                0 -> withAlpha(color, 34)
                1 -> withAlpha(color, 72)
                else -> color
            }
            for (ex in listOf(leftCx, rightCx)) {
                happyPath.reset()
                happyPath.moveTo(ex - eyeW * 0.45f, cy + arcH * 0.35f)
                happyPath.quadTo(ex, cy - arcH * 0.85f, ex + eyeW * 0.45f, cy + arcH * 0.35f)
                canvas.drawPath(happyPath, happyPaint)
            }
        }
    }

    private fun drawEqualizer(canvas: Canvas, cx: Float, cy: Float, minDim: Float, color: Int, level: Float) {
        val bars = 7
        val barW = minDim * 0.022f
        val gap = minDim * 0.024f
        val totalW = bars * barW + (bars - 1) * gap
        val startX = cx - totalW * 0.5f
        val maxH = minDim * 0.13f
        val minH = minDim * 0.018f
        val centerIdx = (bars - 1) / 2f

        for (i in 0 until bars) {
            val dist = abs(i - centerIdx) / centerIdx
            val envelope = 1f - dist * 0.52f
            val wave = 0.55f + 0.45f * sin(animTime * 11f + i * 0.95f)
            val amp = (0.14f + level * 1.35f).coerceIn(0.14f, 1f)
            val bh = (minH + (maxH - minH) * amp * envelope * wave).coerceIn(minH, maxH)
            val left = startX + i * (barW + gap)
            barRect.set(left, cy - bh * 0.5f, left + barW, cy + bh * 0.5f)
            eqPaint.color = withAlpha(color, 65)
            glowRect.set(barRect.left - 4f, barRect.top - 4f, barRect.right + 4f, barRect.bottom + 4f)
            canvas.drawRoundRect(glowRect, barW, barW, eqPaint)
            eqPaint.color = color
            canvas.drawRoundRect(barRect, barW * 0.5f, barW * 0.5f, eqPaint)
        }
    }

    private fun drawMicBar(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        minDim: Float,
        color: Int,
        mic: Float,
        pulsing: Boolean
    ) {
        val baseW = minDim * 0.24f
        val pulse = if (pulsing) (0.35f + 0.35f * sin(animTime * 6f)) else (0.16f + mic * 1.4f).coerceIn(0.16f, 1f)
        val barW = baseW * (0.45f + pulse * 0.95f)
        val barH = minDim * 0.014f
        barRect.set(cx - barW * 0.5f, cy - barH * 0.5f, cx + barW * 0.5f, cy + barH * 0.5f)
        eqPaint.color = withAlpha(color, 70)
        glowRect.set(barRect.left - 8f, barRect.top - 6f, barRect.right + 8f, barRect.bottom + 6f)
        canvas.drawRoundRect(glowRect, barH, barH, eqPaint)
        eqPaint.color = color
        canvas.drawRoundRect(barRect, barH * 0.5f, barH * 0.5f, eqPaint)
    }

    private fun drawThinkingDots(canvas: Canvas, cx: Float, cy: Float, minDim: Float, color: Int) {
        val r = minDim * 0.014f
        val spacing = minDim * 0.055f
        for (i in -1..1) {
            val phase = sin(animTime * 6f - i * 0.8f) * 0.5f + 0.5f
            val dy = -phase * minDim * 0.018f
            eqPaint.color = withAlpha(color, (90 + phase * 165).toInt())
            canvas.drawCircle(cx + i * spacing, cy + dy, r * (0.8f + phase * 0.35f), eqPaint)
        }
    }

    private fun drawPairingHalo(canvas: Canvas, cx: Float, cy: Float, minDim: Float, color: Int) {
        for (i in 0..1) {
            val t = ((animTime * 0.55f + i * 0.5f) % 1f)
            val rad = minDim * (0.28f + t * 0.44f)
            ringPaint.strokeWidth = minDim * 0.008f
            ringPaint.color = withAlpha(color, ((1f - t) * 110).toInt().coerceIn(0, 255))
            canvas.drawCircle(cx, cy, rad, ringPaint)
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun blendColor(c1: Int, c2: Int, ratio: Float): Int {
        val r = ratio.coerceIn(0f, 1f)
        val ir = 1f - r
        return Color.argb(
            255,
            (Color.red(c1) * ir + Color.red(c2) * r).toInt(),
            (Color.green(c1) * ir + Color.green(c2) * r).toInt(),
            (Color.blue(c1) * ir + Color.blue(c2) * r).toInt()
        )
    }
}
