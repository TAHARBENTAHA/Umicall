package com.umicall.app

import android.Manifest
import android.app.role.RoleManager
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var tvStatus: TextView
    private lateinit var btnVoiceCall: MaterialButton
    private lateinit var btnAddContact: MaterialButton
    private lateinit var contactsGrid: GridLayout
    private lateinit var tvCaretakerBar: TextView

    private var tts: TextToSpeech? = null
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isListening = false

    private val requiredPermissions: Array<String>
        get() {
            val perms = mutableListOf(
                Manifest.permission.CALL_PHONE,
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.READ_CALL_LOG
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            return perms.toTypedArray()
        }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val allGranted = result.values.all { it }
        if (allGranted) {
            tvStatus.text = "تم تفعيل الأذونات بنجاح ✓"
            speak("تم تجهيز التطبيق، اضغطي وتكلمي للاتصال")
            requestCallScreeningRole()
        } else {
            tvStatus.text = "يرجى السماح بالأذونات ليعمل التطبيق"
        }
    }

    private val roleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updateStatusText()
    }

    // 1. اختيار جهة اتصال واحدة فقط من دليل الهاتف
    private val pickContactLauncher = registerForActivityResult(
        ActivityResultContracts.PickContact()
    ) { contactUri: Uri? ->
        if (contactUri == null) return@registerForActivityResult
        val picked = extractContactDetails(contactUri)
        if (picked == null) {
            Toast.makeText(this, "لم يتم العثور على رقم هاتف لجهة الاتصال", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        val (name, phone) = picked
        showConfirmContactDialog(name, phone)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        btnVoiceCall = findViewById(R.id.btnVoiceCall)
        btnAddContact = findViewById(R.id.btnAddContact)
        contactsGrid = findViewById(R.id.contactsGrid)
        tvCaretakerBar = findViewById(R.id.tvCaretakerBar)

        tts = TextToSpeech(this, this)

        // طلب الأذونات تلقائياً عند أول تشغيل بعد التثبيت
        if (!hasAllPermissions()) {
            requestAllPermissions()
        } else {
            updateStatusText()
        }

        btnVoiceCall.setOnClickListener {
            if (!hasAllPermissions()) {
                requestAllPermissions()
                return@setOnClickListener
            }
            startOfflineVoiceMatch()
        }

        btnAddContact.setOnClickListener {
            if (!hasPermission(Manifest.permission.READ_CONTACTS) || !hasPermission(Manifest.permission.RECORD_AUDIO)) {
                requestAllPermissions()
                return@setOnClickListener
            }
            pickContactLauncher.launch(null)
        }

        setupCaretakerLongPress()
        renderContactsGrid()
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("ar", "DZ")
        }
    }

    // شريط الإعدادات المحمي بالضغط المطول ثانيتين (مثل Mimallo)
    private fun setupCaretakerLongPress() {
        var holdRunnable: Runnable? = null
        tvCaretakerBar.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    tvCaretakerBar.text = "استمر في الضغط..."
                    holdRunnable = Runnable {
                        tvCaretakerBar.text = "اضغط هنا ثانيتين لفتح إعدادات المشرف"
                        showCaretakerMenu()
                    }
                    mainHandler.postDelayed(holdRunnable!!, 1800)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holdRunnable?.let { mainHandler.removeCallbacks(it) }
                    tvCaretakerBar.text = "اضغط هنا ثانيتين لفتح إعدادات المشرف"
                    v.performClick()
                    true
                }
                else -> false
            }
        }
    }

    private fun showCaretakerMenu() {
        val options = arrayOf(
            "إضافة جهة اتصال وتسجيل صوتها",
            "تفعيل كتم الرنين ونطق اسم المتصل",
            "التحقق من الأذونات المطلوبة"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("إعدادات المشرف")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> pickContactLauncher.launch(null)
                    1 -> requestCallScreeningRole()
                    2 -> requestAllPermissions()
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    // المطابقة الصوتية المحلية بدون إنترنت (تسجيل صوت الأم ومقارنته بالعينات)
    private fun startOfflineVoiceMatch() {
        if (isListening) return
        val contacts = ContactStore.loadAll(this)
        if (contacts.isEmpty()) {
            speak("أضيفي جهة اتصال أولاً")
            Toast.makeText(this, "يرجى إضافة جهة اتصال وتسجيل صوتها أولاً", Toast.LENGTH_LONG).show()
            return
        }

        isListening = true
        btnVoiceCall.text = "قولي الاسم الآن..."
        btnVoiceCall.setBackgroundColor(Color.parseColor("#C8443C"))
        tvStatus.text = "جاري الاستماع (بدون إنترنت)..."

        ioExecutor.execute {
            val querySamples = OfflineVoiceMatcher.recordPcmSamples(2200)
            val result = if (querySamples != null) {
                OfflineVoiceMatcher.findBestMatch(querySamples, contacts)
            } else null

            mainHandler.post {
                isListening = false
                btnVoiceCall.text = "اضغط وتكلم"
                btnVoiceCall.setBackgroundColor(Color.parseColor("#1F7A5A"))

                if (result != null) {
                    val (matchedContact, _) = result
                    tvStatus.text = "تم التعرف على: ${matchedContact.name}"
                    showCallConfirmDialog(matchedContact)
                } else {
                    tvStatus.text = "غير واضح، حاولي مرة أخرى في مكان هادئ"
                    speak("ما سمعتش الاسم مليح، عاودي اضغطي وقولي الاسم")
                }
            }
        }
    }

    // قراءة الاسم والرقم لجهة الاتصال المختارة
    private fun extractContactDetails(contactUri: Uri): Pair<String, String>? {
        var contactId: String? = null
        var displayName: String? = null

        contentResolver.query(
            contactUri,
            arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                contactId = cursor.getString(0)
                displayName = cursor.getString(1)
            }
        }

        val id = contactId ?: return null
        var phoneNumber: String? = null
        contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.CONTACT_ID} = ?",
            arrayOf(id), null
        )?.use { phoneCursor ->
            if (phoneCursor.moveToFirst()) {
                phoneNumber = phoneCursor.getString(0)
            }
        }

        val finalPhone = phoneNumber?.trim() ?: return null
        val finalName = displayName?.trim().takeUnless { it.isNullOrEmpty() } ?: finalPhone
        return Pair(finalName, finalPhone)
    }

    // 2. نافذة التأكيد بعد اختيار جهة اتصال واحدة فقط
    private fun showConfirmContactDialog(name: String, phone: String) {
        val dupWarn = if (ContactStore.hasDuplicateName(this, name)) {
            "\n\n⚠️ تنبيه: يوجد شخص آخر بنفس الاسم، يفضّل تمييزه."
        } else ""

        speak("تم اختيار $name، اضغطي تأكيد لتسجيل الصوت")
        MaterialAlertDialogBuilder(this)
            .setTitle("تأكيد جهة الاتصال")
            .setMessage("الاسم: $name\nالرقم: $phone$dupWarn")
            .setCancelable(false)
            .setPositiveButton("تأكيد وتسجيل الصوت") { _, _ ->
                showRecordThreeSamplesDialog(name, phone)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    // 3. تسجيل صوت نطق الاسم 3 مرات (مثل Mimallo لدقة مطابقة عالية بدون إنترنت)
    private fun showRecordThreeSamplesDialog(name: String, phone: String) {
        val voicesDir = File(filesDir, "voices").apply { mkdirs() }
        val contactId = "c_${System.currentTimeMillis()}"
        val recordedFiles = mutableListOf<File>()
        var recordingNow = false

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        val tvHint = TextView(this).apply {
            text = "سجّل الاسم 3 مرات بصوت الوالدة.\nاضغط الزر ودعها تقول: \"$name\""
            textSize = 16f
            setTextColor(Color.parseColor("#1B2421"))
            setPadding(0, 0, 0, 24)
        }

        val tvProgress = TextView(this).apply {
            text = "العينات المسجلة: 0 / 3"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1F7A5A"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 20)
        }

        val btnRec = MaterialButton(this).apply {
            text = "سجّل العينة 1 من 3"
            textSize = 18f
            setBackgroundColor(Color.parseColor("#1F7A5A"))
            setTextColor(Color.WHITE)
            minimumHeight = 145
        }

        val btnPlay = MaterialButton(this).apply {
            text = "سماع آخر تسجيل"
            textSize = 16f
            setBackgroundColor(Color.parseColor("#E3F3EC"))
            setTextColor(Color.parseColor("#1F7A5A"))
            isEnabled = false
            alpha = 0.5f
        }

        container.addView(tvHint)
        container.addView(tvProgress)
        container.addView(btnRec)
        container.addView(btnPlay)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("تسجيل صوت: $name")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("حفظ", null)
            .setNegativeButton("إلغاء") { _, _ ->
                recordedFiles.forEach { it.delete() }
            }
            .create()

        dialog.setOnShowListener {
            val saveBtn = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            saveBtn.isEnabled = false

            btnRec.setOnClickListener {
                if (recordingNow || recordedFiles.size >= 3) return@setOnClickListener
                recordingNow = true
                val sampleIdx = recordedFiles.size + 1
                btnRec.text = "جاري التسجيل... قولي \"$name\""
                btnRec.setBackgroundColor(Color.parseColor("#C8443C"))
                btnRec.isEnabled = false

                ioExecutor.execute {
                    val samples = OfflineVoiceMatcher.recordPcmSamples(2000)
                    mainHandler.post {
                        recordingNow = false
                        btnRec.isEnabled = true
                        btnRec.setBackgroundColor(Color.parseColor("#1F7A5A"))

                        if (samples != null && samples.size > 1200) {
                            val outFile = File(voicesDir, "${contactId}_$sampleIdx.pcm")
                            OfflineVoiceMatcher.savePcm(outFile, samples)
                            recordedFiles.add(outFile)

                            tvProgress.text = "العينات المسجلة: ${recordedFiles.size} / 3 ✓"
                            btnPlay.isEnabled = true
                            btnPlay.alpha = 1f
                            saveBtn.isEnabled = true

                            if (recordedFiles.size < 3) {
                                btnRec.text = "سجّل العينة ${recordedFiles.size + 1} من 3"
                            } else {
                                btnRec.text = "اكتملت 3 عينات صوتية ✓"
                                btnRec.isEnabled = false
                                tvHint.text = "ممتاز! اضغط على حفظ لإضافة \"$name\" إلى الشاشة الرئيسية."
                            }
                        } else {
                            btnRec.text = "أعد تسجيل العينة $sampleIdx"
                            Toast.makeText(this, "الصوت غير واضح، أعد المحاولة", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }

            btnPlay.setOnClickListener {
                val lastFile = recordedFiles.lastOrNull() ?: return@setOnClickListener
                ioExecutor.execute {
                    OfflineVoiceMatcher.playPcmFile(lastFile, useAlarmStream = false, repeatCount = 1)
                }
            }

            saveBtn.setOnClickListener {
                if (recordedFiles.isEmpty()) return@setOnClickListener
                val saved = SavedContact(
                    id = contactId,
                    name = name,
                    phone = phone,
                    voicePaths = recordedFiles.map { it.absolutePath },
                    colorHex = ContactStore.nextColor(this)
                )
                ContactStore.addOrUpdate(this, saved)
                renderContactsGrid()
                tvStatus.text = "تمت إضافة \"$name\" بنجاح ✓"
                speak("تم حفظ $name بنجاح")
                dialog.dismiss()
            }
        }

        dialog.show()
    }

    private fun renderContactsGrid() {
        contactsGrid.removeAllViews()
        val list = ContactStore.loadAll(this)

        if (list.isEmpty()) {
            val tv = TextView(this).apply {
                text = "اضغط على زر \"إضافة جهة اتصال\" بالأعلى للبدء"
                textSize = 16f
                setTextColor(Color.parseColor("#66756E"))
                gravity = Gravity.CENTER
                setPadding(16, 40, 16, 40)
            }
            val lp = GridLayout.LayoutParams().apply {
                columnSpec = GridLayout.spec(0, 2, 1f)
                width = GridLayout.LayoutParams.MATCH_PARENT
            }
            contactsGrid.addView(tv, lp)
            return
        }

        for (contact in list) {
            val card = MaterialCardView(this).apply {
                radius = 48f
                setCardBackgroundColor(Color.WHITE)
                strokeColor = Color.parseColor("#DDE3DE")
                strokeWidth = 2
                cardElevation = 4f
            }

            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(24, 34, 24, 30)
            }

            val initial = contact.name.trim().let {
                val clean = if (it.startsWith("ال") && it.length > 2) it.substring(2) else it
                clean.firstOrNull()?.toString() ?: "؟"
            }

            val avatar = TextView(this).apply {
                text = initial
                textSize = 30f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(contact.colorHex))
                }
                layoutParams = LinearLayout.LayoutParams(150, 150).apply {
                    bottomMargin = 18
                }
            }

            val tvName = TextView(this).apply {
                text = contact.name
                textSize = 22f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#1B2421"))
                gravity = Gravity.CENTER
                maxLines = 1
            }

            inner.addView(avatar)
            inner.addView(tvName)
            card.addView(inner)

            card.setOnClickListener {
                showCallConfirmDialog(contact)
            }

            card.setOnLongClickListener {
                MaterialAlertDialogBuilder(this)
                    .setTitle(contact.name)
                    .setItems(arrayOf("سماع الصوت المسجل", "حذف جهة الاتصال")) { _, which ->
                        if (which == 0) {
                            val f = contact.voicePaths.firstOrNull()?.let { File(it) }
                            if (f != null && f.exists()) {
                                ioExecutor.execute { OfflineVoiceMatcher.playPcmFile(f) }
                            }
                        } else {
                            ContactStore.deleteById(this, contact.id)
                            renderContactsGrid()
                        }
                    }
                    .show()
                true
            }

            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = GridLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(12, 12, 12, 12)
            }
            contactsGrid.addView(card, lp)
        }
    }

    private fun showCallConfirmDialog(contact: SavedContact) {
        val voiceFile = contact.voicePaths.firstOrNull()?.let { File(it) }
        if (voiceFile != null && voiceFile.exists()) {
            ioExecutor.execute { OfflineVoiceMatcher.playPcmFile(voiceFile) }
        } else {
            speak("هل تريدين الاتصال بـ ${contact.name}؟")
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("تأكيد الاتصال")
            .setMessage("هل تريدين الاتصال بـ ${contact.name}؟")
            .setPositiveButton("نعم، اتصل الآن") { _, _ ->
                ContactStore.incrementCallCount(this, contact.id)
                dialNumber(contact.phone)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasAllPermissions(): Boolean {
        return requiredPermissions.all { hasPermission(it) }
    }

    private fun requestAllPermissions() {
        val missing = requiredPermissions.filter { !hasPermission(it) }.toTypedArray()
        if (missing.isNotEmpty()) {
            permissionsLauncher.launch(missing)
        } else {
            updateStatusText()
        }
    }

    private fun requestCallScreeningRole() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = getSystemService(RoleManager::class.java)
            if (roleManager != null && roleManager.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)) {
                if (!roleManager.isRoleHeld(RoleManager.ROLE_CALL_SCREENING)) {
                    val intent = roleManager.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)
                    roleLauncher.launch(intent)
                }
            }
        }
    }

    private fun dialNumber(phone: String) {
        if (!hasPermission(Manifest.permission.CALL_PHONE)) {
            requestAllPermissions()
            return
        }
        startActivity(Intent(Intent.ACTION_CALL, Uri.parse("tel:$phone")))
    }

    private fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "umi_tts")
    }

    private fun updateStatusText() {
        tvStatus.text = if (hasAllPermissions()) {
            "اضغطي الزر الأخضر وقولي الاسم"
        } else {
            "يرجى منح الأذونات من إعدادات المشرف"
        }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
