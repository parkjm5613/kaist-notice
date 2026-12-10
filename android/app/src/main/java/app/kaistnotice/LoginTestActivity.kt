package app.kaistnotice

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** 자동 로그인을 눈으로 보면서 실행 (문제 확인용). 성공하면 세션이 저장돼 백그라운드 확인도 재개된다. */
class LoginTestActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.sheetTransitions(this)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val bar = TextView(this).apply {
            text = "자동 로그인 진행 중… (화면을 건드리지 마세요)"
            setTextColor(Ui.ink(this@LoginTestActivity)); background = Ui.rounded(this@LoginTestActivity, Ui.card(this@LoginTestActivity), 16)
            textSize = 14f; setPadding(40, 32, 40, 32)
        }
        val web = WebView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(24, 16, 24, 16) })
            addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        Ui.edgeToEdge(this, root)

        if (!Secrets.portalConfigured(this)) {
            bar.text = "먼저 계정·OTP 설정을 저장하세요"
            return
        }
        Store.diag(this, "[login] started in visible mode")
        scope.launch {
            val r = LoginDriver(this@LoginTestActivity, web).run()
            if (r.ok) {
                Store.setLong(this@LoginTestActivity, "lastLoginOk", System.currentTimeMillis())
                bar.setTextColor(Ui.OK)
                bar.text = "✓ 로그인 성공 — 공지 확인을 시작합니다. 뒤로 가기로 닫으세요."
                Store.setFlag(this@LoginTestActivity, "loginBlocked", false)
                Store.setFlag(this@LoginTestActivity, "loginFailNotified", false)
                Scheduler.runNow(this@LoginTestActivity, "manual")
            } else {
                if (r.badCredentials) Store.setFlag(this@LoginTestActivity, "loginBlocked", true)
                bar.setTextColor(Ui.BAD)
                bar.text = "✗ 실패: ${r.reason}\n앱 > 설정 > '진단 정보 복사' 후 보내 주세요."
            }
        }
    }

    override fun finish() { super.finish(); Ui.sheetClosedLegacy(this) }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
