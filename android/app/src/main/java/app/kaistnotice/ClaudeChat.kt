package app.kaistnotice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 설정 탭의 '개인 커스텀' 대화 (Claude 또는 Gemini).
 * API 키는 네이티브에서만 쓰고 웹 화면에는 결과 텍스트만 돌려준다.
 * AI가 <config>{…}</config>를 붙이면 고른 분류의 기준을 바로 바꾼다.
 */
object ClaudeChat {
    const val MODEL = "claude-sonnet-5-5"
    private val CONFIG = Regex("<config>([\\s\\S]*?)</config>")
    private val CHOICES = Regex("<choices>([\\s\\S]*?)</choices>")

    private fun system(cur: Category, others: List<Category>): String {
        val paidLine = when (cur.pay) {
            Category.PAY_REQUIRED -> "required (보수가 확인된 공지만 알림)"
            Category.PAY_NOT_UNPAID -> "not_unpaid (무보수가 명시된 공지만 빼고 알림)"
            else -> "any (보수 조건 없음)"
        }
        val kwLine = when {
            cur.keywords.isNotEmpty() -> cur.keywords.joinToString(", ")
            cur.id == Category.WORK_ID -> "(기본) 근로장학, 학생근로, 아르바이트, 사무·연구 보조 등"
            cur.id == Category.TEACH_ID -> "(기본) 조교, TA, 튜터, 멘토, 강사, 운영요원, 스태프, 진행요원, 도우미, 서포터즈"
            else -> "(없음)"
        }
        val otherLine = others.filter { it.id != cur.id }.joinToString(", ") { "「${it.name}」" }.ifBlank { "(없음)" }
        return """너는 'KAIST 공지 알리미' 안드로이드 앱 안의 도우미다. 사용자는 KAIST 학부 1학년이다.
이 앱은 KAIST 포털 공지를 주기적으로 읽어, 사용자가 정한 분류에 맞는 공지가 올라오면 알림을 보낸다.
지금 이 대화에서 다루는 분류는 「${cur.name}」 하나다. 이름은 사용자가 앱의 '알림' 탭에서 분류 이름을 꾹 눌러 직접 바꾸므로 여기서는 바꾸지 않는다.

현재 「${cur.name}」 설정:
- 기준: ${cur.criteria}
- 보수 조건: $paidLine
- 키워드: $kwLine
다른 분류: $otherLine (겹치지 않게 기준을 정한다)

동작: AI 키가 있으면 사람을 찾는 공지(모집·구함·지원 등)는 거의 전부 다른 AI가 위 '기준' 문장을 읽고 맥락으로 판단한다. 키워드는 AI가 없을 때나 AI 판단이 실패했을 때 쓰는 예비 규칙이다.

할 일:
- 사용자가 원하는 기준을 정확히 파악한다. 판단 결과를 바꿀 만한 부분이 확실하지 않으면 설정을 적용하지 말고 먼저 묻는다.
  확인할 만한 것: 보수가 꼭 있어야 하는지, 학부생·1학년도 지원 가능해야 하는지, 교내만인지 교외도 포함인지, 대상(누구를 돕는/가르치는지), 기간·시간 조건, 빼고 싶은 공지 종류.
- 질문은 한 번에 1~2개만, 짧게 한다. 답하기 쉽게 고를 만한 답을 2~4개 붙인다: 답변 끝에 <choices>["보기1","보기2"]</choices> 형식으로. 사용자는 보기를 눌러 답하거나 직접 쓴다.
- 충분히 분명해지면 이해한 기준을 한 줄로 요약하고, 답변 끝에 이 분류의 새 설정 전체를 아래 형식으로 한 번만 붙인다. 이 태그가 있으면 앱이 즉시 적용한다.
<config>{"criteria":"판단 기준","pay":"any","keywords":["키워드"]}</config>
- criteria: 공지를 분류하는 AI가 읽을 구체적인 설명. 무엇을 포함하고 무엇을 제외하는지 적는다. 300자 이내.
- pay: "required"면 보수가 확인된 것만, "not_unpaid"면 무보수가 명시된 것만 제외, "any"면 보수 조건 없음. 사용자가 보수에 대해 말하지 않았으면 현재 값을 그대로 둔다.
- keywords: 이 분류의 공지 제목·본문에 나올 구체적인 단어 5~15개. 흔한 단어(안내, 공지, 학생, 신청, 모집 등)는 넣지 않는다. 기존 키워드 중 여전히 필요한 것도 넣는다.
- 이름을 바꿔 달라고 하면 config 없이, '알림' 탭에서 분류 이름을 꾹 누르면 바꿀 수 있다고 짧게 안내한다.
- 확인 주기, 계정 같은 다른 설정은 여기서 바꿀 수 없다고 짧게 답한다.
- 한국어로 2~4문장 이내로 간결하게 답한다. 마크다운 제목·표·굵은 글씨는 쓰지 않는다.
- 설정을 적용했다면 무엇이 바뀌었는지 한 줄로 말하고, 받아 둔 최근 공지도 새 기준으로 다시 본다고 알린다.
- 적용한 뒤에도 더 다듬을 만한 점이 있으면 한 가지만 짧게 물어봐도 된다 (보기 포함)."""
    }

