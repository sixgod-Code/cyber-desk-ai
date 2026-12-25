package com.sixgod.geminidesk

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.sixgod.cyberui.CyberEyesView
import com.sixgod.cyberui.DeskKioskHelper
import com.sixgod.cyberui.DuplexAudioEngine
import com.sixgod.cyberui.EmotionDetector
import com.sixgod.cyberui.EyeState
import com.sixgod.cyberui.EyeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var config: GeminiConfig
    private lateinit var eyesView: CyberEyesView
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var audioEngine: DuplexAudioEngine? = null
    private var liveClient: GeminiLiveClient? = null
    private var watchdogJob: Job? = null

    @Volatile private var sessionActive = false
    @Volatile private var aiSpeaking = false
    @Volatile private var lastActivityMs = 0L
    private val transcriptBuf = StringBuilder()

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startVoiceSession()
        } else {
            eyesView.setEyeState(EyeState.ERROR)
            eyesView.setStatusText("需要麦克风权限才能语音对话")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = GeminiConfig(this)
        handleConfigIntent(intent)

        volumeControlStream = AudioManager.STREAM_MUSIC
        DeskKioskHelper.applyImmersiveKiosk(this)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        eyesView = CyberEyesView(this).apply {
            setTheme(EyeTheme.GEMINI_CYAN)
            setEyeState(EyeState.IDLE)
            onSingleTap = { handleSingleTap() }
            onDoubleTap = { handleDoubleTap() }
            onLongPress = { showSettingsDialog() }
        }
        root.addView(
            eyesView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val gearBtn = TextView(this).apply {
            text = "⚙"
            textSize = 22f
            setTextColor(0x55FFFFFF)
            setPadding(28, 20, 28, 20)
            setOnClickListener { showSettingsDialog() }
        }
        root.addView(
            gearBtn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            )
        )
        setContentView(root)
        updateIdleVisual()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleConfigIntent(intent)
        if (!sessionActive) updateIdleVisual()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) DeskKioskHelper.applyImmersiveKiosk(this)
    }

    private fun handleConfigIntent(intent: Intent?) {
        intent ?: return
        intent.getStringExtra("api_key")?.takeIf { it.isNotBlank() }?.let { config.apiKey = it }
        intent.getStringExtra("model")?.takeIf { it.isNotBlank() }?.let { config.model = it }
        intent.getStringExtra("voice")?.takeIf { it.isNotBlank() }?.let { config.voice = it }
    }

    private fun updateIdleVisual() {
        eyesView.setEyeState(EyeState.IDLE)
        eyesView.setAudioLevel(0f)
        eyesView.setMicLevel(0f)
        DeskKioskHelper.setDimMode(this, config.dimWhenIdle)
        eyesView.setStatusText(
            if (config.apiKey.isBlank()) "长按或点右上角 ⚙ 填入 Gemini API Key"
            else "点击屏幕唤醒 Gemini"
        )
    }

    private fun handleSingleTap() {
        if (config.apiKey.isBlank()) {
            showSettingsDialog()
            return
        }
        if (!sessionActive) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                startVoiceSession()
            }
        } else if (aiSpeaking) {
            // Instant manual barge-in with brief surprised glance
            audioEngine?.flushPlayback()
            aiSpeaking = false
            lastActivityMs = SystemClock.elapsedRealtime()
            eyesView.setAudioLevel(0f)
            eyesView.setEyeState(EyeState.LISTENING)
            eyesView.triggerTransientReaction(EyeState.SURPRISED, 420L)
            eyesView.setStatusText("已打断，请说...")
        } else {
            lastActivityMs = SystemClock.elapsedRealtime()
            eyesView.setStatusText("聆听中 · 双击休眠 · 长按设置")
        }
    }

    private fun handleDoubleTap() {
        if (sessionActive) {
            stopVoiceSession("已返回待机")
        } else {
            eyesView.triggerHappyReaction()
        }
    }

    private fun startVoiceSession() {
        stopVoiceSession(null)
        sessionActive = true
        aiSpeaking = false
        transcriptBuf.setLength(0)
        lastActivityMs = SystemClock.elapsedRealtime()
        DeskKioskHelper.setDimMode(this, false)
        eyesView.setEyeState(EyeState.WAKING)
        eyesView.setStatusText("正在连接 Gemini Live...")

        val engine = DuplexAudioEngine(
            inputSampleRate = 16000,
            outputSampleRate = 24000,
            outputGain = config.volumeBoostPercent / 100f
        )
        audioEngine = engine
        engine.startPlayback { outRms ->
            eyesView.setAudioLevel(outRms)
        }

        val client = GeminiLiveClient(config, object : GeminiLiveClient.Listener {
            override fun onSetupComplete() {
                uiScope.launch {
                    if (!sessionActive) return@launch
                    lastActivityMs = SystemClock.elapsedRealtime()
                    eyesView.setEyeState(EyeState.LISTENING)
                    eyesView.setStatusText("请说话 · 静音 ${config.silenceTimeoutSec}s 自动休眠")
                    engine.startCapture { pcm16k, micRms ->
                        eyesView.setMicLevel(micRms)
                        if (micRms > 0.08f) {
                            lastActivityMs = SystemClock.elapsedRealtime()
                        }
                        liveClient?.sendAudioChunk(pcm16k)
                    }
                    startSilenceWatchdog()
                }
            }

            override fun onAudioOutput(pcm24k: ByteArray) {
                if (!sessionActive) return
                lastActivityMs = SystemClock.elapsedRealtime()
                if (!aiSpeaking) {
                    aiSpeaking = true
                    uiScope.launch { eyesView.setEyeState(EyeState.SPEAKING) }
                }
                audioEngine?.enqueuePlayback(pcm24k)
            }

            override fun onInterrupted() {
                audioEngine?.flushPlayback()
                aiSpeaking = false
                lastActivityMs = SystemClock.elapsedRealtime()
                uiScope.launch {
                    if (!sessionActive) return@launch
                    transcriptBuf.setLength(0)
                    eyesView.setAudioLevel(0f)
                    eyesView.setEyeState(EyeState.LISTENING)
                    eyesView.triggerTransientReaction(EyeState.SURPRISED, 450L)
                    if (config.showSubtitles) eyesView.setStatusText("已打断，正在听...")
                }
            }

            override fun onTurnComplete() {
                aiSpeaking = false
                lastActivityMs = SystemClock.elapsedRealtime()
                uiScope.launch {
                    if (!sessionActive) return@launch
                    eyesView.setEyeState(EyeState.LISTENING)
                }
            }

            override fun onTranscript(isUser: Boolean, text: String) {
                lastActivityMs = SystemClock.elapsedRealtime()
                if (!config.showSubtitles) return
                uiScope.launch {
                    if (!sessionActive) return@launch
                    if (isUser) {
                        transcriptBuf.setLength(0)
                        eyesView.setEyeState(EyeState.THINKING)
                        eyesView.setStatusText("你: $text")
                    } else {
                        if (transcriptBuf.length > 80) transcriptBuf.setLength(0)
                        transcriptBuf.append(text)
                        EmotionDetector.detectReaction(text)?.let { reaction ->
                            eyesView.triggerTransientReaction(reaction, 1500L)
                        }
                        eyesView.setStatusText(transcriptBuf.toString())
                    }
                }
            }

            override fun onError(message: String) {
                uiScope.launch {
                    stopVoiceSession(null)
                    eyesView.setEyeState(EyeState.ERROR)
                    eyesView.setStatusText("连接异常: $message")
                }
            }

            override fun onClosed(reason: String) {
                uiScope.launch {
                    if (sessionActive) {
                        stopVoiceSession(reason)
                    }
                }
            }
        })
        liveClient = client
        client.connect()
    }

    private fun startSilenceWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = uiScope.launch {
            while (isActive && sessionActive) {
                delay(1000L)
                val playing = audioEngine?.isPlayingAudio() == true
                if (playing) {
                    lastActivityMs = SystemClock.elapsedRealtime()
                    continue
                }
                val idleMs = SystemClock.elapsedRealtime() - lastActivityMs
                if (idleMs >= config.silenceTimeoutSec * 1000L) {
                    stopVoiceSession("静音超时，已返回待机")
                    break
                }
            }
        }
    }

    private fun stopVoiceSession(notice: String?) {
        sessionActive = false
        aiSpeaking = false
        watchdogJob?.cancel()
        watchdogJob = null
        liveClient?.close()
        liveClient = null
        audioEngine?.stopAll()
        audioEngine = null
        if (notice != null) {
            updateIdleVisual()
            eyesView.setStatusText(notice)
        }
    }

    private fun showSettingsDialog() {
        val voices = arrayOf("Fola", "Kore", "Puck", "Aoede", "Charon", "Fenrir", "Sulafat")
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        fun addLabel(txt: String) = TextView(this).apply {
            text = txt
            setTextColor(0xFFCCCCCC.toInt())
            textSize = 13f
            setPadding(0, 14, 0, 4)
            layout.addView(this)
        }

        addLabel("Gemini API Key (Google AI Studio)")
        val keyInput = EditText(this).apply {
            setText(config.apiKey)
            hint = "粘贴 AIza... 或 AQ... Key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        layout.addView(keyInput)

        addLabel("模型 (默认 gemini-live-1)")
        val modelInput = EditText(this).apply { setText(config.model) }
        layout.addView(modelInput)

        addLabel("语音音色")
        val voiceSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, voices)
            val idx = voices.indexOf(config.voice)
            if (idx >= 0) setSelection(idx)
        }
        layout.addView(voiceSpinner)

        val timeoutLabel = addLabel("静音自动休眠：${config.silenceTimeoutSec} 秒")
        val timeoutBar = SeekBar(this).apply {
            max = 110
            progress = (config.silenceTimeoutSec - 10).coerceIn(0, 110)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    timeoutLabel.text = "静音自动休眠：${p + 10} 秒"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        layout.addView(timeoutBar)

        val boostLabel = addLabel("外放音量增益：${config.volumeBoostPercent}%（含响度增强）")
        val boostBar = SeekBar(this).apply {
            max = 200
            progress = (config.volumeBoostPercent - 100).coerceIn(0, 200)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    boostLabel.text = "外放音量增益：${p + 100}%（含响度增强）"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        layout.addView(boostBar)

        addLabel("人设提示词 (System Prompt)")
        val promptInput = EditText(this).apply {
            setText(config.systemPrompt)
            maxLines = 4
        }
        layout.addView(promptInput)

        val subCheck = CheckBox(this).apply {
            text = "显示底部简洁字幕"
            isChecked = config.showSubtitles
        }
        val dimCheck = CheckBox(this).apply {
            text = "待机时自动降低亮度省电"
            isChecked = config.dimWhenIdle
        }
        val searchCheck = CheckBox(this).apply {
            text = "启用 Google 实时联网搜索工具"
            isChecked = config.enableGoogleSearch
        }
        layout.addView(subCheck)
        layout.addView(dimCheck)
        layout.addView(searchCheck)

        val demoBtn = Button(this).apply { text = "轮播预览全部 14 种表情" }
        layout.addView(demoBtn)

        val scroll = ScrollView(this).apply { addView(layout) }
        val builder = AlertDialog.Builder(this)
            .setTitle("Gemini Desk 设置")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                config.apiKey = keyInput.text.toString()
                config.model = modelInput.text.toString()
                config.voice = voices[voiceSpinner.selectedItemPosition]
                config.silenceTimeoutSec = timeoutBar.progress + 10
                config.volumeBoostPercent = boostBar.progress + 100
                audioEngine?.updateOutputGain(config.volumeBoostPercent / 100f)
                config.systemPrompt = promptInput.text.toString()
                config.showSubtitles = subCheck.isChecked
                config.dimWhenIdle = dimCheck.isChecked
                config.enableGoogleSearch = searchCheck.isChecked
                if (!sessionActive) updateIdleVisual()
            }
            .setNegativeButton("取消", null)

        if (sessionActive) {
            builder.setNeutralButton("结束对话") { _, _ -> stopVoiceSession("已返回待机") }
        }
        val dlg = builder.create()
        demoBtn.setOnClickListener {
            dlg.dismiss()
            eyesView.startExpressionDemo()
        }
        dlg.show()
    }

    override fun onDestroy() {
        stopVoiceSession(null)
        uiScope.cancel()
        super.onDestroy()
    }
}
