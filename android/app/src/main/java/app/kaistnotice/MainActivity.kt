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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
        Store.migrateDiag(this)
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
        // 계정 설정을 저장하고 돌아왔으면: 그때 시작한 확인이 끝날 때까지 화면이 지켜보고 결과를 보여 줌
        if (Store.getFlag(this, "watchCheck")) {
            Store.setFlag(this, "watchCheck", false)
            val since = Store.getStatus(this, "setupSavedAt")
            web.evaluateJavascript("window.onSetupSaved && window.onSetupSaved(${JSONObject.quote(since)})", null)
        }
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

    /** 복사용 진단 보고서 (영어). 계정·비밀번호·키·인증번호는 넣지 않는다 */
    private fun diagnosticsReport(): String {
        fun st(k: String) = Store.getStatus(this, k).ifBlank { "-" }
        val notices = Store.loadNotices(this)
        val cats = Store.categories(this)
        val ai = Ai.provider(this)
        val sb = StringBuilder()
        sb.append("=== KAIST Notice diagnostics ===\n")
        sb.append("time: ${Store.now()} (KST)\n")
        sb.append("app: ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}), installer=${if (fromPlay()) "play" else "sideload"}\n")
        sb.append("device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n")
        sb.append("--- state ---\n")
        sb.append("state=${st("state")} session=${st("session")} running=${st("running")} rejudging=${st("rejudging")}\n")
        sb.append("lastAttempt=${st("lastAttempt")} lastCheck=${st("lastCheck")} nextAlarm=${st("nextAlarm")}\n")
        sb.append("lastLogin=${st("lastLogin")}\n")
        sb.append("lastError=${st("lastError")}\n")
        sb.append("configured=${Secrets.portalConfigured(this)} loginBlocked=${Store.getFlag(this, "loginBlocked")} ")
        sb.append("batteryExempt=${batteryExempt()} notifAllowed=${Notifier.allowed(this)} interval=${Store.intervalMin(this)}min theme=${Store.themeMode(this)}\n")
        sb.append("ranges: all=${Store.rangeDays(this, "all")}d ${cats.joinToString(" ") { "${it.id}=${Store.rangeDays(this, it.id)}d" }} max=${Store.maxRangeDays(this)}d aiRange=${Store.maxCategoryRangeDays(this)}d backfillReached=${Store.getLong(this, "backfillReached")} page=${Store.getLong(this, "backfillPage")}\n")
        sb.append("ai=${ai?.label ?: "none"} prefer=${Store.aiPrefer(this)} geminiKey=${Secrets.has(this, Secrets.GEMINI_KEY)} claudeKey=${Secrets.has(this, Secrets.CLAUDE_KEY)} geminiModel=${st("geminiModel")}\n")
        sb.append("--- categories (${cats.size}) ---\n")
        cats.forEach { sb.append("${it.id}: name=\"${it.name}\" pay=${it.pay}\n") }
        sb.append("--- notices ---\n")
        sb.append("stored=${notices.size} notify=${notices.count { it.optBoolean("notify") }} review=${notices.count { it.optBoolean("review") }} ")
        sb.append("byAi=${notices.count { it.optString("by") == "ai" }} byRule=${notices.count { it.optString("by") == "rule" }} aiPending=${notices.count { it.optBoolean("aiPending") }}\n")
        sb.append("--- log (newest last) ---\n")
        sb.append(Store.readDiag(this).takeLast(15_000))
        return sb.toString()
    }

    /** 분류가 바뀌면 받아 둔 최근 공지를 새 기준으로 다시 판단 (화면을 닫아도 계속) */
    private fun startRejudge(why: String, onlyUnjudged: Boolean = false) {
        val app = applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { Checker.rejudge(app, why, onlyUnjudged) }
    }

    /** {all: 7, categories: {id: days}, choices: [...]} */
    private fun rangesJson(): JSONObject {
        val cats = JSONObject()
        Store.categories(this).forEach { cats.put(it.id, Store.rangeDays(this, it.id)) }
        return JSONObject().put("all", Store.rangeDays(this, "all")).put("categories", cats)
            .put("choices", JSONArray(Store.RANGE_CHOICES)).put("choicesAll", JSONArray(Store.RANGE_CHOICES_ALL))
    }

    private fun batteryExempt(): Boolean =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    inner class Bridge {
        private val ctx get() = this@MainActivity

        /** 화면에 보일 공지만 (전체 공지 범위 안이거나, 분류 범위 안의 알림 대상). 본문은 빼고 */
        @JavascriptInterface
        fun getNotices(): String {
            val arr = JSONArray()
            val now = System.currentTimeMillis()
            Store.loadNotices(ctx).forEach { n ->
                val all = Store.inAll(ctx, n, now)
                val match = Store.inMatch(ctx, n, now)
                if (!all && !match) return@forEach
                n.remove("html")
                arr.put(n.put("inAll", all).put("inMatch", match))
            }
            return arr.toString()
        }

        /** 목록만 받아 둔 공지의 본문을 지금 받기 → window.onNoticeBody(id, html|null) */
        @JavascriptInterface
        fun loadBody(id: String) {
            val nid = id.toLongOrNull() ?: return
            Thread {
                // 받았는데 본문이 비어 있으면 "", 못 받았으면 null
                val html = try {
                    Portal.detail(ctx, nid)?.optString("pstCn")?.also { if (it.isNotBlank()) Store.saveBody(ctx, nid, it) }
                } catch (e: Exception) {
                    Store.diag(ctx, "loadBody: $nid ${e.javaClass.simpleName}: ${e.message}"); null
                }
                runOnUiThread {
                    web.evaluateJavascript("window.onNoticeBody && window.onNoticeBody(${JSONObject.quote(id)}, ${if (html == null) "null" else JSONObject.quote(html)})", null)
                }
            }.start()
        }

        /** 사용 한도 화면 */
        @JavascriptInterface
        fun getUsage(): String = Ai.usageJson(ctx).toString()

        /** 대화 모델 목록 (AI 회사의 모델 목록에서) → window.onChatModels({ok, models:[{id,name}]} | {ok:false, error}) */
        @JavascriptInterface
        fun listChatModels() {
            Thread {
                val res = try {
                    JSONObject().put("ok", true).put("models", Ai.listChatModels(ctx))
                } catch (e: Exception) {
                    Store.diag(ctx, "ai: model list failed: ${e.message?.take(160)}")
                    JSONObject().put("ok", false).put("error", if (e is Ai.AiException && e.code == 0) "연결하지 못했어요" else "목록을 받지 못했어요")
                }
                runOnUiThread { web.evaluateJavascript("window.onChatModels && window.onChatModels($res)", null) }
            }.start()
        }

        /** 대화 모델 고르기 ("" = 자동) → 사용 한도 화면 데이터 */
        @JavascriptInterface
        fun setChatModel(id: String): String {
            Ai.setModelChoice(ctx, id)
            return Ai.usageJson(ctx).toString()
        }

        /** 공지 목록이 바뀌었는지 (바뀌었을 때만 화면이 목록을 다시 받음) */
        @JavascriptInterface
        fun getNoticesVersion(): String = Store.getLong(ctx, "noticesVersion").toString() + ":" +
            Store.rangeDays(ctx, "all") + ":" + Store.categories(ctx).joinToString(",") { "${it.id}=${Store.rangeDays(ctx, it.id)}" }

        /** 검색 범위 바꾸기: scope = "all" 또는 분류 id, days = 7·30·90·180·365 */
        @JavascriptInterface
        fun setRange(scope: String, days: Int): String {
            val before = Store.maxRangeDays(ctx)
            val aiBefore = Store.maxCategoryRangeDays(ctx)
            Store.setRangeDays(ctx, scope, days)
            val after = Store.maxRangeDays(ctx)
            val aiAfter = Store.maxCategoryRangeDays(ctx)
            Store.diag(ctx, "range: $scope=$days (max $before -> $after, ai $aiBefore -> $aiAfter)")
            // 분류 범위가 넓어지면 목록만 받아 둔 공지도 판단 대상이 됨
            if (aiAfter > aiBefore) startRejudge("range widened", onlyUnjudged = true)
            if (after > before) {
                // 더 넓어지면 과거 공지를 처음 쪽부터 다시 훑어 빠진 것을 바로 받음 (목록만이라 빠름)
                Store.setLong(ctx, "backfillReached", 0L); Store.setLong(ctx, "backfillPage", 1L)
                Scheduler.runNow(ctx, "range")
            }
            else Thread { Store.prune(ctx) }.start()                // 좁아지면 범위 밖 정리
            return rangesJson().toString()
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
            s.put("aiBlockedUntil", Ai.blockedUntil(ctx))
            s.put("resets", Store.activeResets(ctx))
            s.put("aiBlockedDaily", Ai.blockedDaily(ctx))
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
            val cats = JSONArray().also { arr -> Store.categories(ctx).forEach { arr.put(it.toJson()) } }
            s.put("categories", cats)
            s.put("categoryMax", Category.MAX_COUNT)
            s.put("aiPrefer", Store.aiPrefer(ctx))
            s.put("ranges", rangesJson())
            s.put("aiPendingCount", Store.getLong(ctx, "aiPendingCount"))
            s.put("chat", true)
            s.put("fromPlay", fromPlay())
            return s.toString()
        }

        @JavascriptInterface
        fun checkNow() = Scheduler.runNow(ctx, "manual")

        @JavascriptInterface
        fun setAiPrefer(v: String) { Store.setAiPrefer(ctx, v) }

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

        /** 개인 커스텀 대화 (고른 분류): 결과는 window.onClaudeReply(reqId, result)로 돌려줌 (키는 웹으로 나가지 않음) */
        @JavascriptInterface
        fun chatCategory(reqId: String, catId: String, historyJson: String) {
            Thread {
                val res = try { ClaudeChat.send(ctx, catId, historyJson) } catch (e: Exception) {
                    Store.diag(ctx, "chat: ${e.javaClass.simpleName}: ${e.message}")
                    JSONObject().put("ok", false).put("error", "오류가 났어요")
                }
                if (res.has("applied")) startRejudge("criteria changed: $catId")
                runOnUiThread {
                    web.evaluateJavascript("window.onClaudeReply && window.onClaudeReply(${JSONObject.quote(reqId)}, $res)", null)
                }
            }.start()
        }

        private fun categoriesJson(extra: JSONObject = JSONObject()): String {
            val arr = JSONArray()
            Store.categories(ctx).forEach { arr.put(it.toJson()) }
            return extra.put("categories", arr).toString()
        }

        /** 분류 추가 (이름만, 기준은 대화로) → {categories, id} 또는 {categories, error} */
        @JavascriptInterface
        fun addCategory(name: String): String {
            val n = Category.cleanName(name)
            val list = Store.categories(ctx)
            if (n.isEmpty()) return categoriesJson(JSONObject().put("error", "이름을 입력해 주세요"))
            if (list.size >= Category.MAX_COUNT) return categoriesJson(JSONObject().put("error", "분류는 ${Category.MAX_COUNT}개까지 만들 수 있어요"))
            if (list.any { it.name == n }) return categoriesJson(JSONObject().put("error", "같은 이름이 있어요"))
            val c = Category.newCustom(n)
            Store.putCategory(ctx, c)
            Store.addInitialCat(ctx, c.id)        // 최초 탐색에서 찾은 공지도 푸시 알림
            Store.diag(ctx, "category added: ${c.id}")
            startRejudge("category added")
            return categoriesJson(JSONObject().put("id", c.id))
        }

        /** 항목의 알림 공지를 비움 → {count, until(되돌릴 수 있는 마감)} */
        @JavascriptInterface
        fun resetCategoryNotices(id: String): String {
            val n = Store.resetCategoryNotices(ctx, id)
            Store.diag(ctx, "category reset: $id ($n notices, undo for 24h)")
            return JSONObject().put("count", n).put("until", Store.resetUntil(ctx, id)).toString()
        }

        /** 하루 안이면 초기화를 되돌림 → {count} */
        @JavascriptInterface
        fun restoreCategoryNotices(id: String): String {
            val n = Store.restoreCategoryNotices(ctx, id)
            Store.diag(ctx, "category restore: $id ($n notices)")
            return JSONObject().put("count", n).toString()
        }

        @JavascriptInterface
        fun renameCategory(id: String, name: String): String {
            val n = Category.cleanName(name)
            val c = Store.category(ctx, id)
            if (c != null && n.isNotEmpty()) Store.putCategory(ctx, c.copy(name = n))
            return categoriesJson()
        }

        @JavascriptInterface
        fun deleteCategory(id: String): String {
            Store.removeCategory(ctx, id)
            Store.clearResetRecord(ctx, id)
            Store.removeInitialCat(ctx, id)
            Store.diag(ctx, "category deleted: $id")
            Thread { Store.prune(ctx) }.start()      // 범위가 좁아졌을 수 있음
            return categoriesJson()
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
        fun getDiagnostics(): String = diagnosticsReport()

        @JavascriptInterface
        fun copyDiagnostics() = runOnUiThread {
            val text = diagnosticsReport()
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("diagnostics", text))
        }

        @JavascriptInterface
        fun clearDiagnostics() { Store.clearDiag(ctx) }
    }
}
