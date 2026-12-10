package app.kaistnotice

import org.json.JSONArray
import org.json.JSONObject

/**
 * 알림 분류 하나. 기본 분류는 없고 전부 사용자가 '+'로 만든다.
 * id는 공지에 저장되는 값이라 바뀌지 않는다 ("c" + 시각; 예전 버전에서 만든 것은 다른 id일 수 있음).
 * 이름은 알림 탭에서 꾹 눌러 바꾸고, 기준은 개인 커스텀 대화로 바꾼다.
 */
data class Category(
    val id: String,
    val name: String,
    val criteria: String,
    /** 보수 조건: PAY_REQUIRED(보수 확인된 것만) | PAY_NOT_UNPAID(무보수 명시만 제외) | PAY_ANY(조건 없음) */
    val pay: String,
    val keywords: List<String>
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("criteria", criteria)
        .put("pay", pay)
        .put("requirePaid", pay == PAY_REQUIRED)
        .put("keywords", JSONArray(keywords))

    /** 사용자 키워드로 만든 정규식. 키워드가 없으면 null */
    fun keywordRegex(): Regex? {
        val parts = keywords.map { it.trim() }.filter { it.isNotEmpty() }
            .map { kw -> kw.split(Regex("\\s+")).joinToString("\\s*") { Regex.escape(it) } }
        if (parts.isEmpty()) return null
        return Regex(parts.joinToString("|"), RegexOption.IGNORE_CASE)
    }

    companion object {
        /** 알림 탭의 분류 버튼에 깨지지 않고 들어가는 최대 글자 수 */
        const val NAME_MAX = 8
        const val MAX_COUNT = 12
        const val PAY_REQUIRED = "required"
        const val PAY_NOT_UNPAID = "not_unpaid"
        const val PAY_ANY = "any"

        fun cleanPay(v: String?): String? = when (v?.trim()?.lowercase()) {
            PAY_REQUIRED, "paid" -> PAY_REQUIRED
            PAY_NOT_UNPAID, "notunpaid", "not-unpaid" -> PAY_NOT_UNPAID
            PAY_ANY, "none", "" -> if (v.isNullOrBlank()) null else PAY_ANY
            else -> null
        }

        fun cleanName(s: String): String {
            val t = s.replace(Regex("[\\p{Cntrl}]"), "").replace(Regex("\\s+"), " ").trim()
            val cps = t.codePoints().limit(NAME_MAX.toLong()).toArray()
            return String(cps, 0, cps.size).trim()
        }

        /** 새로 추가하는 분류: 보수 조건 없음, 이름을 키워드로 두고, 기준은 대화로 다듬는다 */
        fun newCustom(name: String): Category = Category(
            id = "c" + System.currentTimeMillis().toString(36),
            name = name,
            criteria = "‘$name’에 해당하는 모집·안내 공지.",
            pay = PAY_ANY,
            keywords = listOf(name)
        )

        /** 저장값 또는 AI가 준 값 → 검증된 Category. 이름이나 기준이 비면 null */
        fun parse(j: JSONObject?, fallback: Category? = null): Category? {
            if (j == null) return null
            val id = j.optString("id").ifBlank { fallback?.id ?: return null }
            val name = cleanName(j.optString("name"))
            val criteria = j.optString("criteria").trim().take(800)
            if (name.isEmpty() || criteria.isEmpty()) return null
            val base = fallback
            val pay = cleanPay(j.optString("pay", "").ifBlank { null })
                ?: when {
                    // 예전 저장값(참/거짓)
                    j.has("requirePaid") -> if (j.optBoolean("requirePaid")) PAY_REQUIRED else PAY_ANY
                    else -> base?.pay ?: PAY_ANY
                }
            val arr = j.optJSONArray("keywords")
            val kws = mutableListOf<String>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val k = arr.optString(i).trim().take(20)
                    if (k.length >= 2 && k !in kws) kws.add(k)
                    if (kws.size >= 20) break
                }
            }
            return Category(id, name, criteria, pay, kws)
        }
    }
}
