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
    val by: String = "rule",     // ai | rule | filter
    val payRule: String = Category.PAY_REQUIRED,
    val engine: String = "",     // Claude | Gemini (AI가 판단했을 때)
    val review: Boolean = false, // AI는 아니라는데 키워드 규칙은 맞다고 본 공지 → 알림 없이 '확인 필요'
    val aiPending: Boolean = false // AI를 못 불러 키워드로만 판단함 → 나중에 AI로 다시 판단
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

object Classifier {
    // ---- 규칙 (tests/logic.test.mjs 가 이 정규식을 그대로 읽어 검사) ----
    private val RECRUIT = Regex("모집|선발|채용|구인|구합니다|찾습니다|지원\\s*안내|신청\\s*안내")
    private val PAY = Regex("시급|일급|월급|급여|수당|활동비|인건비|사례비|사례금|장학금|강사료|보수|원\\s*지급|만\\s*원|\\d[\\d,]*\\s*원")
    private val UNPAID = Regex("무보수|무급|자원\\s*봉사|보수\\s*없음")
    // AI가 있을 때 본문을 읽혀 볼 공지 (사람을 찾거나 돈·역할 이야기가 있는 공지는 거의 다)
    private val AI_WIDE = Regex("모집|선발|채용|구인|구함|구합니다|모십니다|찾습니다|지원|신청|참여|보조|도우미|인력|조교|튜터|멘토|강사|알바|근로|수당|활동비|장학|사례|시급|급여|봉사|스태프|요원", RegexOption.IGNORE_CASE)

    /** 규칙으로 이 분류에 해당하는지 (분류의 키워드: 제목에 있거나, 본문에 있고 제목이 모집 공지) */
    private fun ruleHit(c: Category, title: String, body: String): Boolean {
        val kw = c.keywordRegex() ?: return false
        return kw.containsMatchIn(title) || (kw.containsMatchIn(body) && RECRUIT.containsMatchIn(title))
    }

    /** AI 없이 규칙만으로 볼 후보인지 (어느 분류든 키워드가 나오는지) */
    fun prefilter(title: String, body: String, cats: List<Category>): Boolean {
        val t = "$title\n$body"
        return cats.any { c -> c.keywordRegex()?.containsMatchIn(t) == true }
    }

    fun rules(title: String, body: String, cats: List<Category>): Judgement {
        val t = "$title\n$body"
        // 무보수 명시 → false, 보수 언급 → true, 언급 없음 → null (미상)
        val paid: Boolean? = when { UNPAID.containsMatchIn(t) -> false; PAY.containsMatchIn(t) -> true; else -> null }
        for (c in cats) {
            if (!ruleHit(c, title, body)) continue
            return Judgement(c.id, paid, payRule = c.pay,
                reason = if (paid == true) "${c.name} 키워드 + 보수 언급" else "${c.name} 키워드, 보수 없음/미상")
        }
        return Judgement("none", null, reason = "해당 없음")
    }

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
            maxTokens = 400, json = true, claudeModel = DEFAULT_MODEL)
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

    fun classify(ctx: Context, board: String, dept: String, title: String, body: String): Judgement {
        val cats = Store.categories(ctx)
        if (cats.isEmpty()) return Judgement("none", null, reason = "분류 없음", by = "filter")
        val hasAi = Ai.provider(ctx) != null
        // AI가 있으면 넓게(맥락은 AI가 판단), 없으면 규칙용 좁은 필터
        val candidate = prefilter(title, body, cats) || (hasAi && AI_WIDE.containsMatchIn("$title\n$body"))
        if (!candidate) return Judgement("none", null, reason = "키워드 사전필터 불통과", by = "filter")
        if (!hasAi) return rules(title, body, cats)
        return try {
            val j = ai(ctx, cats, board, dept, title, body)
            val r = rules(title, body, cats)
            // 안전망: AI는 아니라는데 키워드 규칙은 맞다고 보면 버리지 않고 '확인 필요'로 남김 (푸시 알림은 없음)
            if (!j.notify && r.notify) r.copy(review = true, by = "ai", engine = j.engine,
                reason = "AI는 해당 없음으로 봤어요: ${j.reason.ifBlank { "-" }} (키워드로는 해당돼 확인 필요)")
            else j
        } catch (e: Exception) {
            Store.diag(ctx, "classify: AI failed, fallback to rules: ${e.message}")
            rules(title, body, cats).copy(reason = "AI 판단 대기 중 (지금은 키워드로 판단)", aiPending = true)
        }
    }
}