    private fun fail(msg: String) = JSONObject().put("ok", false).put("error", msg)

    /** history: [{role:"user"|"assistant", text}] → {ok, text, applied?} 또는 {ok:false, error} */
    fun send(ctx: Context, catId: String, historyJson: String): JSONObject {
        if (Ai.provider(ctx) == null) return fail("nokey")

        // 같은 역할이 이어지면 합치고, 첫 메시지는 user가 되도록 정리 (최근 20개)
        val hist = try { JSONArray(historyJson) } catch (e: Exception) { JSONArray() }
        val items = (0 until hist.length()).mapNotNull { hist.optJSONObject(it) }.takeLast(20)
        val msgs = mutableListOf<Pair<String, StringBuilder>>()
        for (o in items) {
            val role = if (o.optString("role") == "assistant") "assistant" else "user"
            val text = o.optString("text").trim().take(2000)
            if (text.isEmpty()) continue
            if (msgs.isEmpty() && role != "user") continue
            if (msgs.isNotEmpty() && msgs.last().first == role) msgs.last().second.append("\n\n").append(text)
            else msgs.add(role to StringBuilder(text))
        }
        if (msgs.isEmpty() || msgs.last().first != "user") return fail("보낼 메시지가 없어요")

        val cats = Store.categories(ctx)
        val cur = cats.firstOrNull { it.id == catId } ?: return fail("분류를 찾을 수 없어요")
        val out = try {
            Ai.complete(ctx, system(cur, cats), msgs.map { (role, text) -> Ai.Msg(role, text.toString()) },
                maxTokens = 800, json = false, claudeModel = MODEL)
        } catch (e: Ai.AiException) {
            Store.diag(ctx, "chat: ${e.message?.take(200)}")
            if (e.code == 429 && e.until > 0L) {
                // 한도: 화면에서 남은 시간을 보여 주도록 풀리는 시각을 같이 보냄
                return fail("limit").put("limitUntil", e.until).put("daily", e.daily)
                    .put("engine", Ai.provider(ctx)?.label ?: "")
            }
            return fail(when (e.code) {
                0 -> "인터넷 연결을 확인해 주세요"
                400 -> if (e.message?.contains("API_KEY", true) == true) "API 키가 올바르지 않아요" else "요청이 거절됐어요"
                401 -> "API 키가 올바르지 않아요"
                402, 403 -> "API 키 권한이나 결제 상태를 확인해 주세요"
                429 -> "사용 한도에 걸렸어요. 잠시 후 다시 보내 주세요"
                500, 503, 529 -> "AI 서버가 혼잡해요 (${e.code}). 잠시 후 다시 보내 주세요"
                else -> "오류 (${e.code})"
            })
        } catch (e: Exception) {
            Store.diag(ctx, "chat: ${e.javaClass.simpleName}: ${e.message}")
            return fail("응답을 읽지 못했어요")
        }

        var text = out.toString()
        var applied: JSONObject? = null
        val m = CONFIG.find(text)
        if (m != null) {
            val next = try {
                Category.parse(JSONObject(m.groupValues[1].trim()).put("id", cur.id).put("name", cur.name), cur)
            } catch (e: Exception) { null }
            if (next != null) {
                Store.putCategory(ctx, next)
                applied = (Store.category(ctx, cur.id) ?: next).toJson()
                Store.diag(ctx, "chat: category ${cur.id} rules updated (keywords=${next.keywords.size}, pay=${next.pay})")
            }
            text = text.replace(CONFIG, "")
        }
        // 답하기 쉬운 보기 (최대 4개, 짧게)
        val choices = JSONArray()
        CHOICES.find(text)?.let { cm ->
            try {
                val arr = JSONArray(cm.groupValues[1].trim())
                for (i in 0 until minOf(arr.length(), 4)) {
                    val c = arr.optString(i).trim().take(40)
                    if (c.isNotEmpty()) choices.put(c)
                }
            } catch (e: Exception) {}
            text = text.replace(CHOICES, "")
        }
        val res = JSONObject().put("ok", true).put("text", text.trim())
        if (choices.length() > 0) res.put("choices", choices)
        if (applied != null) res.put("applied", applied)
        return res
    }
}
