package app.kaistnotice

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.EditText

/** 네이티브 화면 공통 스타일 (web/app.html 과 같은 색) */
object Ui {
    fun isDark(ctx: Context) =
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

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

    /** 상태바·내비게이션바 뒤까지 배경을 깔고, 내용은 그 안쪽에 둔다 (Android 15 강제 edge-to-edge 대응) */
    @Suppress("DEPRECATION")
    fun edgeToEdge(a: Activity, root: View) {
        val dark = isDark(a)
        root.setBackgroundColor(bg(a))
        a.window.statusBarColor = Color.TRANSPARENT
        a.window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 30) {
            a.window.setDecorFitsSystemWindows(false)
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            a.window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
        } else {
            var f = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            if (!dark) f = f or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            a.window.decorView.systemUiVisibility = f
        }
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
