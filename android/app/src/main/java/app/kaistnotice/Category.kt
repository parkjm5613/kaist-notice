package app.kaistnotice

import org.json.JSONArray
import org.json.JSONObject

/**
 * 두 번째 알림 분류(기본: '교육 활동')의 이름과 판단 기준.
 * 설정 탭의 Claude 대화로 바꿀 수 있고, '기본 설정'으로 되돌린다.
 */
data class Category(
    val name: String,
    val criteria: String,
    val requirePaid: Boolean,
    val keywords: List<String>
) {
    val isDefault: Boolean get() = this == DEFAULT

    /** 이름을 뺀 판단 기준이 기본값과 같은지 */
    val rulesDefault: Boolean
        get() = criteria == DEFAULT.criteria && requirePaid == DEFAULT.requirePaid && keywords == DEFAULT.keywords

    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("criteria", criteria)
        .put("requirePaid", requirePaid)
        .put("keywords", JSONArray(keywords))
        .put("custom", !rulesDefault)

    /** 사용자 키워드로 만든 정규식. 키워드가 없으면 null (기본 역할 키워드 사용) */
    fun keywordRegex(): Regex? {
        val parts = keywords.map { it.trim() }.filter { it.isNotEmpty() }
            .map { kw -> kw.split(Regex("\\s+")).joinToString("\\s*") { Regex.escape(it) } }
        if (parts.isEmpty()) return null
        return Regex(parts.joinToString("|"), RegexOption.IGNORE_CASE)
    }

    companion object {
        /** 알림 탭의 분류 버튼에 깨지지 않고 들어가는 최대 글자 수 */
        const val NAME_MAX = 8

        fun cleanName(s: String): String {
            val t = s.replace(Regex("[\\p{Cntrl}]"), "").replace(Regex("\\s+"), " ").trim()
            val cps = t.codePoints().limit(NAME_MAX.toLong()).toArray()
            return String(cps, 0, cps.size).trim()
        }

        val DEFAULT = Category(
            name = "교육 활동",
            criteria = "캠프·멘토링·교육 프로그램·수업에서 사용자가 가르치거나 돕는 쪽으로 참여하는 역할 모집 " +
                "(조교, 튜터, 멘토, 강사, 운영요원·스태프 등). 사용자가 배우는 쪽(멘티, 참가자, 수강생, 교육생)인 모집은 제외.",
            requirePaid = true,
            keywords = emptyList()
        )

        /** 저장값 또는 Claude가 준 값 → 검증된 Category. 이름이나 기준이 비면 null */
        fun parse(j: JSONObject?, fallback: Category = DEFAULT): Category? {
            if (j == null) return null
            val name = cleanName(j.optString("name"))
            val criteria = j.optString("criteria").trim().take(800)
            if (name.isEmpty() || criteria.isEmpty()) return null
            val paid = when {
                j.has("requirePaid") -> j.optBoolean("requirePaid", fallback.requirePaid)
                j.has("require_paid") -> j.optBoolean("require_paid", fallback.requirePaid)
                else -> fallback.requirePaid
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
            return Category(name, criteria, paid, kws)
        }
    }
}
