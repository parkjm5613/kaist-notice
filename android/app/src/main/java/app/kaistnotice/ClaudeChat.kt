package app.kaistnotice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 설정 탭의 'Claude 판단' 대화.
 * API 키는 네이티브에서만 쓰고 웹 화면에는 결과 텍스트만 돌려준다.
 * Claude가 <config>{…}</config>를 붙이면 두 번째 분류 설정을 바로 바꾼다.
 */
object ClaudeChat {
    const val MODEL = "claude-sonnet-5-5"
    private val CONFIG = Regex("<config>([\\s\\S]*?)</config>")

    private fun system(cur: Category): String {
        val paidLine = if (cur.requirePaid) "보수가 확인된 공지만 알림" else "무보수가 명시된 공지만 빼고 알림"
        val kwLine = if (cur.keywords.isEmpty()) "(기본) 조교, TA, 튜터, 멘토, 강사, 운영요원, 스태프, 진행요원, 도우미, 서포터즈 + 모집/선발/채용"
            else cur.keywords.joinToString(", ")
        return """너는 'KAIST 공지 알리미' 안드로이드 앱 안의 도우미다. 사용자는 KAIST 학부 1학년이다.
이 앱은 KAIST 포털 공지를 주기적으로 읽어 두 종류의 공지가 올라오면 알림을 보낸다.
1) 교내 근로 — 고정. 여기서 바꿀 수 없다.
2) 사용자 지정 분류 — 이 대화로 찾는 기준을 바꿀 수 있다. 이름은 사용자가 앱의 '알림' 탭에서 분류 이름을 꾹 눌러 직접 바꾸므로 여기서는 바꾸지 않는다.

현재 2번 분류:
- 이름: ${cur.name}
- 기준: ${cur.criteria}
- 보수 조건: $paidLine
- 키워드: $kwLine

동작: 새 공지는 먼저 키워드로 거른다(근로 키워드, 이 분류의 키워드, 또는 제목의 '모집'+보수 표현). 걸린 공지만 다른 AI가 위 '기준' 문장을 읽고 판단한다. 키워드에 안 걸리는 공지는 판단 대상이 되지 않는다.

할 일:
- 사용자가 원하는 분류를 파악한다. 애매하면 한 번에 하나만 짧게 묻는다.
- 의도가 분명해지면 답변 끝에 새 설정 전체를 아래 형식으로 한 번만 붙인다. 이 태그가 있으면 앱이 즉시 적용한다.
<config>{"criteria":"판단 기준","require_paid":true,"keywords":["키워드"]}</config>
- criteria: 공지를 분류하는 AI가 읽을 구체적인 설명. 무엇을 포함하고 무엇을 제외하는지 적는다. 300자 이내.
- require_paid: true면 보수가 확인된 것만, false면 무보수가 명시된 것만 제외.
- keywords: 이 분류의 공지 제목·본문에 나올 구체적인 단어 5~15개. 흔한 단어(안내, 공지, 학생, 신청, 모집 등)는 넣지 않는다. 기존 기준을 조금 바꾸는 경우 기존 키워드 중 여전히 필요한 것도 넣는다. 빈 배열이면 위의 (기본) 키워드를 쓴다.
- 이름을 바꿔 달라고 하면 config 없이, '알림' 탭에서 분류 이름을 꾹 누르면 바꿀 수 있다고 짧게 안내한다.
- 교내 근로 분류, 확인 주기, 계정 같은 다른 설정은 여기서 바꿀 수 없다고 짧게 답한다.
- 한국어로 2~4문장 이내로 간결하게 답한다. 마크다운 제목·표·굵은 글씨는 쓰지 않는다.
- 설정을 적용했다면 무엇이 바뀌었는지 한 줄로 말하고, 새 기준은 다음 확인부터 적용된다고 알린다."""
    }

    private fun fail(msg: String) = JSONObject().put("ok", false).put("error", msg)

    /** history: [{role:"user"|"assistant", text}] → {ok, text, applied?} 또는 {ok:false, error} */
    fun send(ctx: Context, historyJson: String): JSONObject {
        val key = Secrets.get(ctx, Secrets.CLAUDE_KEY)
        if (key.isNullOrBlank()) return fail("nokey")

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

        val arr = JSONArray()
        msgs.forEach { (role, text) -> arr.put(JSONObject().put("role", role).put("content", text.toString())) }
        val cur = Store.category(ctx)
        val req = JSONObject()
            .put("model", MODEL)
            .put("max_tokens", 800)
            .put("system", system(cur))
            .put("messages", arr)

        val conn = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        val raw: String = try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 90_000
            conn.setRequestProperty("x-api-key", key)
            conn.setRequestProperty("anthropic-version", "2023-06-01")
            conn.setRequestProperty("content-type", "application/json")
            conn.outputStream.use { it.write(req.toString().toByteArray()) }
            val code = conn.responseCode
            val body = (if (code >= 400) conn.errorStream else conn.inputStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code >= 400) {
                Store.diag(ctx, "chat: Claude API HTTP $code: ${body.take(150)}")
                return fail(when (code) {
                    401 -> "API 키가 올바르지 않아요"
                    402, 403 -> "API 키 권한이나 결제 상태를 확인해 주세요"
                    429 -> "요청이 많아요. 잠시 후 다시 보내 주세요"
                    500, 529 -> "Claude가 혼잡해요. 잠시 후 다시 보내 주세요"
                    else -> "오류 ($code)"
                })
            }
            body
        } catch (e: Exception) {
            return fail("연결 실패: ${e.message ?: "네트워크"}")
        } finally {
            conn.disconnect()
        }

        val out = StringBuilder()
        try {
            val content = JSONObject(raw).getJSONArray("content")
            for (i in 0 until content.length()) out.append(content.getJSONObject(i).optString("text"))
        } catch (e: Exception) {
            return fail("응답을 읽지 못했어요")
        }

        var text = out.toString()
        var applied: JSONObject? = null
        val m = CONFIG.find(text)
        if (m != null) {
            val next = try {
                Category.parse(JSONObject(m.groupValues[1].trim()).put("name", cur.name), cur)
            } catch (e: Exception) { null }
            if (next != null) {
                Store.setCategory(ctx, next)
                applied = Store.category(ctx).toJson()
                Store.diag(ctx, "chat: category rules updated (keywords=${next.keywords.size}, requirePaid=${next.requirePaid})")
            }
            text = text.replace(CONFIG, "")
        }
        val res = JSONObject().put("ok", true).put("text", text.trim())
        if (applied != null) res.put("applied", applied)
        return res
    }
}
