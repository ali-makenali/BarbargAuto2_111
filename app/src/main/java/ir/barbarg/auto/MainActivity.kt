package ir.barbarg.auto

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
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
import ir.barbarg.auto.data.SupabaseSession
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var localDb: LocalDatabase
    private lateinit var supabaseSession: SupabaseSession
    private var dashboard: WebView? = null
    private var lastTraceCode = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        localDb = LocalDatabase(this)
        supabaseSession = SupabaseSession(this)
        lastTraceCode = localDb.latestIssuedTrace()
        // ورود به خود اپلیکیشن آزاد است؛ احراز هویت UTCMS فقط هنگام اولین عملیات صدور انجام می‌شود.
        openDashboard()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val web = dashboard
                if (web != null && web.canGoBack()) web.goBack() else finish()
            }
        })
    }

    private fun openOfficialLoginPage() {
        try {
            val intent = Intent(
                Intent.ACTION_VIEW,
                android.net.Uri.parse("https://barname.utcms.ir/Barname/Account/Login")
            )
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
                notifyPage(true, "صفحه ورود رسمی باربرگ باز شد. ورود را در همان صفحه رسمی انجام دهید.")
            } else {
                notifyPage(false, "مرورگر برای بازکردن صفحه رسمی باربرگ پیدا نشد.")
            }
        } catch (e: Exception) {
            notifyPage(false, "بازکردن صفحه ورود رسمی ناموفق بود: " + (e.message ?: ""))
        }
    }

    private fun openDashboard() {
        val web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            addJavascriptInterface(UtcmsBridge(), "BarbargNative")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, url: String) =
                    !url.startsWith("file:///android_asset/")
            }
        }
        dashboard = web
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
    }

    private inner class UtcmsBridge {
        @JavascriptInterface
        fun openOfficialBarbarg() {
            runOnUiThread {
                try {
                    // Prefer the package verified from the supplied official APK.
                    // If the device has a differently branded/packaged release, discover
                    // its launcher by the visible app label rather than guessing classes.
                    val preferred = packageManager.getLaunchIntentForPackage("com.transport")
                    val launchIntent = preferred ?: packageManager.queryIntentActivities(
                        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0
                    ).firstOrNull { resolveInfo ->
                        val label = resolveInfo.loadLabel(packageManager)?.toString()?.lowercase() ?: ""
                        label.contains("باربرگ") || label.contains("baarbarg") || label.contains("barbarg")
                    }?.let { resolveInfo ->
                        Intent(Intent.ACTION_MAIN)
                            .addCategory(Intent.CATEGORY_LAUNCHER)
                            .setClassName(
                                resolveInfo.activityInfo.packageName,
                                resolveInfo.activityInfo.name
                            )
                    }

                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launchIntent)
                        notifyPage(true, "اپلیکیشن باربرگ در حال بازشدن است.")
                    } else {
                        // Fallback: open the official login page when the native app
                        // is absent or its package/launcher differs on this device.
                        val webIntent = Intent(
                            Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://barname.utcms.ir/Barname/Account/Login")
                        )
                        if (webIntent.resolveActivity(packageManager) != null) {
                            startActivity(webIntent)
                            notifyPage(true, "اپلیکیشن رسمی پیدا نشد؛ صفحه ورود رسمی باربرگ در مرورگر باز شد.")
                        } else {
                            notifyPage(false, "نه اپلیکیشن رسمی باربرگ و نه مرورگر قابل اجرا پیدا نشد.")
                        }
                    }
                } catch (e: SecurityException) {
                    notifyPage(false, "اجازه اجرای اپلیکیشن باربرگ وجود ندارد.")
                } catch (e: Exception) {
                    notifyPage(false, "بازکردن باربرگ ناموفق بود: " + (e.message ?: "خطای ناشناخته"))
                }
            }
        }

        @JavascriptInterface
        fun saveLocalRecord(type: String, key: String, json: String): Boolean {
            return try {
                val record = JSONObject(json)
                val saved = localDb.put(type, key, record)
                // Cloud sync is independent from UTCMS driver authentication.
                saved
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun listLocalRecords(type: String): String =
            try { localDb.all(type).toString() } catch (_: Exception) { "[]" }

        @JavascriptInterface
        fun deleteLocalRecord(type: String, key: String): Boolean =
            try { localDb.delete(type, key) } catch (_: Exception) { false }

        @JavascriptInterface
        fun connectService(nationalCode: String, mobile: String) {
            runOnUiThread { openOfficialLoginPage() }
        }

        fun getBolHistory(): String =
            try { localDb.bolHistory().toString() } catch (_: Exception) { "[]" }

        @JavascriptInterface
        fun loadBaseInfo(kind: String) {
            notifyBaseInfo(kind, false, "ورود رسمی راننده لازم است؛ دریافت فهرست‌ها هنوز به نشست رسمی متصل نشده است.")
        }

        fun loadRequiredBaseInfo() {
            listOf("goodTypes", "loadingTypes", "packingTypes", "goods", "provinceCities")
                .forEach { loadBaseInfo(it) }
        }

        @JavascriptInterface
        fun issueBol(json: String) {
            runOnUiThread {
                openOfficialLoginPage()
                notifyPage(false, "احراز هویت قدیمی با کد شرکت/رمز وب‌سرویس و OTP حذف شده است. اتصال صدور به نشست رسمی راننده هنوز تکمیل نشده؛ هیچ درخواست صدوری ارسال نشد.")
            }
        }

        fun startTransport() = runGpsOperation("شروع حمل")
        fun sendTrack() = runGpsOperation("ثبت موقعیت")
        fun endTransport(receiptNo: Int, receiptTime: Int) = runGpsOperation("پایان حمل")
    }

    private fun syncLocalRecord    }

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

    private fun notifyBaseInfo(kind: String, success: Boolean, data: String) {
        val payload = JSONObject().put("kind", kind).put("success", success).put("data", data)
        dashboard?.post {
            dashboard?.evaluateJavascript(
                "window.onBaseInfo && window.onBaseInfo(" + JSONObject.quote(payload.toString()) + ")",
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
        super.onDestroy()
    }
}
