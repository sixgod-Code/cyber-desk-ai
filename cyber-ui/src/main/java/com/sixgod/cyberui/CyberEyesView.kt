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

/**
 * Vector / EMO-grade 60fps glowing cyber-eyes renderer.
 * Features upper/lower eyelid masks, head tilt, micro-saccades, CRT scanline texture,
 * parallax catchlights, glowing blush, sparkle/heart/sleep particles, finger gaze tracking,
 * petting easter egg, idle autonomy (wink/curious/sleepy), and a full expression showcase mode.
 */
class CyberEyesView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private data class Particle(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        var size: Float,
        var life: Float,
        var maxLife: Float,
        val kind: Int // 0 = sparkle diamond, 1 = heart, 2 = Zzz
    )

    private data class Ripple(
        var progress: Float,
        val color: Int
    )

    private var theme: EyeTheme = EyeTheme.GEMINI_CYAN
    private var eyeState: EyeState = EyeState.IDLE

    // Timed transient override (e.g. HAPPY pet, SURPRISED barge-in, LOVE, WINK, demo showcase)
    private var overrideState: EyeState? = null
    private var overrideUntilMs: Long = 0L

    // Demo showcase cycling through all expressions
    private var demoRunning: Boolean = false
    private var demoIndex: Int = 0
    private var demoNextSwitchMs: Long = 0L
    private val demoSequence: List<Pair<EyeState, String>> = listOf(
        EyeState.IDLE to "日常待机 · 灵动眨眼",
        EyeState.WAKING to "唤醒激灵 · 霓虹涟漪",
        EyeState.LISTENING to "专注倾听 · 动态声纹",
        EyeState.THINKING to "歪头思考 · 全息扫描",
        EyeState.SPEAKING to "生动对话 · 微笑声波嘴",
        EyeState.HAPPY to "摸头开心 · 腮红与星光",
        EyeState.LOVE to "宠溺心动 · 脉冲双爱心",
        EyeState.SURPRISED to "惊讶反应 · 打断瞬间",
        EyeState.CURIOUS to "歪头好奇 · 大小眼打量",
        EyeState.WINK to "俏皮 Wink · 单眼放电",
        EyeState.CONFUSED to "疑惑歪眼 · 没听清",
        EyeState.SLEEPY to "困倦打盹 · z Z 睡眠泡",
        EyeState.PAIRING to "蓝牙雷达 · 配对信标",
        EyeState.ERROR to "委屈八字眼 · 状态异常"
    )

    @Volatile private var targetAudioLevel: Float = 0f
    @Volatile private var targetMicLevel: Float = 0f
    @Volatile private var statusText: String? = null

    var onSingleTap: (() -> Unit)? = null
    var onDoubleTap: (() -> Unit)? = null
    var onLongPress: (() -> Unit)? = null

    // Timing & smoothed metrics
    private var lastFrameMs: Long = SystemClock.uptimeMillis()
    private var lastInteractionMs: Long = SystemClock.uptimeMillis()
    private var animTime: Float = 0f
    private var smoothAudio: Float = 0f
    private var smoothMic: Float = 0f

    // Blink
    private var nextBlinkAtMs: Long = SystemClock.uptimeMillis() + 2400L
    private var blinkProgress: Float = 0f
    private var blinking: Boolean = false
    private var blinkElapsed: Float = 0f
    private val blinkDurationSec = 0.145f

    // Autonomous idle micro-behaviors (wink / curious / brief smile)
    private var nextIdleQuirkAtMs: Long = SystemClock.uptimeMillis() + 7500L
    private var idleQuirkState: EyeState? = null
    private var idleQuirkUntilMs: Long = 0L

    // Finger gaze tracking & petting detection
    private var pointerDown: Boolean = false
    private var pointerGazeX: Float = 0f
    private var pointerGazeY: Float = 0f
    private var petAccumDist: Float = 0f
    private var lastTouchX: Float = 0f
    private var lastTouchY: Float = 0f
    private var petTriggeredThisGesture: Boolean = false

    // Smooth spring-damped eye geometry
    private var gazeX: Float = 0f
    private var gazeY: Float = 0f
    private var targetGazeX: Float = 0f
    private var targetGazeY: Float = 0f
    private var nextGazeAtMs: Long = SystemClock.uptimeMillis() + 1800L

    private var leftScaleX: Float = 1f
    private var rightScaleX: Float = 1f
    private var leftScaleY: Float = 1f
    private var rightScaleY: Float = 1f
    private var headTiltDeg: Float = 0f
    private var topLidLeft: Float = 0f     // 0 = open, 0.65 = heavy droopy
    private var topLidRight: Float = 0f
    private var topLidTiltLeft: Float = 0f // positive = inner corner down (focused), negative = outer down (sad)
    private var topLidTiltRight: Float = 0f
    private var bottomSmileLift: Float = 0f // 0..0.38 lifts lower eyelid in gentle happy curve
    private var blushAlpha: Float = 0f
    private var shakeOffsetX: Float = 0f

    // Particles & ripples
    private val particles = mutableListOf<Particle>()
    private val ripples = mutableListOf<Ripple>()
    private var nextParticleAtMs: Long = 0L

    // Reusable Paints & Shapes
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }
    private val scanlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x20000000
        strokeWidth = 2f
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val eqPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        textAlign = Paint.Align.CENTER
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xBBFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
    }

    private val leftRect = RectF()
    private val rightRect = RectF()
    private val tmpRect = RectF()
    private val tmpPath = Path()

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (demoRunning) {
                stopExpressionDemo()
                return true
            }
            markInteraction()
            onSingleTap?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (demoRunning) {
                stopExpressionDemo()
                return true
            }
            markInteraction()
            onDoubleTap?.invoke()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (demoRunning) stopExpressionDemo()
            markInteraction()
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
        lastInteractionMs = lastFrameMs
        postOnAnimation(frameRunnable)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameRunnable)
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = gestureDetector.onTouchEvent(event)
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerDown = true
                lastTouchX = event.x
                lastTouchY = event.y
                petAccumDist = 0f
                petTriggeredThisGesture = false
                pointerGazeX = ((event.x / w) * 2f - 1f).coerceIn(-1f, 1f)
                pointerGazeY = ((event.y / h) * 2f - 1f).coerceIn(-1f, 1f)
                markInteraction()
            }
            MotionEvent.ACTION_MOVE -> {
                pointerGazeX = ((event.x / w) * 2f - 1f).coerceIn(-1f, 1f)
                pointerGazeY = ((event.y / h) * 2f - 1f).coerceIn(-1f, 1f)
                val dx = event.x - lastTouchX
                val dy = event.y - lastTouchY
                petAccumDist += kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
                lastTouchX = event.x
                lastTouchY = event.y
                // Petting easter egg: rubbing the screen smoothly triggers LOVE or HAPPY!
                if (!petTriggeredThisGesture && petAccumDist > min(w, h) * 0.55f) {
                    petTriggeredThisGesture = true
                    val reaction = if (Random.nextFloat() < 0.45f) EyeState.LOVE else EyeState.HAPPY
                    triggerTransientReaction(reaction, 2200L)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pointerDown = false
                petAccumDist = 0f
            }
        }
        return handled || true
    }

    fun setTheme(newTheme: EyeTheme) {
        theme = newTheme
        postInvalidate()
    }

    fun setEyeState(state: EyeState) {
        val prev = eyeState
        eyeState = state
        if (state != EyeState.IDLE) {
            markInteraction()
            idleQuirkState = null
        }
        if (state == EyeState.WAKING && prev != EyeState.WAKING) {
            ripples.add(Ripple(0f, theme.primaryColor))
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
        val pick = when (Random.nextInt(3)) {
            0 -> EyeState.LOVE
            1 -> EyeState.WINK
            else -> EyeState.HAPPY
        }
        triggerTransientReaction(pick, 1900L)
    }

    fun triggerTransientReaction(state: EyeState, durationMs: Long = 1600L) {
        markInteraction()
        overrideState = state
        overrideUntilMs = SystemClock.uptimeMillis() + durationMs
        if (state == EyeState.SURPRISED || state == EyeState.WAKING) {
            ripples.add(Ripple(0f, theme.accentColor))
        }
        postInvalidate()
    }

    fun startExpressionDemo() {
        demoRunning = true
        demoIndex = 0
        demoNextSwitchMs = SystemClock.uptimeMillis() + 2100L
        overrideState = null
        ripples.add(Ripple(0f, theme.primaryColor))
        postInvalidate()
    }

    fun stopExpressionDemo() {
        demoRunning = false
        overrideState = null
        postInvalidate()
    }

    private fun markInteraction() {
        lastInteractionMs = SystemClock.uptimeMillis()
        idleQuirkState = null
    }

    private fun effectiveState(nowMs: Long): EyeState {
        if (demoRunning) {
            return demoSequence[demoIndex % demoSequence.size].first
        }
        val ov = overrideState
        if (ov != null && overrideUntilMs > nowMs) return ov
        if (ov != null && overrideUntilMs <= nowMs) overrideState = null

        if (eyeState == EyeState.IDLE) {
            // Auto-sleepy after 45s of total idle calm (instant wake on touch or session start)
            if (nowMs - lastInteractionMs > 45_000L) {
                return EyeState.SLEEPY
            }
            val quirk = idleQuirkState
            if (quirk != null && idleQuirkUntilMs > nowMs) return quirk
            if (quirk != null && idleQuirkUntilMs <= nowMs) idleQuirkState = null
        }
        return eyeState
    }

    private fun stepAnimation() {
        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrameMs).coerceIn(1L, 50L)) / 1000f
        lastFrameMs = now
        animTime += dt

        // Advance demo showcase if active
        if (demoRunning && now >= demoNextSwitchMs) {
            demoIndex++
            if (demoIndex >= demoSequence.size) {
                demoRunning = false
            } else {
                demoNextSwitchMs = now + 2100L
                val nextSt = demoSequence[demoIndex].first
                if (nextSt == EyeState.WAKING || nextSt == EyeState.SURPRISED) {
                    ripples.add(Ripple(0f, theme.primaryColor))
                }
            }
        }

        // Autonomous idle personality quirks (curious head-tilt, wink, soft smile)
        if (!demoRunning && eyeState == EyeState.IDLE && now - lastInteractionMs <= 45_000L) {
            if (idleQuirkState == null && now >= nextIdleQuirkAtMs) {
                val r = Random.nextFloat()
                idleQuirkState = when {
                    r < 0.45f -> EyeState.CURIOUS
                    r < 0.72f -> EyeState.WINK
                    else -> EyeState.HAPPY
                }
                idleQuirkUntilMs = now + Random.nextLong(1400L, 2600L)
                nextIdleQuirkAtMs = now + Random.nextLong(7000L, 14000L)
            }
        }

        val state = effectiveState(now)

        // Demo synthetic audio/mic animation so equalizer & mic bars shine during preview
        val rawAudio = if (demoRunning && state == EyeState.SPEAKING) {
            0.45f + 0.40f * sin(animTime * 9f) * sin(animTime * 3.7f)
        } else targetAudioLevel
        val rawMic = if (demoRunning && state == EyeState.LISTENING) {
            0.35f + 0.35f * sin(animTime * 7f)
        } else targetMicLevel

        smoothAudio += (rawAudio - smoothAudio) * min(1f, dt * 18f)
        smoothMic += (rawMic - smoothMic) * min(1f, dt * 15f)

        // Organic blink logic (normal + occasional quick double-blink)
        val canBlink = state in setOf(
            EyeState.IDLE, EyeState.LISTENING, EyeState.SPEAKING, EyeState.CURIOUS, EyeState.CONFUSED
        )
        if (canBlink) {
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
                    val delayMs = if (Random.nextFloat() < 0.20f) {
                        Random.nextLong(190L, 360L)
                    } else {
                        Random.nextLong(2200L, 5200L)
                    }
                    nextBlinkAtMs = now + delayMs
                } else {
                    blinkProgress = sin(t * PI).toFloat().coerceIn(0f, 1f)
                }
            }
        } else {
            blinking = false
            blinkProgress = max(0f, blinkProgress - dt * 9f)
        }

        // Gaze targets (finger tracking takes priority!)
        if (pointerDown) {
            targetGazeX = pointerGazeX
            targetGazeY = pointerGazeY * 0.7f
        } else {
            when (state) {
                EyeState.IDLE -> {
                    if (now >= nextGazeAtMs) {
                        if (Random.nextFloat() < 0.42f) {
                            targetGazeX = 0f
                            targetGazeY = 0f
                        } else {
                            targetGazeX = Random.nextFloat() * 1.9f - 0.95f
                            targetGazeY = (Random.nextFloat() * 1.4f - 0.7f) * 0.6f
                        }
                        nextGazeAtMs = now + Random.nextLong(1500L, 3800L)
                    }
                }
                EyeState.THINKING -> {
                    targetGazeX = 0.65f * sin(animTime * 1.5f)
                    targetGazeY = -0.58f
                }
                EyeState.CURIOUS -> {
                    targetGazeX = 0.45f * sin(animTime * 0.9f)
                    targetGazeY = -0.15f
                }
                EyeState.CONFUSED -> {
                    targetGazeX = -0.35f * sin(animTime * 2.2f)
                    targetGazeY = 0.1f
                }
                EyeState.SLEEPY -> {
                    targetGazeX = 0f
                    targetGazeY = 0.35f + 0.12f * sin(animTime * 0.9f)
                }
                else -> {
                    targetGazeX = 0f
                    targetGazeY = 0f
                }
            }
        }
        gazeX += (targetGazeX - gazeX) * min(1f, dt * 7f)
        gazeY += (targetGazeY - gazeY) * min(1f, dt * 7f)

        // Target geometry & eyelid parameters per expression
        var tLx = 1.0f; var tRx = 1.0f
        var tLy = 0.95f; var tRy = 0.95f
        var tTilt = 0f
        var tTopL = 0f; var tTopR = 0f
        var tTopTiltL = 0f; var tTopTiltR = 0f
        var tSmile = 0f
        var tBlush = 0f
        var tShake = 0f

        when (state) {
            EyeState.IDLE -> {
                tLy = 0.95f; tRy = 0.95f
                tSmile = 0.05f
            }
            EyeState.WAKING -> {
                val pop = 1.18f + 0.06f * sin(animTime * 14f)
                tLx = 1.08f; tRx = 1.08f; tLy = pop; tRy = pop
            }
            EyeState.LISTENING -> {
                val p = smoothMic * 0.14f
                tLx = 1.04f + p * 0.3f; tRx = 1.04f + p * 0.3f
                tLy = 1.12f + p; tRy = 1.12f + p
                tTilt = sin(animTime * 2.0f) * 1.8f
                tSmile = 0.08f
            }
            EyeState.THINKING -> {
                tLx = 0.96f; tRx = 1.02f
                tLy = 0.78f; tRy = 1.06f
                tTopL = 0.24f; tTopR = 0.04f
                tTopTiltL = 0.18f; tTopTiltR = -0.06f
                tTilt = -5.5f
            }
            EyeState.SPEAKING -> {
                val b = smoothAudio * 0.16f
                tLx = 1.05f; tRx = 1.05f
                tLy = 0.92f + b; tRy = 0.92f + b
                tSmile = 0.24f + smoothAudio * 0.08f
                tBlush = 0.22f
                tTilt = sin(animTime * 3.1f) * (1.2f + smoothAudio * 2.4f)
            }
            EyeState.HAPPY -> {
                tBlush = 0.75f
                tTilt = sin(animTime * 5.5f) * 3.5f
            }
            EyeState.LOVE -> {
                val beat = abs(sin(animTime * 4.2f))
                val sc = 1.0f + beat * 0.14f
                tLx = sc; tRx = sc; tLy = sc; tRy = sc
                tBlush = 0.85f
                tTilt = sin(animTime * 2.5f) * 3.0f
            }
            EyeState.SURPRISED -> {
                tLx = 1.14f; tRx = 1.14f
                tLy = 1.24f; tRy = 1.24f
                tShake = sin(animTime * 48f) * 5.5f
            }
            EyeState.CURIOUS -> {
                tLx = 0.92f; tRx = 1.10f
                tLy = 0.84f; tRy = 1.12f
                tTopL = 0.16f; tTopTiltL = 0.14f
                tTilt = 7.5f
            }
            EyeState.WINK -> {
                tLx = 1.04f; tLy = 1.06f
                tSmile = 0.16f
                tBlush = 0.55f
                tTilt = 4.5f
            }
            EyeState.SLEEPY -> {
                val nod = sin(animTime * 1.1f) * 0.07f
                tLx = 1.04f; tRx = 1.04f
                tLy = 0.88f; tRy = 0.88f
                tTopL = 0.58f + nod; tTopR = 0.58f + nod
                tTilt = 2.5f * sin(animTime * 0.7f)
            }
            EyeState.CONFUSED -> {
                tLx = 1.08f; tRx = 0.94f
                tLy = 1.08f; tRy = 0.68f
                tTopR = 0.30f; tTopTiltR = -0.22f
                tTilt = -6.5f
            }
            EyeState.PAIRING -> {
                val p = 0.95f + 0.09f * sin(animTime * 3.5f)
                tLx = p; tRx = p; tLy = p; tRy = p
            }
            EyeState.ERROR -> {
                tLx = 1.06f; tRx = 1.06f
                tLy = 0.78f; tRy = 0.78f
                tTopL = 0.34f; tTopR = 0.34f
                // Classic Vector/EMO sad puppy droopy outer corners
                tTopTiltL = -0.28f; tTopTiltR = -0.28f
            }
        }

        val k = min(1f, dt * 11f)
        leftScaleX += (tLx - leftScaleX) * k
        rightScaleX += (tRx - rightScaleX) * k
        leftScaleY += (tLy - leftScaleY) * k
        rightScaleY += (tRy - rightScaleY) * k
        headTiltDeg += (tTilt - headTiltDeg) * min(1f, dt * 7f)
        topLidLeft += (tTopL - topLidLeft) * k
        topLidRight += (tTopR - topLidRight) * k
        topLidTiltLeft += (tTopTiltL - topLidTiltLeft) * k
        topLidTiltRight += (tTopTiltR - topLidTiltRight) * k
        bottomSmileLift += (tSmile - bottomSmileLift) * k
        blushAlpha += (tBlush - blushAlpha) * min(1f, dt * 8f)
        shakeOffsetX = tShake

        // Update ripples
        val rIter = ripples.iterator()
        while (rIter.hasNext()) {
            val rp = rIter.next()
            rp.progress += dt * 1.45f
            if (rp.progress >= 1f) rIter.remove()
        }

        // Spawn & step ambient particles (HAPPY sparkles, LOVE hearts, SLEEPY Zzz)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w > 0f && h > 0f && now >= nextParticleAtMs) {
            val minDim = min(w, h)
            when (state) {
                EyeState.HAPPY -> {
                    particles.add(
                        Particle(
                            x = w * 0.5f + (Random.nextFloat() * 2f - 1f) * minDim * 0.55f,
                            y = h * 0.42f + (Random.nextFloat() * 2f - 1f) * minDim * 0.22f,
                            vx = (Random.nextFloat() * 2f - 1f) * 28f,
                            vy = -Random.nextFloat() * 65f - 35f,
                            size = minDim * Random.nextFloat().coerceIn(0.014f, 0.028f),
                            life = 0f,
                            maxLife = 1.15f,
                            kind = 0
                        )
                    )
                    nextParticleAtMs = now + 220L
                }
                EyeState.LOVE -> {
                    particles.add(
                        Particle(
                            x = w * 0.5f + (Random.nextFloat() * 2f - 1f) * minDim * 0.52f,
                            y = h * 0.44f + (Random.nextFloat() * 2f - 1f) * minDim * 0.18f,
                            vx = (Random.nextFloat() * 2f - 1f) * 22f,
                            vy = -Random.nextFloat() * 58f - 38f,
                            size = minDim * Random.nextFloat().coerceIn(0.018f, 0.032f),
                            life = 0f,
                            maxLife = 1.35f,
                            kind = 1
                        )
                    )
                    nextParticleAtMs = now + 260L
                }
                EyeState.SLEEPY -> {
                    particles.add(
                        Particle(
                            x = w * 0.68f + Random.nextFloat() * minDim * 0.06f,
                            y = h * 0.34f,
                            vx = 18f + Random.nextFloat() * 14f,
                            vy = -34f - Random.nextFloat() * 16f,
                            size = minDim * 0.038f,
                            life = 0f,
                            maxLife = 2.1f,
                            kind = 2
                        )
                    )
                    nextParticleAtMs = now + 1150L
                }
                else -> {}
            }
        }
        val pIter = particles.iterator()
        while (pIter.hasNext()) {
            val pt = pIter.next()
            pt.life += dt
            pt.x += pt.vx * dt
            pt.y += pt.vy * dt
            if (pt.life >= pt.maxLife) pIter.remove()
        }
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
            EyeState.LOVE -> theme.loveColor
            EyeState.SLEEPY -> blendColor(theme.primaryColor, 0xFF3A4B66.toInt(), 0.45f)
            EyeState.LISTENING -> blendColor(theme.primaryColor, theme.accentColor, 0.30f + smoothMic * 0.45f)
            EyeState.SPEAKING -> blendColor(theme.primaryColor, Color.WHITE, smoothAudio * 0.22f)
            EyeState.PAIRING -> blendColor(theme.primaryColor, theme.accentColor, 0.5f + 0.5f * sin(animTime * 3.2f))
            else -> theme.primaryColor
        }

        val cx = w * 0.5f + shakeOffsetX
        val floatY = if (state == EyeState.HAPPY) {
            -abs(sin(animTime * 6.5f)) * (minDim * 0.032f)
        } else {
            sin(animTime * 1.6f) * (minDim * 0.012f)
        }
        val cy = h * 0.44f + floatY

        val baseEyeW = minDim * 0.255f
        val baseEyeH = minDim * 0.315f
        val eyeGap = minDim * 0.145f
        val gazeShiftX = gazeX * minDim * 0.062f
        val gazeShiftY = gazeY * minDim * 0.042f

        // Background ripples & pairing radar
        for (rp in ripples) {
            val rad = minDim * (0.26f + rp.progress * 0.55f)
            strokePaint.strokeWidth = minDim * 0.010f * (1f - rp.progress)
            strokePaint.color = withAlpha(rp.color, ((1f - rp.progress) * 140).toInt())
            canvas.drawCircle(cx, cy, rad, strokePaint)
        }
        if (state == EyeState.PAIRING) {
            drawPairingHalo(canvas, cx, cy, minDim, primaryColor)
        }

        // Apply subtle organic head tilt around eye center
        canvas.save()
        canvas.rotate(headTiltDeg, cx, cy)

        val leftCx = cx - eyeGap * 0.5f - baseEyeW * 0.5f + gazeShiftX
        val rightCx = cx + eyeGap * 0.5f + baseEyeW * 0.5f + gazeShiftX
        val eyeCy = cy + gazeShiftY

        // Soft cyber cheek blush under eyes
        if (blushAlpha > 0.02f) {
            drawCheekBlush(canvas, leftCx, rightCx, eyeCy + baseEyeH * 0.54f, baseEyeW * 0.44f, baseEyeH * 0.14f)
        }

        when (state) {
            EyeState.HAPPY -> {
                drawHappyArc(canvas, leftCx, eyeCy, baseEyeW, baseEyeH * 0.55f, primaryColor)
                drawHappyArc(canvas, rightCx, eyeCy, baseEyeW, baseEyeH * 0.55f, primaryColor)
            }
            EyeState.LOVE -> {
                drawHeartEye(canvas, leftCx, eyeCy, baseEyeW * 0.54f * leftScaleX, primaryColor)
                drawHeartEye(canvas, rightCx, eyeCy, baseEyeW * 0.54f * rightScaleX, primaryColor)
            }
            EyeState.WINK -> {
                // Left eye wide glowing, right eye cheeky ">" wink arc
                val lw = baseEyeW * leftScaleX
                val lh = baseEyeH * leftScaleY
                leftRect.set(leftCx - lw * 0.5f, eyeCy - lh * 0.5f, leftCx + lw * 0.5f, eyeCy + lh * 0.5f)
                drawDetailedEye(canvas, leftRect, primaryColor, state, 0f, 0f, bottomSmileLift, isLeft = true)
                drawWinkRightEye(canvas, rightCx, eyeCy, baseEyeW * 0.85f, baseEyeH * 0.48f, primaryColor)
            }
            else -> {
                val blinkMul = 1f - blinkProgress * 0.94f
                val lw = baseEyeW * leftScaleX
                val rw = baseEyeW * rightScaleX
                val lh = max(minDim * 0.024f, baseEyeH * leftScaleY * blinkMul)
                val rh = max(minDim * 0.024f, baseEyeH * rightScaleY * blinkMul)

                leftRect.set(leftCx - lw * 0.5f, eyeCy - lh * 0.5f, leftCx + lw * 0.5f, eyeCy + lh * 0.5f)
                rightRect.set(rightCx - rw * 0.5f, eyeCy - rh * 0.5f, rightCx + rw * 0.5f, eyeCy + rh * 0.5f)

                drawDetailedEye(canvas, leftRect, primaryColor, state, topLidLeft, topLidTiltLeft, bottomSmileLift, isLeft = true)
                drawDetailedEye(canvas, rightRect, primaryColor, state, topLidRight, topLidTiltRight, bottomSmileLift, isLeft = false)
            }
        }

        // Subtle confused floating "?" accent
        if (state == EyeState.CONFUSED) {
            particlePaint.textSize = minDim * 0.075f
            particlePaint.color = withAlpha(theme.accentColor, (170 + 65 * sin(animTime * 5f)).toInt())
            canvas.drawText("?", rightCx + baseEyeW * 0.62f, eyeCy - baseEyeH * 0.42f + sin(animTime * 4f) * 6f, particlePaint)
        }

        canvas.restore()

        // Particles layer (sparkles, hearts, Zzz)
        drawParticles(canvas, primaryColor)

        // Bottom dynamic mouth / acoustic feedback
        when (state) {
            EyeState.SPEAKING -> drawEqualizer(canvas, cx, h * 0.74f, minDim, primaryColor, smoothAudio)
            EyeState.LISTENING, EyeState.WAKING -> drawDynamicMicWave(canvas, cx, h * 0.75f, minDim, theme.accentColor, smoothMic, state == EyeState.WAKING)
            EyeState.THINKING -> drawThinkingDots(canvas, cx, h * 0.75f, minDim, theme.accentColor)
            else -> {}
        }

        // Bottom caption (shows demo label when in showcase mode)
        val caption = if (demoRunning) {
            val pair = demoSequence[demoIndex % demoSequence.size]
            "表情预览 (${demoIndex + 1}/${demoSequence.size}) · ${pair.second} · 点屏退出"
        } else {
            statusText
        }
        if (!caption.isNullOrBlank()) {
            textPaint.textSize = (minDim * 0.040f).coerceIn(22f, 36f)
            textPaint.color = withAlpha(if (state == EyeState.ERROR) theme.errorColor else Color.WHITE, 165)
            val trimmed = if (caption.length > 56) caption.take(55) + "…" else caption
            canvas.drawText(trimmed, cx, h * 0.90f, textPaint)
        }
    }

    private fun drawDetailedEye(
        canvas: Canvas,
        rect: RectF,
        color: Int,
        state: EyeState,
        topLidFraction: Float,
        topLidTilt: Float,
        smileLift: Float,
        isLeft: Boolean
    ) {
        val radius = min(rect.width(), rect.height()) * (if (state == EyeState.SURPRISED) 0.46f else 0.36f)
        val ex1 = rect.width() * 0.18f
        val ex2 = rect.width() * 0.085f

        // 3-layer hardware-safe neon halo
        glowPaint.color = withAlpha(color, 22)
        tmpRect.set(rect.left - ex1, rect.top - ex1, rect.right + ex1, rect.bottom + ex1)
        canvas.drawRoundRect(tmpRect, radius + ex1 * 0.7f, radius + ex1 * 0.7f, glowPaint)

        glowPaint.color = withAlpha(color, 54)
        tmpRect.set(rect.left - ex2, rect.top - ex2, rect.right + ex2, rect.bottom + ex2)
        canvas.drawRoundRect(tmpRect, radius + ex2 * 0.6f, radius + ex2 * 0.6f, glowPaint)

        // Core eye fill
        eyePaint.color = color
        canvas.drawRoundRect(rect, radius, radius, eyePaint)

        // Surprised bright inner iris ring
        if (state == EyeState.SURPRISED && rect.height() > 30f) {
            strokePaint.strokeWidth = rect.width() * 0.045f
            strokePaint.color = withAlpha(Color.WHITE, 120)
            val inset = rect.width() * 0.16f
            tmpRect.set(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
            canvas.drawRoundRect(tmpRect, radius * 0.75f, radius * 0.75f, strokePaint)
        }

        // Subtle CRT cyber micro-scanlines inside eye
        if (rect.height() > 28f) {
            canvas.save()
            tmpPath.reset()
            tmpPath.addRoundRect(rect, radius, radius, Path.Direction.CW)
            canvas.clipPath(tmpPath)

            val step = max(6f, rect.height() / 22f)
            var sy = rect.top + step * 0.5f
            while (sy < rect.bottom) {
                canvas.drawLine(rect.left, sy, rect.right, sy, scanlinePaint)
                sy += step
            }

            // Dual parallax specular catchlights
            val px = gazeX * rect.width() * 0.07f
            val py = gazeY * rect.height() * 0.06f
            val inset = rect.width() * 0.13f
            highlightPaint.color = withAlpha(Color.WHITE, 64)
            tmpRect.set(
                rect.left + inset + px,
                rect.top + inset * 0.65f + py,
                rect.right - inset + px,
                rect.top + inset * 0.65f + rect.height() * 0.20f + py
            )
            canvas.drawRoundRect(tmpRect, radius * 0.45f, radius * 0.45f, highlightPaint)

            // Secondary crisp tiny catchlight dot
            highlightPaint.color = withAlpha(Color.WHITE, 130)
            canvas.drawCircle(
                rect.left + rect.width() * 0.28f + px * 1.3f,
                rect.top + rect.height() * 0.25f + py * 1.3f,
                rect.width() * 0.055f,
                highlightPaint
            )

            // Thinking holographic sweep bar
            if (state == EyeState.THINKING) {
                val sweepFrac = (sin(animTime * 4.8f) * 0.5f + 0.5f)
                val bandH = rect.height() * 0.16f
                val yTop = rect.top + (rect.height() - bandH) * sweepFrac
                highlightPaint.color = withAlpha(Color.WHITE, 135)
                tmpRect.set(rect.left, yTop, rect.right, yTop + bandH)
                canvas.drawRect(tmpRect, highlightPaint)
            }
            canvas.restore()
        }

        // Upper eyelid mask (gives Vector/EMO focused, sleepy, sad, curious expressions!)
        if ((topLidFraction > 0.01f || abs(topLidTilt) > 0.01f) && rect.height() > 20f) {
            val baseDrop = rect.height() * topLidFraction
            val tiltDelta = rect.height() * topLidTilt * 0.45f
            val leftEdgeY = rect.top + baseDrop + if (isLeft) -tiltDelta else tiltDelta
            val rightEdgeY = rect.top + baseDrop + if (isLeft) tiltDelta else -tiltDelta
            val pad = ex1 + 6f
            tmpPath.reset()
            tmpPath.moveTo(rect.left - pad, rect.top - pad)
            tmpPath.lineTo(rect.right + pad, rect.top - pad)
            tmpPath.lineTo(rect.right + pad, rightEdgeY)
            tmpPath.lineTo(rect.left - pad, leftEdgeY)
            tmpPath.close()
            canvas.drawPath(tmpPath, maskPaint)
        }

        // Lower eyelid gentle smile mask (makes talking/idle eyes look warm & friendly!)
        if (smileLift > 0.02f && rect.height() > 36f) {
            val liftPx = rect.height() * smileLift
            val pad = ex1 + 6f
            tmpPath.reset()
            tmpPath.moveTo(rect.left - pad, rect.bottom + pad)
            tmpPath.lineTo(rect.left - pad, rect.bottom - liftPx * 0.15f)
            tmpPath.quadTo(
                rect.centerX(),
                rect.bottom - liftPx * 1.55f,
                rect.right + pad,
                rect.bottom - liftPx * 0.15f
            )
            tmpPath.lineTo(rect.right + pad, rect.bottom + pad)
            tmpPath.close()
            canvas.drawPath(tmpPath, maskPaint)
        }
    }

    private fun drawHappyArc(canvas: Canvas, ex: Float, cy: Float, eyeW: Float, arcH: Float, color: Int) {
        val stroke = eyeW * 0.19f
        for (layer in 0..2) {
            strokePaint.strokeWidth = when (layer) {
                0 -> stroke * 2.2f
                1 -> stroke * 1.45f
                else -> stroke
            }
            strokePaint.color = when (layer) {
                0 -> withAlpha(color, 30)
                1 -> withAlpha(color, 72)
                else -> color
            }
            tmpPath.reset()
            tmpPath.moveTo(ex - eyeW * 0.46f, cy + arcH * 0.36f)
            tmpPath.quadTo(ex, cy - arcH * 0.90f, ex + eyeW * 0.46f, cy + arcH * 0.36f)
            canvas.drawPath(tmpPath, strokePaint)
        }
    }

    private fun drawWinkRightEye(canvas: Canvas, ex: Float, cy: Float, eyeW: Float, eyeH: Float, color: Int) {
        val stroke = eyeW * 0.19f
        for (layer in 0..2) {
            strokePaint.strokeWidth = when (layer) {
                0 -> stroke * 2.1f
                1 -> stroke * 1.45f
                else -> stroke
            }
            strokePaint.color = when (layer) {
                0 -> withAlpha(color, 30)
                1 -> withAlpha(color, 70)
                else -> color
            }
            tmpPath.reset()
            tmpPath.moveTo(ex + eyeW * 0.40f, cy - eyeH * 0.42f)
            tmpPath.quadTo(ex - eyeW * 0.35f, cy, ex + eyeW * 0.40f, cy + eyeH * 0.42f)
            canvas.drawPath(tmpPath, strokePaint)
        }
    }

    private fun drawHeartEye(canvas: Canvas, cx: Float, cy: Float, size: Float, color: Int) {
        buildHeartPath(tmpPath, cx, cy, size)
        // Outer glow stroke + crisp fill
        strokePaint.strokeWidth = size * 0.34f
        strokePaint.color = withAlpha(color, 36)
        canvas.drawPath(tmpPath, strokePaint)
        strokePaint.strokeWidth = size * 0.16f
        strokePaint.color = withAlpha(color, 78)
        canvas.drawPath(tmpPath, strokePaint)
        eyePaint.color = color
        canvas.drawPath(tmpPath, eyePaint)

        // Specular gloss on left lobe
        highlightPaint.color = withAlpha(Color.WHITE, 110)
        canvas.drawCircle(cx - size * 0.34f, cy - size * 0.28f, size * 0.12f, highlightPaint)
    }

    private fun buildHeartPath(path: Path, cx: Float, cy: Float, s: Float) {
        path.reset()
        path.moveTo(cx, cy + s * 0.78f)
        path.cubicTo(cx - s * 1.15f, cy + s * 0.08f, cx - s * 0.92f, cy - s * 0.92f, cx, cy - s * 0.28f)
        path.cubicTo(cx + s * 0.92f, cy - s * 0.92f, cx + s * 1.15f, cy + s * 0.08f, cx, cy + s * 0.78f)
        path.close()
    }

    private fun drawCheekBlush(canvas: Canvas, leftCx: Float, rightCx: Float, y: Float, rx: Float, ry: Float) {
        val alpha = (blushAlpha * 88).toInt().coerceIn(0, 120)
        glowPaint.color = withAlpha(theme.blushColor, alpha / 2)
        tmpRect.set(leftCx - rx * 1.35f, y - ry * 1.35f, leftCx + rx * 1.35f, y + ry * 1.35f)
        canvas.drawOval(tmpRect, glowPaint)
        tmpRect.set(rightCx - rx * 1.35f, y - ry * 1.35f, rightCx + rx * 1.35f, y + ry * 1.35f)
        canvas.drawOval(tmpRect, glowPaint)

        glowPaint.color = withAlpha(theme.blushColor, alpha)
        tmpRect.set(leftCx - rx * 0.85f, y - ry * 0.85f, leftCx + rx * 0.85f, y + ry * 0.85f)
        canvas.drawOval(tmpRect, glowPaint)
        tmpRect.set(rightCx - rx * 0.85f, y - ry * 0.85f, rightCx + rx * 0.85f, y + ry * 0.85f)
        canvas.drawOval(tmpRect, glowPaint)
    }

    private fun drawParticles(canvas: Canvas, primaryColor: Int) {
        for (p in particles) {
            val frac = (p.life / p.maxLife).coerceIn(0f, 1f)
            val alpha = (sin(frac * PI).toFloat() * 210).toInt().coerceIn(0, 255)
            when (p.kind) {
                0 -> { // 4-point star sparkle
                    particlePaint.color = withAlpha(Color.WHITE, alpha)
                    val s = p.size * (0.7f + 0.5f * (1f - frac))
                    tmpPath.reset()
                    tmpPath.moveTo(p.x, p.y - s)
                    tmpPath.lineTo(p.x + s * 0.32f, p.y - s * 0.32f)
                    tmpPath.lineTo(p.x + s, p.y)
                    tmpPath.lineTo(p.x + s * 0.32f, p.y + s * 0.32f)
                    tmpPath.lineTo(p.x, p.y + s)
                    tmpPath.lineTo(p.x - s * 0.32f, p.y + s * 0.32f)
                    tmpPath.lineTo(p.x - s, p.y)
                    tmpPath.lineTo(p.x - s * 0.32f, p.y - s * 0.32f)
                    tmpPath.close()
                    canvas.drawPath(tmpPath, particlePaint)
                }
                1 -> { // Mini floating heart
                    particlePaint.color = withAlpha(theme.loveColor, alpha)
                    buildHeartPath(tmpPath, p.x, p.y, p.size * 0.75f)
                    canvas.drawPath(tmpPath, particlePaint)
                }
                2 -> { // Floating Zzz
                    particlePaint.color = withAlpha(primaryColor, alpha)
                    particlePaint.textSize = p.size * (0.75f + frac * 0.65f)
                    canvas.drawText(if (frac > 0.45f) "Z" else "z", p.x, p.y, particlePaint)
                }
            }
        }
    }

    private fun drawEqualizer(canvas: Canvas, cx: Float, cy: Float, minDim: Float, color: Int, level: Float) {
        val bars = 9
        val barW = minDim * 0.019f
        val gap = minDim * 0.020f
        val totalW = bars * barW + (bars - 1) * gap
        val startX = cx - totalW * 0.5f
        val maxH = minDim * 0.145f
        val minH = minDim * 0.016f
        val centerIdx = (bars - 1) / 2f

        for (i in 0 until bars) {
            val dist = abs(i - centerIdx) / centerIdx
            val envelope = 1f - dist * 0.58f
            val wave = 0.50f + 0.50f * sin(animTime * 12f + i * 0.85f)
            val amp = (0.12f + level * 1.45f).coerceIn(0.12f, 1f)
            val bh = (minH + (maxH - minH) * amp * envelope * wave).coerceIn(minH, maxH)
            val left = startX + i * (barW + gap)

            tmpRect.set(left - 4f, cy - bh * 0.5f - 4f, left + barW + 4f, cy + bh * 0.5f + 4f)
            eqPaint.color = withAlpha(color, 60)
            canvas.drawRoundRect(tmpRect, barW, barW, eqPaint)

            tmpRect.set(left, cy - bh * 0.5f, left + barW, cy + bh * 0.5f)
            eqPaint.color = blendColor(color, Color.WHITE, (1f - dist) * level * 0.35f)
            canvas.drawRoundRect(tmpRect, barW * 0.5f, barW * 0.5f, eqPaint)
        }
    }

    private fun drawDynamicMicWave(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        minDim: Float,
        color: Int,
        mic: Float,
        pulsing: Boolean
    ) {
        val bars = 5
        val barW = minDim * 0.024f
        val gap = minDim * 0.026f
        val totalW = bars * barW + (bars - 1) * gap
        val startX = cx - totalW * 0.5f
        val centerIdx = (bars - 1) / 2f
        val baseAmp = if (pulsing) (0.35f + 0.35f * sin(animTime * 7f)) else (0.15f + mic * 1.45f).coerceIn(0.15f, 1f)

        for (i in 0 until bars) {
            val dist = abs(i - centerIdx) / centerIdx
            val env = 1f - dist * 0.45f
            val wave = 0.65f + 0.35f * cos(animTime * 9f + i * 1.1f)
            val bh = (minDim * 0.015f + minDim * 0.068f * baseAmp * env * wave)
            val left = startX + i * (barW + gap)

            tmpRect.set(left - 4f, cy - bh * 0.5f - 3f, left + barW + 4f, cy + bh * 0.5f + 3f)
            eqPaint.color = withAlpha(color, 58)
            canvas.drawRoundRect(tmpRect, barW, barW, eqPaint)

            tmpRect.set(left, cy - bh * 0.5f, left + barW, cy + bh * 0.5f)
            eqPaint.color = color
            canvas.drawRoundRect(tmpRect, barW * 0.5f, barW * 0.5f, eqPaint)
        }
    }

    private fun drawThinkingDots(canvas: Canvas, cx: Float, cy: Float, minDim: Float, color: Int) {
        val r = minDim * 0.014f
        val spacing = minDim * 0.055f
        for (i in -1..1) {
            val phase = sin(animTime * 6.5f - i * 0.85f) * 0.5f + 0.5f
            val dy = -phase * minDim * 0.022f
            eqPaint.color = withAlpha(color, (85 + phase * 170).toInt())
            canvas.drawCircle(cx + i * spacing, cy + dy, r * (0.8f + phase * 0.38f), eqPaint)
        }
    }

    private fun drawPairingHalo(canvas: Canvas, cx: Float, cy: Float, minDim: Float, color: Int) {
        for (i in 0..1) {
            val t = ((animTime * 0.55f + i * 0.5f) % 1f)
            val rad = minDim * (0.28f + t * 0.46f)
            strokePaint.strokeWidth = minDim * 0.008f
            strokePaint.color = withAlpha(color, ((1f - t) * 115).toInt().coerceIn(0, 255))
            canvas.drawCircle(cx, cy, rad, strokePaint)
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
