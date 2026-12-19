package com.umicall.app

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.GridLayout
import android.widget.ImageView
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
import java.io.FileOutputStream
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

    // Temporary photo callback for the Add Contact dialog
    private var pendingPhotoCallback: ((String) -> Unit)? = null
    private var pendingPhotoContactId: String = ""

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
            vibratePattern("success")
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

    // اختيار جهة اتصال واحدة فقط من دليل الهاتف
    private val pickContactLauncher = registerForActivityResult(
        ActivityResultContracts.PickContact()
    ) { contactUri: Uri? ->
        if (contactUri == null) return@registerForActivityResult
        val picked = extractContactDetails(contactUri)
        if (picked == null) {
            Toast.makeText(this, "لم يتم العثور على رقم هاتف لجهة الاتصال", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        val (name, phone, initialPhotoPath) = picked
        showConfirmContactDialog(name, phone, initialPhotoPath)
    }

    // اختيار صورة وجه من المعرض لبطاقة جهة الاتصال
    private val pickPhotoLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { imageUri: Uri? ->
        if (imageUri == null) return@registerForActivityResult
        val savedPath = saveResizedPhotoFromUri(imageUri, pendingPhotoContactId)
        if (savedPath != null) {
            pendingPhotoCallback?.invoke(savedPath)
        } else {
            Toast.makeText(this, "تعذر تحميل الصورة المختارة", Toast.LENGTH_SHORT).show()
        }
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

        if (!hasAllPermissions()) {
            requestAllPermissions()
        } else {
            updateStatusText()
        }

        btnVoiceCall.setOnClickListener {
            vibratePattern("tap")
            if (!hasAllPermissions()) {
                requestAllPermissions()
                return@setOnClickListener
            }
            startOfflineVoiceMatch()
        }

        btnAddContact.setOnClickListener {
            vibratePattern("tap")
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
            val res = tts?.setLanguage(Locale("ar", "DZ"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.language = Locale("ar")
            }
            tts?.setSpeechRate(0.9f)
        }
    }

    // اهتزاز لمسي مميز (Haptic Feedback) لكبار السن
    private fun vibratePattern(kind: String) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!vibrator.hasVibrator()) return
            when (kind) {
                "tap" -> vibrator.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE))
                "success" -> vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 40, 60, 50), -1))
                "error" -> vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 90, 70, 90), -1))
            }
        } catch (_: Exception) {
        }
    }

    // شريط المشرف المحمي بالضغط المطول ثانيتين
    private fun setupCaretakerLongPress() {
        var holdRunnable: Runnable? = null
        tvCaretakerBar.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    tvCaretakerBar.text = "استمر في الضغط..."
                    holdRunnable = Runnable {
                        vibratePattern("success")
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
            "إضافة جهة اتصال (مع صورة و3 تسجيلات)",
            "تفعيل كتم الرنين ونطق اسم المتصل",
            "منع إيقاف التطبيق في الخلفية (البطارية)",
            "التحقق من الأذونات المطلوبة"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("إعدادات المشرف — TaharMother")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> pickContactLauncher.launch(null)
                    1 -> requestCallScreeningRole()
                    2 -> openBatterySettings()
                    3 -> requestAllPermissions()
                }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun openBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            Toast.makeText(
                this,
                "اختر TaharMother واجعله غير مقيّد (Unrestricted / Never sleeping)",
                Toast.LENGTH_LONG
            ).show()
        } catch (_: Exception) {
            Toast.makeText(this, "افتح إعدادات البطارية يدوياً واستثنِ TaharMother", Toast.LENGTH_LONG).show()
        }
    }

    // المطابقة الصوتية المحلية مع فحص الهامش (Margin Rejection)
    private fun startOfflineVoiceMatch() {
        if (isListening) return
        val contacts = ContactStore.loadAll(this)
        if (contacts.isEmpty()) {
            vibratePattern("error")
            Toast.makeText(this, "يرجى إضافة جهة اتصال وتسجيل صوتها أولاً", Toast.LENGTH_LONG).show()
            return
        }

        isListening = true
        btnVoiceCall.text = "قولي الاسم الآن..."
        btnVoiceCall.setBackgroundColor(Color.parseColor("#C8443C"))
        tvStatus.text = "جاري الاستماع..."

        ioExecutor.execute {
            val querySamples = OfflineVoiceMatcher.recordPcmSamples(2200)
            val outcome = if (querySamples != null) {
                OfflineVoiceMatcher.matchWithMargin(querySamples, contacts)
            } else {
                VoiceMatchOutcome.NoMatch
            }

            mainHandler.post {
                isListening = false
                btnVoiceCall.text = "اضغط وتكلم"
                btnVoiceCall.setBackgroundColor(Color.parseColor("#1F7A5A"))

                when (outcome) {
                    is VoiceMatchOutcome.Matched -> {
                        vibratePattern("success")
                        tvStatus.text = "تم التعرف على: ${outcome.contact.name}"
                        showVisualCallConfirmDialog(outcome.contact)
                    }
                    is VoiceMatchOutcome.Ambiguous -> {
                        vibratePattern("tap")
                        tvStatus.text = "اختر الشخص المقصود"
                        showAmbiguousChoiceDialog(outcome.first, outcome.second)
                    }
                    VoiceMatchOutcome.NoMatch -> {
                        vibratePattern("error")
                        tvStatus.text = "غير واضح، حاولي مرة أخرى"
                        speak("ما سمعتش الاسم مليح، عاودي اضغطي وقولي الاسم")
                    }
                }
            }
        }
    }

    // في حال تشابه اسمان قريبان، نعرض صورتيهما مباشرة لتختار الوالدة بلمسة واحدة
    private fun showAmbiguousChoiceDialog(first: SavedContact, second: SavedContact) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(24, 32, 24, 24)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("أيهما تريدين الاتصال به؟")
            .setView(row)
            .setNegativeButton("إلغاء", null)
            .create()

        for (c in listOf(first, second)) {
            val card = buildContactCardView(c, compact = true) {
                dialog.dismiss()
                showVisualCallConfirmDialog(c)
            }
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(10, 0, 10, 0)
            }
            row.addView(card, lp)
        }

        dialog.show()
    }

    // قراءة الاسم والرقم وصورة جهة الاتصال المختارة إن وجدت
    private fun extractContactDetails(contactUri: Uri): Triple<String, String, String>? {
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

        // محاولة استخراج صورة جهة الاتصال تلقائياً من دليل الهاتف
        var photoPath = ""
        try {
            val photoStream = ContactsContract.Contacts.openContactPhotoInputStream(contentResolver, contactUri, true)
            if (photoStream != null) {
                val bmp = BitmapFactory.decodeStream(photoStream)
                photoStream.close()
                if (bmp != null) {
                    photoPath = saveBitmapToPhotos(bmp, "c_${System.currentTimeMillis()}")
                }
            }
        } catch (_: Exception) {
        }

        return Triple(finalName, finalPhone, photoPath)
    }

    // خطوة 2: شاشة التأكيد + اختيار صورة الوجه + حقل النطق العربي لـ TTS
    private fun showConfirmContactDialog(name: String, phone: String, initialPhotoPath: String) {
        val tempId = "c_${System.currentTimeMillis()}"
        var currentPhotoPath = initialPhotoPath

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 28, 44, 12)
        }

        val imgPreview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(190, 190).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = 16
            }
            scaleType = ImageView.ScaleType.CENTER_CROP
        }

        fun refreshPreview() {
            val bmp = loadCircularPhoto(currentPhotoPath)
            if (bmp != null) {
                imgPreview.visibility = View.VISIBLE
                imgPreview.setImageBitmap(bmp)
            } else {
                imgPreview.visibility = View.GONE
            }
        }
        refreshPreview()

        val dupWarn = if (ContactStore.hasDuplicateName(this, name)) {
            "\n⚠️ تنبيه: يوجد شخص آخر بنفس الاسم."
        } else ""

        val tvInfo = TextView(this).apply {
            text = "الاسم: $name\nالرقم: $phone$dupWarn"
            textSize = 16f
            setTextColor(Color.parseColor("#1B2421"))
            setPadding(0, 0, 0, 18)
        }

        val btnPickPhoto = MaterialButton(this).apply {
            text = if (currentPhotoPath.isNotEmpty()) "تغيير صورة الوجه" else "+ اختيار صورة الوجه (موصى به)"
            textSize = 15f
            setBackgroundColor(Color.parseColor("#E3F3EC"))
            setTextColor(Color.parseColor("#1F7A5A"))
            setOnClickListener {
                pendingPhotoContactId = tempId
                pendingPhotoCallback = { path ->
                    currentPhotoPath = path
                    text = "تم اختيار الصورة ✓ (اضغط للتغيير)"
                    refreshPreview()
                }
                pickPhotoLauncher.launch("image/*")
            }
        }

        val tvTtsLabel = TextView(this).apply {
            text = "اسم النطق بالعربية عند المكالمة الواردة (مفيد إذا كان الاسم بالفرنسية):"
            textSize = 13f
            setTextColor(Color.parseColor("#52605A"))
            setPadding(0, 18, 0, 6)
        }

        val etSpokenName = EditText(this).apply {
            setText(name)
            hint = "مثال: الطاهر أو خالتي فاطمة"
            textSize = 16f
        }

        container.addView(imgPreview)
        container.addView(tvInfo)
        container.addView(btnPickPhoto)
        container.addView(tvTtsLabel)
        container.addView(etSpokenName)

        MaterialAlertDialogBuilder(this)
            .setTitle("تأكيد جهة الاتصال")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("تأكيد وتسجيل الصوت") { _, _ ->
                val spoken = etSpokenName.text.toString().trim().ifEmpty { name }
                showRecordThreeSamplesDialog(tempId, name, phone, currentPhotoPath, spoken)
            }
            .setNegativeButton("إلغاء") { _, _ ->
                if (currentPhotoPath.isNotEmpty()) File(currentPhotoPath).delete()
            }
            .show()
    }

    // خطوة 3: تسجيل 3 عينات بصوت الوالدة
    private fun showRecordThreeSamplesDialog(
        contactId: String,
        name: String,
        phone: String,
        photoPath: String,
        spokenName: String
    ) {
        val voicesDir = File(filesDir, "voices").apply { mkdirs() }
        val recordedFiles = mutableListOf<File>()
        var recordingNow = false

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 16)
        }

        val tvHint = TextView(this).apply {
            text = "سجّل الاسم 3 مرات بصوت الوالدة في جو طبيعي.\nاضغط الزر ودعها تقول: \"$spokenName\""
            textSize = 16f
            setTextColor(Color.parseColor("#1B2421"))
            setPadding(0, 0, 0, 20)
        }

        val tvProgress = TextView(this).apply {
            text = "العينات المسجلة: 0 / 3"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1F7A5A"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 18)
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
                if (photoPath.isNotEmpty()) File(photoPath).delete()
            }
            .create()

        dialog.setOnShowListener {
            val saveBtn = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            saveBtn.isEnabled = false

            btnRec.setOnClickListener {
                if (recordingNow || recordedFiles.size >= 3) return@setOnClickListener
                recordingNow = true
                val sampleIdx = recordedFiles.size + 1
                vibratePattern("tap")
                btnRec.text = "جاري التسجيل... قولي \"$spokenName\""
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
                            vibratePattern("success")

                            tvProgress.text = "العينات المسجلة: ${recordedFiles.size} / 3 ✓"
                            btnPlay.isEnabled = true
                            btnPlay.alpha = 1f
                            saveBtn.isEnabled = true

                            if (recordedFiles.size < 3) {
                                btnRec.text = "سجّل العينة ${recordedFiles.size + 1} من 3"
                            } else {
                                btnRec.text = "اكتملت 3 عينات صوتية ✓"
                                btnRec.isEnabled = false
                                tvHint.text = "ممتاز! اضغط حفظ لإضافة \"$name\" للشاشة الرئيسية."
                            }
                        } else {
                            vibratePattern("error")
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
                    photoPath = photoPath,
                    spokenName = spokenName,
                    colorHex = ContactStore.nextColor(this)
                )
                ContactStore.addOrUpdate(this, saved)
                renderContactsGrid()
                vibratePattern("success")
                tvStatus.text = "تمت إضافة \"$name\" بنجاح ✓"
                dialog.dismiss()
            }
        }

        dialog.show()
    }

    // نافذة تأكيد بصرية كبيرة بدون الحاجة للقراءة (صورة كبيرة + زر أخضر ✓ + زر أحمر ✕)
    private fun showVisualCallConfirmDialog(contact: SavedContact) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(36, 40, 36, 28)
        }

        val avatarView = buildAvatarView(contact, sizePx = 240)
        val tvName = TextView(this).apply {
            text = contact.name
            textSize = 28f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1B2421"))
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 28)
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(root)
            .create()

        val btnYes = MaterialButton(this).apply {
            text = "✓  اتصال"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#1F7A5A"))
            setTextColor(Color.WHITE)
            cornerRadius = 48
            layoutParams = LinearLayout.LayoutParams(0, 175, 1f).apply { marginEnd = 14 }
            setOnClickListener {
                vibratePattern("success")
                tts?.stop()
                IncomingCallAnnouncer.stopAll()
                dialog.dismiss()
                ContactStore.incrementCallCount(this@MainActivity, contact.id)
                dialNumber(contact.phone)
            }
        }

        val btnNo = MaterialButton(this).apply {
            text = "✕  إلغاء"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#C8443C"))
            setTextColor(Color.WHITE)
            cornerRadius = 48
            layoutParams = LinearLayout.LayoutParams(0, 175, 1f)
            setOnClickListener {
                vibratePattern("tap")
                tts?.stop()
                dialog.dismiss()
            }
        }

        btnRow.addView(btnYes)
        btnRow.addView(btnNo)
        root.addView(avatarView)
        root.addView(tvName)
        root.addView(btnRow)

        dialog.show()
    }

    private fun renderContactsGrid() {
        contactsGrid.removeAllViews()
        val list = ContactStore.loadAll(this)

        // إخفاء زر الإضافة الكبير تلقائياً إذا وُجدت 4 جهات فأكثر لتقليل الازدحام (يبقى متاحاً في وضع المشرف)
        btnAddContact.visibility = if (list.size >= 4) View.GONE else View.VISIBLE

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
            val card = buildContactCardView(contact, compact = false) {
                vibratePattern("tap")
                showVisualCallConfirmDialog(contact)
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

    private fun buildContactCardView(
        contact: SavedContact,
        compact: Boolean,
        onTap: () -> Unit
    ): MaterialCardView {
        val card = MaterialCardView(this).apply {
            radius = 48f
            setCardBackgroundColor(Color.WHITE)
            strokeColor = Color.parseColor(contact.colorHex)
            strokeWidth = 4
            cardElevation = 4f
        }

        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(20, if (compact) 22 else 30, 20, if (compact) 20 else 26)
        }

        val avatarView = buildAvatarView(contact, sizePx = if (compact) 140 else 170)
        val tvName = TextView(this).apply {
            text = contact.name
            textSize = if (compact) 18f else 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#1B2421"))
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(0, 14, 0, 0)
        }

        inner.addView(avatarView)
        inner.addView(tvName)
        card.addView(inner)

        card.setOnClickListener { onTap() }

        if (!compact) {
            card.setOnLongClickListener {
                MaterialAlertDialogBuilder(this)
                    .setTitle(contact.name)
                    .setItems(arrayOf("تغيير صورة الوجه", "سماع الصوت المسجل", "حذف جهة الاتصال")) { _, which ->
                        when (which) {
                            0 -> {
                                pendingPhotoContactId = contact.id
                                pendingPhotoCallback = { newPath ->
                                    ContactStore.addOrUpdate(this, contact.copy(photoPath = newPath))
                                    renderContactsGrid()
                                }
                                pickPhotoLauncher.launch("image/*")
                            }
                            1 -> {
                                val f = contact.voicePaths.firstOrNull()?.let { File(it) }
                                if (f != null && f.exists()) {
                                    ioExecutor.execute { OfflineVoiceMatcher.playPcmFile(f) }
                                }
                            }
                            2 -> {
                                ContactStore.deleteById(this, contact.id)
                                renderContactsGrid()
                            }
                        }
                    }
                    .show()
                true
            }
        }
        return card
    }

    private fun buildAvatarView(contact: SavedContact, sizePx: Int): View {
        val circularBmp = loadCircularPhoto(contact.photoPath)
        if (circularBmp != null) {
            return ImageView(this).apply {
                setImageBitmap(circularBmp)
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            }
        }
        val initial = contact.name.trim().let {
            val clean = if (it.startsWith("ال") && it.length > 2) it.substring(2) else it
            clean.firstOrNull()?.toString() ?: "؟"
        }
        return TextView(this).apply {
            text = initial
            textSize = if (sizePx >= 200) 44f else 30f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(contact.colorHex))
            }
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
        }
    }

    private fun saveResizedPhotoFromUri(uri: Uri, contactId: String): String? {
        return try {
            val input = contentResolver.openInputStream(uri) ?: return null
            val bmp = BitmapFactory.decodeStream(input)
            input.close()
            if (bmp == null) return null
            saveBitmapToPhotos(bmp, contactId)
        } catch (_: Exception) {
            null
        }
    }

    private fun saveBitmapToPhotos(src: Bitmap, contactId: String): String {
        val size = minOf(src.width, src.height)
        val x = (src.width - size) / 2
        val y = (src.height - size) / 2
        val square = Bitmap.createBitmap(src, x, y, size, size)
        val scaled = Bitmap.createScaledBitmap(square, 256, 256, true)

        val dir = File(filesDir, "photos").apply { mkdirs() }
        val outFile = File(dir, "$contactId.jpg")
        FileOutputStream(outFile).use { fos ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 88, fos)
        }
        return outFile.absolutePath
    }

    private fun loadCircularPhoto(path: String): Bitmap? {
        if (path.isBlank()) return null
        val f = File(path)
        if (!f.exists()) return null
        val src = BitmapFactory.decodeFile(path) ?: return null
        val size = minOf(src.width, src.height)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val rect = Rect(0, 0, size, size)
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(src, rect, rect, paint)
        return output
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
        tts?.stop()
        IncomingCallAnnouncer.stopAll()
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
