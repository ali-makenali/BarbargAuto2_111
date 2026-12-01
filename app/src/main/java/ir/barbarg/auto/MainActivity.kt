package ir.barbarg.auto

import android.os.Bundle
import android.net.Uri
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import ir.barbarg.auto.data.LocalDatabase
import ir.barbarg.auto.data.SupabaseSession
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var localDb: LocalDatabase
    private lateinit var supabaseSession: SupabaseSession
    private var dashboard: WebView? = null
    private var officialPortal: WebView? = null
    private var pendingBolJson: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        localDb = LocalDatabase(this)
        supabaseSession = SupabaseSession(this)
        // ورود به برنامه آزاد است؛ احراز هویت فقط در صفحه رسمی باربرگ انجام می‌شود.
        openDashboard()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (officialPortal != null) {
                    closeOfficialPortal()
                    return
                }
                val web = dashboard
                if (web != null && web.canGoBack()) web.goBack() else finish()
            }
        })
    }

    /**
     * Opens the official Barname login in an embedded, isolated WebView.
     * The driver enters credentials and any CAPTCHA directly on the official
     * site. Credentials are never read by this app or forwarded to SIPAAD APIs.
     */
    private fun openOfficialPortal() {
        runOnUiThread {
            if (officialPortal != null) return@runOnUiThread

            val page = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(android.graphics.Color.WHITE)
            }
            val toolbar = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(12, 8, 12, 8)
            }
            val title = TextView(this).apply {
                text = "ورود رسمی سامانه باربرگ"
                textSize = 16f
                setTextColor(android.graphics.Color.BLACK)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val diagnostics = TextView(this).apply {
                text = "در حال بارگذاری صفحه رسمی باربرگ… دکمه شناسایی پس از بارگذاری فعال می‌شود."
                textSize = 11f
                setTextColor(android.graphics.Color.DKGRAY)
                setBackgroundColor(0xFFF1F5F5.toInt())
                setPadding(12, 8, 12, 8)
                setTextIsSelectable(true)
                visibility = android.view.View.VISIBLE
            }
            val back = Button(this).apply {
                text = "بازگشت"
                setOnClickListener { closeOfficialPortal() }
            }
            var web: WebView? = null
            val inspect = Button(this).apply {
                text = "در انتظار بارگذاری"
                isEnabled = false
                setOnClickListener {
                    val script = """
                        (function() {
                          function clean(v) { return String(v || '').replace(/\s+/g, ' ').trim().slice(0, 100); }
                          function safePath(v) {
                            try { var u = new URL(v || location.href, location.href); return u.origin + u.pathname; }
                            catch (e) { return ''; }
                          }
                          var forms = Array.from(document.forms).map(function(f, i) {
                            return {
                              index: i,
                              method: String(f.method || 'GET').toUpperCase(),
                              action: safePath(f.action),
                              fields: Array.from(f.elements).map(function(e) {
                                var labels = e.labels ? Array.from(e.labels).map(function(x) { return clean(x.innerText); }).join(' ') : '';
                                return {
                                  tag: String(e.tagName || '').toLowerCase(),
                                  type: clean(e.type),
                                  name: clean(e.name),
                                  id: clean(e.id),
                                  label: clean(labels || e.getAttribute('aria-label') || e.getAttribute('placeholder') || e.innerText)
                                };
                              }).filter(function(e) { return e.tag && (e.name || e.id || e.label); })
                            };
                          });
                          var fields = Array.from(document.querySelectorAll('input,select,textarea')).map(function(e) {
                            var labels = e.labels ? Array.from(e.labels).map(function(x) { return clean(x.innerText); }).join(' ') : '';
                            return {
                              tag: String(e.tagName || '').toLowerCase(),
                              type: clean(e.type),
                              name: clean(e.name),
                              id: clean(e.id),
                              label: clean(labels || e.getAttribute('aria-label') || e.getAttribute('placeholder'))
                            };
                          }).filter(function(e) { return e.name || e.id || e.label; });
                          var controls = Array.from(document.querySelectorAll('button,input[type=submit],input[type=button]'))
                            .map(function(e) { return clean(e.innerText || e.value || e.getAttribute('aria-label')); })
                            .filter(Boolean);
                          return JSON.stringify({title: document.title, url: safePath(location.href), readyState: document.readyState, forms: forms, fields: fields, buttons: controls});
                        })()
                    """.trimIndent()
                    web?.evaluateJavascript(script) { raw ->
                        val report = try {
                            org.json.JSONTokener(raw).nextValue() as? String
                        } catch (_: Exception) { null }
                        diagnostics.text = report ?: "گزارش صفحه قابل خواندن نیست: " + raw
                        diagnostics.visibility = android.view.View.VISIBLE
                    }
                }
            }
            val fillDraft = Button(this).apply {
                text = "تکمیل فرم"
                isEnabled = false
                setOnClickListener {
                    val draft = pendingBolJson
                    val current = officialPortal
                    if (draft.isNullOrBlank() || current == null) {
                        diagnostics.text = "ابتدا از بخش صدور، اطلاعات حمل را آماده کنید."
                        return@setOnClickListener
                    }
                    val encodedDraft = JSONObject.quote(draft)
                    val script = """
                        (function() {
                          const d = JSON.parse(${encodedDraft});
                          const filled = [], manual = [];
                          const norm = s => String(s || '').replace(/\\s+/g,'').replace(/[يى]/g,'ی').replace(/ك/g,'ک').toLowerCase();
                          function visible(e) { if(!e)return false; const s=getComputedStyle(e); return s.display!=='none' && s.visibility!=='hidden' && e.getClientRects().length>0; }
                          function field(id,value,label) {
                            if(value===undefined || value===null || String(value).trim()==='')return;
                            const list=Array.from(document.querySelectorAll('[id="'+id+'"]'));
                            const e=list.find(visible)||list[0];
                            if(!e){manual.push(label);return;}
                            e.value=String(value); e.dispatchEvent(new Event('input',{bubbles:true})); e.dispatchEvent(new Event('change',{bubbles:true})); filled.push(label);
                          }
                          function choose(id,value,label) {
                            if(value===undefined || value===null || String(value).trim()==='')return;
                            const e=document.getElementById(id);
                            if(!e){manual.push(label);return;}
                            const w=norm(value);
                            const digits=s=>String(s||'').replace(/[۰-۹]/g,ch=>'۰۱۲۳۴۵۶۷۸۹'.indexOf(ch)).replace(/[٠-٩]/g,ch=>'٠١٢٣٤٥٦٧٨٩'.indexOf(ch));
                            const o=Array.from(e.options).find(x=>{
                              const t=norm(x.text), v=norm(x.value);
                              return t.includes(w)||v===w||digits(t).includes(digits(value))||digits(v)===digits(value);
                            });
                            if(!o){manual.push(label);return;}
                            e.value=o.value; e.dispatchEvent(new Event('input',{bubbles:true})); e.dispatchEvent(new Event('change',{bubbles:true})); filled.push(label);
                          }
                          choose('senderSelectType',d.sender&&d.sender.type,'نوع فرستنده');
                          field('txtSenderFirstName',d.sender&&d.sender.name,'نام فرستنده');
                          field('txtSenderLastName',d.sender&&d.sender.lastName,'نام خانوادگی فرستنده');
                          field('txtSenderMobile',d.sender&&d.sender.mobile,'همراه فرستنده');
                          choose('receiverSelectType',d.receiver&&d.receiver.type,'نوع گیرنده');
                          field('txtReceiverFirstName',d.receiver&&d.receiver.name,'نام گیرنده');
                          field('txtReceiverLastName',d.receiver&&d.receiver.lastName,'نام خانوادگی گیرنده');
                          field('txtReceiverMobile',d.receiver&&d.receiver.mobile,'همراه گیرنده');
                          field('txtLoadName',d.cargo&&d.cargo.name,'نام کالا');
                          field('txtWeight',d.cargo&&d.cargo.weightKg,'وزن کالا');
                          field('totalWeight',d.cargo&&d.cargo.weightKg,'وزن کل');
                          field('txtBoxNum',d.cargo&&d.cargo.quantity,'تعداد بسته');
                          field('txtLoadsValue',d.cargo&&d.cargo.declaredValue,'ارزش کالا');
                          field('txtLoadDetail',d.cargo&&d.cargo.description,'توضیحات کالا');
                          choose('ddBoxType',d.cargo&&d.cargo.packing,'نوع بسته‌بندی');
                          field('txtAddressSource',d.route&&d.route.origin,'نشانی مبدأ');
                          field('txtAddressDest',d.route&&d.route.destination,'نشانی مقصد');
                          field('txtkeraye',d.route&&d.route.freight,'کرایه کل');
                          field('txtPishKeraye',d.route&&d.route.prepaid,'پیش‌کرایه');
                          field('txtPasKeraye',d.route&&d.route.payOnDelivery,'پس‌کرایه');
                          field('loadingDate',d.route&&d.route.date,'تاریخ شروع حمل');
                          field('loadingTime',d.route&&d.route.time,'ساعت شروع حمل');
                          choose('PelakComboTajmi',d.vehicle&&d.vehicle.plate,'انتخاب خودرو از فهرست سامانه');
                          choose('DriverListTajmi',(d.driver&&d.driver.name)||(d.driver&&d.driver.nationalCode),'انتخاب راننده از فهرست سامانه');
                          return JSON.stringify({filled:filled,manual:manual,note:'موارد واردشده را بازبینی کنید؛ کد امنیتی و تأیید پیامکی باید دستی انجام شود.'});
                        })()
                    """.trimIndent()
                    current.evaluateJavascript(script) { raw ->
                        val result = try { org.json.JSONTokener(raw).nextValue() as? String } catch (_: Exception) { null }
                        diagnostics.text = result ?: "تکمیل فرم انجام شد؛ موارد باقی‌مانده را دستی بررسی کنید."
                        diagnostics.visibility = android.view.View.VISIBLE
                    }
                }
            }
            toolbar.addView(title)
            toolbar.addView(inspect)
            toolbar.addView(fillDraft)
            toolbar.addView(back)

            web = WebView(this).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.javaScriptCanOpenWindowsAutomatically = false
                settings.setSupportMultipleWindows(false)
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                        inspect.isEnabled = false
                        inspect.text = "در حال بارگذاری…"
                        diagnostics.text = "صفحه رسمی در حال بارگذاری است. پس از پایان بارگذاری، شناسایی فرم را بزنید."
                        diagnostics.visibility = android.view.View.VISIBLE
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        val uri = Uri.parse(url)
                        title.text = if (uri.path?.contains("Login", ignoreCase = true) == true) {
                            "ورود رسمی باربرگ — تکمیل اطلاعات و کپچا"
                        } else {
                            "سامانه رسمی باربرگ — برای بازگشت دکمه را بزنید"
                        }
                        inspect.isEnabled = url.startsWith("https://") &&
                            (uri.host.orEmpty().equals("utcms.ir", true) ||
                             uri.host.orEmpty().lowercase().endsWith(".utcms.ir"))
                        inspect.text = if (inspect.isEnabled) "شناسایی فرم" else "صفحه رسمی در دسترس نیست"
                        fillDraft.isEnabled = inspect.isEnabled &&
                            uri.path.orEmpty().equals("/barname/Document/HagigiHogugi", true) &&
                            !pendingBolJson.isNullOrBlank()
                        diagnostics.text = if (fillDraft.isEnabled) {
                            "فرم صدور شناسایی شد. برای وارد کردن اطلاعات آماده‌شده، «تکمیل فرم» را بزنید."
                        } else {
                            "صفحه بارگذاری شد. پس از ورود و رفتن به فرم صدور، اطلاعات آماده‌شده را می‌توان وارد کرد."
                        }
                    }

                    override fun onReceivedError(
                        view: WebView,
                        request: android.webkit.WebResourceRequest,
                        error: android.webkit.WebResourceError
                    ) {
                        if (request.isForMainFrame) {
                            inspect.isEnabled = false
                            inspect.text = "شناسایی غیرفعال"
                            diagnostics.text = "بارگذاری صفحه ناموفق بود: " + error.description
                            diagnostics.visibility = android.view.View.VISIBLE
                        }
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                        val uri = Uri.parse(url)
                        val host = uri.host.orEmpty().lowercase()
                        // Keep the login flow inside the app only for the official UTCMS
                        // domain. Unknown/external hosts are blocked rather than trusted.
                        return uri.scheme != "https" ||
                            !(host == "utcms.ir" || host.endsWith(".utcms.ir"))
                    }

                }
            }

            android.webkit.CookieManager.getInstance().setAcceptCookie(true)
            val portalWeb = web ?: return@runOnUiThread
            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(portalWeb, false)
            page.addView(toolbar, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            page.addView(diagnostics, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            page.addView(portalWeb, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            officialPortal = portalWeb
            setContentView(page)
            portalWeb.loadUrl("https://barname.utcms.ir/Barname/Account/Login")
        }
    }

    private fun closeOfficialPortal() {
        val web = officialPortal ?: return
        officialPortal = null
        web.stopLoading()
        web.loadUrl("about:blank")
        web.destroy()
        dashboard?.let { setContentView(it) }
        notifyPage(
            false,
            "صفحه رسمی بسته شد. اطلاعات حمل در برنامه آماده شده بود؛ اما هیچ صدوری بدون ثبت و تأیید نهایی در سامانه انجام‌شده محسوب نمی‌شود."
        )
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
            openOfficialPortal()
        }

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
        fun deleteLocalRecord(type: String, key: String): Boolean =
            try { localDb.delete(type, key) } catch (_: Exception) { false }

        @JavascriptInterface
        fun connectService(nationalCode: String, mobile: String) {
            runOnUiThread {
                if (nationalCode.isBlank()) {
                    notifyPage(false, "ابتدا کد ملی راننده را در بخش راننده وارد کنید.")
                    return@runOnUiThread
                }
                // Authentication is performed by the official website WebView.
                // Do not request OTP or substitute driver credentials for company API keys.
                openOfficialPortal()
            }
        }

        @JavascriptInterface
        fun getBolHistory(): String =
            try { localDb.bolHistory().toString() } catch (_: Exception) { "[]" }

        @JavascriptInterface
        fun issueBol(json: String) {
            runOnUiThread {
                pendingBolJson = json
                // Opening the portal is not equivalent to issuing a BOL. The current
                // repository has no verified contract that accepts the portal session
                // for WS01_InsertBOL, so never report a fabricated success or send the
                // driver's website password to the company-credential API.
                openOfficialPortal()
            }
        }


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
        officialPortal?.stopLoading()
        officialPortal?.destroy()
        dashboard?.stopLoading()
        dashboard?.removeJavascriptInterface("BarbargNative")
        dashboard?.destroy()
        super.onDestroy()
    }
}
