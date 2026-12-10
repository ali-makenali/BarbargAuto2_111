package ir.barbarg.auto.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.graphics.Path
import android.accessibilityservice.GestureDescription
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/**
 * UI automation for the user's installed official Barname app.
 * It only acts inside com.baarnameshahri and deliberately stops at final issuance confirmation.
 */
class BarbargAutomationService : AccessibilityService() {

    companion object {
        private const val TARGET_PACKAGE = "com.baarnameshahri"
        private const val PREFS = "barbarg_automation"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastScheduledAt = 0L
    private var lastStatus = ""
    private val clickedActions = mutableSetOf<String>()
    private val automationWatchdog = object : Runnable {
        override fun run() {
            if (!prefs.getBoolean("automation_requested", false) && !prefs.getBoolean("login_only_requested", false)) return
            processCurrentScreen()
            handler.postDelayed(this, 900L)
        }
    }

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    private fun startAutomationWatchdog() {
        handler.removeCallbacks(automationWatchdog)
        if (prefs.getBoolean("automation_requested", false) || prefs.getBoolean("login_only_requested", false)) {
            handler.postDelayed(automationWatchdog, 500L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 350
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        prefs.edit().putBoolean("service_connected", true)
            .putString("service_status", "سرویس تکمیل خودکار فعال است.").apply()
        // Resume an already requested session even if Android does not emit a fresh
        // content-change event when the official app returns to the foreground.
        startAutomationWatchdog()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        prefs.edit().putBoolean("service_connected", false).apply()
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        prefs.edit().putString("service_status", "سرویس تکمیل خودکار موقتاً متوقف شد.").apply()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.packageName?.toString() != TARGET_PACKAGE) return
        if (!prefs.getBoolean("automation_requested", false) && !prefs.getBoolean("login_only_requested", false)) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastScheduledAt < 450L) return
        lastScheduledAt = now
        startAutomationWatchdog()
        handler.postDelayed({ processCurrentScreen() }, 250L)
    }

    private fun processCurrentScreen() {
        if (!prefs.getBoolean("automation_requested", false) && !prefs.getBoolean("login_only_requested", false)) return
        val root = rootInActiveWindow ?: run {
            setStatus("صفحه اپ رسمی هنوز آماده خواندن نیست؛ منتظر صفحه بعدی هستم.", "waiting_screen", "")
            return
        }
        if (root.packageName?.toString() != TARGET_PACKAGE) return

        val nodes = ArrayList<AccessibilityNodeInfo>()
        collectNodes(root, nodes, 0)
        val texts = nodes.mapNotNull { nodeText(it).takeIf(String::isNotBlank) }
        val screen = texts.joinToString(" | ").take(1800)
        val normalizedScreen = normalize(screen)
        val payload = try {
            JSONObject(prefs.getString("payload", "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
android.util.Log.i("BarbargAutoService",
    "PROCESS_SCREEN stage=${prefs.getString("stage", "")} " +
    "step=${prefs.getInt("workflow_step", 0)}")
        if (isFinalReview(normalizedScreen)) {
            prefs.edit().putBoolean("automation_requested", false)
                .putString("stage", "awaiting_manual_confirmation").apply()
            setStatus(
                "اطلاعات واردشده آماده بازبینی است. برای جلوگیری از ثبت ناخواسته، تأیید و صدور نهایی را خودتان در اپ رسمی انجام دهید.",
                "awaiting_manual_confirmation",
                screen
            )
            return
        }

        // First page of the official app: the standalone "ورود" button appears
        // before the national-code/password form. Handle this screen separately.
        val hasCredentialForm = containsPhrase(normalizedScreen, "رمز عبور") ||
            containsPhrase(normalizedScreen, "کلمه عبور") ||
            nodes.any { it.isVisibleToUser && it.isEditable }
        val hasStandaloneLoginAction = nodes.any { node ->
            node.isVisibleToUser &&
                normalize(nodeText(node)).trim() in listOf("ورود", "ورود به سامانه", "ورود کاربران")
        }
        if (!hasCredentialForm && hasStandaloneLoginAction &&
            !prefs.getBoolean("welcome_login_clicked", false)) {
            if (clickLoginAction(nodes)) {
                prefs.edit().putBoolean("welcome_login_clicked", true)
                    .putString("stage", "opening_login_form").apply()
                setStatus("دکمه ورود صفحه اول انتخاب شد؛ منتظر بازشدن فرم کد ملی و رمز هستم.",
                    "opening_login_form", screen)
            } else {
                setStatus("دکمه ورود در صفحه اول دیده شد اما کلیک روی خود دکمه یا والد آن موفق نشد.",
                    "welcome_login_not_clicked", screen)
            }
            return
        }

        if (isLoginScreen(normalizedScreen)) {
            val loginFill = fillLoginCredentials(nodes, screen)
            if (!loginFill.usernameReady) {
                setStatus("کادر اول کد ملی راننده تکمیل نشد؛ از وارد کردن رمز در کادرهای دیگر جلوگیری شد.",
                    "waiting_national_code", screen)
                return
            }
            if (!loginFill.passwordReady) {
                setStatus("کادر دوم رمز راننده تکمیل نشد؛ کادر کپچا با رمز پر نمی‌شود.",
                    "waiting_driver_password", screen)
                return
            }
            if (!loginFill.captchaReady) {
                setStatus("کادر سوم کپچا شناسایی شد، اما عبارت ریاضی قابل محاسبه نبود؛ ورود انجام نشد.",
                    "waiting_captcha", screen)
                return
            }
            if (!prefs.getBoolean("login_clicked", false) &&
                clickAnyText(nodes, listOf("ورود", "ورود به سامانه", "ورود کاربران"))) {
                val edit = prefs.edit().putBoolean("login_clicked", true)
                    .putString("stage", "login_submitted")
                if (prefs.getBoolean("login_only_requested", false)) {
                    edit.putBoolean("login_only_requested", false)
                        .putBoolean("automation_requested", false)
                }
                edit.apply()
                setStatus("کد ملی، رمز راننده و جواب کپچا در کادرهای جداگانه وارد شد؛ دکمه ورود انتخاب شد.",
                    "login_submitted", screen)
                return
            }
            setStatus("هر سه کادر تکمیل شدند، اما دکمه ورود در ساختار دسترس‌پذیری پیدا نشد.",
                "login_button_not_found", screen)
            return
        }

        val realUrbanBolLabels = listOf(
            "بارنامه شهری حقیقی",
            "بارنامه حقیقی شهری",
            "بارنامه حقیقی"
        )
        val hasRealUrbanBolOption = realUrbanBolLabels.any { containsPhrase(normalizedScreen, it) }

        if (prefs.getBoolean("login_only_requested", false) && hasRealUrbanBolOption) {
            prefs.edit().putBoolean("login_only_requested", false)
                .putString("stage", "login_only_ready").apply()
            setStatus("ورود رسمی انجام شد. برای صدور، درخواست کامل را از داشبورد ارسال کنید؛ اجرای فرم با payload خالی متوقف شد.",
                "login_only_ready", screen)
            return
        }

        if (!prefs.getBoolean("target_clicked", false) && hasRealUrbanBolOption) {
            // The official app has used both word orders in different UI versions.
            // Prefer the exact current label before the shorter fallback phrase.
            if (clickAnyText(nodes, realUrbanBolLabels)) {
                prefs.edit()
                    .putBoolean("target_clicked", true)
                    .putBoolean("plate_dropdown_opened", false)
                    .putBoolean("plate_selected", false)
                    .putBoolean("plate_option_clicked", false)
                    .putBoolean("plate_list_close_attempted", false)
                    .putBoolean("vehicle_selected", false)
                    .putBoolean("driver_dropdown_opened", false)
                    .putBoolean("driver_selected", false)
                    .putInt("workflow_step", 2)
                    .putString("stage", "sender_information")
                    .apply()
                setStatus("دکمه «بارنامه حقیقی شهری» انتخاب شد؛ در حال بررسی فرم بعدی.", "opening_real_bol", screen)
                return
            }
            setStatus("صفحه اصلی شناسایی شد اما دکمه بارنامه حقیقی شهری در درخت دسترس‌پذیری قابل کلیک نیست.", "target_button_not_clickable", screen)
            return
        }

        val workflowStep = prefs.getInt("workflow_step", 1)

        // Enforce the requested order: sender, receiver, vehicle, driver, cargo, value, origin, destination.
        if (workflowStep == 2 || workflowStep == 3) {
            val expectedParty = if (workflowStep == 2) "فرستنده" else "گیرنده"
            if (containsPhrase(normalizedScreen, expectedParty)) {
                val partyResult = fillPartyContactFields(nodes, payload, workflowStep == 2)
                if (partyResult) {
                    val continueLabels = listOf("ادامه", "ادامه فرایند", "ادامه فرآیند", "مرحله بعد")
                    if (clickAnyText(nodes, continueLabels)) {
                        val following = workflowStep + 1
                        prefs.edit().putInt("workflow_step", following)
                            .putString("stage", if (following == 3) "receiver_information" else "vehicle_selection").apply()
                        setStatus("نام، نام خانوادگی و شماره همراه " + expectedParty +
                            " وارد شد و دکمه ادامه انتخاب شد؛ منتظر صفحه بعد هستم.",
                            "workflow_step_" + following, screen)
                        return
                    }
                    setStatus("سه کادر " + expectedParty + " تکمیل شد، اما دکمه ادامه پیدا نشد؛ مرحله بعد اجرا نمی‌شود.",
                        "party_continue_not_found_" + workflowStep, screen)
                    return
                }
                val fillError = prefs.getString("party_fill_error", "") ?: ""
                setStatus("فرم " + expectedParty +
                    " شناسایی شد، اما تکمیل سه کادر تأیید نشد." +
                    if (fillError.isNotBlank()) " علت: " + fillError else " اطلاعات ذخیره‌شده یا کادرهای قابل ویرایش کافی نیستند.",
                    "workflow_party_" + workflowStep, screen)
                return
            }
        }

        val driverName = payload.optString("DriverName")
        val driverCode = payload.optString("DriverNationalCode")
        if (workflowStep == 4) {
            if (!prefs.getBoolean("plate_dropdown_opened", false)) {
                if (clickDropdownLabel(nodes, listOf("انتخاب پلاک"))) {
                    prefs.edit().putBoolean("plate_dropdown_opened", true)
                        .putString("stage", "plate_list_opening").apply()
                    setStatus("«انتخاب پلاک» باز شد؛ منتظر نمایش فهرست پلاک‌ها هستم.",
                        "opening_plate_list", screen)
                    return
                }
                setStatus("منتظر گزینه «انتخاب پلاک» هستم؛ تا باز شدن فهرست، پلاکی انتخاب نمی‌شود.",
                    "waiting_plate_dropdown", screen)
                return
            }

            if (!prefs.getBoolean("plate_selected", false)) {
                if (!prefs.getBoolean("plate_option_clicked", false)) {
                    // Randomly choose one of the visible, enabled plate options.
                    // Exclude the dropdown title and navigation controls. Keep the
                    // existing confirmation gate: the list must close and Continue
                    // must become visible before the selection is accepted.
                    val visiblePlateOptions = nodes.asSequence()
                        .filter { node ->
                            if (!node.isVisibleToUser) return@filter false
                            val label = normalize(nodeText(node)).trim()
                            if (label.isBlank() || label in listOf(
                                    normalize("انتخاب پلاک"), normalize("پلاک"),
                                    normalize("ادامه"), normalize("مرحله بعد"),
                                    normalize("انتخاب خودرو"), normalize("فهرست خودروها"),
                                    normalize("فهرست خودرو ها")
                                )) return@filter false
                            var selectable = node.isClickable && node.isEnabled
                            var parent = node.parent
                            var depth = 0
                            while (!selectable && parent != null && depth < 6) {
                                selectable = parent.isVisibleToUser && parent.isEnabled && parent.isClickable
                                parent = parent.parent
                                depth++
                            }
                            selectable
                        }
                        .distinctBy { normalize(nodeText(it)).trim() }
                        .toList()

                    val randomPlate = visiblePlateOptions
                        .shuffled()
                        .firstOrNull { performClick(it) }

                    if (randomPlate != null) {
                        val chosenPlate = nodeText(randomPlate).trim()
                        prefs.edit().putBoolean("plate_option_clicked", true)
                            .putString("selected_plate", chosenPlate).apply()
                        setStatus("پلاک «" + chosenPlate +
                            "» به‌صورت تصادفی از فهرست انتخاب شد؛ منتظر بسته‌شدن فهرست و نمایان‌شدن دکمه «ادامه» هستم.",
                            "plate_option_tapped_waiting_continue", screen)
                        return
                    }
                    setStatus("فهرست «انتخاب پلاک» باز است، اما گزینه قابل انتخابی دیده نمی‌شود؛ منتظر بارگذاری فهرست هستم.",
                        "waiting_visible_plate_option", screen)
                    return
                }

                // A tapped option is not a confirmed selection while the plate
                // chooser/modal is still present. Dismiss the known vehicle-list
                // dialog once, then wait for a fresh accessibility-tree snapshot.
                val plateListTitleVisible =
                    containsPhrase(normalizedScreen, "فهرست خودروها") ||
                    containsPhrase(normalizedScreen, "فهرست خودرو ها")
                if (plateListTitleVisible) {
                    if (!prefs.getBoolean("plate_list_close_attempted", false)) {
                        val dismissed = performGlobalAction(GLOBAL_ACTION_BACK)
                        prefs.edit().putBoolean("plate_list_close_attempted", true).apply()
                        setStatus(
                            if (dismissed) "گزینه پلاک لمس شد؛ فرمان بستن فهرست ارسال شد. تا بسته‌شدن واقعی فهرست، انتخاب تأیید نمی‌شود."
                            else "گزینه پلاک لمس شد، اما فهرست هنوز باز است؛ منتظر بسته‌شدن آن هستم.",
                            "plate_dismissing_vehicle_dialog",
                            screen
                        )
                    } else {
                        setStatus("فهرست پلاک هنوز باز است؛ انتخاب نهایی و رفتن به مرحله بعد متوقف می‌ماند.",
                            "plate_waiting_list_close", screen)
                    }
                    return
                }

                // Also detect native list/dialog containers that do not expose a
                // Persian title. Never mistake a Continue control behind an open
                // chooser for confirmation.
                if (isPlateSelectionListVisible(nodes)) {
                    setStatus("فهرست انتخاب پلاک هنوز باز است؛ منتظر بسته‌شدن فهرست هستم. انتخاب تأیید نمی‌شود.",
                        "plate_waiting_list_close", screen)
                    return
                }

                // Confirmation requires BOTH a closed chooser and a visible,
                // enabled Continue control in the current accessibility viewport.
                if (!hasVisibleContinue(nodes)) {
                    if (scrollToBottom(nodes)) {
                        setStatus("گزینه پلاک لمس شده؛ صفحه به پایین پیمایش شد تا دکمه «ادامه» نمایان شود.",
                            "plate_scrolling_to_continue", screen)
                    } else {
                        setStatus("گزینه پلاک لمس شده، اما دکمه «ادامه» هنوز نمایان نیست؛ انتخاب پلاک تأیید نشده است.",
                            "plate_waiting_continue_visibility", screen)
                    }
                    return
                }

                prefs.edit().putBoolean("plate_selected", true)
                    .putBoolean("plate_list_close_attempted", false)
                    .apply()
                setStatus("فهرست پلاک بسته است و دکمه «ادامه» نمایان شد؛ انتخاب پلاک تأیید شد و اکنون ادامه می‌دهم.",
                    "plate_confirmed_continue_visible", screen)
                // Continue below and click the now-visible button.
            }

            if (clickContinue(nodes)) {
                prefs.edit().putBoolean("vehicle_selected", true)
                    .putBoolean("driver_dropdown_opened", false)
                    .putBoolean("driver_selected", false)
                    .putInt("workflow_step", 5)
                    .putString("stage", "driver_selection").apply()
                setStatus("دکمه «ادامه» پس از نمایان شدن زده شد؛ اکنون فهرست راننده باز می‌شود.",
                    "vehicle_continue_clicked", screen)
                return
            }
            if (scrollToBottom(nodes)) {
                setStatus("دکمه «ادامه» در حال نمایان شدن است؛ صفحه به پایین پیمایش شد.",
                    "plate_scrolling_to_continue", screen)
                return
            }
            setStatus("دکمه «ادامه» نمایان نیست؛ انتخاب پلاک تأیید نمی‌شود و دوباره بررسی می‌شود.",
                "plate_waiting_continue_visibility", screen)
            return
        }

        if (workflowStep == 5) {
            if (!prefs.getBoolean("driver_dropdown_opened", false)) {
                // In the current official UI, driver selection is a separate tab,
                // not always a dropdown. Tap the exact tab label and its clickable
                // parent; then wait for the driver list to become visible.
                if (clickTabLabel(nodes, listOf("راننده", "انتخاب راننده"))) {
                    prefs.edit().putBoolean("driver_dropdown_opened", true)
                        .putString("stage", "driver_list_opening").apply()
                    setStatus("تب «راننده» انتخاب شد؛ منتظر نمایش فهرست رانندگان هستم.",
                        "opening_driver_tab", screen)
                    return
                }
                setStatus("تب «راننده» هنوز قابل کلیک نیست؛ پس از نمایش تب، دوباره تلاش می‌کنم.",
                    "waiting_driver_tab", screen)
                return
            }

            if (!prefs.getBoolean("driver_selected", false)) {
                val driverCandidates = listOf(driverName, driverCode)
                    .filter(String::isNotBlank)
                val matchingDriver = driverCandidates.firstOrNull { option ->
                    tryClickExactValue(nodes, option) || tryClickValue(nodes, option)
                }
                if (matchingDriver != null) {
                    prefs.edit().putBoolean("driver_selected", true)
                        .putString("selected_driver", matchingDriver).apply()
                    setStatus("راننده «" + matchingDriver + "» انتخاب شد؛ اکنون دکمه «ادامه» را می‌زنم.",
                        "driver_selected_waiting_continue", screen)
                    return
                }
                setStatus("تب راننده باز است، اما نام یا کد ملی راننده ثبت‌شده در اطلاعات پروژه در فهرست دیده نمی‌شود؛ انتخاب تصادفی انجام نمی‌شود.",
                    "waiting_matching_driver", screen)
                return
            }

            if (clickContinue(nodes)) {
                prefs.edit().putInt("workflow_step", 6)
                    .putString("stage", "cargo_selection").apply()
                setStatus("راننده انتخاب شد و دکمه «ادامه» زده شد؛ مرحله بعد «ثبت کالای جدید» است.",
                    "driver_continue_clicked", screen)
                return
            }
            setStatus("راننده انتخاب شده است؛ دکمه «ادامه» در حال جست‌وجو است.",
                "driver_waiting_continue", screen)
            return
        }

        if (workflowStep == 6 && !prefs.getBoolean("new_cargo_clicked", false) &&
            prefs.getBoolean("driver_selected", false)) {
            // Different official-app versions either show a separate "new cargo"
            // action or navigate directly to the cargo form after driver Continue.
            val newCargoActionLabels = listOf(
                "ثبت کالای جدید", "افزودن کالای جدید", "افزودن کالا",
                "کالای جدید", "ثبت بار جدید"
            ).map(::normalize)
            val newCargoAction = nodes.firstOrNull { node ->
                node.isVisibleToUser && node.isEnabled &&
                    normalize(nodeText(node)).trim() in newCargoActionLabels
            }

            val directCargoForm = hasDirectCargoForm(nodes)
            if (newCargoAction != null && performClick(newCargoAction)) {
                markCargoEntryOpened(screen, "دکمه ورود به ثبت کالای جدید انتخاب شد")
                return
            }
            if (directCargoForm) {
                markCargoEntryOpened(screen, "فرم کالا مستقیماً پس از انتخاب راننده شناسایی شد")
                return
            }

            // Some releases expose the cargo section as a tab instead of a
            // standalone button. Tap it once, then wait for the actual form.
            if (!prefs.getBoolean("cargo_tab_clicked", false) &&
                clickTabLabel(nodes, listOf("کالا", "اطلاعات کالا", "ثبت بار"))) {
                prefs.edit().putBoolean("cargo_tab_clicked", true)
                    .putString("stage", "opening_cargo_tab").apply()
                setStatus("تب اطلاعات کالا انتخاب شد؛ منتظر نمایش فرم ثبت کالا هستم.",
                    "opening_cargo_tab", screen)
                return
            }

            prefs.edit().putString("stage6_last_screen", screen.take(1200)).apply()
            setStatus(
                "مرحله ۶ فعال است، اما نه دکمه ورود به ثبت کالا و نه فرم مستقیم کالا شناسایی نشد. متن صفحه: " +
                    screen.take(350),
                "waiting_workflow_step_6", screen
            )
            return
        }

        // Cargo selection is a two-phase dropdown interaction:
        // open the "ثبت کالا" control (including its down-arrow parent), then
        // choose one real option from the expanded list. Only after the list
        // closes and the selected label is visible do we fill the value field.
        if (prefs.getInt("workflow_step", 1) == 60 &&
            prefs.getBoolean("new_cargo_clicked", false) &&
            !prefs.getBoolean("cargo_selected", false)) {
            if (!prefs.getBoolean("cargo_dropdown_opened", false)) {
                if (clickTopmostDropdownLabel(nodes, listOf("ثبت کالاها", "ثبت کالا ها", "ثبت کالا"))) {
                    prefs.edit().putBoolean("cargo_dropdown_opened", true)
                        .putString("stage", "cargo_dropdown_opening").apply()
                    setStatus("فلش مقابل «ثبت کالا» لمس شد؛ منتظر بازشدن فهرست کالاها هستم.",
                        "opening_cargo_list", screen)
                } else {
                    setStatus("کنترل کشویی «ثبت کالا» پیدا نشد؛ تا بازشدن فهرست هیچ باری انتخاب نمی‌شود.",
                        "waiting_cargo_dropdown", screen)
                }
                return
            }

            val cargoListVisible = isCargoSelectionListVisible(nodes, normalizedScreen)
            if (!prefs.getBoolean("cargo_option_clicked", false)) {
                val excluded = listOf(
                    "ثبت کالا", "ثبت کالاها", "ثبت کالا ها", "ارزش کالا", "ادامه", "مرحله بعد", "ذخیره",
                    "ذخیره کالا", "ثبت", "انصراف", "بازگشت", "لغو",
                    "نام کالا", "انتخاب کالا", "کالا",
                    // The red empty-state message on the collapsed form is NOT a cargo option.
                    "هنوز کالایی ثبت نشده است", "هنوز کالایی ثبت نشده",
                    "هیچ کالایی ثبت نشده است", "لیست کالاها خالی است"
                ).map(::normalize).toSet()

                // Some versions of the official app render the dropdown as a
                // WebView popup without ListView/RecyclerView accessibility classes.
                // In that case, identify options by their clickable nodes below the
                // UPPER "ثبت کالا" control and above the value field.
                val cargoDropdownLabels = listOf("ثبت کالاها", "ثبت کالا ها", "ثبت کالا")
                    .map(::normalize).toSet()
                val upperCargoLabel = nodes.filter { node ->
                    node.isVisibleToUser && normalize(nodeText(node)).trim() in cargoDropdownLabels
                }.minByOrNull {
                    android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.top
                }
                val cargoTop = upperCargoLabel?.let {
                    android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.bottom
                } ?: -1
                val valueTop = nodes.filter { node ->
                    node.isVisibleToUser && normalize(nodeText(node)).contains(normalize("ارزش کالا"))
                }.minOfOrNull {
                    android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.top
                } ?: Int.MAX_VALUE

                val options = nodes.asSequence()
                    .filter { node ->
                        if (!node.isVisibleToUser || !node.isEnabled || node.isEditable) return@filter false
                        val label = normalize(nodeText(node)).trim()
                        if (label.isBlank() || label in excluded || label.length > 100) return@filter false
                        val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                        if (cargoTop >= 0 && (rect.centerY() <= cargoTop || rect.top >= valueTop)) return@filter false
                        var selectable = node.isClickable
                        var parent = node.parent
                        var depth = 0
                        while (!selectable && parent != null && depth < 6) {
                            selectable = parent.isVisibleToUser && parent.isEnabled && parent.isClickable
                            parent = parent.parent
                            depth++
                        }
                        selectable
                    }
                    .distinctBy { normalize(nodeText(it)).trim() }
                    .toList()

                if (!cargoListVisible && options.isEmpty()) {
                    // A gesture dispatch can succeed even when the WebView has not
                    // expanded. Retry the upper control instead of getting stuck in
                    // a false "opened" state.
                    prefs.edit().putBoolean("cargo_dropdown_opened", false).apply()
                    setStatus("فهرست باز نشد؛ کنترل بالایی «ثبت کالا» دوباره لمس می‌شود.",
                        "retry_open_cargo_list", screen)
                    return
                }

                val chosen = options.shuffled().firstOrNull { candidate ->
                    val candidateLabel = normalize(nodeText(candidate)).trim()
                    candidateLabel.isNotBlank() &&
                        !candidateLabel.contains(normalize("ثبت نشده")) &&
                        !candidateLabel.contains(normalize("ارزش کالا")) &&
                        tapNodeCenter(candidate)
                }
                if (chosen != null) {
                    val chosenLabel = nodeText(chosen).trim()
                    prefs.edit().putBoolean("cargo_option_clicked", true)
                        .putString("selected_cargo", chosenLabel).apply()
                    setStatus("بار «" + chosenLabel +
                        "» به‌صورت تصادفی انتخاب شد؛ منتظر بسته‌شدن فهرست و نمایش انتخاب هستم.",
                        "cargo_option_tapped", screen)
                } else {
                    setStatus("فهرست کالاها باز است، اما گزینه قابل انتخابی شناسایی نشد؛ انتخاب تصادفی انجام نشد.",
                        "waiting_cargo_options", screen)
                }
                return
            }

            if (cargoListVisible) {
                setStatus("گزینه بار لمس شده، اما فهرست هنوز باز است؛ تا بسته‌شدن فهرست انتخاب تأیید نمی‌شود.",
                    "cargo_waiting_list_close", screen)
                return
            }

            val selectedCargo = prefs.getString("selected_cargo", "").orEmpty()
            if (selectedCargo.isBlank() ||
                selectedCargo.contains("ثبت نشده") ||
                normalize(selectedCargo).contains(normalize("ارزش کالا")) ||
                !containsPhrase(normalizedScreen, selectedCargo)) {
                setStatus("فهرست بسته شده، اما نمایش بار انتخاب‌شده تأیید نشد؛ ورود ارزش کالا متوقف است.",
                    "cargo_selection_not_confirmed", screen)
                return
            }

            prefs.edit().putBoolean("cargo_selected", true)
                .putString("stage", "cargo_selected_value_pending").apply()
            setStatus("بار «" + selectedCargo +
                "» در صفحه نمایش داده شد؛ انتخاب تأیید شد و اکنون کادر ارزش کالا تکمیل می‌شود.",
                "cargo_selected_value_pending", screen)
            return
        }

        // If the driver was already selected before automation reached this page, infer that state.
        if (!prefs.getBoolean("driver_selected", false) &&
            driverName.isNotBlank() && containsPhrase(normalizedScreen, driverName) &&
            (containsPhrase(normalizedScreen, "راننده") || containsPhrase(normalizedScreen, "کالا"))) {
            prefs.edit().putBoolean("driver_selected", true).apply()
        }

        var activeStep = prefs.getInt("workflow_step", 1)

        // Recovery guard: an old/stale session can arrive at step 7 (cargo
        // value) without ever confirming a cargo selection. Rewind to the
        // cargo dropdown instead of touching the value input.
        if (activeStep >= 7 && !prefs.getBoolean("cargo_selected", false)) {
            prefs.edit()
                .putInt("workflow_step", 60)
                .putBoolean("new_cargo_clicked", true)
                .putBoolean("cargo_dropdown_opened", false)
                .putBoolean("cargo_option_clicked", false)
                .putBoolean("cargo_selected", false)
                .remove("selected_cargo")
                .putString("stage", "cargo_selection_recovery")
                .apply()
            activeStep = 60
            setStatus(
                "مرحله ارزش بدون انتخاب تأییدشده کالا شناسایی شد؛ روند به فهرست کالا برگشت و ورود ارزش متوقف شد.",
                "cargo_selection_recovery",
                screen
            )
            return
        }

        // HARD GATE: never inspect or fill the cargo value field until a real
        // cargo option was tapped, the popup closed, and that exact selected
        // cargo label is visible in the current screen. This also blocks stale
        // or partially initialized step-60 sessions.
        if (activeStep == 60) {
            val selectedCargo = prefs.getString("selected_cargo", "").orEmpty()
            val cargoConfirmed = prefs.getBoolean("new_cargo_clicked", false) &&
                prefs.getBoolean("cargo_dropdown_opened", false) &&
                prefs.getBoolean("cargo_option_clicked", false) &&
                prefs.getBoolean("cargo_selected", false) &&
                selectedCargo.isNotBlank() &&
                containsPhrase(normalizedScreen, selectedCargo) &&
                !isCargoSelectionListVisible(nodes, normalizedScreen)
            if (!cargoConfirmed) {
                setStatus(
                    "ورود ارزش کالا قفل است؛ ابتدا باید انتخاب واقعی کالا و بسته‌شدن فهرست در همین صفحه تأیید شود.",
                    "cargo_value_blocked_until_selection",
                    screen
                )
                return
            }
        }

        val expectedScreen = when (activeStep) {
            60 -> prefs.getBoolean("cargo_selected", false) &&
                containsPhrase(normalizedScreen, prefs.getString("selected_cargo", "").orEmpty())
            7 -> containsPhrase(normalizedScreen, "ارزش")
            8 -> containsPhrase(normalizedScreen, "مبدا") || containsPhrase(normalizedScreen, "بارگیری")
            9 -> containsPhrase(normalizedScreen, "مقصد") || containsPhrase(normalizedScreen, "تخلیه")
            else -> false
        }
        if (expectedScreen) {
            val optionAction = selectVisibleOptions(nodes, screen, payload)
            if (optionAction.isNotBlank()) {
                setStatus(optionAction, "selecting_lists", screen)
                return
            }

            val fillResult = fillVisibleFields(nodes, screen, payload)
            if (fillResult.changed > 0) {
                setStatus("تعداد " + fillResult.changed + " فیلد از مرحله " + activeStep +
                    " تکمیل شد؛ در حال بررسی ادامه همین مرحله.", "filling_form", screen)
            }

            if (fillResult.recognized > 0 && fillResult.unfilled == 0) {
                val nextLabel = findNextAction(nodes, normalizedScreen)
                val actionClicked = if (activeStep == 60 && normalize(nextLabel) == normalize("ثبت کالا")) {
                    // There are two identical labels on this screen: the upper dropdown
                    // and the lower submit button. After filling CargoValue, submit only
                    // through the lower button; never reopen the dropdown by text order.
                    clickBottommostExactText(nodes, "ثبت کالا")
                } else if (nextLabel.isNotBlank()) {
                    clickText(nodes, nextLabel)
                } else false
                if (nextLabel.isNotBlank() && actionClicked) {
                    val following = when (activeStep) { 60 -> 7; 7 -> 8; 8 -> 9; else -> 10 }
                    prefs.edit().putInt("workflow_step", following)
                        .putString("stage", when (following) {
                            7 -> "cargo_value"
                            8 -> "origin_information"
                            9 -> "destination_information"
                            else -> "final_review"
                        }).apply()
                    setStatus("مرحله " + activeStep + " تکمیل شد؛ مرحله بعد طبق ترتیب تعیین‌شده باز می‌شود.",
                        "workflow_step_" + following, screen)
                    return
                }
            }
        }

        if (!expectedScreen && activeStep >= 2) {
            setStatus("منتظر صفحه مرحله " + activeStep + " هستم؛ تا شناسایی بخش درست، مرحله دیگری اجرا نمی‌شود.",
                "waiting_workflow_step_" + activeStep, screen)
        }
    }

    private fun hasDirectCargoForm(nodes: List<AccessibilityNodeInfo>): Boolean {
        val dropdownLabels = listOf("ثبت کالا", "ثبت کالاها", "ثبت کالا ها").map(::normalize).toSet()
        val hasDropdown = nodes.any { node ->
            node.isVisibleToUser && normalize(nodeText(node)).trim() in dropdownLabels
        }
        if (!hasDropdown) return false

        val hasValueControl = nodes.any { node ->
            if (!node.isVisibleToUser) return@any false
            val visibleText = normalize(nodeText(node))
            val hint = if (Build.VERSION.SDK_INT >= 26) {
                try { normalize(node.hintText?.toString().orEmpty()) } catch (_: Exception) { "" }
            } else ""
            val combined = "$visibleText $hint"
            combined.contains(normalize("ارزش کالا")) ||
                (node.isEditable && combined.contains(normalize("ارزش")))
        }
        return hasValueControl
    }

    private fun markCargoEntryOpened(screen: String, reason: String) {
        prefs.edit()
            .putBoolean("new_cargo_clicked", true)
            .putBoolean("cargo_tab_clicked", false)
            .putBoolean("cargo_dropdown_opened", false)
            .putBoolean("cargo_option_clicked", false)
            .putBoolean("cargo_selected", false)
            .remove("selected_cargo")
            .putInt("workflow_step", 60)
            .putString("stage", "new_cargo")
            .apply()
        setStatus(reason + "؛ حالا فهرست کالا باز می‌شود.",
            "new_cargo", screen)
    }

    private data class LoginFillResult(val usernameReady: Boolean, val passwordReady: Boolean, val captchaReady: Boolean)

    private fun readSavedDriverPassword(): String {
        return try {
            val credentials = getSharedPreferences("barbarg_driver_credentials", MODE_PRIVATE)
            val iv = credentials.getString("password_iv", null) ?: return ""
            val data = credentials.getString("password_data", null) ?: return ""
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val key = store.getKey("barname_driver_password_key", null) as? SecretKey ?: return ""
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    private fun fillLoginCredentials(
        nodes: List<AccessibilityNodeInfo>,
        screen: String
    ): LoginFillResult {
        val credentials = getSharedPreferences("barbarg_driver_credentials", MODE_PRIVATE)
        val nationalCode = credentials.getString("driver_national_code", "").orEmpty()
        val password = readSavedDriverPassword()

        // Sort editable controls by their actual screen position, not inputType:
        // the official login form order is national code, driver password, captcha.
        val fields = nodes.filter { it.isVisibleToUser && it.isEditable }.sortedWith(
            compareBy<AccessibilityNodeInfo> {
                android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.top
            }.thenBy {
                android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.left
            }
        )
        if (fields.size < 3 || nationalCode.length != 10 || password.isBlank()) {
            return LoginFillResult(false, false, false)
        }

        val nationalCodeField = fields[0]
        val passwordField = fields[1]
        val captchaField = fields[2]

        fun setField(node: AccessibilityNodeInfo, value: String): Boolean {
            if (node.text?.toString()?.trim() == value) return true
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    value
                )
            }
            return try {
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } catch (_: Exception) {
                false
            }
        }

        // Deliberately never infer username/password roles from inputType:
        // some versions of the official app expose misleading inputType flags.
        val usernameReady = setField(nationalCodeField, nationalCode)
        val passwordReady = setField(passwordField, password)
        val captchaAnswer = solveCaptcha(screen)
        val captchaReady = captchaAnswer.isNotBlank() && setField(captchaField, captchaAnswer)
        return LoginFillResult(usernameReady, passwordReady, captchaReady)
    }

    private fun solveCaptcha(screen:String):String {
        val pattern=Regex("(\\d{1,3})\\s*([+＋\\-−×x*÷/])\\s*(\\d{1,3})")
        val match=pattern.find(normalize(screen)) ?: return ""
        val a=match.groupValues[1].toIntOrNull() ?: return ""
        val b=match.groupValues[3].toIntOrNull() ?: return ""
        val result=when(match.groupValues[2]) {
            "+","＋" -> a+b
            "-","−" -> a-b
            "×","x","*" -> a*b
            "÷","/" -> if(b!=0 && a%b==0) a/b else return ""
            else -> return ""
        }
        return result.toString()
    }

    /**
     * The official sender/receiver forms use six ordered inputs:
     * first name, last name, mobile, then three optional fields set to zero.
     * Fill by visual position because some app versions expose no reliable labels.
     */
    private fun fillPartyContactFields(
        nodes: List<AccessibilityNodeInfo>,
        payload: JSONObject,
        isSender: Boolean
    ): Boolean {
        fun digitsOnly(value: String): String = value
            .replace('۰', '0').replace('۱', '1').replace('۲', '2')
            .replace('۳', '3').replace('۴', '4').replace('۵', '5')
            .replace('۶', '6').replace('۷', '7').replace('۸', '8')
            .replace('۹', '9')
            .replace('٠', '0').replace('١', '1').replace('٢', '2')
            .replace('٣', '3').replace('٤', '4').replace('٥', '5')
            .replace('٦', '6').replace('٧', '7').replace('٨', '8')
            .replace('٩', '9')
            .filter(Char::isDigit)

        // Accept both the official BOL property names and the dashboard's
        // persisted route-field IDs. Older saved drafts may contain either shape.
        fun firstNonBlank(vararg keys: String): String =
            keys.asSequence().map { payload.optString(it).trim() }
                .firstOrNull { it.isNotBlank() }.orEmpty()

        val firstName = if (isSender) {
            firstNonBlank("SenderName", "senderName", "sender_name", "s_name")
        } else {
            firstNonBlank("RecieverName", "ReceiverName", "receiverName", "receiver_name", "r_name")
        }
        val lastName = if (isSender) {
            firstNonBlank("SenderLastName", "senderLastName", "sender_last_name", "s_family")
        } else {
            firstNonBlank("RecieverLastName", "ReceiverLastName", "receiverLastName", "receiver_last_name", "r_family")
        }
        val rawMobile = if (isSender) {
            firstNonBlank("SenderMobile", "senderMobile", "sender_mobile", "s_phone")
        } else {
            firstNonBlank("RecieverMobile", "ReceiverMobile", "receiverMobile", "receiver_mobile", "r_phone")
        }

        var mobile = digitsOnly(rawMobile)
        if (mobile.startsWith("0098")) mobile = "0" + mobile.drop(4)
        else if (mobile.startsWith("98") && mobile.length == 12) mobile = "0" + mobile.drop(2)
        else if (mobile.length == 10 && mobile.startsWith("9")) mobile = "0" + mobile
android.util.Log.i("BarbargAutoService",
    "FILL_PARTY sender=$isSender inputPresent=${firstName.isNotBlank() && lastName.isNotBlank() && mobile.isNotBlank()}")
        if (firstName.isBlank() || lastName.isBlank() || !mobile.matches(Regex("09\\d{9}"))) {
            prefs.edit().putString(
                "party_fill_error",
                when {
                    firstName.isBlank() && lastName.isBlank() ->
                        "نام و نام خانوادگی " + (if (isSender) "فرستنده" else "گیرنده") +
                            " در اطلاعات ارسالی وجود ندارد؛ اطلاعات همان شخص را در داشبورد ذخیره کنید."
                    firstName.isBlank() ->
                        "نام " + (if (isSender) "فرستنده" else "گیرنده") + " در اطلاعات ارسالی خالی است."
                    lastName.isBlank() ->
                        "نام خانوادگی " + (if (isSender) "فرستنده" else "گیرنده") + " در اطلاعات ارسالی خالی است."
                    else -> "شماره همراه باید ۱۱ رقم و با 09 شروع شود؛ شماره ذخیره‌شده معتبر نیست."
                }
            ).apply()
            return false
        }

        // The sender/receiver page may expose optional inputs as editable nodes too.
        // Select visible controls in visual order; only the first three are mandatory.
        val candidates = nodes.filter { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@filter false
            val cls = node.className?.toString().orEmpty()
            if (!(node.isEditable || cls.contains("EditText", ignoreCase = true))) return@filter false
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            rect.width() > 0 && rect.height() > 0
        }.sortedWith(
            compareBy<AccessibilityNodeInfo> {
                android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.top
            }.thenBy {
                android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.left
            }
        ).distinctBy { node ->
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            "${rect.left}:${rect.top}:${rect.right}:${rect.bottom}"
        }

        if (candidates.size < 3) {
            prefs.edit().putString(
                "party_fill_error",
                "درخت دسترس‌پذیری فقط ${candidates.size} کادر قابل ویرایش پیدا کرد؛ حداقل ۳ کادر لازم است."
            ).apply()
            return false
        }

        fun writeAndVerify(field: AccessibilityNodeInfo, expected: String): Boolean {
            val expectedNormalized = normalize(expected)
            try {
                field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                var applied = field.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply {
                        putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                            expected
                        )
                    }
                )
                if (!applied) {
                    field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    applied = field.performAction(
                        AccessibilityNodeInfo.ACTION_SET_TEXT,
                        Bundle().apply {
                            putCharSequence(
                                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                                expected
                            )
                        }
                    )
                }
                // Re-read the active accessibility tree after SET_TEXT; the captured
                // node can be stale when the official form is WebView-backed.
                val expectedBounds = android.graphics.Rect().also { field.getBoundsInScreen(it) }
                val freshRoot = rootInActiveWindow
                val freshValues = mutableListOf<String>()
                fun collectEditable(root: AccessibilityNodeInfo?) {
                    if (root == null) return
                    val rect = android.graphics.Rect()
                    root.getBoundsInScreen(rect)
                    val editable = root.isEditable ||
                        root.className?.toString()?.contains("EditText", ignoreCase = true) == true
                    if (root.isVisibleToUser && root.isEnabled && editable && rect == expectedBounds) {
                        freshValues.add(root.text?.toString()?.trim().orEmpty())
                    }
                    for (i in 0 until root.childCount) collectEditable(root.getChild(i))
                }
                collectEditable(freshRoot)
                val actual = freshValues.map(::normalize).firstOrNull { it.isNotBlank() }.orEmpty()
                freshRoot?.recycle()
                // ACTION_SET_TEXT returning true is not proof that the form accepted
                // the value. Continue only after reading the expected value back.
                return applied && actual == expectedNormalized
            } catch (_: Exception) {
                return false
            }
        }
        val requiredValues = listOf(firstName, lastName, mobile)
        val results = candidates.take(3).mapIndexed { index, field ->
            writeAndVerify(field, requiredValues[index])
        }
        if (results.any { !it }) {
            prefs.edit().putString(
                "party_fill_error",
                "حداقل یکی از سه کادر نام، نام خانوادگی یا همراه مقدار را نپذیرفت؛ نتیجه ثبت متن در کنترل‌ها تأیید نشد."
            ).apply()
            return false
        }

        // Optional fields are not prerequisites. Keep the requested zero defaults
        // only when the official form exposes those controls.
        candidates.drop(3).take(3).forEach { field -> writeAndVerify(field, "0") }
        prefs.edit().remove("party_fill_error").apply()
        return true
    }

    private data class FillResult(val changed: Int, val recognized: Int, val unfilled: Int)

    private fun fillVisibleFields(
        nodes: List<AccessibilityNodeInfo>,
        screen: String,
        payload: JSONObject
    ): FillResult {
        var changed = 0
        var recognized = 0
        var unfilled = 0

        nodes.forEachIndexed { index, node ->
            if (!node.isVisibleToUser || !node.isEditable) return@forEachIndexed
            val label = fieldLabel(nodes, index, node)
            val value = valueForLabel(label, screen, payload)
            if (value.isBlank()) return@forEachIndexed

            recognized++
            val current = node.text?.toString()?.trim().orEmpty()
            if (normalize(current) == normalize(value)) return@forEachIndexed

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            val success = try {
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } catch (_: Exception) {
                false
            }
            if (success) changed++ else unfilled++
        }
        return FillResult(changed, recognized, unfilled)
    }

    private fun fieldLabel(
        nodes: List<AccessibilityNodeInfo>,
        index: Int,
        input: AccessibilityNodeInfo
    ): String {
        val pieces = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            input.hintText?.toString()?.let(pieces::add)
        }
        input.contentDescription?.toString()?.let(pieces::add)
        if (pieces.isEmpty()) {
            for (i in index - 1 downTo maxOf(0, index - 5)) {
                val previous = nodes[i]
                if (previous.isEditable) continue
                val candidate = nodeText(previous)
                if (candidate.isNotBlank() && candidate.length <= 70) {
                    pieces.add(candidate)
                    break
                }
            }
        }
        return normalize(pieces.joinToString(" "))
    }

    private fun valueForLabel(label: String, screen: String, payload: JSONObject): String {
        val s = normalize(screen)
        val l = normalize(label)
        val sender = containsPhrase(s, "فرستنده")
        val receiver = containsPhrase(s, "گیرنده")
        val driver = containsPhrase(s, "راننده")
        val cargo = containsPhrase(s, "کالا") || containsPhrase(s, "ثبت کالای جدید")
        val route = containsPhrase(s, "مبدا") || containsPhrase(s, "مقصد") ||
            containsPhrase(s, "بارگیری") || containsPhrase(s, "تخلیه") || containsPhrase(s, "کرایه")

        if (l.contains("نام خانوادگی") || l.contains("نام‌خانوادگی")) {
            if (sender) return payload.optString("SenderLastName")
            if (receiver) return payload.optString("RecieverLastName")
        }
        if (l.contains("کد ملی") || l.contains("کدملی") || l.contains("شناسه ملی")) {
            if (sender) return payload.optString("SenderNationalID")
            if (receiver) return payload.optString("RecieverNationalID")
            if (driver) return payload.optString("DriverNationalCode")
        }
        if (l.contains("موبایل") || l.contains("همراه") || l.contains("تلفن")) {
            if (sender) return payload.optString("SenderMobile")
            if (receiver) return payload.optString("RecieverMobile")
            if (driver) return payload.optString("DriverMobile")
        }
        if (l.contains("نشانی") || l.contains("آدرس")) {
            if (sender) return payload.optString("SenderAddress")
            if (receiver) return payload.optString("RecieverAddress")
        }

        if (l.contains("نام راننده")) return payload.optString("DriverName")

        if (l.contains("نام کالا") || l == "کالا") return payload.optString("GoodName")
        if (l.contains("نوع کالا") || l.contains("گروه کالا") || l.contains("گروه")) return payload.optString("GoodTypeName")
        if (l.contains("بسته")) return payload.optString("PackingTypeName")
        if (l.contains("وزن")) return goodsValue(payload, "WeightKg")
        if (l.contains("ارزش")) return payload.optString("CargoValue")
        if (l.contains("تعداد") || l.contains("مقدار")) return goodsValue(payload, "Value")
        if (l.contains("توضیحات") || l.contains("شرح کالا")) return goodsValue(payload, "Description")

        if (l.contains("پیش کرایه") || l.contains("پیش‌کرایه")) return payload.optString("PreFreightage")
        if (l.contains("کرایه")) return payload.optString("Freightage")
        if (l.contains("تاریخ")) return payload.optString("TransportDate", payload.optString("IssueDate"))
        if (l.contains("ساعت") || l.contains("زمان")) return payload.optString("TransportTime")
        if (l.contains("مبدا") || l.contains("بارگیری") || l.contains("محل بار")) return payload.optString("LoadingPlaceAddress")
        if (l.contains("مقصد") || l.contains("تخلیه") || l.contains("محل تخلیه")) return payload.optString("OffLoadingPlaceAddress")

        if (l == "نام" || l.contains("نام و نام خانوادگی")) {
            if (sender) return payload.optString("SenderName")
            if (receiver) return payload.optString("RecieverName")
            if (driver) return payload.optString("DriverName")
        }
        if (l.contains("نام فرستنده")) return payload.optString("SenderName")
        if (l.contains("نام گیرنده")) return payload.optString("RecieverName")

        if (route && l.contains("شهر")) {
            if (l.contains("مبدا") || l.contains("بارگیری")) return payload.optString("LoadingCityName")
            if (l.contains("مقصد") || l.contains("تخلیه")) return payload.optString("OffLoadingCityName")
        }
        return ""
    }

    private fun goodsValue(payload: JSONObject, key: String): String {
        val goods = payload.optJSONObject("Goods")?.optJSONArray("BOLGoodCnt")
            ?.optJSONObject(0)
        return goods?.optString(key).orEmpty()
    }

    private fun selectVisibleOptions(
        nodes: List<AccessibilityNodeInfo>,
        screen: String,
        payload: JSONObject
    ): String {
        val normalizedScreen = normalize(screen)
        val choices = listOf(
            payload.optString("GoodName"),
            payload.optString("GoodTypeName"),
            payload.optString("PackingTypeName"),
            payload.optString("LoadingCityName"),
            payload.optString("OffLoadingCityName"),
            payload.optString("SenderTypeName"),
            payload.optString("RecieverTypeName")
        ).filter(String::isNotBlank)

        for (choice in choices) {
            if (tryClickValue(nodes, choice)) {
                return "گزینه «" + choice + "» از فهرست انتخاب شد."
            }
        }

        val dropdownLabels = listOf(
            "نوع کالا" to payload.optString("GoodTypeName"),
            "گروه کالا" to payload.optString("GoodTypeName"),
            "بسته بندی" to payload.optString("PackingTypeName"),
            "نوع فرستنده" to payload.optString("SenderTypeName"),
            "نوع گیرنده" to payload.optString("RecieverTypeName"),
            "شهر بارگیری" to payload.optString("LoadingCityName"),
            "شهر تخلیه" to payload.optString("OffLoadingCityName")
        )

        for ((label, value) in dropdownLabels) {
            if (value.isBlank() || containsPhrase(normalizedScreen, value)) continue
            val spinner = nodes.firstOrNull { node ->
                node.isVisibleToUser &&
                    (node.className?.toString()?.contains("Spinner", true) == true ||
                        (node.isClickable && normalize(nodeText(node)).contains(normalize(label))))
            }
            if (spinner != null && performClick(spinner)) {
                return "فهرست «" + label + "» باز شد تا گزینه درست انتخاب شود."
            }
        }
        return ""
    }

    private fun findNextAction(nodes: List<AccessibilityNodeInfo>, screen: String): String {
        val normalized = normalize(screen)
        if (containsPhrase(normalized, "تایید نهایی") ||
            containsPhrase(normalized, "ثبت نهایی") ||
            containsPhrase(normalized, "صدور باربرگ")) return ""

        val candidates = if (containsPhrase(normalized, "کالا")) {
            listOf("ذخیره کالا", "ثبت کالا", "ذخیره", "ادامه", "مرحله بعد", "بعدی")
        } else {
            listOf("مرحله بعد", "ادامه", "بعدی", "ذخیره اطلاعات", "ذخیره")
        }
        for (candidate in candidates) {
            if (nodes.any { normalize(nodeText(it)) == normalize(candidate) && it.isVisibleToUser }) {
                return candidate
            }
        }
        return ""
    }

    private fun isFinalReview(screen: String): Boolean {
        return containsPhrase(screen, "تایید نهایی") ||
            containsPhrase(screen, "تأیید نهایی") ||
            containsPhrase(screen, "ثبت نهایی باربرگ") ||
            containsPhrase(screen, "خلاصه باربرگ") ||
            containsPhrase(screen, "بازبینی باربرگ")
    }

    private fun isLoginScreen(screen: String): Boolean {
        val hasPassword = containsPhrase(screen, "رمز عبور") || containsPhrase(screen, "کلمه عبور")
        val hasLogin = containsPhrase(screen, "ورود") || containsPhrase(screen, "کد ملی")
        return hasPassword && hasLogin && !containsPhrase(screen, "بارنامه حقیقی شهری")
    }

    private fun clickLoginAction(nodes: List<AccessibilityNodeInfo>): Boolean {
        val labels = setOf("ورود", "ورود به سامانه", "ورود کاربران")
        val candidates = nodes.filter { node ->
            node.isVisibleToUser && node.isEnabled &&
                normalize(nodeText(node)).trim() in labels
        }.sortedByDescending { node ->
            (if (node.isClickable) 100 else 0) +
                (if (node.className?.toString()?.contains("Button", true) == true) 80 else 0) +
                (if (normalize(nodeText(node)).trim() == "ورود") 30 else 0)
        }
        for (node in candidates) {
            if (performClick(node)) return true
        }
        return false
    }

    private fun clickAnyText(nodes: List<AccessibilityNodeInfo>, phrases: List<String>): Boolean {
        for (phrase in phrases) {
            val expected = normalize(phrase)
            val candidates = nodes.filter { node ->
                node.isVisibleToUser && node.isEnabled &&
                    normalize(nodeText(node)).contains(expected)
            }.sortedByDescending { node ->
                (if (node.isClickable) 100 else 0) +
                    (if (node.className?.toString()?.contains("Button", true) == true) 20 else 0) +
                    (if (normalize(nodeText(node)) == expected) 10 else 0)
            }
            for (candidate in candidates) {
                if (performClick(candidate)) return true
            }
        }
        return false
    }

    private fun clickContinue(nodes: List<AccessibilityNodeInfo>): Boolean {
        return clickAnyText(
            nodes,
            listOf("ادامه", "ادامه فرایند", "ادامه فرآیند", "مرحله بعد", "بعدی")
        )
    }

    private fun isCargoSelectionListVisible(
        nodes: List<AccessibilityNodeInfo>,
        screen: String
    ): Boolean {
        val listMarkers = listOf("فهرست کالاها", "فهرست کالا ها", "لیست کالاها", "لیست کالا ها")
        if (listMarkers.any { containsPhrase(screen, it) }) return true
        val listContainerMarkers = listOf(
            "listview", "abslistview", "recyclerview", "alertdialog", "popupwindow"
        )
        return nodes.any { node ->
            if (!node.isVisibleToUser) return@any false
            val className = node.className?.toString()?.lowercase().orEmpty()
            listContainerMarkers.any { marker -> className.contains(marker) }
        }
    }

    private fun isPlateSelectionListVisible(nodes: List<AccessibilityNodeInfo>): Boolean {
        val listContainerMarkers = listOf(
            "listview", "abslistview", "recyclerview", "alertdialog", "popupwindow"
        )
        return nodes.any { node ->
            if (!node.isVisibleToUser) return@any false
            val className = node.className?.toString()?.lowercase().orEmpty()
            listContainerMarkers.any { marker -> className.contains(marker) }
        }
    }

    private fun hasVisibleContinue(nodes: List<AccessibilityNodeInfo>): Boolean {
        val labels = listOf("ادامه", "ادامه فرایند", "ادامه فرآیند", "مرحله بعد", "بعدی")
            .map(::normalize)
        return nodes.any { node ->
            node.isVisibleToUser && node.isEnabled &&
                labels.any { label -> normalize(nodeText(node)).trim().contains(label) }
        }
    }

    private fun scrollToBottom(nodes: List<AccessibilityNodeInfo>): Boolean {
        val scrollables = nodes.filter { it.isVisibleToUser && it.isEnabled && it.isScrollable }
            .sortedByDescending {
                val rect = android.graphics.Rect()
                it.getBoundsInScreen(rect)
                rect.width() * rect.height()
            }
        for (node in scrollables) {
            try {
                if (node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true
            } catch (_: Exception) { }
        }
        val root = rootInActiveWindow
        if (root != null) {
            try {
                if (root.isEnabled &&
                    root.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true
            } catch (_: Exception) { }
        }
        return false
    }

    /**
     * Click a dropdown's visible label, not an item from its expanded list.
     * Exact label matching prevents a driver name or a plate option from
     * being mistaken for the dropdown control.
     */
    /**
     * Select the driver tab in the official app. The tab text may be a child
     * of a clickable tab container, or the text node itself may be clickable.
     */
    private fun clickTabLabel(
        nodes: List<AccessibilityNodeInfo>,
        labels: List<String>
    ): Boolean {
        val expected = labels.map(::normalize)
        val matches = nodes.filter { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@filter false
            normalize(nodeText(node)).trim() in expected
        }.sortedByDescending { node ->
            (if (node.isClickable) 100 else 0) +
                (if (node.className?.toString()?.contains("Tab", true) == true) 80 else 0)
        }
        for (match in matches) {
            if (performClick(match)) return true
            var parent = match.parent
            var depth = 0
            while (parent != null && depth < 6) {
                if (parent.isVisibleToUser && parent.isEnabled && parent.isClickable &&
                    performClick(parent)) return true
                parent = parent.parent
                depth++
            }
            if (tapNodeCenter(match)) return true
            val row = match.parent
            if (row != null && tapNodeCenter(row)) return true
        }
        return false
    }

    private fun clickDropdownLabel(
        nodes: List<AccessibilityNodeInfo>,
        labels: List<String>
    ): Boolean {
        val expected = labels.map(::normalize)
        val matches = nodes.filter { node ->
            if (!node.isVisibleToUser || !node.isEnabled) return@filter false
            val label = normalize(nodeText(node)).trim()
            label in expected || expected.any { label.startsWith("$it ") }
        }
        // The text and the down-arrow are often separate children in the same
        // dropdown. Click the nearest clickable container first, then its full
        // visible row so the arrow area is included.
        for (match in matches) {
            var parent = match.parent
            var depth = 0
            while (parent != null && depth < 8) {
                if (parent.isVisibleToUser && parent.isEnabled && parent.isClickable) {
                    if (performClick(parent)) return true
                }
                parent = parent.parent
                depth++
            }
            if (performClick(match)) return true
            parent = match.parent
            if (parent != null && tapNodeCenter(parent)) return true
        }
        return false
    }

    /**
     * The official cargo form can expose two controls named "ثبت کالا".
     * Always target only the uppermost visible occurrence (the one with the
     * dropdown arrow). Never fall through to the lower duplicate.
     */
    /**
     * The official cargo form may expose the upper dropdown as either
     * «ثبت کالاها», «ثبت کالا ها» or «ثبت کالا». Select the uppermost
     * occurrence only; the lower duplicate is the submit button.
     *
     * The requested down-arrow is on the LEFT side of the Persian label.
     * Search visible image/icon nodes inside the same row and to the left
     * of the label; if the icon is not exposed separately, tap the left edge
     * of that exact row. Never use the lower duplicate submit control.
     */
    private fun clickTopmostDropdownLabel(
        nodes: List<AccessibilityNodeInfo>,
        labels: List<String>
    ): Boolean {
        val expected = labels.map(::normalize).toSet()
        val topmost = nodes.filter { node ->
            node.isVisibleToUser && node.isEnabled &&
                normalize(nodeText(node)).trim() in expected
        }.minByOrNull {
            android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.top
        } ?: return false

        val labelRect = android.graphics.Rect().also { topmost.getBoundsInScreen(it) }
        var rowNode: AccessibilityNodeInfo? = null
        var rowRect: android.graphics.Rect? = null
        var row: AccessibilityNodeInfo? = topmost.parent
        var depth = 0
        while (row != null && depth < 8) {
            val bounds = android.graphics.Rect().also { row!!.getBoundsInScreen(it) }
            if (row!!.isVisibleToUser && bounds.width() >= labelRect.width() * 2 &&
                bounds.height() >= labelRect.height() && bounds.height() <= labelRect.height() * 5) {
                rowNode = row
                rowRect = bounds
                break
            }
            row = row!!.parent
            depth++
        }

        val target = rowRect ?: android.graphics.Rect().also {
            it.set(0, labelRect.top, resources.displayMetrics.widthPixels, labelRect.bottom)
        }
        if (target.width() <= 0 || target.height() <= 0) return false

        // The screenshot-confirmed down-arrow is LEFT of the Persian label.
        // Only consider icon nodes on that side and inside the same row.
        val iconHints = listOf("arrow", "chevron", "expand", "dropdown", "drop down",
            "down", "فلش", "بازکردن", "باز کن", "کشویی")
        val iconCandidates = nodes.asSequence()
            .filter { node ->
                if (node === topmost || !node.isVisibleToUser || !node.isEnabled) return@filter false
                val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                if (!target.contains(rect) || rect.centerX() >= labelRect.centerX()) return@filter false
                val className = node.className?.toString()?.lowercase().orEmpty()
                val description = normalize(nodeText(node))
                val iconLike = className.contains("imagebutton") ||
                    className.contains("imageview") ||
                    className.contains("spinner") ||
                    iconHints.any { description.contains(normalize(it)) }
                iconLike && (node.isClickable || className.contains("image"))
            }
            .sortedByDescending {
                android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.centerX()
            }
            .toList()

        // Gesture-tap the icon's own bounds. Do not call performClick here:
        // performClick walks up ancestors and can activate the whole card or
        // another control instead of the small dropdown arrow.
        for (icon in iconCandidates) {
            if (tapNodeCenter(icon)) return true
        }

        // Screenshot layout: the down-arrow sits near the left edge of the
        // full-width row, about one tenth of the row width from its left edge.
        // A proportional coordinate is more stable than a fixed dp offset.
        val x = (target.left.toFloat() + target.width() * 0.105f)
            .coerceAtLeast((target.left + 1).toFloat())
            .coerceAtMost((target.right - 1).toFloat())
        val y = target.exactCenterY()
        android.util.Log.i(
            "BarbargAutoService",
            "CARGO_DROPDOWN label=${nodeText(topmost)} labelBounds=$labelRect " +
                "rowBounds=$target iconCandidates=${iconCandidates.size} tapSide=LEFT"
        )
        if (Build.VERSION.SDK_INT < 24) return false
        return try {
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 100))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Exception) { false }
    }

    /**
     * On the cargo form, the exact text «ثبت کالا» appears twice:
     * the upper dropdown label and the lower submit button. Once the selected
     * goods and CargoValue are ready, activate only the lower occurrence.
     */
    private fun clickBottommostExactText(
        nodes: List<AccessibilityNodeInfo>,
        label: String
    ): Boolean {
        val expected = normalize(label)
        val candidates = nodes.filter { node ->
            node.isVisibleToUser && node.isEnabled &&
                normalize(nodeText(node)).trim() == expected
        }.sortedByDescending { node ->
            android.graphics.Rect().also { rect -> node.getBoundsInScreen(rect) }.centerY()
        }
        for (candidate in candidates) {
            if (performClick(candidate)) return true
            var parent = candidate.parent
            var depth = 0
            while (parent != null && depth < 8) {
                if (parent.isVisibleToUser && parent.isEnabled && parent.isClickable &&
                    performClick(parent)) return true
                parent = parent.parent
                depth++
            }
        }
        return false
    }

    private fun tapNodeCenter(node: AccessibilityNodeInfo): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 24) return false
        return try {
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            if (!node.isVisibleToUser || rect.width() <= 0 || rect.height() <= 0) return false
            val path = Path().apply { moveTo(rect.exactCenterX(), rect.exactCenterY()) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 100))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Exception) { false }
    }

    private fun clickText(nodes: List<AccessibilityNodeInfo>, phrase: String): Boolean {
        val expected = normalize(phrase)
        val node = nodes.firstOrNull {
            it.isVisibleToUser && normalize(nodeText(it)).contains(expected)
        } ?: return false
        return performClick(node)
    }

    private fun tryClickValue(nodes: List<AccessibilityNodeInfo>, value: String): Boolean {
        val expected = normalize(value).filterNot(Char::isWhitespace)
        if (expected.isBlank()) return false
        val node = nodes.firstOrNull { candidate ->
            if (!candidate.isVisibleToUser) return@firstOrNull false
            val text = normalize(nodeText(candidate)).filterNot(Char::isWhitespace)
            text == expected || (expected.length >= 5 && text.contains(expected))
        } ?: return false
        return performClick(node)
    }

    private fun tryClickExactValue(nodes: List<AccessibilityNodeInfo>, value: String): Boolean {
        val expected = normalize(value).filterNot(Char::isWhitespace)
        if (expected.isBlank()) return false
        val node = nodes.firstOrNull { candidate ->
            candidate.isVisibleToUser &&
                normalize(nodeText(candidate)).filterNot(Char::isWhitespace) == expected
        } ?: return false
        return performClick(node)
    }

    private fun performClick(node: AccessibilityNodeInfo): Boolean {
        // Some official-app WebViews expose the HTML button text as a non-clickable
        // accessibility node. Try ACTION_CLICK on the text node and its ancestors first.
        try {
            if (node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        } catch (_: Exception) { }

        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 7) {
            if (current.isEnabled && current.isClickable) {
                try {
                    if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                } catch (_: Exception) { }
            }
            current = current.parent
            depth++
        }

        // Last resort: tap the center of the matched visible control, not a guessed screen coordinate.
        if (android.os.Build.VERSION.SDK_INT < 24) return false
        return try {
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            if (!node.isVisibleToUser || rect.width() <= 0 || rect.height() <= 0) return false
            val x = rect.exactCenterX()
            val y = rect.exactCenterY()
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
                .build()
            dispatchGesture(gesture, null, null)
        } catch (_: Exception) {
            false
        }
    }

    private fun collectNodes(
        node: AccessibilityNodeInfo,
        output: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 24 || output.size > 1200) return
        if (node.isVisibleToUser) output.add(node)
        for (index in 0 until node.childCount) {
            val child = try { node.getChild(index) } catch (_: Exception) { null } ?: continue
            collectNodes(child, output, depth + 1)
        }
    }

    private fun nodeText(node: AccessibilityNodeInfo): String {
        val text = node.text?.toString().orEmpty()
        if (text.isNotBlank()) return text.trim()
        return node.contentDescription?.toString()?.trim().orEmpty()
    }

    private fun containsPhrase(source: String, phrase: String): Boolean {
        val target = normalize(phrase)
        return target.isNotBlank() && normalize(source).contains(target)
    }

    private fun normalize(value: String): String {
        return value
            .replace('ي', 'ی')
            .replace('ك', 'ک')
            .replace('۰', '0').replace('۱', '1').replace('۲', '2')
            .replace('۳', '3').replace('۴', '4').replace('۵', '5')
            .replace('۶', '6').replace('۷', '7').replace('۸', '8')
            .replace('۹', '9')
            .replace('٠', '0').replace('١', '1').replace('٢', '2')
            .replace('٣', '3').replace('٤', '4').replace('٥', '5')
            .replace('٦', '6').replace('٧', '7').replace('٨', '8')
            .replace('٩', '9')
            .replace('\u200c', ' ')
            .replace('\u200e', ' ')
            .replace('\u200f', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
            .lowercase()
    }

    private fun setStatus(message: String, stage: String, screen: String) {
        val editor = prefs.edit()
            .putString("stage", stage)
            .putString("last_screen", screen.take(1800))
            .putLong("status_at", System.currentTimeMillis())
        if (message != lastStatus) {
            lastStatus = message
            editor.putString("status", message)
        }
        editor.apply()
    }
}