package app.kaistnotice

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import org.json.JSONArray
import org.json.JSONObject

/**
 * 화면은 웹(GitHub Pages)의 app.html을 불러와 그린다 → 화면 수정은 앱 재설치 없이 반영.
 * 인터넷이 안 되면 앱에 내장된 app.html을 쓴다.
 * 웹 화면이 쓸 수 있는 기능은 아래 Bridge뿐이며, 계정 정보는 Bridge로 절대 내보내지 않는다.
 */
class MainActivity : Activity() {
    companion object {
        const val EXTRA_OPEN_ID = "open_id"
        private const val ASSET_UI = "file:///android_asset/app.html"
    }

    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    @Volatile private var pendingOpenId: Long = 0

    private val remoteUi: String get() = BuildConfig.UI_URL
    private val remoteBase: String get() = remoteUi.substringBeforeLast('/') + "/"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(Ui.bg(this))
        web.overScrollMode = View.OVER_SCROLL_NEVER // 당겨서 새로고침은 화면(app.html)이 직접 그림
        root = FrameLayout(this).apply { addView(web, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
        setContentView(root)
        Ui.edgeToEdge(this, root)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return true
                if (isTrusted(url)) return false
                openExternal(url); return true
            }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true && web.url?.startsWith(ASSET_UI) != true) web.loadUrl(ASSET_UI)
            }
        }
        pendingOpenId = intent?.getLongExtra(EXTRA_OPEN_ID, 0) ?: 0
        // 매번 최신 화면을 받도록 주소 뒤에 시각을 붙임 (오프라인이면 내장 화면)
        web.loadUrl(if (remoteUi.startsWith("https://")) "$remoteUi?v=${System.currentTimeMillis()}" else ASSET_UI)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
        Scheduler.schedule(this)
        // 새 방식 뒤로가기: 화면이 처리하지 않으면 앱을 뒤로 보냄 (기존 기본 동작과 같음)
        Ui.onBack(this) {
            web.evaluateJavascript("(window.onBack && window.onBack()) ? 'handled' : ''") { r ->
                if (r?.contains("handled") != true) moveTaskToBack(true)
            }
        }
    }

    private fun isTrusted(url: String) =
        url.startsWith(ASSET_UI) || (remoteUi.startsWith("https://") && url.startsWith(remoteBase))

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        val id = intent?.getLongExtra(EXTRA_OPEN_ID, 0) ?: 0
        if (id != 0L) web.evaluateJavascript("window.openNotice && window.openNotice('$id')", null)
    }

    /** 폰 다크 모드가 바뀌거나 앱 테마를 바꿨을 때 (재시작 없이 색만 다시 칠함) */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        repaint()
    }

    private fun repaint() {
        Ui.paintBars(this, root)
        web.setBackgroundColor(Ui.bg(this))
        web.evaluateJavascript("window.onThemeChanged && window.onThemeChanged()", null)
    }

    override fun onResume() {
        super.onResume()
        web.evaluateJavascript("window.onAppResume && window.onAppResume()", null)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("(window.onBack && window.onBack()) ? 'handled' : ''") { r ->
            if (r?.contains("handled") != true) super@MainActivity.onBackPressed()
        }
    }

    private fun openExternal(url: String) {
        if (!url.startsWith("https://") && !url.startsWith("http://")) return
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
    }

    /** Play 스토어로 설치됐으면 업데이트도 Play가 맡음 (홈페이지 APK 안내를 숨김) */
    @Suppress("DEPRECATION")
    private fun fromPlay(): Boolean = try {
        val src = if (Build.VERSION.SDK_INT >= 30) packageManager.getInstallSourceInfo(packageName).installingPackageName
            else packageManager.getInstallerPackageName(packageName)
        src == "com.android.vending"
    } catch (e: Exception) { false }

    private fun batteryExempt(): Boolean =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    inner class Bridge {
        private val ctx get() = this@MainActivity

        @JavascriptInterface
        fun getNotices(): String {
            val arr = JSONArray()
            Store.loadNotices(ctx).forEach { n ->
                val o = JSONObject(n.toString())
                o.remove("html")
                arr.put(o)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun getNotice(id: String): String = Store.getNotice(ctx, id.toLongOrNull() ?: 0)?.toString() ?: "null"

        @JavascriptInterface
        fun markRead(id: String) { id.toLongOrNull()?.let { Store.markRead(ctx, it) } }

        @JavascriptInterface
        fun takeOpenId(): String { val v = pendingOpenId; pendingOpenId = 0; return if (v == 0L) "" else v.toString() }

        @JavascriptInterface
        fun getStatus(): String {
            val s = JSONObject()
            listOf("running", "state", "session", "lastCheck", "lastAttempt", "lastResult", "lastError", "lastLogin", "nextAlarm")
                .forEach { s.put(it, Store.getStatus(ctx, it)) }
            s.put("configured", Secrets.portalConfigured(ctx))
            s.put("portalId", Secrets.get(ctx, Secrets.PORTAL_ID) ?: "")
            s.put("aiEnabled", Ai.provider(ctx) != null)
            s.put("aiEngine", Ai.provider(ctx)?.label ?: "")
            s.put("rejudging", Store.getStatus(ctx, "rejudging") == "1")
            s.put("loginBlocked", Store.getFlag(ctx, "loginBlocked"))
            s.put("batteryExempt", batteryExempt())
            s.put("notifAllowed", Notifier.allowed(ctx))
            s.put("interval", Store.intervalMin(ctx))
            s.put("versionCode", BuildConfig.VERSION_CODE)
            s.put("versionName", BuildConfig.VERSION_NAME)
            s.put("apkUrl", BuildConfig.APK_URL)
            s.put("theme", Store.themeMode(ctx))
            s.put("dark", Ui.isDark(ctx))
            s.put("category", Store.category(ctx).toJson())
            s.put("chat", true)
            s.put("fromPlay", fromPlay())
            return s.toString()
        }

        @JavascriptInterface
        fun checkNow() = Scheduler.runNow(ctx, "manual")

        @JavascriptInterface
        fun setInterval(min: Int) { Store.setIntervalMin(ctx, min); Scheduler.schedule(ctx) }

        @JavascriptInterface
        fun openSetup() = runOnUiThread { startActivity(Intent(ctx, SetupActivity::class.java)); Ui.sheetOpenedLegacy(ctx) }

        /** Claude API 키만 입력하는 화면 */
        @JavascriptInterface
        fun openKeySetup() = runOnUiThread {
            startActivity(Intent(ctx, SetupActivity::class.java).putExtra(SetupActivity.EXTRA_KEY_ONLY, true))
            Ui.sheetOpenedLegacy(ctx)
        }

        /** Claude 대화: 결과는 window.onClaudeReply(reqId, result)로 돌려줌 (키는 웹으로 나가지 않음) */
        @JavascriptInterface
        fun claudeChat(reqId: String, historyJson: String) {
            Thread {
                val res = try { ClaudeChat.send(ctx, historyJson) } catch (e: Exception) {
                    JSONObject().put("ok", false).put("error", "오류: ${e.message}")
                }
                runOnUiThread {
                    web.evaluateJavascript("window.onClaudeReply && window.onClaudeReply(${JSONObject.quote(reqId)}, $res)", null)
                }
            }.start()
        }

        /** 두 번째 분류를 이름까지 기본('교육 활동')으로 되돌림 */
        @JavascriptInterface
        fun resetCategory(): String {
            Store.resetCategory(ctx)
            Store.diag(ctx, "category reset to default")
            return Store.category(ctx).toJson().toString()
        }

        /** 두 번째 분류 이름 바꾸기 (최대 Category.NAME_MAX 글자) */
        @JavascriptInterface
        fun setCategoryName(name: String): String {
            val n = Category.cleanName(name)
            if (n.isNotEmpty()) Store.setCategory(ctx, Store.category(ctx).copy(name = n))
            return Store.category(ctx).toJson().toString()
        }

        @JavascriptInterface
        fun openLoginTest() = runOnUiThread { startActivity(Intent(ctx, LoginTestActivity::class.java)); Ui.sheetOpenedLegacy(ctx) }

        /** 당겨서 새로고침이 기준선을 넘을 때 짧은 진동 (권한 불필요) */
        @JavascriptInterface
        fun haptic() = runOnUiThread {
            web.performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)
        }

        /** 화면 테마 변경 (system | light | dark). 실제로 적용된 값(dark/light)을 돌려줌 */
        @JavascriptInterface
        fun setTheme(mode: String): String {
            Ui.applyTheme(ctx, if (mode == "light" || mode == "dark") mode else "system")
            // 화면(웹)의 테마 전환과 같은 시간 동안 상태바·내비게이션바도 함께 바뀌도록
            runOnUiThread { Ui.paintBarsAnimated(ctx, root); web.setBackgroundColor(Ui.bg(ctx)) }
            return if (Ui.isDark(ctx)) "dark" else "light"
        }

        @JavascriptInterface
        fun openExternal(url: String) = runOnUiThread { this@MainActivity.openExternal(url) }

        /** 포털 주소는 앱 안 포털 화면(로그인된 상태)으로, 나머지는 외부 브라우저로 */
        @JavascriptInterface
        fun openPortal(url: String) = runOnUiThread {
            if (url.startsWith(Portal.BASE + "/")) {
                startActivity(Intent(ctx, PortalActivity::class.java).putExtra(PortalActivity.EXTRA_URL, url))
                Ui.pageOpenedLegacy(ctx)
            } else this@MainActivity.openExternal(url)
        }

        @JavascriptInterface
        fun requestBatteryExemption() = runOnUiThread {
            if (batteryExempt()) return@runOnUiThread
            try {
                @SuppressLint("BatteryLife")
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                startActivity(i)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        @JavascriptInterface
        fun openNotificationSettings() = runOnUiThread {
            if (Build.VERSION.SDK_INT >= 26) {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
        }

        @JavascriptInterface
        fun getDiagnostics(): String = Store.readDiag(ctx).takeLast(20_000)

        @JavascriptInterface
        fun copyDiagnostics() = runOnUiThread {
            val text = "app ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) / ${Build.MANUFACTURER} ${Build.MODEL}\n" +
                getStatus() + "\n\n" + Store.readDiag(ctx).takeLast(15_000)
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("diagnostics", text))
        }

        @JavascriptInterface
        fun clearDiagnostics() { Store.clearDiag(ctx) }
    }
}
