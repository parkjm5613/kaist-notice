package app.kaistnotice

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class Judgement(
    val category: String,        // work | teach | none
    val paid: Boolean?,          // 보수 있음/없음/미상
    val undergradOk: Boolean = true,
    val role: String = "",
    val pay: String = "",
    val deadline: String = "",
    val reason: String = "",
    val by: String = "rule",     // ai | rule | filter
    val requirePaid: Boolean = true
) {
    /** 알림 조건: 교내 근로(무보수 명시 아님) 또는 두 번째 분류(보수 조건은 분류 설정에 따름). 학부생 불가 명시는 제외 */
    val notify: Boolean
        get() = when {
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

    private fun ai(apiKey: String, model: String, cat: Category, board: String, dept: String, title: String, body: String): Judgement {
        val req = JSONObject()
            .put("model", model)
            .put("max_tokens", 400)
            .put("system", systemPrompt(cat))
            .put("messages", org.json.JSONArray().put(JSONObject()
                .put("role", "user")
                .put("content", "게시판: $board\n작성부서: $dept\n제목: $title\n\n본문:\n${body.take(4000)}")))
        val conn = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("x-api-key", apiKey)
            conn.setRequestProperty("anthropic-version", "2023-06-01")
            conn.setRequestProperty("content-type", "application/json")
            conn.outputStream.use { it.write(req.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code >= 400) conn.errorStream else conn.inputStream).bufferedReader().use { it.readText() }
            if (code >= 400) throw RuntimeException("Claude API $code: ${text.take(150)}")
            val content = JSONObject(text).getJSONArray("content")
            val out = StringBuilder()
            for (i in 0 until content.length()) out.append(content.getJSONObject(i).optString("text"))
            val m = Regex("\\{[\\s\\S]*\\}").find(out) ?: throw RuntimeException("Claude 응답 파싱 실패")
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
                requirePaid = cat.requirePaid
            )
        } finally {
            conn.disconnect()
        }
    }

    fun classify(ctx: Context, board: String, dept: String, title: String, body: String): Judgement {
        val cat = Store.category(ctx)
        if (!prefilter(title, body, cat)) return Judgement("none", null, reason = "키워드 사전필터 불통과", by = "filter")
        val key = Secrets.get(ctx, Secrets.CLAUDE_KEY)
        if (!key.isNullOrBlank()) {
            try {
                return ai(key, DEFAULT_MODEL, cat, board, dept, title, body)
            } catch (e: Exception) {
                Store.diag(ctx, "classify: AI failed, fallback to rules: ${e.message}")
                return rules(title, body, cat).copy(reason = "AI 실패, 규칙 판단")
            }
        }
        return rules(title, body, cat)
    }
}
