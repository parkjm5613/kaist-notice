package app.kaistnotice

import android.content.Context
import org.json.JSONObject

data class Judgement(
    val category: String,        // 분류 id | none
    val paid: Boolean?,          // 보수 있음/없음/미상
    val undergradOk: Boolean = true,
    val role: String = "",
    val pay: String = "",
    val deadline: String = "",
    val reason: String = "",
    val by: String = "ai",       // ai | wait(AI 대기) | none(항목 없음) | list(목록만)
    val payRule: String = Category.PAY_REQUIRED,
    val engine: String = "",     // Claude | Gemini (AI가 판단했을 때)
    val review: Boolean = false, // 예전 버전의 '확인 필요' (더 이상 만들지 않음)
    val aiPending: Boolean = false // AI를 못 불러 아직 판단하지 않음 → AI를 쓸 수 있을 때 판단
) {
    /** 알림 조건: 분류에 해당하고, 분류의 보수 조건을 만족. 학부생 불가 명시는 제외 */
    val notify: Boolean
        get() = when {
            review -> false
            !undergradOk -> false
            category == "none" || category.isBlank() -> false
            payRule == Category.PAY_REQUIRED -> paid == true
            payRule == Category.PAY_NOT_UNPAID -> paid != false
            else -> true
        }
}

/**
 * 공지 판단은 언제나 AI만 한다 (키워드·규칙 판단 없음).
 * AI를 쓸 수 없으면(키 없음·사용 한도 도달·오류) 판단하지 않고 '대기'로 두었다가, 쓸 수 있을 때 판단한다.
 */
object Classifier {
    private fun systemPrompt(cats: List<Category>): String {
        val lines = cats.joinToString("\n") { "- \"${it.id}\": 「${it.name}」 — ${it.criteria}" }
        val ids = (cats.map { it.id } + "none").joinToString("|")
        return """너는 KAIST 포털 공지를 분류한다. 사용자는 KAIST 학부 1학년이다.
아래 공지를 읽고 JSON 하나만 출력하라. 다른 텍스트 금지.

category: 아래 분류 중 공지가 해당하는 것의 id. 어디에도 해당하지 않으면 "none".
$lines
여러 분류에 해당하면 가장 구체적으로 맞는 하나를 고른다. 키워드가 아니라 공지의 실제 내용과 맥락으로 판단한다.

paid: 보수(시급, 수당, 활동비, 장학금 지급, 사례비, 인건비 등)를 준다는 내용이 있으면 true, 무보수가 명시되면 false, 언급 없으면 null.
undergrad_ok: 학부생 지원 불가(대학원생만 등)가 명시되면 false, 아니면 true.

형식: {"category":"$ids","paid":true|false|null,"undergrad_ok":true|false,"role":"역할 한 줄","pay":"보수 정보 한 줄 또는 빈 문자열","deadline":"마감일 또는 빈 문자열","reason":"판단 근거 한 줄"}"""
    }

    const val DEFAULT_MODEL = "claude-haiku-5-5"

    private fun ai(ctx: Context, cats: List<Category>, board: String, dept: String, title: String, body: String): Judgement {
        val engine = Ai.provider(ctx)?.label ?: ""
        val text = Ai.complete(ctx, systemPrompt(cats),
            listOf(Ai.Msg("user", "게시판: $board\n작성부서: $dept\n제목: $title\n\n본문:\n${body.take(4000)}")),
            maxTokens = 400, json = true, claudeModel = Ai.claudeModel(ctx, DEFAULT_MODEL), geminiModel = Ai.geminiChoice(ctx))
        val m = Regex("\\{[\\s\\S]*\\}").find(text) ?: throw RuntimeException("AI reply is not JSON: ${text.take(120)}")
        val j = JSONObject(m.value)
        val id = j.optString("category", "none")
        val cat = cats.firstOrNull { it.id == id }
        return Judgement(
            category = cat?.id ?: "none",
            paid = if (j.isNull("paid") || !j.has("paid")) null else j.optBoolean("paid"),
            undergradOk = j.optBoolean("undergrad_ok", true),
            role = j.optString("role"),
            pay = j.optString("pay"),
            deadline = j.optString("deadline"),
            reason = j.optString("reason"),
            by = "ai",
            payRule = cat?.pay ?: Category.PAY_REQUIRED,
            engine = engine
        )
    }

    /** AI를 쓸 수 없어 아직 판단하지 않은 상태 (알림 탭에 올리지 않음) */
    fun waiting(reason: String) = Judgement("none", null, reason = reason, by = "wait", aiPending = true)

    fun classify(ctx: Context, board: String, dept: String, title: String, body: String): Judgement {
        val cats = Store.categories(ctx)
        if (cats.isEmpty()) return Judgement("none", null, reason = "항목 없음", by = "none")
        if (Ai.provider(ctx) == null) return waiting("AI 키 없음")
        return try {
            ai(ctx, cats, board, dept, title, body)
        } catch (e: Exception) {
            Store.diag(ctx, "classify: AI unavailable, wait: ${e.message?.take(160)}")
            waiting("AI 판단 대기")
        }
    }
}
