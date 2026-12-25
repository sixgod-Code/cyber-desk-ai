package com.sixgod.cyberui

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt
import kotlin.math.tanh

class DuplexAudioEngine(
    val inputSampleRate: Int = 16000,
    val outputSampleRate: Int = 24000,
    @Volatile var outputGain: Float = 1.8f
) {
    private val tag = "DuplexAudioEngine"

    private val capturing = AtomicBoolean(false)
    private val playing = AtomicBoolean(false)
    private val playbackGen = AtomicLong(0L)
    private val lastPlayedMs = AtomicLong(0L)

    private var recordThread: Thread? = null
    private var playThread: Thread? = null

    private var audioRecord: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    private val trackLock = Any()
    private var audioTrack: AudioTrack? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private val playbackQueue = LinkedBlockingQueue<Pair<Long, ByteArray>>(512)

    fun updateOutputGain(gain: Float) {
        outputGain = gain.coerceIn(0.5f, 3.5f)
        synchronized(trackLock) {
            applyLoudnessBoost(loudnessEnhancer, outputGain)
        }
    }

    @SuppressLint("MissingPermission")
    fun startCapture(onPcmChunk: (ByteArray, Float) -> Unit) {
        if (!capturing.compareAndSet(false, true)) return
        val frameSamples = inputSampleRate / 25 // 40ms frame
        val frameBytes = frameSamples * 2
        val minBuf = AudioRecord.getMinBufferSize(
            inputSampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minBuf * 2, frameBytes * 4)

        try {
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                inputSampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(tag, "AudioRecord init failed")
                rec.release()
                capturing.set(false)
                return
            }
            audioRecord = rec
            attachAudioEffects(rec.audioSessionId)
            rec.startRecording()

            recordThread = Thread({
                val buf = ByteArray(frameBytes)
                while (capturing.get()) {
                    var offset = 0
                    while (offset < frameBytes && capturing.get()) {
                        val read = rec.read(buf, offset, frameBytes - offset)
                        if (read > 0) {
                            offset += read
                        } else {
                            break
                        }
                    }
                    if (offset > 0 && capturing.get()) {
                        val chunk = if (offset == frameBytes) buf.copyOf() else buf.copyOf(offset)
                        val rms = computeRms(chunk)
                        onPcmChunk(chunk, rms)
                    }
                }
            }, "DuplexMicThread").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        } catch (e: Throwable) {
            Log.e(tag, "startCapture error", e)
            capturing.set(false)
            releaseRecord()
        }
    }

    fun stopCapture() {
        capturing.set(false)
        try {
            audioRecord?.stop()
        } catch (_: Throwable) {
        }
        try {
            recordThread?.join(400)
        } catch (_: Throwable) {
        }
        recordThread = null
        releaseRecord()
    }

    fun startPlayback(onOutputRms: (Float) -> Unit) {
        if (!playing.compareAndSet(false, true)) return
        val minBuf = AudioTrack.getMinBufferSize(
            outputSampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minBuf * 2, outputSampleRate * 2 / 5) // >= 200ms buffer

        try {
            // Use USAGE_MEDIA to engage full-power bottom loudspeaker amplifier instead of capped earpiece/call amp
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(outputSampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            track.setVolume(AudioTrack.getMaxVolume())

            synchronized(trackLock) {
                audioTrack = track
                try {
                    loudnessEnhancer = LoudnessEnhancer(track.audioSessionId).also { le ->
                        applyLoudnessBoost(le, outputGain)
                        le.enabled = true
                    }
                } catch (e: Throwable) {
                    Log.w(tag, "LoudnessEnhancer unavailable", e)
                }
                track.play()
            }

            playThread = Thread({
                while (playing.get()) {
                    val item = try {
                        playbackQueue.poll(100, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        null
                    }
                    if (item == null) {
                        if (SystemClock.elapsedRealtime() - lastPlayedMs.get() > 140L) {
                            onOutputRms(0f)
                        }
                        continue
                    }
                    if (item.first != playbackGen.get()) continue
                    val boosted = applySoftLimitedGain(item.second, outputGain)
                    lastPlayedMs.set(SystemClock.elapsedRealtime())
                    onOutputRms(computeRms(boosted))
                    synchronized(trackLock) {
                        val t = audioTrack
                        if (t != null && playing.get() && item.first == playbackGen.get()) {
                            t.write(boosted, 0, boosted.size)
                        }
                    }
                }
                onOutputRms(0f)
            }, "DuplexPlayThread").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
        } catch (e: Throwable) {
            Log.e(tag, "startPlayback error", e)
            playing.set(false)
            releaseTrack()
        }
    }

    fun enqueuePlayback(pcm16Le: ByteArray) {
        if (!playing.get() || pcm16Le.isEmpty()) return
        val entry = playbackGen.get() to pcm16Le
        if (!playbackQueue.offer(entry)) {
            playbackQueue.poll()
            playbackQueue.offer(entry)
        }
    }

    fun flushPlayback() {
        playbackGen.incrementAndGet()
        playbackQueue.clear()
        lastPlayedMs.set(0L)
        synchronized(trackLock) {
            val t = audioTrack ?: return
            try {
                t.pause()
                t.flush()
                if (playing.get()) {
                    t.play()
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun isPlayingAudio(): Boolean {
        if (!playing.get()) return false
        if (playbackQueue.isNotEmpty()) return true
        val last = lastPlayedMs.get()
        return last > 0L && (SystemClock.elapsedRealtime() - last) < 280L
    }

    fun stopAll() {
        stopCapture()
        playing.set(false)
        playbackGen.incrementAndGet()
        playbackQueue.clear()
        try {
            playThread?.join(400)
        } catch (_: Throwable) {
        }
        playThread = null
        releaseTrack()
    }

    private fun applyLoudnessBoost(le: LoudnessEnhancer?, gain: Float) {
        le ?: return
        // Map gain 1.0..3.0 -> 0..1600 mB (0..+16 dB) hardware loudness boost with native limiter
        val targetMb = ((gain - 1.0f) * 800f).toInt().coerceIn(0, 1600)
        try {
            le.setTargetGain(targetMb)
        } catch (_: Throwable) {
        }
    }

    private fun applySoftLimitedGain(pcm16Le: ByteArray, gain: Float): ByteArray {
        if (gain in 0.98f..1.02f) return pcm16Le
        val out = ByteArray(pcm16Le.size)
        var i = 0
        while (i + 1 < pcm16Le.size) {
            val lo = pcm16Le[i].toInt() and 0xFF
            val hi = pcm16Le[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val scaled = (sample / 32768.0) * gain
            // Smooth tanh soft-limiter prevents harsh digital clipping at high gain
            val limited = if (scaled > 0.85 || scaled < -0.85) tanh(scaled) else scaled
            val outSample = (limited * 32767.0).toInt().coerceIn(-32768, 32767)
            out[i] = (outSample and 0xFF).toByte()
            out[i + 1] = ((outSample shr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

    private fun attachAudioEffects(sessionId: Int) {
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Throwable) {
        }
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Throwable) {
        }
        try {
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseRecord() {
        try { aec?.release() } catch (_: Throwable) {}
        try { ns?.release() } catch (_: Throwable) {}
        try { agc?.release() } catch (_: Throwable) {}
        aec = null; ns = null; agc = null
        try { audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
    }

    private fun releaseTrack() {
        synchronized(trackLock) {
            try { loudnessEnhancer?.release() } catch (_: Throwable) {}
            loudnessEnhancer = null
            try {
                audioTrack?.stop()
                audioTrack?.release()
            } catch (_: Throwable) {
            }
            audioTrack = null
        }
    }

    private fun computeRms(pcm16Le: ByteArray): Float {
        val sampleCount = pcm16Le.size / 2
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < pcm16Le.size) {
            val lo = pcm16Le[i].toInt() and 0xFF
            val hi = pcm16Le[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val norm = sample / 32768.0
            sumSq += norm * norm
            i += 2
        }
        val rms = sqrt(sumSq / sampleCount).toFloat()
        return (rms * 3.8f).coerceIn(0f, 1f)
    }
}
