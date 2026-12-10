package app.kaistnotice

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
    val pay: String
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("criteria", criteria)
        .put("pay", pay)
        .put("requirePaid", pay == PAY_REQUIRED)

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

        /** 새로 추가하는 분류: 조건 없음. 기준은 대화로 다듬는다 (판단은 언제나 AI) */
        fun newCustom(name: String): Category = Category(
            id = "c" + System.currentTimeMillis().toString(36),
            name = name,
            criteria = "‘$name’에 해당하는 모집·안내 공지.",
            pay = PAY_ANY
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
            return Category(id, name, criteria, pay)
        }
    }
}
