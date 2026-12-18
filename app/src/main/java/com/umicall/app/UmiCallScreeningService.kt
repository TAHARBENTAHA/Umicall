package com.umicall.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.speech.tts.TextToSpeech
import android.telecom.Call
import android.telecom.CallScreeningService
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class UmiCallScreeningService : CallScreeningService() {

    private var tts: TextToSpeech? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()

    override fun onScreenCall(callDetails: Call.Details) {
        val number = callDetails.handle?.schemeSpecificPart.orEmpty()
        val savedContact = ContactStore.findByPhone(applicationContext, number)

        val builder = CallResponse.Builder()
            .setDisallowCall(false)
            .setRejectCall(false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setSilenceCall(true)
        }

        respondToCall(callDetails, builder.build())

        val voiceFile = savedContact?.voicePaths?.firstOrNull()?.let { File(it) }
        if (voiceFile != null && voiceFile.exists()) {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)

            ioExecutor.execute {
                OfflineVoiceMatcher.playPcmFile(voiceFile, useAlarmStream = true, repeatCount = 3)
            }
        } else {
            val contactName = savedContact?.name ?: lookupContactName(number)
            val message = if (!contactName.isNullOrBlank()) {
                "$contactName يتصل بيك"
            } else {
                val lastTwo = if (number.length >= 2) number.takeLast(2) else number
                val spacedDigits = lastTwo.toCharArray().joinToString(" ")
                "رقم غريب يتصل، آخر رقمين $spacedDigits"
            }
            announceTtsThreeTimes(message)
        }
    }

    private fun lookupContactName(phoneNumber: String): String? {
        if (phoneNumber.isBlank()) return null
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            Uri.encode(phoneNumber)
        )
        return try {
            contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun announceTtsThreeTimes(text: String) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)

        tts = TextToSpeech(applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.setAudioAttributes(attrs)
                tts?.language = Locale("ar", "DZ")
                for (i in 1..3) {
                    val mode = if (i == 1) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                    tts?.speak(text, mode, null, "caller_$i")
                    if (i < 3) {
                        tts?.playSilentUtterance(900L, TextToSpeech.QUEUE_ADD, "pause_$i")
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
