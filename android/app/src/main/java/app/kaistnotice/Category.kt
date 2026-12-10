package app.kaistnotice

import org.json.JSONArray
import org.json.JSONObject

/**
 * 알림 분류 하나 (교내 근로, 교육 활동, 사용자가 추가한 분류).
 * id는 공지에 저장되는 값이라 바뀌지 않는다: "work", "teach", 추가한 분류는 "c" + 시각.
 * 이름은 알림 탭에서 꾹 눌러 바꾸고, 기준은 개인 커스텀 대화로 바꾼다.
 */
data class Category(
    val id: String,
    val name: String,
    val criteria: String,
    /** true: 보수가 확인된 공지만 알림 / false: 무보수가 명시된 공지만 제외 */
    val requirePaid: Boolean,
    val keywords: List<String>
) {
    val builtin: Boolean get() = id == WORK_ID || id == TEACH_ID

    /** 이름을 뺀 판단 기준이 기본값과 같은지 (기본 분류만 해당) */
    val rulesDefault: Boolean
        get() {
            val d = defaultOf(id) ?: return false
            return criteria == d.criteria && requirePaid == d.requirePaid && keywords == d.keywords
        }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("criteria", criteria)
        .put("requirePaid", requirePaid)
        .put("keywords", JSONArray(keywords))
        .put("builtin", builtin)
        .put("custom", !rulesDefault)

    /** 사용자 키워드로 만든 정규식. 키워드가 없으면 null (기본 분류는 내장 규칙 사용) */
    fun keywordRegex(): Regex? {
        val parts = keywords.map { it.trim() }.filter { it.isNotEmpty() }
            .map { kw -> kw.split(Regex("\\s+")).joinToString("\\s*") { Regex.escape(it) } }
        if (parts.isEmpty()) return null
        return Regex(parts.joinToString("|"), RegexOption.IGNORE_CASE)
    }

    companion object {
        const val WORK_ID = "work"
        const val TEACH_ID = "teach"
        /** 알림 탭의 분류 버튼에 깨지지 않고 들어가는 최대 글자 수 */
        const val NAME_MAX = 8
        const val MAX_COUNT = 12

        fun cleanName(s: String): String {
            val t = s.replace(Regex("[\\p{Cntrl}]"), "").replace(Regex("\\s+"), " ").trim()
            val cps = t.codePoints().limit(NAME_MAX.toLong()).toArray()
            return String(cps, 0, cps.size).trim()
        }

        val WORK = Category(
            id = WORK_ID,
            name = "교내 근로",
            criteria = "교내에서 돈을 버는 일자리·근로 모집 (근로장학생, 학생근로, 아르바이트, 사무·연구 보조 등). 장학금을 받는 쪽의 신청 안내는 제외.",
            requirePaid = false,
            keywords = emptyList()
        )
        val TEACH = Category(
            id = TEACH_ID,
            name = "교육 활동",
            criteria = "캠프·멘토링·교육 프로그램·수업에서 사용자가 가르치거나 돕는 쪽으로 참여하는 역할 모집 " +
                "(조교, 튜터, 멘토, 강사, 운영요원·스태프 등). 사용자가 배우는 쪽(멘티, 참가자, 수강생, 교육생)인 모집은 제외.",
            requirePaid = true,
            keywords = emptyList()
        )
        val DEFAULTS = listOf(WORK, TEACH)

        fun defaultOf(id: String): Category? = DEFAULTS.firstOrNull { it.id == id }

        /** 새로 추가하는 분류: 이름을 키워드로 두고, 기준은 대화로 다듬는다 */
        fun newCustom(name: String): Category = Category(
            id = "c" + System.currentTimeMillis().toString(36),
            name = name,
            criteria = "‘$name’에 해당하는 모집·안내 공지.",
            requirePaid = false,
            keywords = listOf(name)
        )

        /** 저장값 또는 AI가 준 값 → 검증된 Category. 이름이나 기준이 비면 null */
        fun parse(j: JSONObject?, fallback: Category? = null): Category? {
            if (j == null) return null
            val id = j.optString("id").ifBlank { fallback?.id ?: TEACH_ID }
            val name = cleanName(j.optString("name"))
            val criteria = j.optString("criteria").trim().take(800)
            if (name.isEmpty() || criteria.isEmpty()) return null
            val base = fallback ?: defaultOf(id)
            val paid = when {
                j.has("requirePaid") -> j.optBoolean("requirePaid", base?.requirePaid ?: false)
                j.has("require_paid") -> j.optBoolean("require_paid", base?.requirePaid ?: false)
                else -> base?.requirePaid ?: false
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
            return Category(id, name, criteria, paid, kws)
        }
    }
}
