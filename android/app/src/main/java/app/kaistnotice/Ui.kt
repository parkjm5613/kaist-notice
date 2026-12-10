package app.kaistnotice

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.animation.ValueAnimator
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.animation.PathInterpolator
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.EditText

/** 네이티브 화면 공통 스타일 (web/app.html 과 같은 색) */
object Ui {
    /** 앱 테마 설정(라이트/다크)이 우선, '자동'이면 폰 설정을 따름 */
    fun isDark(ctx: Context): Boolean = when (Store.themeMode(ctx)) {
        "dark" -> true
        "light" -> false
        else -> (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    /** 테마 저장. 색은 각 화면이 isDark()로 직접 칠함 (시작 화면 0.5초만 폰 설정을 따름) */
    fun applyTheme(ctx: Context, mode: String) = Store.setThemeMode(ctx, mode)

    // ---- 설정·로그인 화면이 아래에서 떠오르고 내려가며 닫히는 전환 ----
    fun sheetTransitions(a: Activity) {
        if (Build.VERSION.SDK_INT >= 34) {
            a.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, R.anim.sheet_in, R.anim.hold)
            a.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, R.anim.hold, R.anim.sheet_out)
        }
    }
    // ---- 포털 원문 화면: 오른쪽에서 밀려 들어오고, 뒤 화면은 살짝만 밀림 ----
    fun pageTransitions(a: Activity) {
        if (Build.VERSION.SDK_INT >= 34) {
            a.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, R.anim.page_in, R.anim.page_behind)
            a.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, R.anim.page_back, R.anim.page_out)
        }
    }
    @Suppress("DEPRECATION")
    fun pageOpenedLegacy(caller: Activity) { if (Build.VERSION.SDK_INT < 34) caller.overridePendingTransition(R.anim.page_in, R.anim.page_behind) }
    @Suppress("DEPRECATION")
    fun pageClosedLegacy(a: Activity) { if (Build.VERSION.SDK_INT < 34) a.overridePendingTransition(R.anim.page_back, R.anim.page_out) }

    @Suppress("DEPRECATION")
    fun sheetOpenedLegacy(caller: Activity) { if (Build.VERSION.SDK_INT < 34) caller.overridePendingTransition(R.anim.sheet_in, R.anim.hold) }
    @Suppress("DEPRECATION")
    fun sheetClosedLegacy(a: Activity) { if (Build.VERSION.SDK_INT < 34) a.overridePendingTransition(R.anim.hold, R.anim.sheet_out) }

    fun bg(ctx: Context) = if (isDark(ctx)) 0xFF0B0B0D.toInt() else 0xFFF4F4F5.toInt()
    fun card(ctx: Context) = if (isDark(ctx)) 0xFF17171A.toInt() else 0xFFFFFFFF.toInt()
    fun soft(ctx: Context) = if (isDark(ctx)) 0xFF202024.toInt() else 0xFFF1F1F3.toInt()
    fun ink(ctx: Context) = if (isDark(ctx)) 0xFFF4F4F5.toInt() else 0xFF18181B.toInt()
    fun sub(ctx: Context) = if (isDark(ctx)) 0xFFB4B4BB.toInt() else 0xFF52525B.toInt()
    fun faint(ctx: Context) = if (isDark(ctx)) 0xFF71717A.toInt() else 0xFFA1A1AA.toInt()
    val OK = 0xFF2F9E44.toInt()
    val BAD = 0xFFE03131.toInt()

    fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    fun rounded(ctx: Context, color: Int, radiusDp: Int) = GradientDrawable().apply {
        cornerRadius = dp(ctx, radiusDp).toFloat(); setColor(color)
    }

    /**
     * 뒤로가기. Android 16(타깃 36)부터는 onBackPressed가 불리지 않아 새 콜백도 등록한다.
     * (예전 기기·설정에서는 이 콜백이 무시되고 onBackPressed가 그대로 쓰임)
     */
    fun onBack(a: Activity, handler: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 33) {
            a.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, OnBackInvokedCallback { handler() })
        }
    }

    /** 상태바·내비게이션바 뒤까지 배경을 깔고, 내용은 그 안쪽에 둔다 (Android 15 강제 edge-to-edge 대응) */
    @Suppress("DEPRECATION")
    fun edgeToEdge(a: Activity, root: View) {
        a.window.statusBarColor = Color.TRANSPARENT
        a.window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 30) a.window.setDecorFitsSystemWindows(false)
        paintBars(a, root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        root.requestApplyInsets()
    }

    /** 테마에 맞춰 배경색과 상태바 아이콘 색(밝음/어두움)을 칠함 */
    fun paintBars(a: Activity, root: View) {
        barAnim?.cancel()
        val c = bg(a)
        root.setBackgroundColor(c)
        a.window.decorView.setBackgroundColor(c)
        barIcons(a, isDark(a))
    }

    private var barAnim: ValueAnimator? = null

    /**
     * 다크 모드 스위치용: 화면(웹)이 0.26초 동안 ease 곡선으로 섞이며 바뀌는 것에 맞춤.
     * ease는 앞쪽에서 빨리 변해(절반 시간에 약 80%) 지연 없이 바로 시작하고,
     * 아이콘 색은 색이 절반쯤 바뀌는 70ms 지점에서 바꿈.
     */
    fun paintBarsAnimated(a: Activity, root: View, durationMs: Long = 240, delayMs: Long = 0, iconAtMs: Long = 70) {
        val from = (root.background as? ColorDrawable)?.color ?: bg(a)
        val to = bg(a)
        val dark = isDark(a)
        barAnim?.cancel()
        barAnim = ValueAnimator.ofArgb(from, to).apply {
            duration = durationMs
            startDelay = delayMs
            interpolator = PathInterpolator(0.25f, 0.1f, 0.25f, 1f)   // CSS ease와 같은 곡선
            addUpdateListener { v ->
                val c = v.animatedValue as Int
                root.setBackgroundColor(c)
                a.window.decorView.setBackgroundColor(c)
            }
            start()
        }
        root.postDelayed({ barIcons(a, dark) }, delayMs + iconAtMs)
    }

    @Suppress("DEPRECATION")
    private fun barIcons(a: Activity, dark: Boolean) {
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            a.window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
        } else {
            var f = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            if (!dark) f = f or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            a.window.decorView.systemUiVisibility = f
        }
    }

    /** 둥근 사각형 버튼. primary = 검정(다크 모드에선 흰색) 바탕 */
    fun button(ctx: Context, text: String, primary: Boolean, textColor: Int? = null) = Button(ctx).apply {
        this.text = text
        isAllCaps = false
        textSize = 15f
        setTypeface(typeface, Typeface.BOLD)
        stateListAnimator = null
        minHeight = dp(ctx, 52)
        background = rounded(ctx, if (primary) ink(ctx) else soft(ctx), 14)
        setTextColor(textColor ?: if (primary) bg(ctx) else ink(ctx))
    }

    fun field(ctx: Context, hint: String, password: Boolean) = EditText(ctx).apply {
        this.hint = hint
        val variation = if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        inputType = InputType.TYPE_CLASS_TEXT or variation
        setSingleLine(true)
        textSize = 16f
        setTextColor(ink(ctx))
        setHintTextColor(faint(ctx))
        background = rounded(ctx, card(ctx), 14)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14))
    }
}
