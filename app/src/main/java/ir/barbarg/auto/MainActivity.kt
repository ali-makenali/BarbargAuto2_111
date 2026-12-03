package ir.barbarg.auto

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.EditText
import android.text.InputType
import android.app.AlertDialog
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.security.KeyStore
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
import ir.barbarg.auto.data.SupabaseSession
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var localDb: LocalDatabase
    private lateinit var supabaseSession: SupabaseSession
    private var dashboard: WebView? = null
    private var contentRoot: FrameLayout? = null
    private var officialLoginView: WebView? = null
    private var lastTraceCode = ""
    private var pendingDriverNationalCode = ""
    private val credentialPrefs by lazy { getSharedPreferences("barname_credentials", MODE_PRIVATE) }
    private val baseInfoPrefs by lazy { getSharedPreferences("barbarg_base_info_cache", MODE_PRIVATE) }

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

    private fun requestDriverPassword(nationalCode: String) {
        if (readDriverPassword().isNotBlank()) {
            openOfficialLoginPage(nationalCode)
            return
        }
        val input = EditText(this).apply {
            hint = "رمز مشترک رانندگان"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("ذخیره رمز ورود باربرگ")
            .setMessage("رمز مشترک رانندگان را یک‌بار وارد کنید. رمز به‌صورت رمزنگاری‌شده روی همین دستگاه ذخیره می‌شود.")
            .setView(input)
            .setPositiveButton("ذخیره و ادامه") { _, _ ->
                val password = input.text?.toString().orEmpty()
                if (password.isNotBlank()) {
                    try {
                        saveDriverPassword(password)
                        openOfficialLoginPage(nationalCode)
                    } catch (_: Exception) {
                        notifyPage(false, "ذخیره امن رمز ممکن نشد.")
                    }
                } else notifyPage(false, "رمز خالی ذخیره نشد.")
            }
            .setNegativeButton("فعلاً نه", null).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        localDb = LocalDatabase(this)
        supabaseSession = SupabaseSession(this)
        lastTraceCode = localDb.latestIssuedTrace()
        // داشبورد بدون ورود داخلی اجرا می‌شود؛ ورود رسمی از صفحه سامانه انجام می‌شود.
        openDashboard()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val login = officialLoginView
                if (login != null && login.visibility == View.VISIBLE) {
                    if (login.canGoBack()) {
                        login.goBack()
                    } else {
                        login.visibility = View.GONE
                        dashboard?.visibility = View.VISIBLE
                    }
                    return
                }
                finish()
            }
        })
    }

    private fun openOfficialLoginPage(driverNationalCode: String = "") {
        pendingDriverNationalCode = driverNationalCode.takeIf { it.matches(Regex("\\d{10}")) } ?: ""
        val root = contentRoot
        val dashboardWeb = dashboard
        if (root == null || dashboardWeb == null) {
            notifyPage(false, "نمایشگر داخلی برنامه آماده نیست.")
            return
        }

        try {
            // Keep the dashboard WebView and its native bridge isolated from the
            // official website. The official site runs in a separate WebView
            // without any JavaScript interface.
            android.webkit.CookieManager.getInstance().setAcceptCookie(true)
            val loginWeb = officialLoginView ?: WebView(this).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest
                    ): Boolean {
                        val uri = request.url
                        return !(uri.scheme == "https" && uri.host == "barname.utcms.ir")
                    }

                    @Suppress("DEPRECATION")
                    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                        val uri = android.net.Uri.parse(url)
                        return !(uri.scheme == "https" && uri.host == "barname.utcms.ir")
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        super.onPageFinished(view, url)
                        android.webkit.CookieManager.getInstance().flush()
                        val nationalCode = pendingDriverNationalCode
                        if (url.startsWith("https://barname.utcms.ir/") &&
                            nationalCode.matches(Regex("\\d{10}"))) {
                            val value = JSONObject.quote(nationalCode)
                            val script = """
                                (function() {
                                  var code = $value;
                                  var password = ${JSONObject.quote(readDriverPassword())};
                                  var inputs = Array.prototype.slice.call(
                                    document.querySelectorAll('input:not([type=password]):not([type=hidden]):not([type=submit])')
                                  );
                                  var target = inputs.find(function(el) {
                                    var labels = el.labels ? Array.prototype.map.call(el.labels, function(x) { return x.innerText || ''; }).join(' ') : '';
                                    var attrs = [el.id, el.name, el.placeholder, el.getAttribute('aria-label'), labels].join(' ');
                                    return /(national|username|user.?code|melli|کد.?ملی|شناسه.?ملی)/i.test(attrs);
                                  }) || inputs.find(function(el) { return el.maxLength === 10; });
                                  if (!target) return 'NATIONAL_CODE_FIELD_NOT_FOUND';
                                  var setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
                                  setter.call(target, code);
                                  target.dispatchEvent(new Event('input', {bubbles:true}));
                                  target.dispatchEvent(new Event('change', {bubbles:true}));
                                  var passwordField = document.querySelector('input[type="password"]');
                                  if (passwordField && password) {
                                    var passwordSetter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
                                    passwordSetter.call(passwordField, password);
                                    passwordField.dispatchEvent(new Event('input', {bubbles:true}));
                                    passwordField.dispatchEvent(new Event('change', {bubbles:true}));
                                  }
                                  return passwordField && password ? 'LOGIN_FIELDS_FILLED' : 'NATIONAL_CODE_FILLED';
                                })();
                            """.trimIndent()
                            view.evaluateJavascript(script, null)
                        }
                        val loginPath = url.contains("/Barname/Account/Login", ignoreCase = true)
                        if (!loginPath && url.startsWith("https://barname.utcms.ir/")) {
                            // Wait for the authenticated page, open the hamburger menu,
                            // then select the fourth menu entry: «بارنامه حقیقی».
                            val menuScript = """
                                (function() {
                                  if (window.__barbargRealBillMenuWatcher) return 'WATCHER_ALREADY_RUNNING';
                                  window.__barbargRealBillMenuWatcher = true;
                                  var attempts = 0, menuOpened = false, targetClicked = false;
                                  var clickAttempt = 0, originalUrl = location.href;
                                  var norm = function(value) {
                                    return String(value || '').replace(/[\\u200c\\u200f\\u202a-\\u202e]/g, ' ')
                                      .replace(/ي/g, 'ی').replace(/ك/g, 'ک').replace(/\\s+/g, ' ').trim();
                                  };
                                  var visible = function(el) {
                                    if (!el) return false;
                                    var s = getComputedStyle(el), r = el.getBoundingClientRect();
                                    return s.display !== 'none' && s.visibility !== 'hidden' &&
                                      Number(s.opacity || 1) > 0 && r.width > 1 && r.height > 1 &&
                                      r.bottom > 0 && r.right > 0 && r.top < innerHeight && r.left < innerWidth;
                                  };
                                  var label = function(el) {
                                    return norm((el.innerText || el.textContent || '') + ' ' +
                                      (el.getAttribute('aria-label') || '') + ' ' +
                                      (el.getAttribute('title') || ''));
                                  };
                                  var click = function(el) {
                                    if (!el) return false;
                                    try {
                                      el.scrollIntoView({block:'center', inline:'nearest'});
                                      el.click();
                                      return true;
                                    } catch (_) { return false; }
                                  };
                                  var clickable = function(el) {
                                    return el && (el.closest('a,button,[role="button"],[role="menuitem"]') || el);
                                  };
                                  var findMenuButton = function() {
                                    var selectors = [
                                      '.navbar-toggler','button.navbar-toggler','.menu-toggle',
                                      '.sidebar-toggle','.hamburger','.hamburger-menu',
                                      '[aria-label*="menu" i]','[title*="menu" i]',
                                      '[aria-label*="منو"]','[title*="منو"]',
                                      'button:has(.fa-bars)','a:has(.fa-bars)',
                                      'button:has(i[class*="bars"])','button:has(svg)',
                                      'button[data-toggle="collapse"]','button[data-bs-toggle="collapse"]'
                                    ];
                                    var found = [];
                                    selectors.forEach(function(q) {
                                      try { found = found.concat(Array.from(document.querySelectorAll(q))); } catch (_) {}
                                    });
                                    found = found.filter(visible);
                                    if (found.length) return clickable(found[0]);
                                    var point = document.elementsFromPoint(Math.max(1, innerWidth - 30), 30);
                                    for (var i = 0; i < point.length; i++) {
                                      var candidate = clickable(point[i]);
                                      if (candidate && visible(candidate) &&
                                          candidate.getBoundingClientRect().right > innerWidth - 110) return candidate;
                                    }
                                    var topRight = Array.from(document.querySelectorAll('button,a,[role="button"],div'))
                                      .filter(function(el) {
                                        if (!visible(el)) return false;
                                        var r = el.getBoundingClientRect();
                                        return r.top >= 0 && r.top < 100 && r.right > innerWidth - 110 &&
                                          !!el.querySelector('svg,i,span');
                                      }).sort(function(a,b) {
                                        return a.getBoundingClientRect().width - b.getBoundingClientRect().width;
                                      });
                                    return topRight.length ? clickable(topRight[0]) : null;
                                  };
                                  var findRealBill = function() {
                                    var all = Array.from(document.querySelectorAll(
                                      'a,button,[role="button"],[role="menuitem"],li'
                                    )).filter(visible);
                                    var matches = all.filter(function(el) {
                                      var t = label(el);
                                      return /^(بارنامه حقیقی|باربرگ حقیقی)$/.test(t) ||
                                        /^(بارنامه حقیقی|باربرگ حقیقی)\\s/.test(t);
                                    });
                                    if (!matches.length) return null;
                                    matches.sort(function(a,b) {
                                      return a.querySelectorAll('*').length - b.querySelectorAll('*').length;
                                    });
                                    return clickable(matches[0]);
                                  };
                                  var pageConfirmed = function() {
                                    var body = norm(document.body ? document.body.innerText : '');
                                    return location.href !== originalUrl ||
                                      /مشخصات فرستنده|اطلاعات بارنامه|نوع فرستنده|مشخصات گیرنده/.test(body);
                                  };
                                  var timer = setInterval(function() {
                                    attempts++;
                                    if (targetClicked) {
                                      if (pageConfirmed()) {
                                        clearInterval(timer);
                                        window.__barbargRealBillMenuWatcher = false;
                                        window.__barbargRealBillMenuSelected = true;
                                        document.documentElement.setAttribute('data-barbarg-real-bill','confirmed');
                                      } else if (attempts - clickAttempt >= 20) {
                                        clearInterval(timer);
                                        window.__barbargRealBillMenuWatcher = false;
                                        window.__barbargRealBillMenuFailed = 'گزینه کلیک شد اما صفحه بارنامه حقیقی تأیید نشد';
                                      }
                                      return;
                                    }
                                    var exact = findRealBill();
                                    if (exact && !menuOpened) menuOpened = true;
                                    if (exact && menuOpened) {
                                      if (click(exact)) {
                                        targetClicked = true;
                                        clickAttempt = attempts;
                                        window.__barbargMenuOpened = true;
                                      }
                                      return;
                                    }
                                    if (!menuOpened) {
                                      var button = findMenuButton();
                                      if (button && click(button)) {
                                        menuOpened = true;
                                        window.__barbargMenuOpened = true;
                                      }
                                    }
                                    if (attempts >= 90) {
                                      clearInterval(timer);
                                      window.__barbargRealBillMenuWatcher = false;
                                      window.__barbargRealBillMenuFailed = 'منوی اصلی یا گزینه چهارم بارنامه حقیقی پیدا نشد';
                                    }
                                  }, 500);
                                  return 'REAL_BILL_MENU_WATCHER_STARTED';
                                })();
                            """.trimIndent()
                            view.evaluateJavascript(menuScript, null)
                        }
                    }
                }
            }.also { created ->
                root.addView(
                    created,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                officialLoginView = created
            }

            android.webkit.CookieManager.getInstance()
                .setAcceptThirdPartyCookies(loginWeb, true)
            dashboardWeb.visibility = View.GONE
            loginWeb.visibility = View.VISIBLE
            if (loginWeb.url.isNullOrBlank()) {
                loginWeb.loadUrl("https://barname.utcms.ir/Barname/Account/Login")
            }
        } catch (e: Exception) {
            dashboardWeb.visibility = View.VISIBLE
            notifyPage(false, "بازکردن صفحه ورود رسمی ناموفق بود: " + (e.message ?: ""))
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
                        UtcmsBridge().loadRequiredBaseInfo()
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
            runOnUiThread { openOfficialLoginPage() }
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
            runOnUiThread { requestDriverPassword(nationalCode) }
        }

        @JavascriptInterface
        fun getBolHistory(): String =
            try { localDb.bolHistory().toString() } catch (_: Exception) { "[]" }

        @JavascriptInterface
        fun loadBaseInfo(kind: String) {
            val allowed = setOf("goodTypes", "loadingTypes", "packingTypes", "goods", "provinceCities")
            if (kind !in allowed) {
                notifyBaseInfo(kind, false, "نوع فهرست در برنامه پشتیبانی نمی‌شود.")
                return
            }
            val cached = baseInfoPrefs.getString(kind, null)
            val cachedAt = baseInfoPrefs.getLong(kind + "_at", 0L)
            if (!cached.isNullOrBlank() && System.currentTimeMillis() - cachedAt < 24L * 60L * 60L * 1000L) {
                notifyBaseInfo(kind, true, cached)
                return
            }
            lifecycleScope.launch {
                try {
                    val data = supabaseSession.loadBaseInfo(kind)
                    baseInfoPrefs.edit().putString(kind, data)
                        .putLong(kind + "_at", System.currentTimeMillis()).apply()
                    notifyBaseInfo(kind, true, data)
                } catch (e: Exception) {
                    if (!cached.isNullOrBlank()) notifyBaseInfo(kind, true, cached)
                    else notifyBaseInfo(kind, false, e.message ?: "دریافت فهرست از UTCMS ناموفق بود.")
                }
            }
        }

        fun loadRequiredBaseInfo() {
            listOf("goodTypes", "loadingTypes", "packingTypes", "goods", "provinceCities")
                .forEach { loadBaseInfo(it) }
        }

        @JavascriptInterface
        fun issueBol(json: String) {
            runOnUiThread {
                val nationalCode = try { JSONObject(json).optString("DriverNationalCode") } catch (_: Exception) { "" }
                requestDriverPassword(nationalCode)
                notifyPage(false, if (nationalCode.matches(Regex("\\d{10}")))
                    "کد ملی راننده انتخاب‌شده به صفحه ورود رسمی منتقل شد؛ ورود و تأیید نهایی را در سامانه انجام دهید. درخواست صدور هنوز ارسال نشده است."
                else
                    "کد ملی معتبر راننده در اطلاعات انتخاب‌شده پیدا نشد؛ ابتدا راننده را انتخاب و اطلاعاتش را ذخیره کنید.")
            }
        }

        @JavascriptInterface
        fun startTransport() = runGpsOperation("شروع حمل")

        @JavascriptInterface
        fun sendTrack() = runGpsOperation("ثبت موقعیت")

        @JavascriptInterface
        fun endTransport(receiptNo: Int, receiptTime: Int) = runGpsOperation("پایان حمل")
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
        officialLoginView?.stopLoading()
        officialLoginView?.destroy()
        officialLoginView = null
        contentRoot = null
        super.onDestroy()
    }
}
