package app.kaistnotice

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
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
        title = "계정·OTP 설정"
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(24), px(20), px(32))
        }
        fun label(t: String, sub: String? = null) {
            col.addView(TextView(this).apply {
                text = t; textSize = 15f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.parseColor("#1f2328"))
                setPadding(0, px(18), 0, px(4))
            })
            if (sub != null) col.addView(TextView(this).apply { text = sub; textSize = 12.5f; setTextColor(Color.parseColor("#656d76")) })
        }
        fun field(hint: String, type: Int): EditText = EditText(this).apply {
            this.hint = hint; inputType = type; setSingleLine(true); textSize = 16f
            col.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        col.addView(TextView(this).apply {
            text = "계정·OTP 설정"; textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(Color.parseColor("#0b3d91"))
        })
        col.addView(TextView(this).apply {
            text = "입력한 정보는 이 폰의 보안 저장소(Android Keystore)로 암호화돼 이 앱 안에만 저장됩니다. 외부 서버로 전송되지 않으며, KAIST 로그인 페이지에만 입력됩니다."
            textSize = 13f; setTextColor(Color.parseColor("#57606a")); setPadding(0, px(8), 0, 0)
        })

        label("포털 아이디")
        idField = field("KAIST 포털 아이디", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        idField.setText(Secrets.get(this, Secrets.PORTAL_ID) ?: "")

        label("비밀번호", if (Secrets.has(this, Secrets.PORTAL_PW)) "저장됨 · 바꿀 때만 입력" else null)
        pwField = field("포털 비밀번호", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)

        label("Google OTP 키", "iam2.kaist.ac.kr에서 Google OTP 등록 시 나오는 문자열 키 (또는 otpauth:// 주소)")
        otpField = field(if (Secrets.has(this, Secrets.OTP_SECRET)) "저장됨 · 바꿀 때만 입력" else "예: JBSWY3DPEHPK3PXP…", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        otpStatus = TextView(this).apply { textSize = 13f; setPadding(0, px(6), 0, 0) }
        col.addView(otpStatus)

        label("Claude API 키 (선택)", if (Secrets.has(this, Secrets.CLAUDE_KEY)) "저장됨 · AI 판단 사용 중" else "없으면 키워드 규칙으로 판단")
        keyField = field("sk-ant-…", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)

        col.addView(Button(this).apply {
            text = "저장"; textSize = 16f
            setOnClickListener { save() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(28) })

        col.addView(Button(this).apply {
            text = "Claude API 키만 삭제"
            setOnClickListener { Secrets.put(this@SetupActivity, Secrets.CLAUDE_KEY, null); toast("Claude API 키 삭제됨"); finish() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(8) })

        col.addView(Button(this).apply {
            text = "저장된 정보 모두 삭제"; setTextColor(Color.parseColor("#cf222e"))
            setOnClickListener { Secrets.clearAll(this@SetupActivity); toast("모두 삭제됨"); finish() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(8) })

        col.addView(TextView(this).apply {
            gravity = Gravity.START; textSize = 12f; setTextColor(Color.parseColor("#656d76")); setPadding(0, px(20), 0, 0)
            text = "유출이 의심되면 iam2.kaist.ac.kr에서 비밀번호 변경 + OTP 키 재발급을 하세요. 저장된 정보가 즉시 무효가 됩니다."
        })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    private fun updateOtpStatus() {
        val typed = otpField.text.toString().trim()
        val secret = if (typed.isNotEmpty()) typed else Secrets.get(this, Secrets.OTP_SECRET)
        if (secret.isNullOrEmpty()) { otpStatus.text = ""; return }
        if (!Totp.isValid(secret)) {
            otpStatus.setTextColor(Color.parseColor("#cf222e"))
            otpStatus.text = "키 형식이 올바르지 않습니다 (영문 대문자 A–Z, 숫자 2–7)"
            return
        }
        otpStatus.setTextColor(Color.parseColor("#1a7f37"))
        otpStatus.text = "현재 코드 ${Totp.code(secret)} (${Totp.secondsLeft()}초 남음) — Google OTP 앱 숫자와 같으면 정상"
    }

    private fun save() {
        val id = idField.text.toString().trim()
        val pw = pwField.text.toString()
        val otp = otpField.text.toString().trim()
        val key = keyField.text.toString().trim()
        if (id.isEmpty()) return toast("아이디를 입력하세요")
        if (pw.isEmpty() && !Secrets.has(this, Secrets.PORTAL_PW)) return toast("비밀번호를 입력하세요")
        if (otp.isEmpty() && !Secrets.has(this, Secrets.OTP_SECRET)) return toast("OTP 키를 입력하세요")
        if (otp.isNotEmpty() && !Totp.isValid(otp)) return toast("OTP 키 형식이 올바르지 않습니다")

        Secrets.put(this, Secrets.PORTAL_ID, id)
        if (pw.isNotEmpty()) Secrets.put(this, Secrets.PORTAL_PW, pw)
        if (otp.isNotEmpty()) Secrets.put(this, Secrets.OTP_SECRET, Totp.normalize(otp))
        if (key.isNotEmpty()) Secrets.put(this, Secrets.CLAUDE_KEY, key)
        Store.setFlag(this, "loginBlocked", false)
        Store.setFlag(this, "loginFailNotified", false)
        Scheduler.runNow(this, "manual")
        toast("저장됨 · 확인을 시작합니다")
        finish()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onResume() { super.onResume(); handler.post(tick) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }
}
