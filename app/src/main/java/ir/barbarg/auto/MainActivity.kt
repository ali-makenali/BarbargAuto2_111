package ir.barbarg.auto

import android.Manifest
import android.content.Context
import android.content.ComponentName
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.webkit.WebResourceRequest
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Spinner
import android.widget.ArrayAdapter
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import ir.barbarg.auto.data.LocalDatabase
import ir.barbarg.auto.data.ExcelWorkbook
import ir.barbarg.auto.data.PartyContactResolver
import ir.barbarg.auto.data.SupabaseSession
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class MainActivity : AppCompatActivity() {
    private lateinit var localDb: LocalDatabase
    private lateinit var supabaseSession: SupabaseSession
    private var dashboard: WebView? = null
    private var contentRoot: FrameLayout? = null
    private var lastTraceCode = ""
    private lateinit var excelExportLauncher: androidx.activity.result.ActivityResultLauncher<String>
    private lateinit var excelImportLauncher: androidx.activity.result.ActivityResultLauncher<Array<String>>
    private val credentialPrefs by lazy { getSharedPreferences("barbarg_driver_credentials", MODE_PRIVATE) }
    private val automationPrefs by lazy { getSharedPreferences("barbarg_automation", MODE_PRIVATE) }

    private fun normalizeNationalCode(value: String): String = value
        .replace('۰', '0').replace('۱', '1').replace('۲', '2')
        .replace('۳', '3').replace('۴', '4').replace('۵', '5')
        .replace('۶', '6').replace('۷', '7').replace('۸', '8')
        .replace('۹', '9')
        .replace('٠', '0').replace('١', '1').replace('٢', '2')
        .replace('٣', '3').replace('٤', '4').replace('٥', '5')
        .replace('٦', '6').replace('٧', '7').replace('٨', '8')
        .replace('٩', '9')
        .filter { it in '0'..'9' }

    private fun credentialKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "barname_driver_password_key"
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    private fun saveDriverPassword(password: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, credentialKey())
        val encrypted = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
        credentialPrefs.edit()
            .putString("password_iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("password_data", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
    }

    private fun readDriverPassword(): String {
        val iv = credentialPrefs.getString("password_iv", null) ?: return ""
        val data = credentialPrefs.getString("password_data", null) ?: return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, credentialKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) { "" }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        excelExportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")) { uri ->
            if (uri != null) writeExcel(uri) else notifyExcel(false, "ذخیره فایل Excel لغو شد.")
        }
        excelImportLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) readExcel(uri) else notifyExcel(false, "انتخاب فایل Excel لغو شد.")
        }
        localDb = LocalDatabase(this)
        supabaseSession = SupabaseSession(this)
        lastTraceCode = localDb.latestIssuedTrace()
        // Restore/publish this installation's owner-scoped records for Telegram pairing and cloud backup.
        syncExistingLocalData()
        // داشبورد بدون ورود داخلی اجرا می‌شود؛ ورود رسمی از صفحه سامانه انجام می‌شود.
        openDashboard()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                finish()
            }
        })
    }

    private fun isAutomationServiceEnabled(): Boolean {
        val component = ComponentName(this, ir.barbarg.auto.automation.BarbargAutomationService::class.java)
            .flattenToString()
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.split(':').any { it.equals(component, ignoreCase = true) }
    }

    private fun openAutomationSettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            notifyPage(false, "بازکردن تنظیمات دسترسی‌پذیری ناموفق بود: " + (e.message ?: "خطای نامشخص"))
        }
    }

    private fun beginAutomation(payload: String, driverNationalCode: String) {
        val selectedNationalCode = normalizeNationalCode(driverNationalCode)
        if (!selectedNationalCode.matches(Regex("\\d{10}"))) {
            notifyPage(false, "کد ملی راننده انتخاب‌شده معتبر نیست؛ ابتدا اطلاعات همان راننده را ذخیره کنید.")
            return
        }

        Log.i("BarbargAuto",
            "BEGIN_AUTOMATION payloadLength=${payload.length}; personal payload omitted")

        // The login service reads this value from the credentials store. Persist
        // the currently selected driver here as well, including Excel-imported drivers.
        credentialPrefs.edit()
            .putString("driver_national_code", selectedNationalCode)
            .apply()

        automationPrefs.edit()
            .putString("payload", payload)
            .putBoolean("automation_requested", true)
            .putBoolean("login_only_requested", false)
            .putBoolean("pending_launch", true)
            .putBoolean("welcome_login_clicked", false)
            .putBoolean("login_clicked", false)
            .putBoolean("target_clicked", false)
            // Start every issuance attempt with a clean workflow state.
            // Preferences survive app launches, so stale optional-prompt/address
            // flags from a previous attempt must not block this new run.
            .putBoolean("vehicle_selected", false)
            .putBoolean("driver_selected", false)
            .putBoolean("plate_dropdown_opened", false)
            .putBoolean("plate_selected", false)
            .putBoolean("plate_option_clicked", false)
            .putBoolean("plate_list_close_attempted", false)
            .putBoolean("driver_dropdown_opened", false)
            .putBoolean("driver_tab_clicked", false)
            .putBoolean("cargo_tab_clicked", false)
            .putBoolean("new_cargo_clicked", false)
            .putBoolean("cargo_dropdown_opened", false)
            .putBoolean("cargo_option_clicked", false)
            .putBoolean("cargo_pack_dropdown_opened", false)
            .putBoolean("cargo_pack_selected", false)
            .putBoolean("cargo_add_clicked", false)
            .putBoolean("cargo_selected", false)
            .putBoolean("post_cargo_no_thanks_waiting", false)
            .putInt("post_cargo_no_thanks_count", 0)
            .putBoolean("origin_recent_address_selected", false)
            .putBoolean("destination_recent_address_selected", false)
            .remove("selected_cargo")
            .remove("origin_recent_address_text")
            .remove("destination_recent_address_text")
            .putInt("workflow_step", 1)
            .putString("stage", "waiting_accessibility")
            .putString("status", "اطلاعات حمل ذخیره شد؛ در حال آماده‌سازی اتوماسیون اپ رسمی.")
            .putString("driver_national_code", selectedNationalCode)
            .apply()

        if (isAutomationServiceEnabled()) {
            automationPrefs.edit().putBoolean("pending_launch", false).apply()
            launchOfficialMobileApp(selectedNationalCode)
        } else {
            notifyPage(false, "برای تکمیل خودکار، سرویس «تکمیل خودکار باربرگ» را در صفحه تنظیمات دسترسی‌پذیری فعال کنید؛ پس از بازگشت، اپ رسمی باز می‌شود.")
            openAutomationSettings()
        }
    }

    override fun onResume() {
        super.onResume()
        if (automationPrefs.getBoolean("pending_launch", false) && isAutomationServiceEnabled()) {
            automationPrefs.edit().putBoolean("pending_launch", false).apply()
            launchOfficialMobileApp(automationPrefs.getString("driver_national_code", "") ?: "")
        }
    }

    private fun launchOfficialMobileApp(driverNationalCode: String = "") {
        // Package name supplied from the installed official app details.
        val packageName = "com.baarnameshahri"
        val launcherIntent = packageManager.getLaunchIntentForPackage(packageName)

        // Resolve the exported launcher activity dynamically. Do not guess Activity class names.
        val resolvedIntent = launcherIntent ?: run {
            val query = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(packageName)
            packageManager.queryIntentActivities(query, 0)
                .firstOrNull()
                ?.activityInfo
                ?.let { info ->
                    Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(info.packageName, info.name)
                }
        }

        if (resolvedIntent == null) {
            val installed = try {
                packageManager.getApplicationInfo(packageName, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }

            val message = if (installed) {
                "برنامه رسمی با شناسه com.baarnameshahri نصب است، اما اندروید هیچ فعالیتی با نقش لانچر برای آن پیدا نکرد. نسخه برنامه یا فعال‌بودن آن بررسی شود."
            } else {
                "برنامه رسمی باربرگ با شناسه com.baarnameshahri در همین فضای کاربری اندروید پیدا نشد. نصب‌بودن آن در همین پروفایل بررسی شود."
            }
            notifyPage(false, message)
            return
        }

        try {
            resolvedIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(resolvedIntent)

            val suffix = if (automationPrefs.getBoolean("automation_requested", false)) {
                " پس از ورود راننده، اتوماسیون انتخاب بارنامه حقیقی شهری و تکمیل فرم‌ها را آغاز می‌کند."
            } else if (driverNationalCode.matches(Regex("\\d{10}"))) {
                " کد ملی راننده برای اجرای فرایند آماده شد."
            } else {
                " ورود و ثبت باربرگ را در اپ رسمی انجام دهید."
            }
            notifyPage(true, "اپلیکیشن رسمی باربرگ اجرا شد." + suffix)
        } catch (e: Exception) {
            notifyPage(false, "اجرای اپلیکیشن رسمی باربرگ ناموفق بود: " + (e.message ?: "خطای نامشخص"))
        }
    }

    private fun openDashboard() {
        val root = FrameLayout(this)
        val web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            addJavascriptInterface(UtcmsBridge(), "BarbargNative")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                    // The bridged dashboard must never navigate to a remote origin.
                    return !url.startsWith("file:///android_asset/")
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    return !request.url.toString().startsWith("file:///android_asset/")
                }

                override fun onPageFinished(view: WebView, url: String) {
                    super.onPageFinished(view, url)
                    if (url.startsWith("file:///android_asset/")) {
                        view.addJavascriptInterface(UtcmsBridge(), "BarbargNative")
                    }
                }
            }
        }
        dashboard = web
        contentRoot = root
        root.addView(
            web,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(root)
        web.loadUrl("file:///android_asset/index.html")
    }

    inner class UtcmsBridge {
        @JavascriptInterface
        fun openOfficialBarbarg() {
            runOnUiThread { launchOfficialMobileApp() }
        }

        @JavascriptInterface
        fun enableAutomation() {
            runOnUiThread { openAutomationSettings() }
        }

        @JavascriptInterface
        fun getAutomationStatus(): String {
            val result = JSONObject()
                .put("enabled", isAutomationServiceEnabled())
                .put("requested", automationPrefs.getBoolean("automation_requested", false))
                .put("stage", automationPrefs.getString("stage", "idle"))
                .put("message", automationPrefs.getString("status", "سرویس تکمیل خودکار هنوز اجرا نشده است."))
                .put("screen", automationPrefs.getString("last_screen", ""))
            return result.toString()
        }

        @JavascriptInterface
        fun hasSavedDriverPassword(): Boolean = readDriverPassword().isNotBlank()

        @JavascriptInterface
        fun saveDriverCredentials(nationalCode: String, password: String): Boolean {
            val normalizedCode = normalizeNationalCode(nationalCode)
            if (!normalizedCode.matches(Regex("\\d{10}"))) return false
            return try {
                if (password.isNotBlank()) {
                    saveDriverPassword(password)
                } else if (readDriverPassword().isBlank()) {
                    return false
                }
                credentialPrefs.edit().putString("driver_national_code", normalizedCode).apply()
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun copyDriverCredential(kind: String): Boolean {
            val value = when (kind) {
                "nationalCode" -> credentialPrefs.getString("driver_national_code", "") ?: ""
                "password" -> readDriverPassword()
                else -> ""
            }
            if (value.isBlank()) return false
            return try {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("اطلاعات ورود راننده", value))
                true
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun exportExcel() { runOnUiThread { excelExportLauncher.launch("barbarg-data.xlsx") } }

        @JavascriptInterface
        fun importExcel() { runOnUiThread { excelImportLauncher.launch(arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/vnd.ms-excel")) } }

        @JavascriptInterface
        fun saveLocalRecord(type: String, key: String, json: String): Boolean {
            return try {
                val record = JSONObject(json)
                val saved = localDb.put(type, key, record)
                if (saved) syncLocalRecord(type, key, record)
                saved
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun listLocalRecords(type: String): String =
            try { localDb.all(type).toString() } catch (_: Exception) { "[]" }

        @JavascriptInterface
        fun getLocalRecord(type: String, key: String): String =
            try { localDb.get(type, key)?.toString() ?: "{}" } catch (_: Exception) { "{}" }

        @JavascriptInterface
        fun deleteLocalRecord(type: String, key: String): Boolean =
            try { localDb.delete(type, key) } catch (_: Exception) { false }

        @JavascriptInterface
        fun connectService(nationalCode: String, mobile: String) {
            runOnUiThread {
                val selectedNationalCode = normalizeNationalCode(nationalCode)
                if (!selectedNationalCode.matches(Regex("\\d{10}"))) {
                    notifyPage(false, "کد ملی راننده برای شروع نشست خودکار معتبر نیست.")
                    return@runOnUiThread
                }
                if (!isAutomationServiceEnabled()) {
                    notifyPage(false, "سرویس تکمیل خودکار در تنظیمات اندروید فعال نیست.")
                    openAutomationSettings()
                    return@runOnUiThread
                }
                // Keep the selected driver's national code in both stores:
                // the session state and the encrypted-credentials store used by login autofill.
                credentialPrefs.edit()
                    .putString("driver_national_code", selectedNationalCode)
                    .apply()
                // This path is for authentication/list loading only. It must not
                // launch the issuance workflow with an empty payload.
                automationPrefs.edit()
                    .putString("payload", "{}")
                    .putString("driver_national_code", selectedNationalCode)
                    .putBoolean("automation_requested", false)
                    .putBoolean("login_only_requested", true)
                    .putBoolean("pending_launch", false)
                    .putBoolean("welcome_login_clicked", false)
                    .putBoolean("login_clicked", false)
                    .putBoolean("target_clicked", false)
                    .putString("stage", "starting_login_session")
                    .putString("status", "ورود رسمی برای اتصال آغاز شد؛ پس از ورود، صدور با درخواست کامل جداگانه شروع می‌شود.")
                    .apply()
                launchOfficialMobileApp(selectedNationalCode)
            }
        }

        @JavascriptInterface
        fun getBolHistory(): String =
            try { localDb.bolHistory().toString() } catch (_: Exception) { "[]" }

        @JavascriptInterface
        fun askAssistant(message: String) {
            lifecycleScope.launch {
                try {
                    val result = supabaseSession.askAssistant(message)
                    notifyAssistant(true, result.toString())
                } catch (e: Exception) {
                    notifyAssistant(false, e.message ?: "ارتباط با دستیار هوشمند ناموفق بود.")
                }
            }
        }

        @JavascriptInterface
        fun loadAssistantReport() {
            lifecycleScope.launch {
                try {
                    val result = supabaseSession.loadAssistantReport()
                    notifyAssistant(true, result.toString())
                } catch (e: Exception) {
                    notifyAssistant(false, e.message ?: "دریافت گزارش ناموفق بود.")
                }
            }
        }

        @JavascriptInterface
        fun issueBol(json: String) {
            runOnUiThread {
                try {
                    val request = JSONObject(json)
                    // Merge the submitted request with the durable route record. This
                    // prevents a stale/partial WebView payload from dropping contacts
                    // that were explicitly saved in the Sender/Receiver sections.
                    val savedRoute = localDb.get("route", "current") ?: JSONObject()
                    val savedSender = localDb.get("sender", "current") ?: JSONObject()
                    val savedReceiver = localDb.get("receiver", "current") ?: JSONObject()

                    fun JSONObject.toFieldMap(): Map<String, String> {
                        val result = mutableMapOf<String, String>()
                        val iterator = keys()
                        while (iterator.hasNext()) {
                            val key = iterator.next()
                            result[key] = optString(key).trim()
                        }
                        return result
                    }

                    // Resolve each party independently. Live form values win; if a WebView
                    // payload omitted a field, recover it from that party's durable record,
                    // then from the legacy route snapshot used by older app builds.
                    val sender = PartyContactResolver.resolve(
                        isSender = true,
                        request = request.toFieldMap(),
                        savedParty = savedSender.toFieldMap(),
                        legacyRoute = savedRoute.toFieldMap()
                    )
                    val receiver = PartyContactResolver.resolve(
                        isSender = false,
                        request = request.toFieldMap(),
                        savedParty = savedReceiver.toFieldMap(),
                        legacyRoute = savedRoute.toFieldMap()
                    )
                    request.put("SenderName", sender.firstName)
                    request.put("SenderLastName", sender.lastName)
                    request.put("SenderMobile", sender.mobile)
                    request.put("RecieverName", receiver.firstName)
                    request.put("RecieverLastName", receiver.lastName)
                    request.put("RecieverMobile", receiver.mobile)

                    val nationalCode = request.optString("DriverNationalCode").trim()
                    if (!nationalCode.matches(Regex("\\d{10}"))) {
                        notifyPage(false, "کد ملی معتبر راننده در اطلاعات انتخاب‌شده پیدا نشد؛ ابتدا راننده را انتخاب و اطلاعاتش را ذخیره کنید.")
                        return@runOnUiThread
                    }

                    val missing = listOf(
                        "نام فرستنده" to request.optString("SenderName"),
                        "نام خانوادگی فرستنده" to request.optString("SenderLastName"),
                        "شماره همراه فرستنده" to request.optString("SenderMobile"),
                        "نام گیرنده" to request.optString("RecieverName"),
                        "نام خانوادگی گیرنده" to request.optString("RecieverLastName"),
                        "شماره همراه گیرنده" to request.optString("RecieverMobile")
                    ).filter { it.second.isBlank() }.map { it.first }

                    if (missing.isNotEmpty()) {
                        notifyPage(false, "اطلاعات ارسالی ناقص است: " + missing.joinToString("، ") + "؛ اطلاعات را در داشبورد تکمیل و ذخیره کنید.")
                        return@runOnUiThread
                    }

                    Log.i("BarbargAuto", "ISSUE_BOL_READY senderComplete=${sender.isComplete} receiverComplete=${receiver.isComplete}")
                    beginAutomation(request.toString(), nationalCode)
                } catch (e: Exception) {
                    notifyPage(false, "خواندن اطلاعات درخواست صدور ناموفق بود: " + (e.message ?: "خطای نامشخص"))
                }
            }
        }

        @JavascriptInterface
        fun startTransport() = runGpsOperation("شروع حمل")

        @JavascriptInterface
        fun sendTrack() = runGpsOperation("ثبت موقعیت")

        @JavascriptInterface
        fun endTransport(receiptNo: Int, receiptTime: Int) = runGpsOperation("پایان حمل")
    }

    private fun writeExcel(uri: Uri) {
        try {
            val records = mutableListOf<ExcelWorkbook.Record>()
            listOf("vehicle", "driver", "cargo", "route", "sender", "receiver").forEach { type ->
                val rows = localDb.all(type)
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    records.add(ExcelWorkbook.Record(type, row.optString("key"), row.optJSONObject("data") ?: JSONObject()))
                }
            }
            contentResolver.openOutputStream(uri)?.use { ExcelWorkbook.write(it, records) } ?: error("امکان نوشتن فایل انتخاب‌شده وجود ندارد.")
            notifyExcel(true, "خروجی Excel ذخیره شد. تعداد رکورد: " + records.size)
        } catch (e: Exception) { notifyExcel(false, "ساخت فایل Excel ناموفق بود: " + (e.message ?: "خطای نامشخص")) }
    }

    private fun readExcel(uri: Uri) {
        try {
            val imported = contentResolver.openInputStream(uri)?.use { ExcelWorkbook.read(it) } ?: error("امکان خواندن فایل انتخاب‌شده وجود ندارد.")
            var saved = 0
            imported.forEach { record -> if (localDb.put(record.type, record.key, record.data)) saved++ }
            // Imported records must be pushed to the same owner-scoped cloud store as manually saved records.
            syncExistingLocalData()
            dashboard?.post { dashboard?.evaluateJavascript("window.load && window.load(); window.refreshCounts && window.refreshCounts();", null) }
            notifyExcel(true, "ورود Excel انجام شد؛ رکوردهای ذخیره‌شده: " + saved)
        } catch (e: Exception) { notifyExcel(false, "ورود فایل Excel ناموفق بود: " + (e.message ?: "فایل یا ساختار آن معتبر نیست.")) }
    }

    private fun notifyExcel(success: Boolean, message: String) {
        val payload = JSONObject().put("success", success).put("message", message)
        dashboard?.post { dashboard?.evaluateJavascript("window.onExcelResult && window.onExcelResult(" + JSONObject.quote(payload.toString()) + ")", null) }
    }

    private fun syncLocalRecord(type: String, key: String, record: JSONObject) {
        val entity = when (type) {
            "vehicle" -> "vehicles"
            "driver" -> "drivers"
            "cargo" -> "cargo"
            "route" -> "routes"
            else -> return
        }
        val mapped = cloudRecord(type, key, record) ?: return
        lifecycleScope.launch { supabaseSession.sync(entity, "upsert", mapped) }
    }

    private fun syncExistingLocalData() {
        lifecycleScope.launch {
            val mapping = listOf("vehicle" to "vehicles", "driver" to "drivers", "cargo" to "cargo", "route" to "routes")
            mapping.forEach { (type, entity) ->
                // Push local changes first, then restore cloud-only records to this device.
                val rows = localDb.all(type)
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val key = row.optString("key")
                    val data = row.optJSONObject("data") ?: continue
                    val mapped = cloudRecord(type, key, data)
                    if (mapped != null) supabaseSession.sync(entity, "upsert", mapped)
                }
                val remote = supabaseSession.list(entity) ?: return@forEach
                for (i in 0 until remote.length()) {
                    val row = remote.optJSONObject(i) ?: continue
                    val key = row.optString("local_key")
                    val metadata = row.optJSONObject("metadata") ?: continue
                    if (key.isNotBlank() && localDb.get(type, key) == null) localDb.put(type, key, metadata)
                }
            }
        }
    }

    private fun cloudRecord(type: String, key: String, record: JSONObject): JSONObject? {
        val mapped = JSONObject()
        when (type) {
            "vehicle" -> {
                mapped.put("local_key", key).put("plate_id", key)
                listOf("plate_type", "vehicle_type", "capacity").forEach { if (record.has(it)) mapped.put(it, record.get(it)) }
            }
            "driver" -> {
                mapped.put("local_key", key).put("national_code", key)
                listOf("mobile", "full_name").forEach { if (record.has(it)) mapped.put(it, record.get(it)) }
            }
            "cargo" -> {
                mapped.put("local_key", key)
                mapped.put("title", record.optString("c_name", record.optString("title", key)))
                if (record.has("goods_code")) mapped.put("goods_code", record.get("goods_code"))
            }
            "route" -> {
                mapped.put("local_key", key)
                if (record.has("origin")) mapped.put("origin", record.get("origin"))
                if (record.has("destination")) mapped.put("destination", record.get("destination"))
            }
            else -> return null
        }
        mapped.put("metadata", record)
        return mapped
    }

    private fun syncBolIssuance(trace: String, request: JSONObject, response: JSONObject, status: String) {
        val payload = JSONObject()
            .put("local_trace_code", trace.ifBlank { "LOCAL-" + System.currentTimeMillis() })
            .put("status", status)
            .put("request_payload", request)
            .put("response_payload", response)
        if (trace.isNotBlank()) payload.put("trace_code", trace)
        lifecycleScope.launch { supabaseSession.sync("bol", "upsert", payload) }
    }

    private fun runGpsOperation(label: String) {
        notifyPage(false, "$label تا زمان اتصال نشست رسمی راننده به سرویس صدور غیرفعال است.")
    }

    private fun currentGps(): Location? {
        val fine = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 501)
            return null
        }
        val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val candidates = manager.getProviders(true).mapNotNull { provider ->
            try { manager.getLastKnownLocation(provider) } catch (_: SecurityException) { null }
        }
        val best = candidates.maxByOrNull { it.time } ?: return null
        if (System.currentTimeMillis() - best.time > 120_000L) return null
        return best
    }

    private fun gpsJson(location: Location) = JSONObject()
        .put("Latitude", location.latitude)
        .put("Longitude", location.longitude)
        .put("Altitude", location.altitude)
        .put("Bearing", location.bearing.toDouble())
        .put("NumberOfSatellite", 0)
        .put("PDOP", 0)
        .put("GPSSpeed", (location.speed * 3.6f).toInt())
        .put("GPSMaxSpeed", 0)
        .put("GPSTotalTraveledDistance", 0)

    private fun notifyAssistant(success: Boolean, data: String) {
        val payload = JSONObject()
            .put("success", success)
            .put("data", data)
        dashboard?.post {
            dashboard?.evaluateJavascript(
                "window.onAssistantResult && window.onAssistantResult(" + JSONObject.quote(payload.toString()) + ")",
                null
            )
        }
    }

    private fun notifyPage(success: Boolean, message: String, trace: String = "") {
        val payload = JSONObject().put("success", success).put("message", message).put("traceCode", trace)
        dashboard?.post {
            dashboard?.evaluateJavascript(
                "window.onNativeResult && window.onNativeResult(" + JSONObject.quote(payload.toString()) + ")",
                null
            )
        }
    }

    override fun onDestroy() {
        if (::localDb.isInitialized) localDb.close()
        dashboard?.stopLoading()
        dashboard?.removeJavascriptInterface("BarbargNative")
        dashboard?.destroy()
        contentRoot = null
        super.onDestroy()
    }
}
