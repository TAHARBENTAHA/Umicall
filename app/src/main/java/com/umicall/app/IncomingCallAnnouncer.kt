package com.umicall.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

object IncomingCallAnnouncer {
    @Volatile
    private var isRinging = false
    private var tts: TextToSpeech? = null
    private var ringtone: Ringtone? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun startAnnouncement(context: Context, spokenText: String) {
        stopAll()
        isRinging = true
        val appCtx = context.applicationContext

        val audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        try {
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
        } catch (_: Exception) {
        }

        val ttsAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        tts = TextToSpeech(appCtx) { status ->
            if (!isRinging) {
                stopAll()
                return@TextToSpeech
            }
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts ?: return@TextToSpeech
                engine.setAudioAttributes(ttsAttrs)
                val res = engine.setLanguage(Locale("ar", "DZ"))
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine.setLanguage(Locale("ar"))
                }
                engine.setSpeechRate(0.9f)

                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == "caller_3") {
                            mainHandler.post { startRingtoneAfterAnnounce(appCtx) }
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == "caller_3") {
                            mainHandler.post { startRingtoneAfterAnnounce(appCtx) }
                        }
                    }
                })

                // نطق الاسم (المسجل كنص) 3 مرات بوضوح
                for (i in 1..3) {
                    val mode = if (i == 1) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                    engine.speak(spokenText, mode, null, "caller_$i")
                    if (i < 3) {
                        engine.playSilentUtterance(750L, TextToSpeech.QUEUE_ADD, "pause_$i")
                    }
                }
            } else {
                // إذا تعذر TTS نشغّل الرنين مباشرة حتى لا تفوت المكالمة
                mainHandler.post { startRingtoneAfterAnnounce(appCtx) }
            }
        }
    }

    private fun startRingtoneAfterAnnounce(context: Context) {
        if (!isRinging) return
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            val r = RingtoneManager.getRingtone(context, uri)
            if (r != null) {
                r.audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    r.isLooping = true
                }
                ringtone = r
                r.play()
            }
        } catch (_: Exception) {
        }
    }

    fun stopAll() {
        isRinging = false
        mainHandler.removeCallbacksAndMessages(null)
        try {
            ringtone?.stop()
        } catch (_: Exception) {
        }
        ringtone = null

        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }
}
