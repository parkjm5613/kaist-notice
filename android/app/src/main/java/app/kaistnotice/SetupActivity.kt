package app.kaistnotice

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * 계정 정보 입력 화면 (웹이 아닌 네이티브 화면).
 * 입력값은 Keystore로 암호화해 폰에만 저장. 화면 캡처·최근 앱 미리보기 차단(FLAG_SECURE).
 */
class SetupActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var otpStatus: TextView
    private lateinit var idField: EditText
    private lateinit var pwField: EditText
    private lateinit var otpField: EditText
    private lateinit var keyField: EditText

    private val tick = object : Runnable {
        override fun run() { updateOtpStatus(); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val ctx = this
        fun px(v: Int) = Ui.dp(ctx, v)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(28), px(20), px(32))
        }
        fun text(t: String, size: Float, color: Int, bold: Boolean = false, top: Int = 0) = TextView(ctx).apply {
            text = t; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(top), 0, 0)
            setLineSpacing(0f, 1.15f)
        }.also { col.addView(it) }
        fun label(t: String, sub: String? = null) {
            text(t, 14f, Ui.ink(ctx), bold = true, top = 22)
            if (sub != null) text(sub, 12.5f, Ui.faint(ctx), top = 2)
            col.addView(android.view.View(ctx), LinearLayout.LayoutParams(1, px(8)))
        }
        fun addField(f: EditText) = col.addView(f, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        fun addButton(b: android.widget.Button, top: Int) =
            col.addView(b, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(top) })

        text("계정·OTP 설정", 26f, Ui.ink(ctx), bold = true)
        text("입력한 정보는 이 폰의 보안 저장소(Android Keystore)로 암호화돼 이 앱 안에만 저장돼요. 외부 서버로 보내지 않고, KAIST 로그인 페이지에만 입력해요.",
            13.5f, Ui.sub(ctx), top = 10)

        label("포털 아이디")
        idField = Ui.field(ctx, "KAIST 포털 아이디", password = false).also { addField(it) }
        idField.setText(Secrets.get(ctx, Secrets.PORTAL_ID) ?: "")

        label("비밀번호", if (Secrets.has(ctx, Secrets.PORTAL_PW)) "저장돼 있어요 · 바꿀 때만 입력" else null)
        pwField = Ui.field(ctx, "포털 비밀번호", password = true).also { addField(it) }

        label("Google OTP 키", "iam2.kaist.ac.kr에서 Google OTP를 등록할 때 나오는 문자열 키 (otpauth:// 주소도 가능)")
        otpField = Ui.field(ctx, if (Secrets.has(ctx, Secrets.OTP_SECRET)) "저장돼 있어요 · 바꿀 때만 입력" else "예: JBSWY3DPEHPK3PXP", password = true).also { addField(it) }
        otpStatus = text("", 13f, Ui.sub(ctx), top = 8)

        label("Claude API 키 (선택)", if (Secrets.has(ctx, Secrets.CLAUDE_KEY)) "저장돼 있어요 · Claude가 판단 중" else "없으면 키워드 규칙으로 판단해요")
        keyField = Ui.field(ctx, "sk-ant-…", password = true).also { addField(it) }

        addButton(Ui.button(ctx, "저장", primary = true).apply { setOnClickListener { save() } }, 30)
        addButton(Ui.button(ctx, "Claude API 키만 삭제", primary = false).apply {
            setOnClickListener { Secrets.put(ctx, Secrets.CLAUDE_KEY, null); toast("Claude API 키를 지웠어요"); finish() }
        }, 10)
        addButton(Ui.button(ctx, "저장된 정보 모두 삭제", primary = false, textColor = Ui.BAD).apply {
            setOnClickListener { Secrets.clearAll(ctx); toast("모두 지웠어요"); finish() }
        }, 10)

        text("유출이 의심되면 iam2.kaist.ac.kr에서 비밀번호를 바꾸고 OTP 키를 재발급하세요. 저장된 정보는 그 즉시 쓸모없어져요.",
            12.5f, Ui.faint(ctx), top = 22)

        val scroll = ScrollView(this).apply { addView(col); isFillViewport = true }
        setContentView(scroll)
        Ui.edgeToEdge(this, scroll)
    }

    private fun updateOtpStatus() {
        val typed = otpField.text.toString().trim()
        val secret = if (typed.isNotEmpty()) typed else Secrets.get(this, Secrets.OTP_SECRET)
        if (secret.isNullOrEmpty()) { otpStatus.text = ""; return }
        if (!Totp.isValid(secret)) {
            otpStatus.setTextColor(Ui.BAD)
            otpStatus.text = "키 형식이 맞지 않아요 (영문 대문자 A–Z, 숫자 2–7)"
            return
        }
        otpStatus.setTextColor(Ui.OK)
        otpStatus.text = "현재 코드 ${Totp.code(secret)} · ${Totp.secondsLeft()}초 남음 — Google OTP 앱 숫자와 같으면 정상이에요"
    }

    private fun save() {
        val id = idField.text.toString().trim()
        val pw = pwField.text.toString()
        val otp = otpField.text.toString().trim()
        val key = keyField.text.toString().trim()
        if (id.isEmpty()) return toast("아이디를 입력해 주세요")
        if (pw.isEmpty() && !Secrets.has(this, Secrets.PORTAL_PW)) return toast("비밀번호를 입력해 주세요")
        if (otp.isEmpty() && !Secrets.has(this, Secrets.OTP_SECRET)) return toast("OTP 키를 입력해 주세요")
        if (otp.isNotEmpty() && !Totp.isValid(otp)) return toast("OTP 키 형식이 맞지 않아요")

        Secrets.put(this, Secrets.PORTAL_ID, id)
        if (pw.isNotEmpty()) Secrets.put(this, Secrets.PORTAL_PW, pw)
        if (otp.isNotEmpty()) Secrets.put(this, Secrets.OTP_SECRET, Totp.normalize(otp))
        if (key.isNotEmpty()) Secrets.put(this, Secrets.CLAUDE_KEY, key)
        Store.setFlag(this, "loginBlocked", false)
        Store.setFlag(this, "loginFailNotified", false)
        Scheduler.runNow(this, "manual")
        toast("저장했어요 · 확인을 시작할게요")
        finish()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onResume() { super.onResume(); handler.post(tick) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }
}
