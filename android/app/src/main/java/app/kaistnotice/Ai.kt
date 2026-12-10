package app.kaistnotice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * AI 호출 한 곳으로 모음. 키가 있는 쪽을 쓰고, 둘 다 있으면 계정 설정에서 고른 쪽을 쓴다.
 * 키는 이 파일 안에서만 쓰고 웹 화면으로는 절대 나가지 않는다.
 */
object Ai {
    enum class Provider(val label: String) { CLAUDE("Claude"), GEMINI("Gemini") }

    class Msg(val role: String, val text: String)   // role: user | assistant

    /** code: HTTP 상태 (네트워크 오류는 0) */
    class AiException(val code: Int, message: String) : RuntimeException(message)

    /** 키가 하나면 그것, 둘 다 있으면 계정 설정에서 고른 쪽 (기본 Gemini) */
    fun provider(ctx: Context): Provider? {
        val claude = !Secrets.get(ctx, Secrets.CLAUDE_KEY).isNullOrBlank()
        val gemini = !Secrets.get(ctx, Secrets.GEMINI_KEY).isNullOrBlank()
        return when {
            claude && gemini -> if (Store.aiPrefer(ctx) == "claude") Provider.CLAUDE else Provider.GEMINI
            claude -> Provider.CLAUDE
            gemini -> Provider.GEMINI
            else -> null
        }
    }

    /** 시스템 지시 + 대화로 답 한 개를 받음. json=true면 JSON 하나만 달라고 요청 */
    fun complete(ctx: Context, system: String, msgs: List<Msg>, maxTokens: Int, json: Boolean, claudeModel: String): String {
        return when (provider(ctx)) {
            Provider.CLAUDE -> claude(Secrets.get(ctx, Secrets.CLAUDE_KEY)!!, claudeModel, system, msgs, maxTokens)
            Provider.GEMINI -> gemini(ctx, Secrets.get(ctx, Secrets.GEMINI_KEY)!!, system, msgs, json)
            null -> throw AiException(-1, "no key")
        }
    }

    private fun post(url: String, headers: Map<String, String>, body: JSONObject, timeoutMs: Int): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = timeoutMs
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.setRequestProperty("content-type", "application/json")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code >= 400) conn.errorStream else conn.inputStream)?.bufferedReader()?.use { it.readText() } ?: ""
            return code to text
        } catch (e: java.io.IOException) {
            throw AiException(0, "network: ${e.message}")
        } finally {
            conn.disconnect()
        }
    }

    // ---------------- Claude ----------------
    private fun claude(key: String, model: String, system: String, msgs: List<Msg>, maxTokens: Int): String {
        val arr = JSONArray()
        msgs.forEach { arr.put(JSONObject().put("role", it.role).put("content", it.text)) }
        val req = JSONObject().put("model", model).put("max_tokens", maxTokens).put("system", system).put("messages", arr)
        val (code, text) = post("https://api.anthropic.com/v1/messages",
            mapOf("x-api-key" to key, "anthropic-version" to "2023-06-01"), req, 90_000)
        if (code >= 400) throw AiException(code, "Claude HTTP $code: ${text.take(200)}")
        val content = JSONObject(text).getJSONArray("content")
        val out = StringBuilder()
        for (i in 0 until content.length()) out.append(content.getJSONObject(i).optString("text"))
        return out.toString()
    }

    // ---------------- Gemini (무료 등급 포함) ----------------
    // 모델 이름이 자주 바뀌어서 '최신 Flash' 별칭을 먼저 쓰고, 없으면 다음 후보로. 되는 이름은 기억해 둠
    private val GEMINI_MODELS = listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-flash-latest", "gemini-3.5-flash",
        "gemini-flash-lite-latest", "gemini-2.5-flash")
    private const val MIN_GAP_MS = 4_500L          // 무료 등급 분당 요청 한도에 걸리지 않도록 간격 두기
    private val gate = Any()
    @Volatile private var lastCallAt = 0L

    private fun gemini(ctx: Context, key: String, system: String, msgs: List<Msg>, json: Boolean): String {
        val contents = JSONArray()
        msgs.forEach {
            contents.put(JSONObject()
                .put("role", if (it.role == "assistant") "model" else "user")
                .put("parts", JSONArray().put(JSONObject().put("text", it.text))))
        }
        val gen = JSONObject().put("maxOutputTokens", 8192)   // 생각(thinking) 토큰까지 포함되므로 넉넉히
        if (json) gen.put("responseMimeType", "application/json")
        val req = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents)
            .put("generationConfig", gen)

        val remembered = Store.getStatus(ctx, "geminiModel")
        val order = (listOf(remembered) + GEMINI_MODELS).filter { it.isNotBlank() }.distinct()
        var last: AiException? = null
        for (model in order) {
            try {
                val out = geminiCall(key, model, req)
                if (model != remembered) {
                    Store.setStatus(ctx, "geminiModel", model)
                    Store.diag(ctx, "ai: gemini model = $model")
                }
                return out
            } catch (e: AiException) {
                last = e
                // 모델이 없거나(404), 새 형식(AQ.) 키를 받지 않는 예전 모델(401)이면 다음 후보로
                val skip = e.code == 404 || e.code == 500 || e.code == 503 ||
                    (e.code == 401 && e.message?.contains("ACCESS_TOKEN_TYPE_UNSUPPORTED") == true)
                if (!skip) throw e
                Store.diag(ctx, "ai: gemini model unusable (${e.code}): $model")
            }
        }
        throw last ?: AiException(404, "no gemini model available")
    }

    private fun geminiCall(key: String, model: String, req: JSONObject): String {
        var retried = false
        while (true) {
            synchronized(gate) {
                val wait = lastCallAt + MIN_GAP_MS - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                lastCallAt = System.currentTimeMillis()
            }
            val (code, text) = post("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent",
                mapOf("x-goog-api-key" to key), req, 120_000)
            if ((code == 500 || code == 503) && !retried) { retried = true; Thread.sleep(2_500); continue }
            if (code == 429 && !retried) {
                val delay = retryDelaySec(text)
                if (delay in 1..45) { retried = true; Thread.sleep(delay * 1000L + 500); continue }
            }
            if (code >= 400) throw AiException(code, "Gemini HTTP $code ($model): ${text.take(300)}")
            val root = JSONObject(text)
            val cands = root.optJSONArray("candidates")
            if (cands == null || cands.length() == 0) {
                throw AiException(200, "Gemini empty ($model): ${root.optJSONObject("promptFeedback")?.optString("blockReason") ?: "no candidates"}")
            }
            val c = cands.getJSONObject(0)
            val parts = c.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
            val out = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (!p.optBoolean("thought", false)) out.append(p.optString("text"))
            }
            if (out.isBlank()) throw AiException(200, "Gemini no text ($model): finishReason=${c.optString("finishReason")}")
            return out.toString()
        }
    }

    /** 429 응답의 RetryInfo.retryDelay ("17s") → 초 */
    private fun retryDelaySec(body: String): Int {
        return try {
            val details = JSONObject(body).optJSONObject("error")?.optJSONArray("details") ?: return 0
            for (i in 0 until details.length()) {
                val d = details.getJSONObject(i)
                val v = d.optString("retryDelay")
                if (v.isNotBlank()) return v.removeSuffix("s").toDouble().toInt().coerceAtLeast(1)
            }
            0
        } catch (e: Exception) { 0 }
    }
}
