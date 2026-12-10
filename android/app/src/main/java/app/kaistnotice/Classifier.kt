package app.kaistnotice

import android.content.Context
import org.json.JSONObject

data class Judgement(
    val category: String,        // work | teach | none
    val paid: Boolean?,          // 보수 있음/없음/미상
    val undergradOk: Boolean = true,
    val role: String = "",
    val pay: String = "",
    val deadline: String = "",
    val reason: String = "",
    val by: String = "rule",     // ai | rule | filter
    val requirePaid: Boolean = true,
    val engine: String = "",     // Claude | Gemini (AI가 판단했을 때)
    val review: Boolean = false  // AI는 아니라는데 키워드 규칙은 맞다고 본 공지 → 알림 없이 '확인 필요'
) {
    /** 알림 조건: 교내 근로(무보수 명시 아님) 또는 두 번째 분류(보수 조건은 분류 설정에 따름). 학부생 불가 명시는 제외 */
    val notify: Boolean
        get() = when {
            review -> false
            !undergradOk -> false
            category == "work" -> paid != false
            category == "teach" -> if (requirePaid) paid == true else paid != false
            else -> false
        }
}

object Classifier {
    // ---- 규칙 (tests/logic.test.mjs 가 이 정규식을 그대로 읽어 검사) ----
    private val WORK = Regex("근로\\s*장학|근로\\s*학생|학생\\s*근로|국가\\s*근로|교내\\s*근로|아르바이트|알바생?|단기\\s*근로|(사무|업무|행정|연구)\\s*보조")
    private val ROLE = Regex("조교|\\bTA\\b|튜터|tutor|멘토(?!링)|mentor(?!ing)|강사|지도\\s*학생|운영\\s*(요원|인력|스태프)|스태프|staff|진행\\s*요원|보조\\s*인력|도우미|서포터즈", RegexOption.IGNORE_CASE)
    private val RECRUIT = Regex("모집|선발|채용|구인|구합니다|찾습니다|지원\\s*안내|신청\\s*안내")
    private val PAY = Regex("시급|일급|월급|급여|수당|활동비|인건비|사례비|사례금|장학금|강사료|보수|원\\s*지급|만\\s*원|\\d[\\d,]*\\s*원")
    private val LEARNER = Regex("멘티|수강생|참가자|참여자|교육생|수혜자")
    private val UNPAID = Regex("무보수|무급|자원\\s*봉사|보수\\s*없음")
    // AI가 있을 때 본문을 읽혀 볼 공지 (사람을 찾거나 돈·역할 이야기가 있는 공지는 거의 다)
    private val AI_WIDE = Regex("모집|선발|채용|구인|구함|구합니다|모십니다|찾습니다|지원|신청|참여|보조|도우미|인력|조교|튜터|멘토|강사|알바|근로|수당|활동비|장학|사례|시급|급여|봉사|스태프|요원", RegexOption.IGNORE_CASE)

    /** AI에 보낼 후보인지 (비용 절감용, 넓게). 사용자 키워드가 있으면 기본 역할 키워드 대신 그것을 씀 */
    fun prefilter(title: String, body: String, cat: Category = Category.DEFAULT): Boolean {
        val t = "$title\n$body"
        if (WORK.containsMatchIn(t)) return true
        if (RECRUIT.containsMatchIn(title) && PAY.containsMatchIn(t)) return true
        val kw = cat.keywordRegex()
        return if (kw == null) ROLE.containsMatchIn(t) && RECRUIT.containsMatchIn(t) else kw.containsMatchIn(t)
    }

    fun rules(title: String, body: String, cat: Category = Category.DEFAULT): Judgement {
        val t = "$title\n$body"
        if (WORK.containsMatchIn(title) || (WORK.containsMatchIn(body) && RECRUIT.containsMatchIn(title))) {
            return Judgement("work", if (UNPAID.containsMatchIn(t)) false else true, reason = "근로/아르바이트 키워드")
        }
        val paid = if (UNPAID.containsMatchIn(t)) false else PAY.containsMatchIn(t)
        val kw = cat.keywordRegex()
        if (kw == null) {
            val learnerOnly = LEARNER.containsMatchIn(title) && !ROLE.containsMatchIn(title)
            if (!learnerOnly && ROLE.containsMatchIn(t) && RECRUIT.containsMatchIn(t)) {
                return Judgement("teach", paid, requirePaid = cat.requirePaid,
                    reason = if (paid) "${cat.name} 모집 + 보수 언급" else "${cat.name} 모집, 보수 없음/미상")
            }
        } else if (kw.containsMatchIn(title) || (kw.containsMatchIn(body) && RECRUIT.containsMatchIn(title))) {
            return Judgement("teach", paid, requirePaid = cat.requirePaid, reason = "${cat.name} 키워드")
        }
        return Judgement("none", null, reason = "해당 없음")
    }

