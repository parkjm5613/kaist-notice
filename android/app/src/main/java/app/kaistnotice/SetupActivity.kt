package app.kaistnotice

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 계정 정보 입력 화면 (웹이 아닌 네이티브 화면).
 * 입력값은 Keystore로 암호화해 폰에만 저장. 화면 캡처·최근 앱 미리보기 차단(FLAG_SECURE).
 */
class SetupActivity : Activity() {
    private val GEMINI_KEY_URL = "https://aistudio.google.com/app/apikey"
    private val SAVED_HINT = "저장돼 있어요 · 바꿀 때만 입력"
    private val UNSUPPORTED_MAIL = "Gmail·네이버·다음·카카오·네이트·Outlook 메일만 쓸 수 있어요"

    /** 저장할 IMAP 서버: 자동으로 아는 메일이면 ""(자동), 예전에 직접 넣은 서버가 있으면 그것, 둘 다 아니면 null */
    private fun mailHostFor(addr: String): String? =
        if (MailOtpReader.hostFor(addr) != null) "" else Secrets.get(this, Secrets.MAIL_HOST)?.ifBlank { null }

    companion object {
        /** true면 Claude API 키만 입력하는 짧은 화면 */
        const val EXTRA_KEY_ONLY = "key_only"
    }

    private lateinit var idField: EditText
    private lateinit var pwField: EditText
    private lateinit var mailField: EditText
    private lateinit var mailPwField: EditText
    private lateinit var keyField: EditText
    private lateinit var geminiField: EditText
    private lateinit var mailStatus: TextView
    private lateinit var aiStatus: TextView
    private var saveBtn: android.widget.Button? = null
    private var aiTestBtn: android.widget.Button? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Ui.sheetTransitions(this)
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
        fun section(t: String) = text(t, 13f, Ui.faint(ctx), bold = true, top = 30)
        fun label(t: String, sub: String? = null, optional: Boolean = false): TextView? {
            if (optional) {
                // 제목은 굵게, '(선택)'은 흐린 보통 글씨
                val sb = SpannableStringBuilder(t).append("  (선택)")
                sb.setSpan(StyleSpan(Typeface.BOLD), 0, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(Ui.faint(ctx)), t.length, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                text("", 14f, Ui.ink(ctx), top = 18).text = sb
            } else text(t, 14f, Ui.ink(ctx), bold = true, top = 18)
            val subView = if (sub != null) text(sub, 12.5f, Ui.faint(ctx), top = 2) else null
            col.addView(android.view.View(ctx), LinearLayout.LayoutParams(1, px(8)))
            return subView
        }
        fun addField(f: EditText) = col.addView(f, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        fun addButton(b: android.widget.Button, top: Int) =
            col.addView(b, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(top) })
        fun saved(name: String) = Secrets.has(ctx, name)

        fun aiFields() {
            // 발급 주소 (꾹 누르면 복사). 공식 문서의 키 발급 페이지: https://aistudio.google.com/app/apikey
            val gSub = label("Gemini API 키", "aistudio.google.com/app/apikey에서 발급할 수 있어요", optional = true)
            gSub?.setOnLongClickListener { v ->
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Gemini API 키 발급", GEMINI_KEY_URL))
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                // 안드로이드 13부터는 시스템이 복사 알림을 띄움
                if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(ctx, "링크를 복사했어요", Toast.LENGTH_SHORT).show()
                true
            }
            geminiField = Ui.field(ctx, if (saved(Secrets.GEMINI_KEY)) SAVED_HINT else "AQ.…", password = true).also { addField(it) }
            label("Claude API 키", null, optional = true)
            keyField = Ui.field(ctx, if (saved(Secrets.CLAUDE_KEY)) SAVED_HINT else "sk-ant-…", password = true).also { addField(it) }
            // 두 키가 모두 있을 때만 '사용할 AI' 선택을 보여 줌
            val switchBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            col.addView(switchBox, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            switchBox.addView(TextView(ctx).apply {
                text = "사용할 AI"; textSize = 14f; setTextColor(Ui.ink(ctx)); setTypeface(typeface, Typeface.BOLD)
                setPadding(0, px(18), 0, px(8))
            })
            val seg = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                background = Ui.rounded(ctx, Ui.soft(ctx), 12)
                setPadding(px(3), px(3), px(3), px(3))
            }
            val opts = listOf("gemini" to "Gemini", "claude" to "Claude")
            val onColor = if (Ui.isDark(ctx)) 0xFF34343B.toInt() else 0xFFFFFFFF.toInt()
            val views = opts.map { (_, label) ->
                TextView(ctx).apply {
                    text = label; textSize = 14.5f; gravity = Gravity.CENTER
                    setTypeface(typeface, Typeface.BOLD); setPadding(0, px(10), 0, px(10))
                }
            }
            fun paint() {
                val cur = Store.aiPrefer(ctx)
                views.forEachIndexed { i, tv ->
                    val on = opts[i].first == cur
                    tv.background = if (on) Ui.rounded(ctx, onColor, 9) else null
                    tv.setTextColor(if (on) Ui.ink(ctx) else Ui.sub(ctx))
                }
            }
            views.forEachIndexed { i, tv ->
                seg.addView(tv, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                tv.setOnClickListener { Store.setAiPrefer(ctx, opts[i].first); paint() }
            }
            paint()
            switchBox.addView(seg, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            fun refreshSwitch() {
                val both = (saved(Secrets.GEMINI_KEY) || geminiField.text.isNotBlank()) &&
                    (saved(Secrets.CLAUDE_KEY) || keyField.text.isNotBlank())
                switchBox.visibility = if (both) View.VISIBLE else View.GONE
            }
            val watcher = object : TextWatcher {
                override fun afterTextChanged(e: Editable?) = refreshSwitch()
                override fun beforeTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(t: CharSequence?, a: Int, b: Int, c: Int) {}
            }
            geminiField.addTextChangedListener(watcher)
            keyField.addTextChangedListener(watcher)
            refreshSwitch()
            addButton(Ui.button(ctx, "AI 연결 확인", primary = false).also { aiTestBtn = it }.apply {
                setOnClickListener { if (!busy) testAi() }
            }, 12)
            aiStatus = text("", 13f, Ui.sub(ctx), top = 8)
            aiStatus.visibility = View.GONE
        }
        fun clearAiKeys() { Secrets.put(ctx, Secrets.GEMINI_KEY, null); Secrets.put(ctx, Secrets.CLAUDE_KEY, null) }

        if (intent?.getBooleanExtra(EXTRA_KEY_ONLY, false) == true) {
            text("AI 키", 26f, Ui.ink(ctx), bold = true)
            text("공지 판단과 개인 커스텀 대화에 쓰여요. 이 폰의 보안 저장소에 암호화돼 저장돼요.", 13.5f, Ui.sub(ctx), top = 10)
            aiFields()
            addButton(Ui.button(ctx, "저장", primary = true).also { saveBtn = it }.apply {
                setOnClickListener {
                    if (busy) return@setOnClickListener
                    if (geminiField.text.isBlank() && keyField.text.isBlank()) return@setOnClickListener toast("키를 입력해 주세요")
                    // 키를 확인하고, 쓸 수 있으면 저장 → 결과를 이 화면에 보여 준 뒤 닫음
                    checkKeys { ok -> if (ok) aiStatus.postDelayed({ finish() }, 1400) }
                }
            }, 24)
            if (saved(Secrets.CLAUDE_KEY) || saved(Secrets.GEMINI_KEY)) addButton(Ui.button(ctx, "AI 키 모두 삭제", primary = false, textColor = Ui.BAD).apply {
                setOnClickListener { clearAiKeys(); toast("AI 키를 지웠어요"); finish() }
            }, 10)
            val sc = ScrollView(this).apply { addView(col); isFillViewport = true }
            setContentView(sc)
            Ui.edgeToEdge(this, sc)
            return
        }

        text("계정 설정", 26f, Ui.ink(ctx), bold = true)
        text("입력한 정보는 이 폰의 보안 저장소(Android Keystore)로 암호화돼 이 앱 안에만 저장돼요. 포털 정보는 KAIST 로그인 페이지에만, 메일 정보는 메일 서버에만 쓰여요.",
            13.5f, Ui.sub(ctx), top = 10)

        section("KAIST 포털")
        label("아이디")
        idField = Ui.field(ctx, "KAIST 포털 아이디", password = false).also { addField(it) }
        idField.setText(Secrets.get(ctx, Secrets.PORTAL_ID) ?: "")
        label("비밀번호")
        pwField = Ui.field(ctx, if (saved(Secrets.PORTAL_PW)) SAVED_HINT else "포털 비밀번호", password = true).also { addField(it) }

        section("2차 인증 메일")
        label("메일 주소")
        mailField = Ui.field(ctx, "예: name@gmail.com", password = false).also { addField(it) }
        mailField.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        mailField.setText(Secrets.get(ctx, Secrets.MAIL_ADDRESS) ?: "")
        label("메일 앱 비밀번호", if (saved(Secrets.MAIL_PASSWORD)) null else "Gmail은 '앱 비밀번호' 16자리, 네이버는 IMAP 사용 설정 후 비밀번호(2단계 인증 사용 시 앱 비밀번호)")
        mailPwField = Ui.field(ctx, if (saved(Secrets.MAIL_PASSWORD)) SAVED_HINT else "메일 앱 비밀번호", password = true).also { addField(it) }
        addButton(Ui.button(ctx, "메일 연결 확인", primary = false).apply { setOnClickListener { testMail() } }, 12)
        mailStatus = text("", 13f, Ui.sub(ctx), top = 8)

        section("AI 판단")
        aiFields()

        addButton(Ui.button(ctx, "저장", primary = true).also { saveBtn = it }.apply { setOnClickListener { if (!busy) save() } }, 30)
        addButton(Ui.button(ctx, "저장된 정보 모두 삭제", primary = false, textColor = Ui.BAD).apply {
            setOnClickListener { Secrets.clearAll(ctx); toast("모두 지웠어요"); finish() }
        }, 10)


        val scroll = ScrollView(this).apply { addView(col); isFillViewport = true }
        setContentView(scroll)
        Ui.edgeToEdge(this, scroll)
    }

    /** 입력칸 값(없으면 저장된 값)으로 메일 접속만 시험 */
    private fun testMail() {
        val addr = mailField.text.toString().trim()
        val mpw = mailPwField.text.toString()
        if (addr.isEmpty()) return toast("메일 주소를 입력해 주세요")
        if (mpw.isEmpty() && !Secrets.has(this, Secrets.MAIL_PASSWORD)) return toast("메일 앱 비밀번호를 입력해 주세요")
        val host = mailHostFor(addr) ?: return toast(UNSUPPORTED_MAIL)
        // 시험하려면 값이 저장돼 있어야 하므로 메일 정보만 먼저 저장
        Secrets.put(this, Secrets.MAIL_ADDRESS, addr)
        if (mpw.isNotEmpty()) Secrets.put(this, Secrets.MAIL_PASSWORD, mpw)
        Secrets.put(this, Secrets.MAIL_HOST, host)
        mailStatus.setTextColor(Ui.sub(this))
        mailStatus.text = "확인 중…"
        Thread {
            val msg = try {
                MailOtpReader(this).test()
                Ui.OK to "연결 성공"
            } catch (e: javax.mail.AuthenticationFailedException) {
                Ui.BAD to "로그인 거부: 메일 주소나 앱 비밀번호를 확인하세요"
            } catch (e: Exception) {
                Ui.BAD to "실패: ${e.message}"
            }
            runOnUiThread { mailStatus.setTextColor(msg.first); mailStatus.text = msg.second }
        }.start()
    }

    private fun save() {
        val id = idField.text.toString().trim()
        val pw = pwField.text.toString()
        val addr = mailField.text.toString().trim()
        val mpw = mailPwField.text.toString()
        if (id.isEmpty()) return toast("아이디를 입력해 주세요")
        if (pw.isEmpty() && !Secrets.has(this, Secrets.PORTAL_PW)) return toast("비밀번호를 입력해 주세요")
        if (!addr.contains('@')) return toast("메일 주소를 입력해 주세요")
        if (mpw.isEmpty() && !Secrets.has(this, Secrets.MAIL_PASSWORD)) return toast("메일 앱 비밀번호를 입력해 주세요")
        val host = mailHostFor(addr) ?: return toast(UNSUPPORTED_MAIL)

        // 새로 넣은 AI 키가 있으면 먼저 확인 (틀린 키면 저장하지 않고 여기서 알려 줌)
        if (geminiField.text.isNotBlank() || keyField.text.isNotBlank()) {
            checkKeys { ok -> if (ok) aiStatus.postDelayed({ saveAccount(id, pw, addr, mpw, host) }, 1200) }
            return
        }
        saveAccount(id, pw, addr, mpw, host)
    }

    private fun saveAccount(id: String, pw: String, addr: String, mpw: String, host: String) {
        Secrets.put(this, Secrets.PORTAL_ID, id)
        if (pw.isNotEmpty()) Secrets.put(this, Secrets.PORTAL_PW, pw)
        Secrets.put(this, Secrets.MAIL_ADDRESS, addr)
        if (mpw.isNotEmpty()) Secrets.put(this, Secrets.MAIL_PASSWORD, mpw)
        Secrets.put(this, Secrets.MAIL_HOST, host)
        Store.setFlag(this, "loginBlocked", false)
        Store.setFlag(this, "loginFailNotified", false)
        // 메인 화면이 이 확인이 끝날 때까지 지켜보고 결과를 보여 줌
        Store.setStatus(this, "setupSavedAt", Store.now())
        Store.setFlag(this, "watchCheck", true)
        Scheduler.runNow(this, "manual")
        finish()
    }

    /** AI 연결 확인: 입력한 키가 있으면 그 키를(맞으면 저장), 없으면 저장된 키를 시험 */
    private fun testAi() {
        if (geminiField.text.isNotBlank() || keyField.text.isNotBlank()) { checkKeys { }; return }
        val app = applicationContext
        val keys = listOf(Ai.Provider.GEMINI to Secrets.get(app, Secrets.GEMINI_KEY), Ai.Provider.CLAUDE to Secrets.get(app, Secrets.CLAUDE_KEY))
            .filter { !it.second.isNullOrBlank() }
        if (keys.isEmpty()) return toast("AI 키를 입력해 주세요")
        busy = true
        saveBtn?.isEnabled = false; aiTestBtn?.isEnabled = false
        aiStatus.visibility = View.VISIBLE
        aiStatus.setTextColor(Ui.sub(this))
        aiStatus.text = "확인 중…"
        Thread {
            val res = keys.map { (p, k) -> p to Ai.verify(app, p, k!!) }
            res.filter { it.second.first == 0 }.forEach { Ai.clearBlock(app, it.first) }
            val bad = res.any { it.second.first == 2 }
            val lines = res.map { "${it.first.label}: ${it.second.second}" }
            runOnUiThread {
                busy = false
                saveBtn?.isEnabled = true; aiTestBtn?.isEnabled = true
                aiStatus.setTextColor(if (bad) Ui.BAD else Ui.OK)
                aiStatus.text = if (lines.size == 1) lines[0].substringAfter(": ") else lines.joinToString("\n")
            }
        }.start()
    }

    /**
     * 입력한 AI 키를 확인하고, 쓸 수 있는 키만 저장. 결과는 키 입력칸 아래에 보여 줌.
     * 키를 바꾸면 예전 키의 사용 한도 기록은 지움 (새 키는 한도가 따로).
     * done(true): 틀린 키 없이 끝남
     */
    private fun checkKeys(done: (Boolean) -> Unit) {
        val g = geminiField.text.toString().trim()
        val c = keyField.text.toString().trim()
        if (g.isEmpty() && c.isEmpty()) return done(true)
        busy = true
        saveBtn?.isEnabled = false; aiTestBtn?.isEnabled = false
        aiStatus.visibility = View.VISIBLE
        aiStatus.setTextColor(Ui.sub(this))
        aiStatus.text = "AI 키를 확인하는 중…"
        val app = applicationContext
        Thread {
            val hadAi = Ai.provider(app) != null
            val lines = mutableListOf<String>()
            var bad = false
            for ((p, key, name) in listOf(Triple(Ai.Provider.GEMINI, g, Secrets.GEMINI_KEY), Triple(Ai.Provider.CLAUDE, c, Secrets.CLAUDE_KEY))) {
                if (key.isEmpty()) continue
                val (code, msg) = Ai.verify(app, p, key)
                lines.add("${p.label}: $msg")
                if (code == 2) { bad = true; continue }
                Secrets.put(app, name, key)
                if (code == 0) Ai.clearBlock(app, p)
            }
            val ready = Ai.ready(app)
            if (!bad) {
                if (!hadAi && Ai.provider(app) != null) startRejudge()
                else if (ready) Scheduler.runNow(app, "ai key")     // 미뤄 둔 공지 판단을 바로 이어서
            }
            runOnUiThread {
                busy = false
                saveBtn?.isEnabled = true; aiTestBtn?.isEnabled = true
                aiStatus.setTextColor(if (bad) Ui.BAD else Ui.OK)
                aiStatus.text = if (lines.size == 1) lines[0].substringAfter(": ") else lines.joinToString("\n")
                if (!bad) { geminiField.text.clear(); keyField.text.clear() }
                done(!bad)
            }
        }.start()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    /** AI 키를 처음 넣으면 최근 공지를 AI로 다시 판단 (화면을 닫아도 계속) */
    private fun startRejudge() {
        val app = applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { Checker.rejudge(app) }
    }

    override fun finish() { super.finish(); Ui.sheetClosedLegacy(this) }
}
