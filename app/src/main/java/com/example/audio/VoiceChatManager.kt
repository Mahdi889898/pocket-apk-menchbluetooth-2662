package com.example.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Low-latency peer-to-peer Voice Chat engine for Bluetooth RFCOMM.
 * Captures 8 kHz mono 16-bit PCM using VOICE_COMMUNICATION (hardware echo cancellation),
 * compresses frames 2:1 with G.711 mu-law (64 kbps total), and plays incoming peer frames via AudioTrack.
 */
class VoiceChatManager(private val context: Context) {

    companion object {
        private const val SAMPLE_RATE = 8000
        private const val FRAME_SAMPLES = 640 // 80ms chunks -> 640 mu-law bytes per packet
        private const val VOICE_ACTIVITY_THRESHOLD = 320f
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var recordJob: Job? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private val playbackLock = Any()

    private val _isMicActive = MutableStateFlow(false)
    val isMicActive: StateFlow<Boolean> = _isMicActive.asStateFlow()

    private val _localVoiceLevel = MutableStateFlow(0f) // 0f..1f
    val localVoiceLevel: StateFlow<Float> = _localVoiceLevel.asStateFlow()

    @Volatile
    var isSpeakerMuted: Boolean = false

    fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun startMicrophone(onEncodedFrame: (base64MuLaw: String, isSpeaking: Boolean) -> Unit): Boolean {
        if (!hasAudioPermission()) return false
        if (_isMicActive.value) return true

        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) return false

        val bufferSize = maxOf(minBufBytes * 2, FRAME_SAMPLES * 4)
        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        }.getOrNull() ?: return false

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return false
        }

        audioRecord = recorder
        _isMicActive.value = true

        recordJob = scope.launch {
            val pcmFrame = ShortArray(FRAME_SAMPLES)
            val muLawBytes = ByteArray(FRAME_SAMPLES)
            try {
                recorder.startRecording()
                while (isActive && _isMicActive.value) {
                    var readTotal = 0
                    while (readTotal < FRAME_SAMPLES && isActive && _isMicActive.value) {
                        val n = recorder.read(pcmFrame, readTotal, FRAME_SAMPLES - readTotal)
                        if (n <= 0) break
                        readTotal += n
                    }
                    if (readTotal <= 0) continue

                    // Compute RMS level for live voice activity indicator
                    var sumSq = 0.0
                    for (i in 0 until readTotal) {
                        val s = pcmFrame[i].toDouble()
                        sumSq += s * s
                    }
                    val rms = sqrt(sumSq / readTotal).toFloat()
                    val normalized = ((rms - 120f) / 3800f).coerceIn(0f, 1f)
                    _localVoiceLevel.value = normalized

                    val speaking = rms >= VOICE_ACTIVITY_THRESHOLD
                    if (speaking) {
                        for (i in 0 until readTotal) {
                            muLawBytes[i] = linearToMuLaw(pcmFrame[i])
                        }
                        val encoded = Base64.encodeToString(
                            muLawBytes,
                            0,
                            readTotal,
                            Base64.NO_WRAP
                        )
                        onEncodedFrame(encoded, true)
                    } else {
                        onEncodedFrame("", false)
                    }
                }
            } catch (_: Exception) {
                // Recording interrupted
            } finally {
                _localVoiceLevel.value = 0f
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
                if (audioRecord === recorder) {
                    audioRecord = null
                }
                _isMicActive.value = false
            }
        }
        return true
    }

    fun stopMicrophone() {
        _isMicActive.value = false
        _localVoiceLevel.value = 0f
        recordJob?.cancel()
        recordJob = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
    }

    fun playIncomingFrame(base64MuLaw: String) {
        if (isSpeakerMuted || base64MuLaw.isEmpty()) return
        scope.launch {
            val decoded = runCatching { Base64.decode(base64MuLaw, Base64.NO_WRAP) }.getOrNull()
                ?: return@launch
            if (decoded.isEmpty()) return@launch

            val pcm = ShortArray(decoded.size) { i -> muLawToLinear(decoded[i]) }
            synchronized(playbackLock) {
                val track = ensureAudioTrack() ?: return@synchronized
                runCatching {
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        track.play()
                    }
                    track.write(pcm, 0, pcm.size)
                }
            }
        }
    }

    private fun ensureAudioTrack(): AudioTrack? {
        audioTrack?.let { if (it.state == AudioTrack.STATE_INITIALIZED) return it }
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, FRAME_SAMPLES * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return null

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            return null
        }
        audioTrack = track
        return track
    }

    fun stopPlayback() {
        synchronized(playbackLock) {
            runCatching { audioTrack?.pause() }
            runCatching { audioTrack?.flush() }
            runCatching { audioTrack?.stop() }
            runCatching { audioTrack?.release() }
            audioTrack = null
        }
    }

    fun release() {
        stopMicrophone()
        stopPlayback()
        scope.cancel()
    }

    // Standard ITU-T G.711 mu-law compression (16-bit PCM <-> 8-bit)
    private fun linearToMuLaw(sample: Short): Byte {
        val bias = 0x84
        val clip = 32635
        var s = sample.toInt()
        val sign = if (s < 0) 0x80 else 0
        if (s < 0) s = -s
        if (s > clip) s = clip
        s += bias

        var exponent = 7
        var expMask = 0x4000
        while (exponent > 0 && (s and expMask) == 0) {
            exponent--
            expMask = expMask shr 1
        }
        val mantissa = (s shr (exponent + 3)) and 0x0F
        val muLaw = (sign or (exponent shl 4) or mantissa).inv()
        return muLaw.toByte()
    }

    private fun muLawToLinear(muLawByte: Byte): Short {
        val mu = muLawByte.toInt().inv() and 0xFF
        val sign = mu and 0x80
        val exponent = (mu shr 4) and 0x07
        val mantissa = mu and 0x0F
        var sample = ((mantissa shl 3) + 0x84) shl exponent
        sample -= 0x84
        return (if (sign != 0) -sample else sample).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}
