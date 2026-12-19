package com.umicall.app

import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.CallScreeningService

class UmiCallScreeningService : CallScreeningService() {

    override fun onScreenCall(callDetails: Call.Details) {
        val number = callDetails.handle?.schemeSpecificPart.orEmpty()

        val builder = CallResponse.Builder()
            .setDisallowCall(false)
            .setRejectCall(false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setSilenceCall(true)
        }
        respondToCall(callDetails, builder.build())

        // الأولوية: اسم النطق العربي المخصص -> اسم جهة الاتصال في الهاتف -> آخر رقمين
        val saved = ContactStore.findByPhone(applicationContext, number)
        val spokenText = when {
            saved != null && saved.spokenName.isNotBlank() -> saved.spokenName.trim()
            else -> {
                val phonebookName = lookupContactName(number) ?: saved?.name
                if (!phonebookName.isNullOrBlank()) {
                    phonebookName
                } else {
                    val digitsOnly = number.filter { it.isDigit() }
                    val lastTwo = if (digitsOnly.length >= 2) digitsOnly.takeLast(2) else digitsOnly
                    val spaced = lastTwo.toCharArray().joinToString(" ")
                    "رقم مجهول، آخر رقمين $spaced"
                }
            }
        }

        IncomingCallAnnouncer.startAnnouncement(applicationContext, spokenText)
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
}
