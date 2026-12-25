package com.sixgod.musedesk

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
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

    private lateinit var config: MuseConfig
    private lateinit var apiClient: MuseApiClient
    private lateinit var bleServer: MuseBlePairingServer
    private lateinit var eyesView: CyberEyesView
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var audioEngine: DuplexAudioEngine? = null
    private var voiceClient: MuseVoiceClient? = null
    private var watchdogJob: Job? = null

    @Volatile private var sessionActive = false
    @Volatile private var pairingActive = false
    @Volatile private var aiSpeaking = false
    @Volatile private var lastActivityMs = 0L
    private val transcriptBuf = StringBuilder()

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startVoiceSession()
        else {
            eyesView.setEyeState(EyeState.ERROR)
            eyesView.setStatusText("需要麦克风权限才能与 Muse 对话")
        }
    }

    private val blePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        if (perms.values.all { it }) startBlePairing()
        else {
            eyesView.setEyeState(EyeState.ERROR)
            eyesView.setStatusText("需要蓝牙广播与连接权限才能配对 Muse")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = MuseConfig(this)
        apiClient = MuseApiClient()
        bleServer = MuseBlePairingServer(this, config, apiClient)
        handleConfigIntent(intent)

        volumeControlStream = AudioManager.STREAM_MUSIC
        DeskKioskHelper.applyImmersiveKiosk(this)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        eyesView = CyberEyesView(this).apply {
            setTheme(EyeTheme.MUSE_VIOLET)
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
        if (!sessionActive && !pairingActive) updateIdleVisual()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) DeskKioskHelper.applyImmersiveKiosk(this)
    }

    private fun handleConfigIntent(intent: Intent?) {
        intent ?: return
        intent.getStringExtra("sdk_token")?.takeIf { it.isNotBlank() }?.let { config.sdkToken = it }
        intent.getStringExtra("config_json")?.takeIf { it.isNotBlank() }?.let {
            config.importLinuxConfigJson(it)
        }
    }

    private fun updateIdleVisual() {
        eyesView.setEyeState(EyeState.IDLE)
        eyesView.setAudioLevel(0f)
        eyesView.setMicLevel(0f)
        DeskKioskHelper.setDimMode(this, config.dimWhenIdle)
        eyesView.setStatusText(
            if (config.isPaired) {
                val user = config.username.ifBlank { "Muse" }
                "已配对 ($user) · 点击屏幕唤醒对话"
            } else {
                "未配对 · 点击开启蓝牙配对 (MuseGadget-OPPO) 或长按导入凭证"
            }
        )
    }

    private fun handleSingleTap() {
        if (pairingActive) {
            stopBlePairing("已退出蓝牙配对")
            return
        }
        if (!config.isPaired) {
            requestBleAndStartPairing()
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
            audioEngine?.flushPlayback()
            aiSpeaking = false
            lastActivityMs = SystemClock.elapsedRealtime()
            eyesView.setAudioLevel(0f)
            eyesView.setEyeState(EyeState.LISTENING)
            eyesView.setStatusText("已打断，请说...")
        } else {
            lastActivityMs = SystemClock.elapsedRealtime()
            eyesView.setStatusText("Muse 聆听中 · 双击休眠 · 长按设置")
        }
    }

    private fun handleDoubleTap() {
        when {
            sessionActive -> stopVoiceSession("已返回待机")
            pairingActive -> stopBlePairing("已退出蓝牙配对")
            else -> eyesView.triggerHappyReaction()
        }
    }

    private fun requestBleAndStartPairing() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startBlePairing() else blePermLauncher.launch(missing.toTypedArray())
    }

    private fun startBlePairing() {
        stopVoiceSession(null)
        pairingActive = true
        DeskKioskHelper.setDimMode(this, false)
        eyesView.setEyeState(EyeState.PAIRING)
        eyesView.setStatusText("正在启动 BLE 广播 (MuseGadget-OPPO)...")

        bleServer.start(
            onStatus = { msg -> uiScope.launch { eyesView.setStatusText(msg) } },
            onPaired = { username ->
                uiScope.launch {
                    bleServer.stop()
                    pairingActive = false
                    eyesView.triggerHappyReaction()
                    updateIdleVisual()
                    eyesView.setStatusText("配对成功 ($username)！点击屏幕即可语音对话")
                }
            },
            onError = { err ->
                uiScope.launch {
                    bleServer.stop()
                    pairingActive = false
                    eyesView.setEyeState(EyeState.ERROR)
                    eyesView.setStatusText(err)
                }
            }
        )
    }

    private fun stopBlePairing(notice: String?) {
        bleServer.stop()
        pairingActive = false
        if (notice != null) {
            updateIdleVisual()
            eyesView.setStatusText(notice)
        }
    }

    private fun startVoiceSession() {
        stopBlePairing(null)
        stopVoiceSession(null)
        sessionActive = true
        aiSpeaking = false
        transcriptBuf.setLength(0)
        lastActivityMs = SystemClock.elapsedRealtime()
        DeskKioskHelper.setDimMode(this, false)
        eyesView.setEyeState(EyeState.WAKING)
        eyesView.setStatusText("正在连接 Muse 云端...")

        val engine = DuplexAudioEngine(
            inputSampleRate = 24000,
            outputSampleRate = 24000,
            outputGain = config.volumeBoostPercent / 100f
        )
        audioEngine = engine
        engine.startPlayback { outRms -> eyesView.setAudioLevel(outRms) }

        val client = MuseVoiceClient(config, apiClient, object : MuseVoiceClient.Listener {
            override fun onStatus(text: String) {
                uiScope.launch { if (sessionActive) eyesView.setStatusText(text) }
            }

            override fun onReady() {
                uiScope.launch {
                    if (!sessionActive) return@launch
                    lastActivityMs = SystemClock.elapsedRealtime()
                    eyesView.setEyeState(EyeState.LISTENING)
                    eyesView.setStatusText("Muse 已就绪 · 静音 ${config.silenceTimeoutSec}s 自动休眠")
                    engine.startCapture { pcm24k, micRms ->
                        eyesView.setMicLevel(micRms)
                        if (micRms > 0.08f) lastActivityMs = SystemClock.elapsedRealtime()
                        voiceClient?.sendAudioChunk(pcm24k)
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

            override fun onUserSpeechStarted() {
                audioEngine?.flushPlayback()
                aiSpeaking = false
                lastActivityMs = SystemClock.elapsedRealtime()
                uiScope.launch {
                    if (!sessionActive) return@launch
                    transcriptBuf.setLength(0)
                    eyesView.setAudioLevel(0f)
                    eyesView.setEyeState(EyeState.LISTENING)
                    eyesView.triggerTransientReaction(EyeState.SURPRISED, 450L)
                }
            }

            override fun onWorking(working: Boolean) {
                lastActivityMs = SystemClock.elapsedRealtime()
                uiScope.launch {
                    if (!sessionActive) return@launch
                    if (working && !aiSpeaking) eyesView.setEyeState(EyeState.THINKING)
                }
            }

            override fun onResponseStarted() {
                transcriptBuf.setLength(0)
                lastActivityMs = SystemClock.elapsedRealtime()
            }

            override fun onResponseDone() {
                aiSpeaking = false
                lastActivityMs = SystemClock.elapsedRealtime()
                uiScope.launch {
                    if (sessionActive) eyesView.setEyeState(EyeState.LISTENING)
                }
            }

            override fun onTranscript(delta: String) {
                lastActivityMs = SystemClock.elapsedRealtime()
                if (!config.showSubtitles) return
                uiScope.launch {
                    if (!sessionActive) return@launch
                    if (transcriptBuf.length > 80) transcriptBuf.setLength(0)
                    transcriptBuf.append(delta)
                    EmotionDetector.detectReaction(delta)?.let { reaction ->
                        eyesView.triggerTransientReaction(reaction, 1500L)
                    }
                    eyesView.setStatusText(transcriptBuf.toString())
                }
            }

            override fun onError(message: String) {
                uiScope.launch {
                    stopVoiceSession(null)
                    eyesView.setEyeState(EyeState.ERROR)
                    eyesView.setStatusText("Muse 异常: $message")
                }
            }

            override fun onEnded(reason: String) {
                uiScope.launch { if (sessionActive) stopVoiceSession(reason) }
            }
        })
        voiceClient = client
        client.start()
    }

    private fun startSilenceWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = uiScope.launch {
            while (isActive && sessionActive) {
                delay(1000L)
                if (audioEngine?.isPlayingAudio() == true) {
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
        voiceClient?.stop()
        voiceClient = null
        audioEngine?.stopAll()
        audioEngine = null
        if (notice != null) {
            updateIdleVisual()
            eyesView.setStatusText(notice)
        }
    }

    private fun showSettingsDialog() {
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

        val statusTxt = if (config.isPaired) {
            "状态：已配对 (${config.username.ifBlank { "Muse" }}) · 节点 ${config.nodeId}"
        } else {
            "状态：未配对 · 节点 ${config.nodeId}"
        }
        addLabel(statusTxt)

        addLabel("Muse SDK Token (gadgets.muse.ai 获取的 mgst_...)")
        val sdkInput = EditText(this).apply {
            setText(config.sdkToken)
            hint = "mgst_..."
        }
        layout.addView(sdkInput)

        val pairBtn = Button(this).apply {
            text = if (pairingActive) "停止蓝牙广播配对" else "开启蓝牙广播配对 (MuseGadget-OPPO)"
        }
        val importBtn = Button(this).apply {
            text = "导入 Linux musegadget config.json 凭证"
        }
        val clearBtn = Button(this).apply {
            text = "清除配对凭证"
            isEnabled = config.isPaired
        }
        layout.addView(pairBtn)
        layout.addView(importBtn)
        layout.addView(clearBtn)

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

        val subCheck = CheckBox(this).apply {
            text = "显示底部简洁字幕"
            isChecked = config.showSubtitles
        }
        val dimCheck = CheckBox(this).apply {
            text = "待机时自动降低亮度省电"
            isChecked = config.dimWhenIdle
        }
        val demoBtn = Button(this).apply { text = "轮播预览全部 14 种表情" }
        layout.addView(subCheck)
        layout.addView(dimCheck)
        layout.addView(demoBtn)

        val scroll = ScrollView(this).apply { addView(layout) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Muse Desk 设置")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                config.sdkToken = sdkInput.text.toString()
                config.silenceTimeoutSec = timeoutBar.progress + 10
                config.volumeBoostPercent = boostBar.progress + 100
                audioEngine?.updateOutputGain(config.volumeBoostPercent / 100f)
                config.showSubtitles = subCheck.isChecked
                config.dimWhenIdle = dimCheck.isChecked
                if (!sessionActive && !pairingActive) updateIdleVisual()
            }
            .setNegativeButton("取消", null)
            .create()

        demoBtn.setOnClickListener {
            dialog.dismiss()
            eyesView.startExpressionDemo()
        }

        pairBtn.setOnClickListener {
            config.sdkToken = sdkInput.text.toString()
            dialog.dismiss()
            if (pairingActive) stopBlePairing("已退出蓝牙配对") else requestBleAndStartPairing()
        }
        importBtn.setOnClickListener {
            dialog.dismiss()
            showImportJsonDialog()
        }
        clearBtn.setOnClickListener {
            config.clearPairing()
            dialog.dismiss()
            stopVoiceSession("已清除配对凭证")
        }
        dialog.show()
    }

    private fun showImportJsonDialog() {
        val input = EditText(this).apply {
            hint = "{\"access_token\":\"...\",\"refresh_token\":\"...\",\"device_id\":\"...\"}"
            minLines = 5
            maxLines = 10
        }
        AlertDialog.Builder(this)
            .setTitle("导入 Muse 凭证 JSON")
            .setView(input)
            .setPositiveButton("导入") { _, _ ->
                val ok = config.importLinuxConfigJson(input.text.toString())
                if (ok) {
                    eyesView.triggerHappyReaction()
                    updateIdleVisual()
                    eyesView.setStatusText("凭证导入成功！点击屏幕即可连接 Muse")
                } else {
                    eyesView.setEyeState(EyeState.ERROR)
                    eyesView.setStatusText("JSON 格式无效或缺少 access_token / refresh_token")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    override fun onDestroy() {
        stopBlePairing(null)
        stopVoiceSession(null)
        uiScope.cancel()
        super.onDestroy()
    }
}
