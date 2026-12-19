package com.umicall.app

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

sealed class VoiceMatchOutcome {
    data class Matched(val contact: SavedContact, val distance: Double) : VoiceMatchOutcome()
    data class Ambiguous(val first: SavedContact, val second: SavedContact) : VoiceMatchOutcome()
    object NoMatch : VoiceMatchOutcome()
}

object OfflineVoiceMatcher {
    const val SAMPLE_RATE = 16000
    private const val FRAME_SIZE = 320 // 20 ms
    private const val HOP_SIZE = 160   // 10 ms
    private const val ABS_THRESHOLD = 2.55
    private const val MARGIN_THRESHOLD = 0.12

    private val BAND_FREQS = doubleArrayOf(
        200.0, 320.0, 460.0, 650.0, 900.0, 1200.0,
        1600.0, 2100.0, 2700.0, 3400.0, 4200.0, 5200.0
    )

    @SuppressLint("MissingPermission")
    fun recordPcmSamples(durationMs: Int = 2200): ShortArray? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return null
        }

        val targetSamples = (SAMPLE_RATE * durationMs) / 1000
        val out = ShortArray(targetSamples)
        var offset = 0
        try {
            recorder.startRecording()
            while (offset < targetSamples) {
                val read = recorder.read(out, offset, min(1024, targetSamples - offset))
                if (read <= 0) break
                offset += read
            }
        } catch (_: Exception) {
            return null
        } finally {
            try { recorder.stop() } catch (_: Exception) {}
            recorder.release()
        }

        if (offset < SAMPLE_RATE / 5) return null
        return trimSilence(out.copyOf(offset))
    }

    fun savePcm(file: File, samples: ShortArray) {
        val bb = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) bb.putShort(s)
        file.writeBytes(bb.array())
    }

    fun loadPcm(file: File): ShortArray? {
        if (!file.exists() || file.length() < 400) return null
        val bytes = file.readBytes()
        val count = bytes.size / 2
        val samples = ShortArray(count)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) samples[i] = bb.short
        return samples
    }

    fun playPcmFile(file: File, useAlarmStream: Boolean = false, repeatCount: Int = 1) {
        val samples = loadPcm(file) ?: return
        val bytes = ByteArray(samples.size * 2)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) bb.putShort(s)

        val usage = if (useAlarmStream) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_MEDIA
        val attrs = AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf, bytes.size))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        try {
            track.play()
            for (r in 0 until repeatCount) {
                track.write(bytes, 0, bytes.size)
                if (r < repeatCount - 1) {
                    val silence = ByteArray(SAMPLE_RATE)
                    track.write(silence, 0, silence.size)
                }
            }
            track.stop()
        } catch (_: Exception) {
        } finally {
            track.release()
        }
    }

    // مطابقة محسّنة بعتبة ثقة + فحص الهامش بين الأول والثاني لمنع الأخطاء
    fun matchWithMargin(querySamples: ShortArray, contacts: List<SavedContact>): VoiceMatchOutcome {
        val queryFeat = extractFeatures(querySamples)
        if (queryFeat.size < 6) return VoiceMatchOutcome.NoMatch

        val scores = mutableListOf<Pair<SavedContact, Double>>()

        for (contact in contacts) {
            var minContactDist = Double.MAX_VALUE
            for (path in contact.voicePaths) {
                val refSamples = loadPcm(File(path)) ?: continue
                val refFeat = extractFeatures(refSamples)
                if (refFeat.size < 6) continue
                val d = dtwDistance(queryFeat, refFeat)
                if (d < minContactDist) minContactDist = d
            }
            if (minContactDist < Double.MAX_VALUE) {
                scores.add(Pair(contact, minContactDist))
            }
        }

        if (scores.isEmpty()) return VoiceMatchOutcome.NoMatch
        scores.sortBy { it.second }

        val best = scores[0]
        if (best.second >= ABS_THRESHOLD) return VoiceMatchOutcome.NoMatch

        if (scores.size >= 2) {
            val second = scores[1]
            val margin = second.second - best.second
            if (margin < MARGIN_THRESHOLD && second.second < ABS_THRESHOLD) {
                return VoiceMatchOutcome.Ambiguous(best.first, second.first)
            }
        }

        return VoiceMatchOutcome.Matched(best.first, best.second)
    }

    private fun trimSilence(samples: ShortArray): ShortArray {
        var maxAmp = 1
        for (s in samples) {
            val a = abs(s.toInt())
            if (a > maxAmp) maxAmp = a
        }
        val thresh = (maxAmp * 0.12).toInt().coerceAtLeast(350)
        var start = 0
        while (start < samples.size && abs(samples[start].toInt()) < thresh) start++
        var end = samples.size - 1
        while (end > start && abs(samples[end].toInt()) < thresh) end--

        val pad = SAMPLE_RATE / 15
        val sIdx = (start - pad).coerceAtLeast(0)
        val eIdx = (end + pad).coerceAtMost(samples.size - 1)
        return if (eIdx > sIdx + 800) samples.copyOfRange(sIdx, eIdx + 1) else samples
    }

    private fun extractFeatures(samples: ShortArray): Array<DoubleArray> {
        val frames = mutableListOf<DoubleArray>()
        var pos = 0
        while (pos + FRAME_SIZE <= samples.size && frames.size < 140) {
            val vec = DoubleArray(BAND_FREQS.size)
            for (b in BAND_FREQS.indices) {
                val freq = BAND_FREQS[b]
                val w = 2.0 * PI * freq / SAMPLE_RATE
                val coeff = 2.0 * cos(w)
                var s0: Double
                var s1 = 0.0
                var s2 = 0.0
                for (i in 0 until FRAME_SIZE) {
                    val hann = 0.5 - 0.5 * cos(2.0 * PI * i / (FRAME_SIZE - 1))
                    val x = (samples[pos + i] / 32768.0) * hann
                    s0 = x + coeff * s1 - s2
                    s2 = s1
                    s1 = s0
                }
                val power = (s1 * s1 + s2 * s2 - coeff * s1 * s2).coerceAtLeast(1e-9)
                vec[b] = ln(power)
            }
            var mean = 0.0
            for (v in vec) mean += v
            mean /= vec.size
            var variance = 0.0
            for (v in vec) variance += (v - mean) * (v - mean)
            val std = sqrt(variance / vec.size).coerceAtLeast(1e-5)
            for (i in vec.indices) vec[i] = (vec[i] - mean) / std
            frames.add(vec)
            pos += HOP_SIZE
        }
        return frames.toTypedArray()
    }

    private fun dtwDistance(a: Array<DoubleArray>, b: Array<DoubleArray>): Double {
        val n = a.size
        val m = b.size
        val dp = Array(n + 1) { DoubleArray(m + 1) { Double.POSITIVE_INFINITY } }
        dp[0][0] = 0.0
        for (i in 1..n) {
            for (j in 1..m) {
                var diffSq = 0.0
                val va = a[i - 1]
                val vb = b[j - 1]
                for (k in va.indices) {
                    val d = va[k] - vb[k]
                    diffSq += d * d
                }
                val cost = sqrt(diffSq / va.size)
                val prev = minOf(dp[i - 1][j], dp[i][j - 1], dp[i - 1][j - 1])
                dp[i][j] = cost + prev
            }
        }
        return dp[n][m] / (n + m)
    }
}
