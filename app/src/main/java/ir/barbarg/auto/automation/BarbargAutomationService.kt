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
                setStatus(loginFill.message.ifBlank {
                    "کادر کد ملی راننده تکمیل نشد؛ اطلاعات ورود در کادرهای دیگر وارد نمی‌شود."
                }, "waiting_national_code", screen)
                return
            }
            if (!loginFill.passwordReady) {
                setStatus(loginFill.message.ifBlank {
                    "کادر رمز راننده تکمیل نشد؛ ورود متوقف شد."
                }, "waiting_driver_password", screen)
                return
            }
            if (!loginFill.captchaReady) {
                setStatus(loginFill.message.ifBlank {
                    "کادر کپچا تکمیل نشد؛ ورود انجام نشد."
                }, "waiting_captcha", screen)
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

        if (prefs.getInt("workflow_step", 1) == 60 &&
            !prefs.getBoolean("cargo_selected", false) &&
            !containsPhrase(normalizedScreen, "مشخصات کالا") &&
            (containsPhrase(normalizedScreen, "هنوز کالایی ثبت نشده") ||
                containsPhrase(normalizedScreen, "هیچ کالایی ثبت نشده"))) {
            nodes.forEachIndexed { index, node ->
                if (!node.isVisibleToUser || !node.isEnabled || !node.isEditable) return@forEachIndexed
                val label = normalize(fieldLabel(nodes, index, node) + " " +
                    node.contentDescription?.toString().orEmpty())
                if (label.contains(normalize("ارزش کالا")) &&
                    node.text?.toString()?.isNotBlank() == true) {
                    setTextAndVerify(node, "")
                }
            }
        }

        // Cargo entry in the official app is a DETAILS DIALOG, not a ready-made
        // list. The arrow opens «مشخصات کالا»; fill its required controls,
        // select the exact saved package type, tap «افزودن کالا», then wait
        // until the dialog closes and the cargo name is shown on the main page.
        if (prefs.getInt("workflow_step", 1) == 60 &&
            prefs.getBoolean("new_cargo_clicked", false) &&
            !prefs.getBoolean("cargo_selected", false) &&
            (containsPhrase(normalizedScreen, "آیا برای حذف") ||
                containsPhrase(normalizedScreen, "حذف مطمئن هستید"))) {
            // Safety recovery: a cargo-row tap must never confirm deletion.
            // If an older build or an ambiguous accessibility node opened this
            // dialog, cancel it and retry selection using text-only row targets.
            if (clickAnyText(nodes, listOf("انصراف", "لغو"))) {
                prefs.edit()
                    .putBoolean("cargo_option_clicked", false)
                    .remove("selected_cargo")
                    .putString("stage", "cargo_delete_dialog_cancelled")
                    .apply()
                setStatus("پنجره حذف اشتباهی شناسایی شد؛ «انصراف» انتخاب شد. هیچ کالایی حذف نشد و انتخاب بار دوباره انجام می‌شود.",
                    "cargo_delete_dialog_cancelled", screen)
            } else {
                setStatus("پنجره تأیید حذف شناسایی شد، اما دکمه انصراف قابل شناسایی نیست؛ عملیات متوقف است و هیچ گزینه‌ای تأیید نمی‌شود.",
                    "cargo_delete_dialog_blocked", screen)
            }
            return
        }

        if (prefs.getInt("workflow_step", 1) == 60 &&
            prefs.getBoolean("new_cargo_clicked", false) &&
            !prefs.getBoolean("cargo_selected", false)) {

            val cargoName = payload.optString("GoodName").trim()
            val packageName = payload.optString("PackingTypeName").trim()

            // The actual control shown by the official app is a modal titled
            // «فهرست کالاها» (not «مشخصات کالا»). Choose a visible text row,
            // never the adjacent delete icon, then wait for the modal to close.
            val cargoListVisible = containsPhrase(normalizedScreen, "فهرست کالاها") ||
                containsPhrase(normalizedScreen, "فهرست کالا ها") ||
                containsPhrase(normalizedScreen, "لیست کالاها") ||
                containsPhrase(normalizedScreen, "لیست کالا ها")
            if (cargoListVisible) {
                val alreadyTapped = prefs.getBoolean("cargo_option_clicked", false)
                if (!alreadyTapped) {
                    val excluded = listOf(
                        "فهرست کالاها", "فهرست کالا ها", "لیست کالاها", "لیست کالا ها",
                        "ثبت کالا", "ارزش کالا", "حذف", "ادامه", "×"
                    ).map(::normalize)
                    val rows = nodes.filter { node ->
                        if (!node.isVisibleToUser || !node.isEnabled) return@filter false
                        // Only tap a real visible text label. contentDescription-only
                        // icon nodes (especially the adjacent trash/delete icon) are
                        // never valid cargo choices.
                        val rawText = node.text?.toString()?.trim().orEmpty()
                        val label = normalize(rawText).trim()
                        if (rawText.isBlank() || label.isBlank() || label in excluded ||
                            label.contains("حذف") || label.contains("پاک") ||
                            label.contains("زباله") || label.contains("ارزش") ||
                            label.contains("ثبت")) return@filter false
                        if (node.className?.toString()?.contains("TextView", true) != true) {
                            return@filter false
                        }
                        val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                        rect.width() > 0 && rect.height() > 0
                    }.distinctBy { normalize(it.text?.toString().orEmpty()).trim() }
                    val chosen = rows.shuffled().firstOrNull { tapNodeCenter(it) }
                    if (chosen != null) {
                        val chosenName = nodeText(chosen).trim()
                        prefs.edit().putBoolean("cargo_option_clicked", true)
                            .putString("selected_cargo", chosenName)
                            .putString("stage", "cargo_list_option_tapped").apply()
                        setStatus("گزینه «" + chosenName +
                            "» از فهرست کالاها لمس شد؛ تا بسته‌شدن فهرست و تأیید انتخاب، ارزش کالا وارد نمی‌شود.",
                            "cargo_list_option_tapped_waiting_close", screen)
                    } else {
                        setStatus("پنجره «فهرست کالاها» باز است، اما ردیف متنی قابل انتخاب شناسایی نشد؛ هیچ آیکون حذفی لمس نمی‌شود.",
                            "cargo_list_rows_not_found", screen)
                    }
                    return
                }

                setStatus("گزینه کالا لمس شده است؛ پنجره «فهرست کالاها» هنوز باز است، بنابراین انتخاب نهایی تأیید نمی‌شود.",
                    "cargo_list_waiting_close", screen)
                return
            }

            if (prefs.getBoolean("cargo_option_clicked", false) &&
                !prefs.getBoolean("cargo_selected", false)) {
                val selected = prefs.getString("selected_cargo", "").orEmpty()
                if (selected.isNotBlank() && containsPhrase(normalizedScreen, selected)) {
                    prefs.edit().putBoolean("cargo_selected", true)
                        .putInt("workflow_step", 7)
                        .putString("stage", "cargo_added_value_pending").apply()
                    setStatus("فهرست کالاها بسته شد و کالای «" + selected +
                        "» در صفحه اصلی دیده شد؛ انتخاب تأیید شد و اکنون ارزش کالا مجاز است.",
                        "cargo_list_selection_confirmed", screen)
                } else {
                    setStatus("فهرست کالاها بسته شده، اما نمایش کالای انتخاب‌شده تأیید نشد؛ ورود ارزش همچنان قفل است.",
                        "cargo_list_selection_not_confirmed", screen)
                }
                return
            }

            // The dialog title itself is the confirmation signal. Do not mark the
            // dropdown as opened merely because Android accepted a touch gesture.
            val cargoDialogVisible =
                containsPhrase(normalizedScreen, "مشخصات کالا")

            if (cargoDialogVisible && !prefs.getBoolean("cargo_dropdown_opened", false)) {
                prefs.edit()
                    .putBoolean("cargo_dropdown_opened", true)
                    .putInt("cargo_arrow_attempts", 0)
                    .remove("cargo_arrow_last_tap_at")
                    .putString("stage", "cargo_details_dialog_open")
                    .apply()
                setStatus("پنجره «مشخصات کالا» شناسایی شد؛ اکنون تکمیل مشخصات مجاز است.",
                    "cargo_details_dialog_confirmed", screen)
            }

            // Retry only the exact arrow beside the upper «ثبت کالا» title.
            // A successful dispatchGesture is not proof that the popup opened.
            if (!prefs.getBoolean("cargo_dropdown_opened", false)) {
                val now = SystemClock.elapsedRealtime()
                val lastTapAt = prefs.getLong("cargo_arrow_last_tap_at", 0L)
                val attempts = prefs.getInt("cargo_arrow_attempts", 0)
                if (attempts >= 5) {
                    setStatus("پس از ۵ تلاش، پنجره «مشخصات کالا» باز نشد؛ عملیات متوقف شد و هیچ ارزش یا مشخصات دیگری وارد نمی‌شود.",
                        "cargo_arrow_retry_limit_reached", screen)
                    return
                }
                if (now - lastTapAt < 1800L) {
                    setStatus("فلش سمت چپ عنوان بالایی «ثبت کالا» لمس شده یا در صف لمس است؛ منتظر تأیید پنجره «مشخصات کالا» هستم.",
                        "cargo_arrow_waiting_dialog", screen)
                    return
                }
                val dispatched = clickTopmostDropdownLabel(
                    nodes,
                    listOf("ثبت کالاها", "ثبت کالا ها", "ثبت کالا")
                )
                prefs.edit()
                    .putLong("cargo_arrow_last_tap_at", now)
                    .putInt("cargo_arrow_attempts", attempts + 1)
                    .putString("stage", "cargo_details_dialog_opening")
                    .apply()
                if (dispatched) {
                    setStatus("تلاش " + (attempts + 1) +
                        " از ۵: فقط فلشِ سمت چپ عنوان بالایی «ثبت کالا» لمس شد؛ تا شناسایی پنجره «مشخصات کالا» هیچ فیلدی پر نمی‌شود.",
                        "opening_cargo_details_dialog", screen)
                } else {
                    setStatus("تلاش " + (attempts + 1) +
                        " از ۵: محل فلش کنار عنوان بالایی «ثبت کالا» قابل لمس نبود؛ هیچ فیلدی تکمیل نمی‌شود.",
                        "waiting_cargo_details_arrow", screen)
                }
                return
            }

            if (cargoDialogVisible) {
                if (cargoName.isBlank() || packageName.isBlank() ||
                    goodsValue(payload, "WeightKg").isBlank() ||
                    goodsValue(payload, "Value").isBlank()) {
                    setStatus("مشخصات ضروری کالا در اطلاعات ذخیره‌شده کامل نیست: نام، نوع بسته‌بندی، وزن/حجم و تعداد باید مقدار داشته باشند.",
                        "cargo_details_payload_incomplete", screen)
                    return
                }

                if (!prefs.getBoolean("cargo_pack_dropdown_opened", false)) {
                    if (clickDropdownLabel(nodes, listOf("بسته بندی (اجباری)", "بسته بندی", "نوع بسته بندی"))) {
                        prefs.edit().putBoolean("cargo_pack_dropdown_opened", true).apply()
                        setStatus("فهرست نوع بسته‌بندی باز شد؛ فقط گزینه «" + packageName + "» انتخاب می‌شود.",
                            "opening_cargo_pack_list", screen)
                    } else {
                        setStatus("فهرست «بسته‌بندی» در پنجره مشخصات کالا پیدا نشد؛ کالا اضافه نمی‌شود.",
                            "cargo_pack_dropdown_not_found", screen)
                    }
                    return
                }

                if (!prefs.getBoolean("cargo_pack_selected", false)) {
                    val exactPackageOption = nodes.firstOrNull { node ->
                        node.isVisibleToUser && node.isEnabled &&
                            normalize(nodeText(node)).trim() == normalize(packageName)
                    }
                    if (exactPackageOption != null && tapNodeCenter(exactPackageOption)) {
                        prefs.edit().putBoolean("cargo_pack_selected", true).apply()
                        setStatus("نوع بسته‌بندی دقیقاً «" + packageName + "» انتخاب شد؛ در حال تکمیل سایر مشخصات کالا هستم.",
                            "cargo_pack_selected", screen)
                    } else {
                        setStatus("منتظر گزینه دقیق «" + packageName +
                            "» در فهرست بسته‌بندی هستم؛ گزینه دیگری به‌صورت تصادفی انتخاب نمی‌شود.",
                            "waiting_exact_cargo_pack_option", screen)
                    }
                    return
                }

                val fieldResult = fillCargoDetailsDialog(nodes, payload)
                if (fieldResult.isNotBlank()) {
                    setStatus(fieldResult, "filling_cargo_details_dialog", screen)
                    return
                }

                if (!prefs.getBoolean("cargo_add_clicked", false)) {
                    if (clickAnyText(nodes, listOf("افزودن کالا"))) {
                        prefs.edit().putBoolean("cargo_add_clicked", true)
                            .putString("stage", "cargo_add_submitted").apply()
                        setStatus("مشخصات کالا تکمیل شد و «افزودن کالا» انتخاب شد؛ منتظر ثبت واقعی کالا در صفحه اصلی هستم.",
                            "cargo_add_submitted_waiting_confirmation", screen)
                    } else {
                        setStatus("فیلدهای ضروری تکمیل شده‌اند، اما دکمه «افزودن کالا» پیدا نشد؛ مرحله ارزش اجرا نمی‌شود.",
                            "cargo_add_button_not_found", screen)
                    }
                    return
                }

                setStatus("درخواست افزودن کالا ارسال شده، اما پنجره مشخصات هنوز باز است؛ ثبت کالا تأیید نشده است.",
                    "cargo_add_waiting_dialog_close", screen)
                return
            }

            if (prefs.getBoolean("cargo_add_clicked", false)) {
                val emptyCargoMessage =
                    containsPhrase(normalizedScreen, "هنوز کالایی ثبت نشده") ||
                    containsPhrase(normalizedScreen, "هیچ کالایی ثبت نشده")
                if (cargoName.isNotBlank() && containsPhrase(normalizedScreen, cargoName) &&
                    !emptyCargoMessage) {
                    prefs.edit()
                        .putBoolean("cargo_selected", true)
                        .putString("selected_cargo", cargoName)
                        .putInt("workflow_step", 7)
                        .putString("stage", "cargo_added_value_pending")
                        .apply()
                    setStatus("کالای «" + cargoName +
                        "» به صفحه اصلی اضافه شد و نمایش آن تأیید شد؛ اکنون مرحله ارزش کالا فعال می‌شود.",
                        "cargo_added_confirmed", screen)
                } else {
                    setStatus("پنجره مشخصات بسته شده، اما نمایش کالای «" + cargoName +
                        "» در فهرست تأیید نشد؛ ورود ارزش همچنان متوقف است.",
                        "cargo_add_not_confirmed", screen)
                }
                return
            }

            setStatus("آیکون لمس شده، اما پنجره «مشخصات کالا» هنوز شناسایی نشده است؛ تا شناسایی پنجره، هیچ مقدار دیگری وارد نمی‌شود.",
                "waiting_cargo_details_dialog", screen)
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
                .putInt("cargo_arrow_attempts", 0)
                .remove("cargo_arrow_last_tap_at")
                .putBoolean("cargo_option_clicked", false)
                .putBoolean("cargo_pack_dropdown_opened", false)
                .putBoolean("cargo_pack_selected", false)
                .putBoolean("cargo_add_clicked", false)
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

        // HARD GATE: never inspect or fill the cargo value field until the
        // details dialog has been submitted and the added cargo is visible
        // on the main form. This also blocks stale step-7 sessions.
        if (activeStep == 60) {
            val selectedCargo = prefs.getString("selected_cargo", "").orEmpty()
            val cargoConfirmed = prefs.getBoolean("new_cargo_clicked", false) &&
                prefs.getBoolean("cargo_dropdown_opened", false) &&
                prefs.getBoolean("cargo_pack_selected", false) &&
                prefs.getBoolean("cargo_add_clicked", false) &&
                prefs.getBoolean("cargo_selected", false) &&
                selectedCargo.isNotBlank() &&
                containsPhrase(normalizedScreen, selectedCargo) &&
                !isCargoSelectionListVisible(nodes, normalizedScreen)
            if (!cargoConfirmed) {
                setStatus(
                    "ورود ارزش کالا قفل است؛ ابتدا باید بسته‌شدن پنجره و نمایش کالای اضافه‌شده تأیید شود.",
                    "cargo_value_blocked_until_selection",
                    screen
                )
                return
            }
        }

        // Step 7 is the mandatory cargo-value field on the main cargo page.
        // Handle it explicitly instead of the generic field mapper: after a
        // confirmed cargo selection, locate only the editable control whose
        // semantic label identifies the approximate cargo value, write the
        // saved CargoValue, read it back, and only then press Continue.
        if (activeStep == 7) {
            val cargoValue = payload.optString("CargoValue").trim()
            if (cargoValue.isBlank()) {
                setStatus(
                    "ارزش کالا در اطلاعات ذخیره‌شده خالی است؛ تا دریافت مقدار معتبر، ادامه انجام نمی‌شود.",
                    "cargo_value_payload_missing",
                    screen
                )
                return
            }

            val valueField = nodes.withIndex().firstOrNull { (index, node) ->
                if (!node.isVisibleToUser || !node.isEnabled || !node.isEditable) {
                    return@firstOrNull false
                }
                val hint = if (Build.VERSION.SDK_INT >= 26) {
                    try { node.hintText?.toString().orEmpty() } catch (_: Exception) { "" }
                } else ""
                val semanticLabel = normalize(
                    hint + " " + node.contentDescription?.toString().orEmpty() + " " +
                        fieldLabel(nodes, index, node)
                )
                semanticLabel.contains(normalize("ارزش تقریبی کالا")) ||
                    semanticLabel.contains(normalize("ارزش کالا"))
            }?.value

            if (valueField == null) {
                setStatus(
                    "کادر «ارزش تقریبی کالا» در صفحه فعلی شناسایی نشد؛ هیچ کادر دیگری پر و دکمه‌ای لمس نمی‌شود.",
                    "cargo_value_field_not_found",
                    screen
                )
                return
            }

            if (!setTextAndVerify(valueField, cargoValue)) {
                setStatus(
                    "مقدار ارزش کالا وارد شدنی بود اما بازخوانی آن تأیید نشد؛ دکمه ادامه زده نمی‌شود.",
                    "cargo_value_write_not_verified",
                    screen
                )
                return
            }

            if (clickContinue(nodes)) {
                prefs.edit().putInt("workflow_step", 8)
                    .putString("stage", "origin_information").apply()
                setStatus(
                    "ارزش کالا در کادر مربوط وارد و بازخوانی آن تأیید شد؛ دکمه «ادامه» انتخاب شد.",
                    "cargo_value_saved_continue_clicked",
                    screen
                )
                return
            }

            if (scrollToBottom(nodes)) {
                setStatus(
                    "ارزش کالا با موفقیت وارد و تأیید شد؛ صفحه برای نمایان‌شدن دکمه «ادامه» پیمایش شد.",
                    "cargo_value_verified_scrolling_continue",
                    screen
                )
            } else {
                setStatus(
                    "ارزش کالا با موفقیت وارد و تأیید شد، اما دکمه «ادامه» هنوز پیدا نشد؛ مرحله متوقف و دوباره بررسی می‌شود.",
                    "cargo_value_verified_waiting_continue",
                    screen
                )
            }
            return
        }

        // After the cargo page, dismiss the two optional prompts in order.
        // A prompt counts only after its button disappears from a fresh screen.
        if (activeStep == 8) {
            val dismissedCount = prefs.getInt("post_cargo_no_thanks_count", 0)
            val waitingForPromptToClose = prefs.getBoolean("post_cargo_no_thanks_waiting", false)
            val noThanksVisible = nodes.any { node ->
                node.isVisibleToUser && node.isEnabled &&
                    normalize(nodeText(node)).trim() == normalize("نه متشکرم")
            }
            if (dismissedCount < 2 && waitingForPromptToClose) {
                if (noThanksVisible) {
                    setStatus("گزینه «نه متشکرم» انتخاب شد؛ منتظر بسته‌شدن همین صفحه هستم تا مرحله بعد اشتباهی اجرا نشود.",
                        "post_cargo_waiting_prompt_close", screen)
                } else {
                    prefs.edit().putInt("post_cargo_no_thanks_count", dismissedCount + 1)
                        .putBoolean("post_cargo_no_thanks_waiting", false).apply()
                    setStatus("صفحه اختیاری بسته شد؛ مرحله «نه متشکرم» " + (dismissedCount + 1) +
                        " تأیید شد. منتظر صفحه بعد هستم.", "post_cargo_prompt_closed", screen)
                }
                return
            }
            if (dismissedCount < 2) {
                if (noThanksVisible && clickAnyText(nodes, listOf("نه متشکرم"))) {
                    prefs.edit().putBoolean("post_cargo_no_thanks_waiting", true).apply()
                    setStatus("گزینه «نه متشکرم» شماره " + (dismissedCount + 1) +
                        " انتخاب شد؛ منتظر تغییر صفحه هستم.", "post_cargo_no_thanks_clicked", screen)
                    return
                }

                // Optional prompts are not guaranteed to appear in every official-app
                // session/version. Never deadlock the route flow merely because this
                // optional button is absent. If the route picker is already visible,
                // continue directly to recent-address selection; otherwise let the
                // dedicated address-screen detector below report what is missing.
                if (routeMarkersForAddress(nodes, normalizedScreen, true)) {
                    prefs.edit().putInt("post_cargo_no_thanks_count", 2)
                        .putBoolean("post_cargo_no_thanks_waiting", false).apply()
                    setStatus("صفحه انتخاب آدرس مبدأ شناسایی شد؛ گزینه‌های اختیاری در این نشست نمایش داده نشدند و انتخاب آدرس‌های اخیر آغاز می‌شود.",
                        "optional_prompts_skipped_route_picker_detected", screen)
                }
            }
        }

        // Address selection uses the saved/recent place row on the map picker.
        // Do not type into a generic field: tap the intended recent address,
        // wait for the map preview, then press the matching origin/destination
        // confirmation button.
        if (activeStep == 8 || activeStep == 9) {
            val isOrigin = activeStep == 8
            val routeCaption = if (isOrigin) "مبدأ" else "مقصد"
            val selectionKey = if (isOrigin) "origin_recent_address_selected" else "destination_recent_address_selected"
            val selected = prefs.getBoolean(selectionKey, false)

            if (routeMarkersForAddress(nodes, normalizedScreen, isOrigin).not()) {
                setStatus("منتظر صفحه انتخاب آدرس " + routeCaption +
                    " هستم؛ تا شناسایی نقشه و محل درست، اقدامی انجام نمی‌شود.",
                    if (isOrigin) "waiting_origin_address_screen" else "waiting_destination_address_screen",
                    screen)
                return
            }

            if (!selected) {
                // Select from the official app's own recent-address list. No address is
                // hardcoded: wait for the recent-list heading, then choose its first
                // visible, enabled address row (not a generic button or map control).
                val recentHeadingIndex = nodes.indexOfFirst { node ->
                    node.isVisibleToUser && isRecentAddressHeading(nodeText(node))
                }
                val suggestion = if (recentHeadingIndex >= 0) {
                    nodes.drop(recentHeadingIndex + 1).firstOrNull { node ->
                        isRecentAddressRow(node)
                    }
                } else null
                if (suggestion == null || !performClick(suggestion)) {
                    setStatus("فهرست آدرس‌های اخیر اپ اصلی برای " + routeCaption +
                        " هنوز شناسایی نشده؛ تا نمایش خود فهرست هیچ آدرسی انتخاب نمی‌شود.",
                        if (isOrigin) "origin_recent_list_not_found" else "destination_recent_list_not_found",
                        screen)
                    return
                }
                val chosenAddress = nodeText(suggestion).take(100)
                prefs.edit().putBoolean(selectionKey, true)
                    .putString(if (isOrigin) "origin_recent_address_text" else "destination_recent_address_text", chosenAddress)
                    .apply()
                setStatus("اولین آدرس نمایش‌داده‌شده در فهرست آدرس‌های اخیر اپ اصلی برای " +
                    routeCaption + " انتخاب شد؛ منتظر نمایش نقشه و دکمه تأیید همان مرحله هستم.",
                    if (isOrigin) "origin_recent_address_selected" else "destination_recent_address_selected",
                    screen)
                return
            }

            val confirmLabels = if (isOrigin) {
                listOf("تأیید مبدأ", "تایید مبدأ", "تأیید مبدا", "تایید مبدا")
            } else {
                listOf("تأیید مقصد", "تایید مقصد")
            }
            // The map screen may expose the button label with punctuation,
            // a prefix/suffix, or extra accessibility text (for example a colon).
            // Exact equality can therefore hide a visibly rendered confirmation
            // button and leave the workflow stuck on the map preview.
            val normalizedConfirmLabels = confirmLabels.map(::normalize)
            val confirmVisible = nodes.any { node ->
                if (!node.isVisibleToUser || !node.isEnabled) return@any false
                val label = normalize(nodeText(node)).trim()
                normalizedConfirmLabels.any { expected ->
                    label == expected || label.contains(expected)
                }
            }
            if (!confirmVisible || !clickAnyText(nodes, confirmLabels)) {
                setStatus("آدرس " + routeCaption + " انتخاب شده است؛ منتظر دکمه اختصاصی «" +
                    (if (isOrigin) "تأیید مبدأ" else "تأیید مقصد") + "» هستم.",
                    if (isOrigin) "origin_waiting_confirm_button" else "destination_waiting_confirm_button",
                    screen)
                return
            }

            prefs.edit().putBoolean(selectionKey, false)
                .putInt("workflow_step", activeStep + 1)
                .putString("stage", if (isOrigin) "destination_information" else "route_continue_pending")
                .apply()
            setStatus("آدرس پیش‌فرض " + routeCaption + " انتخاب و دکمه تأیید همان مرحله زده شد؛ منتظر صفحه بعد هستم.",
                if (isOrigin) "origin_address_confirmed" else "destination_address_confirmed",
                screen)
            return
        }

        // The destination confirmation is followed by a separate Continue action.
        if (activeStep == 10) {
            if (hasVisibleContinue(nodes) && clickContinue(nodes)) {
                prefs.edit().putInt("workflow_step", 11)
                    .putString("stage", "route_information_completed").apply()
                setStatus("پس از تأیید مقصد، دکمه «ادامه» انتخاب شد؛ مراحل آدرس کامل شدند.",
                    "route_continue_clicked", screen)
            } else {
                setStatus("مقصد تأیید شده است؛ منتظر نمایان‌شدن دکمه «ادامه» هستم.",
                    "route_waiting_continue", screen)
            }
            return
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

    private fun isRecentAddressHeading(value: String): Boolean {
        val label = normalize(value)
        return label.contains(normalize("آدرس های اخیر")) ||
            label.contains(normalize("آدرس‌های اخیر")) ||
            label.contains(normalize("مکان های اخیر")) ||
            label.contains(normalize("مکان‌های اخیر")) ||
            label.contains(normalize("آخرین آدرس ها")) ||
            label.contains(normalize("آخرین آدرس‌ها"))
    }

    private fun isRecentAddressRow(node: AccessibilityNodeInfo): Boolean {
        if (!node.isVisibleToUser || !node.isEnabled) return false
        val value = nodeText(node).trim()
        val label = normalize(value)
        if (value.length < 8 || label.isBlank()) return false
        if (isRecentAddressHeading(value)) return false
        val excluded = listOf(
            "تأیید", "تایید", "مبدأ", "مبدا", "مقصد", "ادامه",
            "بازگشت", "جستجو", "موقعیت فعلی", "انتخاب روی نقشه"
        ).map(::normalize)
        if (excluded.any { label == it || label.startsWith("$it ") }) return false
        val looksLikeAddress = value.contains('،') || value.contains(',') ||
            value.contains('-') || label.contains(normalize("خیابان")) ||
            label.contains(normalize("جاده")) || label.contains(normalize("بلوار")) ||
            label.contains(normalize("استان")) || label.contains(normalize("شهرستان"))
        if (!looksLikeAddress) return false
        // Avoid tapping a parent container that merely wraps several address rows.
        return node.childCount == 0 || node.isClickable
    }

    private fun routeMarkersForAddress(
        nodes: List<AccessibilityNodeInfo>,
        normalizedScreen: String,
        isOrigin: Boolean
    ): Boolean {
        val markers = if (isOrigin) listOf("مبدأ", "مبدا", "بارگیری", "محل بار")
            else listOf("مقصد", "تخلیه", "محل تخلیه")
        return markers.any { containsPhrase(normalizedScreen, it) } ||
            containsPhrase(normalizedScreen, "محل بارگیری") ||
            containsPhrase(normalizedScreen, "محل تخلیه") ||
            nodes.any { node ->
                node.isVisibleToUser && node.isEditable &&
                    normalize(nodeText(node) + " " + node.contentDescription?.toString().orEmpty())
                        .let { label -> markers.any { marker -> label.contains(normalize(marker)) } }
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

    /**
     * Fill the four editable controls shown by the official «مشخصات کالا» dialog.
     * The package selector is handled separately because it is a native dropdown.
     * The payload keys are the same fields saved in the dashboard.
     */
    private fun fillCargoDetailsDialog(
        nodes: List<AccessibilityNodeInfo>,
        payload: JSONObject
    ): String {
        val goodsName = payload.optString("GoodName").trim()
        val weight = goodsValue(payload, "WeightKg").trim()
        val quantity = goodsValue(payload, "Value").trim()
        val description = goodsValue(payload, "Description").trim()

        val indexedFields = nodes.withIndex().filter { (_, node) ->
            node.isVisibleToUser && node.isEnabled && node.isEditable
        }
        fun semanticLabel(index: Int, node: AccessibilityNodeInfo): String {
            val hint = if (Build.VERSION.SDK_INT >= 26) {
                try { node.hintText?.toString().orEmpty() } catch (_: Exception) { "" }
            } else ""
            return normalize(
                hint + " " + node.contentDescription?.toString().orEmpty() + " " +
                    fieldLabel(nodes, index, node)
            )
        }

        val eligible = indexedFields.filter { (index, node) ->
            val label = semanticLabel(index, node)
            if (label.contains(normalize("ارزش کالا"))) return@filter false
            val rect = android.graphics.Rect().also { node.getBoundsInScreen(it) }
            rect.width() > 0 && rect.height() > 0
        }
        fun findField(predicate: (String) -> Boolean): AccessibilityNodeInfo? =
            eligible.firstOrNull { (index, node) -> predicate(semanticLabel(index, node)) }?.value

        val nameField = findField { it.contains(normalize("نام کالا")) } ?: eligible.getOrNull(0)?.value
        val weightField = findField { it.contains(normalize("وزن")) || it.contains(normalize("حجم")) }
            ?: eligible.getOrNull(1)?.value
        val countField = findField { it.contains(normalize("تعداد")) || it.contains(normalize("مقدار")) }
            ?: eligible.getOrNull(2)?.value
        val descriptionField = findField { it.contains(normalize("توضیحات")) || it.contains(normalize("شرح")) }

        if (nameField == null || weightField == null || countField == null) {
            return "کادرهای نام کالا، وزن/حجم و تعداد در پنجره مشخصات شناسایی نشدند؛ هیچ دکمه‌ای زده نمی‌شود."
        }
        if (!setTextAndVerify(nameField, goodsName) ||
            !setTextAndVerify(weightField, weight) ||
            !setTextAndVerify(countField, quantity)) {
            return "حداقل یکی از کادرهای ضروری کالا مقدار را نپذیرفت؛ ثبت کالا متوقف شد."
        }
        if (description.isNotBlank() && descriptionField != null) {
            setTextAndVerify(descriptionField, description)
        }
        return ""
    }

    private fun setTextAndVerify(node: AccessibilityNodeInfo, value: String): Boolean {
        try {
            if (normalize(node.text?.toString().orEmpty()) == normalize(value)) return true
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    value
                )
            }
            val applied = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!applied) return false
            try { node.refresh() } catch (_: Exception) { }
            val actual = node.text?.toString().orEmpty()
            return normalize(actual) == normalize(value)
        } catch (_: Exception) {
            return false
        }
    }

    private fun markCargoEntryOpened(screen: String, reason: String) {
        prefs.edit()
            .putBoolean("new_cargo_clicked", true)
            .putBoolean("cargo_tab_clicked", false)
            .putBoolean("cargo_dropdown_opened", false)
            .putInt("cargo_arrow_attempts", 0)
            .remove("cargo_arrow_last_tap_at")
            .putBoolean("cargo_option_clicked", false)
            .putBoolean("cargo_pack_dropdown_opened", false)
            .putBoolean("cargo_pack_selected", false)
            .putBoolean("cargo_add_clicked", false)
            .putBoolean("cargo_selected", false)
            .remove("selected_cargo")
            .putInt("workflow_step", 60)
            .putString("stage", "new_cargo")
            .apply()
        setStatus(reason + "؛ حالا پنجره مشخصات کالا باز می‌شود.",
            "new_cargo", screen)
    }

    private data class LoginFillResult(
        val usernameReady: Boolean,
        val passwordReady: Boolean,
        val captchaReady: Boolean,
        val message: String = ""
    )

    private fun digitsOnlyNationalCode(value: String): String = value
        .replace('۰', '0').replace('۱', '1').replace('۲', '2')
        .replace('۳', '3').replace('۴', '4').replace('۵', '5')
        .replace('۶', '6').replace('۷', '7').replace('۸', '8')
        .replace('۹', '9')
        .replace('٠', '0').replace('١', '1').replace('٢', '2')
        .replace('٣', '3').replace('٤', '4').replace('٥', '5')
        .replace('٦', '6').replace('٧', '7').replace('٨', '8')
        .replace('٩', '9')
        .filter { it in '0'..'9' }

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
        val nationalCode = listOf(
            credentials.getString("driver_national_code", "").orEmpty(),
            prefs.getString("driver_national_code", "").orEmpty()
        ).asSequence()
            .map(::digitsOnlyNationalCode)
            .firstOrNull { it.length == 10 }
            .orEmpty()
        val password = readSavedDriverPassword()

        // Prefer semantic labels/hints for the national-code and password fields.
        // Fall back to the official visual order only when the app exposes no labels.
        val fields = nodes.filter { it.isVisibleToUser && it.isEnabled && it.isEditable }
            .sortedWith(
                compareBy<AccessibilityNodeInfo> {
                    android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.top
                }.thenBy {
                    android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.left
                }
            )

        if (nationalCode.length != 10) {
            return LoginFillResult(
                false, false, false,
                "کد ملی راننده انتخاب‌شده در نشست ورود پیدا نشد یا ۱۰ رقم نیست؛ کد ملی راننده را در داشبورد بررسی کنید."
            )
        }
        if (fields.size < 3) {
            return LoginFillResult(
                false, false, false,
                "سه کادر جداگانه کد ملی، رمز و کپچا در اپ رسمی شناسایی نشدند (کادرهای قابل ویرایش: ${fields.size})؛ ورود تا شناسایی دقیق متوقف شد."
            )
        }

        fun fieldMetadata(node: AccessibilityNodeInfo): String {
            val parts = mutableListOf<String>()
            fun addMetadata(item: AccessibilityNodeInfo?) {
                if (item == null) return
                try { item.text?.toString()?.takeIf { it.isNotBlank() }?.let(parts::add) } catch (_: Exception) { }
                try { item.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let(parts::add) } catch (_: Exception) { }
                try { item.viewIdResourceName?.takeIf { it.isNotBlank() }?.let(parts::add) } catch (_: Exception) { }
                if (Build.VERSION.SDK_INT >= 26) {
                    try { item.hintText?.toString()?.takeIf { it.isNotBlank() }?.let(parts::add) } catch (_: Exception) { }
                }
            }

            addMetadata(node)
            var parent = try { node.parent } catch (_: Exception) { null }
            var depth = 0
            while (parent != null && depth < 2) {
                addMetadata(parent)
                // Nearby labels are often exposed as siblings of the EditText.
                // Keep this bounded so unrelated page text is not used as a label.
                if (parent.childCount in 1..14) {
                    for (index in 0 until parent.childCount) {
                        val sibling = try { parent.getChild(index) } catch (_: Exception) { null }
                        if (sibling != null && sibling !== node && !sibling.isEditable) {
                            addMetadata(sibling)
                        }
                    }
                }
                parent = try { parent.parent } catch (_: Exception) { null }
                depth++
            }
            return normalize(parts.joinToString(" "))
        }

        fun isNationalCodeField(node: AccessibilityNodeInfo): Boolean {
            val label = fieldMetadata(node)
            return listOf(
                "کد ملی", "کدملی", "شماره ملی", "national code",
                "national_code", "nationalcode", "national id", "national_id"
            ).any { label.contains(normalize(it)) }
        }

        fun isPasswordField(node: AccessibilityNodeInfo): Boolean {
            val label = fieldMetadata(node)
            if (listOf("رمز", "کلمه عبور", "password", "passcode").any { label.contains(normalize(it)) }) {
                return true
            }
            val variation = node.inputType and android.text.InputType.TYPE_MASK_VARIATION
            return variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }

        val nationalMatches = fields.filter(::isNationalCodeField)
        val nationalField = when {
            nationalMatches.size == 1 -> nationalMatches.first()
            nationalMatches.isEmpty() && fields.size == 3 -> fields.first()
            else -> return LoginFillResult(
                false, false, false,
                "کادر کد ملی به‌صورت یکتا شناسایی نشد؛ برای جلوگیری از جابه‌جایی اطلاعات، ورود متوقف شد."
            )
        }
        val remainingFields = fields.filterNot { it === nationalField }
        val passwordMatches = remainingFields.filter(::isPasswordField)
        val passwordField = when {
            passwordMatches.size == 1 -> passwordMatches.first()
            passwordMatches.isEmpty() && fields.size == 3 -> remainingFields.firstOrNull()
            else -> null
        }
        val captchaMatches = remainingFields.filter { candidate ->
            if (candidate === passwordField) return@filter false
            val label = fieldMetadata(candidate)
            listOf(
                "کپچا", "captcha", "security code", "verification code",
                "عبارت امنیتی", "حاصل جمع", "حاصل‌جمع"
            ).any { label.contains(normalize(it)) }
        }
        val captchaField = when {
            captchaMatches.size == 1 -> captchaMatches.first()
            captchaMatches.isEmpty() && fields.size == 3 ->
                remainingFields.firstOrNull { it !== passwordField }
            else -> null
        }

        if (passwordField == null || captchaField == null || passwordField === captchaField) {
            return LoginFillResult(
                false, false, false,
                "کادرهای کد ملی، رمز و کپچا به‌صورت یکتا قابل تفکیک نیستند؛ ورود متوقف شد تا اطلاعات در فیلد اشتباه نوشته نشود."
            )
        }

        fun findFreshEquivalent(previous: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val root = rootInActiveWindow ?: return null
            val latest = mutableListOf<AccessibilityNodeInfo>()
            collectNodes(root, latest, 0)
            val editable = latest.filter { it.isVisibleToUser && it.isEnabled && it.isEditable }
            val oldId = try { previous.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
            if (oldId.isNotBlank()) {
                editable.firstOrNull {
                    try { it.viewIdResourceName == oldId } catch (_: Exception) { false }
                }?.let { return it }
            }

            val oldRect = android.graphics.Rect()
            try { previous.getBoundsInScreen(oldRect) } catch (_: Exception) { return null }
            if (oldRect.width() <= 0 || oldRect.height() <= 0) return null
            return editable.minByOrNull { candidate ->
                val rect = android.graphics.Rect()
                candidate.getBoundsInScreen(rect)
                kotlin.math.abs(rect.centerX() - oldRect.centerX()) +
                    kotlin.math.abs(rect.centerY() - oldRect.centerY())
            }
        }

        fun setField(node: AccessibilityNodeInfo, value: String, verifyVisibleText: Boolean): Boolean {
            val expectedDigits = digitsOnlyNationalCode(value)
            fun matches(candidate: AccessibilityNodeInfo): Boolean =
                digitsOnlyNationalCode(candidate.text?.toString().orEmpty()) == expectedDigits

            try { node.refresh() } catch (_: Exception) { }
            if (verifyVisibleText && matches(node)) return true

            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    value
                )
            }

            var target = node
            var applied = false
            try {
                if (!target.isFocused) target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                applied = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

                // Some versions of the official app expose an editable WebView node
                // before it is actually focused. Click/focus once and retry that same field.
                if (!applied) {
                    try { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Exception) { }
                    try { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Exception) { }
                    applied = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                }
            } catch (_: Exception) {
                applied = false
            }

            if (!applied) {
                target = findFreshEquivalent(node) ?: return false
                try { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Exception) { }
                applied = try { target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) } catch (_: Exception) { false }
            }
            if (!applied) return false
            if (!verifyVisibleText) return true

            try { target.refresh() } catch (_: Exception) { }
            if (matches(target)) return true

            // Re-read the active accessibility tree; the original node may be stale
            // after ACTION_SET_TEXT even though the official app accepted the input.
            val fresh = findFreshEquivalent(target) ?: return false
            try { fresh.refresh() } catch (_: Exception) { }
            return matches(fresh)
        }

        val nationalCodeReady = setField(nationalField, nationalCode, true)
        if (!nationalCodeReady) {
            return LoginFillResult(
                false, false, false,
                "کادر کد ملی در اپ رسمی شناسایی شد اما مقدار واردشده در صفحه تأیید نشد؛ رمز در کادرهای دیگر وارد نشد."
            )
        }

        if (password.isBlank()) {
            return LoginFillResult(
                true, false, false,
                "رمز مشترک راننده در حافظه امن برنامه پیدا نشد؛ رمز را یک‌بار در بخش اطلاعات راننده ذخیره کنید."
            )
        }
        val passwordReady = setField(passwordField, password, false)
        if (!passwordReady) {
            return LoginFillResult(
                true, false, false,
                "کادر رمز راننده فرمان ورود را نپذیرفت؛ کپچا و دکمه ورود اجرا نشدند."
            )
        }

        // CAPTCHA remains a human verification step. Never calculate or insert
        // its answer; resume only after the user enters it in the official app.
        val captchaEnteredByUser = captchaField.text?.toString()?.isNotBlank() == true
        if (!captchaEnteredByUser) {
            return LoginFillResult(
                true, true, false,
                "کپچای سامانه باید توسط شما در کادر سوم اپ رسمی وارد شود؛ پس از ورود آن، ادامه فرایند انجام می‌شود."
            )
        }
        return LoginFillResult(true, true, true)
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
        // Use only the upper caption. The lower duplicate belongs to the submit
        // action and must never be used to locate the dropdown arrow.
        val topmost = nodes.filter { node ->
            node.isVisibleToUser && node.isEnabled &&
                normalize(nodeText(node)).trim() in expected
        }.minByOrNull {
            android.graphics.Rect().also { rect -> it.getBoundsInScreen(rect) }.top
        } ?: return false

        val labelRect = android.graphics.Rect().also { topmost.getBoundsInScreen(it) }
        val screenWidth = resources.displayMetrics.widthPixels
        if (labelRect.width() <= 0 || labelRect.height() <= 0 || screenWidth <= 0) return false

        // Fixed target calibrated against the user's screenshot (789px wide):
        // the center of the black-outlined down-arrow is at x ~= 111px,
        // i.e. 14.1% of screen width. Align it with the label's vertical center.
        // Never inspect or click other ImageViews/parents; there are unrelated
        // icons in this form and those heuristics caused the repeated mis-taps.
        val x = (screenWidth * 0.141f).coerceIn(1f, (screenWidth - 1).toFloat())
        val y = labelRect.exactCenterY() + (3f * resources.displayMetrics.density)

        android.util.Log.i(
            "BarbargAutoService",
            "CARGO_DROPDOWN_FIXED label=${nodeText(topmost)} labelBounds=$labelRect " +
                "tapX=${x.toInt()} tapY=${y.toInt()} screenWidth=$screenWidth"
        )
        if (Build.VERSION.SDK_INT < 24) return false
        return try {
            // A short one-pixel stroke is treated as a tap by Android's
            // gesture dispatcher and avoids creating a zero-length path.
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x + 1f, y + 1f)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 120))
                .build()
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        android.util.Log.i(
                            "BarbargAutoService",
                            "CARGO_ARROW_GESTURE_COMPLETED x=${x.toInt()} y=${y.toInt()}"
                        )
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        android.util.Log.w(
                            "BarbargAutoService",
                            "CARGO_ARROW_GESTURE_CANCELLED x=${x.toInt()} y=${y.toInt()}"
                        )
                    }
                },
                handler
            )
        } catch (_: Exception) {
            false
        }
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