    private fun systemPrompt(cat: Category): String = """너는 KAIST 포털 공지를 분류한다. 사용자는 KAIST 학부 1학년이다.
아래 공지를 읽고 JSON 하나만 출력하라. 다른 텍스트 금지.

category:
- "work": 교내에서 돈을 버는 일자리·근로 모집 (근로장학생, 학생근로, 아르바이트, 사무/연구 보조 등). 장학금 수혜 신청은 work가 아니다.
- "teach": 「${cat.name}」 — ${cat.criteria}
- "none": 위 둘 다 아닌 것 (단순 행사 안내 등).
work와 teach에 모두 해당하면 teach.

paid: 보수(시급, 수당, 활동비, 장학금 지급, 사례비, 인건비 등)를 준다는 내용이 있으면 true, 무보수가 명시되면 false, 언급 없으면 null.
undergrad_ok: 학부생 지원 불가(대학원생만 등)가 명시되면 false, 아니면 true.

형식: {"category":"work|teach|none","paid":true|false|null,"undergrad_ok":true|false,"role":"역할 한 줄","pay":"보수 정보 한 줄 또는 빈 문자열","deadline":"마감일 또는 빈 문자열","reason":"판단 근거 한 줄"}"""

    const val DEFAULT_MODEL = "claude-haiku-5-5"

    private fun ai(ctx: Context, cat: Category, board: String, dept: String, title: String, body: String): Judgement {
        val engine = Ai.provider(ctx)?.label ?: ""
        val text = Ai.complete(ctx, systemPrompt(cat),
            listOf(Ai.Msg("user", "게시판: $board\n작성부서: $dept\n제목: $title\n\n본문:\n${body.take(4000)}")),
            maxTokens = 400, json = true, claudeModel = DEFAULT_MODEL)
        val m = Regex("\\{[\\s\\S]*\\}").find(text) ?: throw RuntimeException("AI 응답 파싱 실패")
        val j = JSONObject(m.value)
        return Judgement(
            category = j.optString("category", "none"),
            paid = if (j.isNull("paid") || !j.has("paid")) null else j.optBoolean("paid"),
            undergradOk = j.optBoolean("undergrad_ok", true),
            role = j.optString("role"),
            pay = j.optString("pay"),
            deadline = j.optString("deadline"),
            reason = j.optString("reason"),
            by = "ai",
            requirePaid = cat.requirePaid,
            engine = engine
        )
    }

    fun classify(ctx: Context, board: String, dept: String, title: String, body: String): Judgement {
        val cat = Store.category(ctx)
        val hasAi = Ai.provider(ctx) != null
        // AI가 있으면 넓게(맥락은 AI가 판단), 없으면 규칙용 좁은 필터
        val candidate = if (hasAi) prefilter(title, body, cat) || AI_WIDE.containsMatchIn("$title\n$body") else prefilter(title, body, cat)
        if (!candidate) return Judgement("none", null, reason = "키워드 사전필터 불통과", by = "filter")
        if (!hasAi) return rules(title, body, cat)
        return try {
            val j = ai(ctx, cat, board, dept, title, body)
            val r = rules(title, body, cat)
            // 안전망: AI는 아니라는데 키워드 규칙은 맞다고 보면 버리지 않고 '확인 필요'로 남김 (푸시 알림은 없음)
            if (!j.notify && r.notify) r.copy(review = true, by = "ai", engine = j.engine,
                reason = "AI는 해당 없음으로 봤어요: ${j.reason.ifBlank { "-" }} (키워드로는 해당돼 확인 필요)")
            else j
        } catch (e: Exception) {
            Store.diag(ctx, "classify: AI failed, fallback to rules: ${e.message}")
            rules(title, body, cat).copy(reason = "AI 판단 실패, 키워드로 판단")
        }
    }
}
