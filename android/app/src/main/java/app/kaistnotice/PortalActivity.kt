package app.kaistnotice

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.Intent
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 포털 공지 원문을 앱 안에서 연다.
 * 앱의 로그인 쿠키를 그대로 쓰므로 로그인된 상태로 열리고,
 * 세션이 풀려 있으면 먼저 자동 로그인(화면은 가림)한 뒤 연다.
 * KAIST 밖 주소는 외부 브라우저로, 첨부파일은 '다운로드' 폴더로.
 */
class PortalActivity : Activity() {
    companion object { const val EXTRA_URL = "url" }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var web: WebView
    private lateinit var titleView: TextView
    private lateinit var bar: View
    private lateinit var overlay: LinearLayout
    private lateinit var overlayText: TextView
    private var clearHistoryAfterLoad = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.pageTransitions(this)
        Ui.onBack(this) { goBack() }
        val ctx = this
        fun px(v: Int) = Ui.dp(ctx, v)
        val target = intent.getStringExtra(EXTRA_URL)?.takeIf { it.startsWith(Portal.BASE) } ?: Portal.BOARD_PAGE

        fun iconButton(res: Int, desc: String, onClick: () -> Unit) = ImageButton(ctx).apply {
            setImageResource(res)
            setColorFilter(Ui.ink(ctx), PorterDuff.Mode.SRC_IN)
            background = Ui.rounded(ctx, Ui.card(ctx), 12)
            contentDescription = desc
            setPadding(px(9), px(9), px(9), px(9))
            setOnClickListener { onClick() }
        }

        // 상단: 뒤로 · 제목 · 브라우저로 열기
        titleView = TextView(ctx).apply {
            text = "포털"; textSize = 15f; setTextColor(Ui.ink(ctx)); setTypeface(typeface, Typeface.BOLD)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), 0, px(12), 0)
        }
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(8), px(12), px(8))
            addView(iconButton(R.drawable.ic_back, "닫기") { finish() }, LinearLayout.LayoutParams(px(40), px(40)))
            addView(titleView, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(iconButton(R.drawable.ic_open, "브라우저로 열기") { openExternal(web.url ?: target) }, LinearLayout.LayoutParams(px(40), px(40)))
        }
        // 얇은 진행 표시줄
        bar = View(ctx).apply { setBackgroundColor(Ui.ink(ctx)); pivotX = 0f; scaleX = 0f; alpha = 0f }

        web = WebView(ctx).apply { setBackgroundColor(Ui.bg(ctx)) }
        overlayText = TextView(ctx).apply { textSize = 14f; setTextColor(Ui.sub(ctx)); gravity = Gravity.CENTER; setPadding(0, px(14), 0, 0) }
        overlay = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(Ui.bg(ctx)); visibility = View.GONE; isClickable = true
            addView(ProgressBar(ctx), LinearLayout.LayoutParams(px(28), px(28)))
            addView(overlayText)
        }
        val frame = FrameLayout(ctx).apply {
            addView(web, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(this@PortalActivity.overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, px(2)))
            addView(frame, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        Ui.edgeToEdge(this, root)
        configureWeb()
        scope.launch { open(target) }
    }

    private suspend fun open(target: String) {
        val alive = withContext(Dispatchers.IO) {
            try { Portal.sessionAlive(this@PortalActivity) } catch (e: Exception) { false }
        }
        if (!alive && Secrets.portalConfigured(this)) {
            showOverlay("포털에 로그인하는 중…")
            val r = LoginDriver(this, web).run()
            configureWeb() // 로그인 도우미가 바꾼 설정을 원래대로
            if (r.ok) {
                Store.setLong(this, "lastLoginOk", System.currentTimeMillis())
            } else {
                overlayText.text = "자동 로그인에 실패했어요\n포털 화면에서 직접 로그인할 수 있어요"
                delay(1400)
            }
            clearHistoryAfterLoad = true // 뒤로 가기로 로그인 화면이 나오지 않게
        }
        web.loadUrl(target)
        hideOverlay()
    }

    private fun showOverlay(msg: String) {
        overlayText.text = msg
        overlay.alpha = 0f; overlay.visibility = View.VISIBLE
        overlay.animate().alpha(1f).setDuration(160).start()
    }

    private fun hideOverlay() {
        if (overlay.visibility != View.VISIBLE) return
        overlay.animate().alpha(0f).setDuration(220).withEndAction { overlay.visibility = View.GONE }.start()
    }

    private fun showProgress(p: Int) {
        if (p >= 100) {
            bar.animate().scaleX(1f).setDuration(120).withEndAction { bar.animate().alpha(0f).setDuration(220).start() }.start()
        } else {
            bar.alpha = 1f
            bar.animate().scaleX(p / 100f).setDuration(160).start()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWeb() {
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.builtInZoomControls = true   // 표가 넓은 공지는 확대해서 보기
        web.settings.displayZoomControls = false
        web.settings.loadWithOverviewMode = true
        web.settings.useWideViewPort = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) = showProgress(newProgress)
            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank() && !title.startsWith("http")) titleView.text = title
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                val host = uri.host ?: return true
                if (host == "kaist.ac.kr" || host.endsWith(".kaist.ac.kr")) return false
                openExternal(uri.toString()); return true
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                CookieManager.getInstance().flush()
                if (clearHistoryAfterLoad && url?.startsWith(Portal.BASE) == true) {
                    clearHistoryAfterLoad = false
                    web.clearHistory()
                }
            }
        }
        web.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            download(url, userAgent, contentDisposition, mimetype)
        }
    }

    /** 첨부파일: 로그인 쿠키를 붙여 '다운로드' 폴더로 */
    private fun download(url: String, ua: String?, cd: String?, mime: String?) {
        try {
            val name = URLUtil.guessFileName(url, cd, mime)
            val req = DownloadManager.Request(Uri.parse(url)).apply {
                CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                if (!ua.isNullOrBlank()) addRequestHeader("User-Agent", ua)
                addRequestHeader("Referer", web.url ?: Portal.BASE)
                if (!mime.isNullOrBlank()) setMimeType(mime)
                setTitle(name)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            }
            getSystemService(DownloadManager::class.java).enqueue(req)
            toast("다운로드를 시작했어요 · $name")
        } catch (e: Exception) {
            toast("이 파일은 앱에서 받지 못했어요 · 오른쪽 위 버튼으로 브라우저에서 받아 주세요")
        }
    }

    private fun openExternal(url: String) {
        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun goBack() {
        if (overlay.visibility != View.VISIBLE && web.canGoBack()) web.goBack()
        else finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() = goBack()

    override fun finish() { super.finish(); Ui.pageClosedLegacy(this) }

    override fun onDestroy() {
        scope.cancel()
        web.stopLoading()
        web.destroy()
        super.onDestroy()
    }
}
