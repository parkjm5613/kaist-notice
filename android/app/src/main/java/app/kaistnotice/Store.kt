package app.kaistnotice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 공지·상태·진단 기록 저장 (앱 전용 저장소) */
object Store {
    private const val MAX_KNOWN = 40_000
    private const val MAX_DIAG = 60_000
    private const val DAY_MS = 86_400_000L
    /** 검색 범위 선택지 (일). 항목·전체 공지 모두 하루~한 달 */
    val RANGE_CHOICES = listOf(1, 3, 7, 30)
    val RANGE_CHOICES_ALL = listOf(1, 3, 7, 30)
    fun rangeChoices(scope: String) = if (scope == "all") RANGE_CHOICES_ALL else RANGE_CHOICES
    const val DEFAULT_ALL_RANGE = 7
    const val DEFAULT_CATEGORY_RANGE = 1      // 항목을 새로 만들면 1일

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("state", Context.MODE_PRIVATE)
    private fun noticeFile(ctx: Context) = File(ctx.filesDir, "notices.json")
    private fun knownFile(ctx: Context) = File(ctx.filesDir, "known.txt")
    private fun bodyDir(ctx: Context) = File(ctx.filesDir, "bodies").apply { mkdirs() }
    private fun bodyFile(ctx: Context, id: Long) = File(bodyDir(ctx), "$id.html")
    private fun diagFile(ctx: Context) = File(ctx.filesDir, "diag.txt")
    private val lock = Any()

    // ---------- 검색 범위 ----------
    /** scope: "all"(전체 공지) 또는 분류 id */
    fun rangeDays(ctx: Context, scope: String): Int {
        val def = if (scope == "all") DEFAULT_ALL_RANGE else DEFAULT_CATEGORY_RANGE
        return prefs(ctx).getInt("range_$scope", def).let { if (it in rangeChoices(scope)) it else def }
    }
    fun setRangeDays(ctx: Context, scope: String, days: Int) {
        if (days in rangeChoices(scope)) prefs(ctx).edit().putInt("range_$scope", days).apply()
    }
    /** 분류 검색 범위 중 가장 먼 것: 이 안의 공지만 AI가 판단 */
    fun maxCategoryRangeDays(ctx: Context): Int = categories(ctx).map { rangeDays(ctx, it.id) }.maxOrNull() ?: 0
    /** 공지를 받아 둬야 하는 가장 먼 기간 (전체 공지와 모든 분류 중 최대) */
    fun maxRangeDays(ctx: Context): Int =
        (listOf(rangeDays(ctx, "all")) + categories(ctx).map { rangeDays(ctx, it.id) }).maxOrNull() ?: DEFAULT_ALL_RANGE

    /** 공지 날짜(포털 regDt, 예: 2026.12.10 09:12:00) → epoch ms. 못 읽으면 0 */
    fun dateMs(s: String?): Long {
        val m = Regex("(\\d{4})\\D(\\d{1,2})\\D(\\d{1,2})(?:\\D+(\\d{1,2})\\D(\\d{2}))?").find(s ?: "") ?: return 0L
        val (y, mo, d) = Triple(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
        val h = m.groupValues[4].toIntOrNull() ?: 0; val mi = m.groupValues[5].toIntOrNull() ?: 0
        return try {
            java.time.LocalDateTime.of(y, mo, d, h, mi).atZone(java.time.ZoneId.of("Asia/Seoul")).toInstant().toEpochMilli()
        } catch (e: Exception) { 0L }
    }
    fun noticeMs(n: JSONObject): Long = dateMs(n.optString("date")).takeIf { it > 0 } ?: dateMs(n.optString("fetchedAt"))
    /**
     * 기간은 달력 날짜가 아니라 지금부터 거슬러 올라간 시간 (공지 등록 시각 기준):
     * 1일 = 24시간, 3일 = 72시간, 일주일 = 168시간, 한 달 = 30 × 24시간.
     * 과거 공지 채우기(cutoff)와 AI 판단 범위(aiCut)도 같은 방식 (지금 − 일수 × 24시간)
     */
    private fun within(n: JSONObject, days: Int, now: Long): Boolean {
        val t = noticeMs(n)
        return t == 0L || now - t <= days * DAY_MS
    }
    /** 전체 공지에 보이는지 */
    fun inAll(ctx: Context, n: JSONObject, now: Long = System.currentTimeMillis()) = within(n, rangeDays(ctx, "all"), now)
    /**
     * 알림 탭(항목)에 보이는지: AI가 알림 대상으로 판단했고, 항목이 있고, 초기화하지 않은 공지.
     * 항목의 알림 공지는 기간이 지나도 없어지지 않음 (검색 범위는 처음 찾을 때만 씀)
     */
    @Suppress("UNUSED_PARAMETER")
    fun inMatch(ctx: Context, n: JSONObject, now: Long = System.currentTimeMillis()): Boolean =
        n.optBoolean("notify") && !n.optBoolean("dismissed") && n.optString("category") in categoryIds(ctx)

    // ---------- 항목 초기화 (알림 공지 비우기, 하루 동안 되돌리기) ----------
    private const val RESTORE_MS = 86_400_000L
    private fun resetRecord(ctx: Context, catId: String): JSONObject? {
        val raw = prefs(ctx).getString("reset_$catId", null) ?: return null
        val j = try { JSONObject(raw) } catch (e: Exception) { return null }
        return j.takeIf { it.optLong("until") > System.currentTimeMillis() }
    }
    /** 되돌릴 수 있는 마감 시각 (없으면 0) */
    fun resetUntil(ctx: Context, catId: String): Long = resetRecord(ctx, catId)?.optLong("until") ?: 0L
    /** {항목 id: 되돌릴 수 있는 마감 시각} */
    fun activeResets(ctx: Context): JSONObject {
        val o = JSONObject()
        categories(ctx).forEach { c -> resetUntil(ctx, c.id).takeIf { it > 0 }?.let { o.put(c.id, it) } }
        return o
    }
    /** 항목의 알림 공지를 모두 비움 (하루 동안은 되돌릴 수 있게 기억). 비운 개수 */
    fun resetCategoryNotices(ctx: Context, catId: String): Int { return synchronized(lock) {
        val now = System.currentTimeMillis()
        val ids = JSONArray()
        resetRecord(ctx, catId)?.optJSONArray("ids")?.let { for (i in 0 until it.length()) ids.put(it.optLong(i)) }  // 하루 안에 또 비우면 합침
        val list = loadNotices(ctx)
        var n = 0
        for (x in list) {
            if (x.optString("category") != catId || !x.optBoolean("notify") || x.optBoolean("dismissed")) continue
            x.put("dismissed", true); ids.put(x.optLong("id")); n++
        }
        prefs(ctx).edit().putString("reset_$catId", JSONObject().put("until", now + RESTORE_MS).put("ids", ids).toString()).apply()
        saveNotices(ctx, list)
        n
    } }
    /** 하루 안이면 초기화를 되돌림. 되돌린 개수 */
    fun restoreCategoryNotices(ctx: Context, catId: String): Int { return synchronized(lock) {
        val rec = resetRecord(ctx, catId) ?: return 0
        val ids = HashSet<Long>()
        rec.optJSONArray("ids")?.let { for (i in 0 until it.length()) ids.add(it.optLong(i)) }
        val list = loadNotices(ctx)
        var n = 0
        for (x in list) if (x.optLong("id") in ids && x.optBoolean("dismissed")) { x.remove("dismissed"); n++ }
        saveNotices(ctx, list)
        prefs(ctx).edit().remove("reset_$catId").apply()
        n
    } }
    fun clearResetRecord(ctx: Context, catId: String) = prefs(ctx).edit().remove("reset_$catId").apply()

    // ---------- 최초 탐색 중인 항목 (이때 찾은 공지도 푸시 알림) ----------
    fun initialCats(ctx: Context): Set<String> = prefs(ctx).getStringSet("initialSearchCats", emptySet())?.toSet() ?: emptySet()
    fun addInitialCat(ctx: Context, id: String) = prefs(ctx).edit().putStringSet("initialSearchCats", initialCats(ctx) + id).apply()
    fun removeInitialCat(ctx: Context, id: String) = prefs(ctx).edit().putStringSet("initialSearchCats", initialCats(ctx) - id).apply()
    fun clearInitialCats(ctx: Context) = prefs(ctx).edit().remove("initialSearchCats").apply()

    /** 지금 있는 분류 id (삭제한 분류의 공지는 알림 탭에서 빠짐). 저장값이 같으면 다시 읽지 않음 */
    @Volatile private var catCache: Pair<String?, Set<String>> = Pair("\u0000", emptySet())
    private fun categoryIds(ctx: Context): Set<String> {
        val raw = prefs(ctx).getString("categories", null)
        val c = catCache
        if (c.first == raw) return c.second
        return categories(ctx).map { it.id }.toSet().also { catCache = Pair(raw, it) }
    }

    // ---------- 공지 (목록은 가볍게, 본문은 공지마다 따로 파일) ----------
    fun loadNotices(ctx: Context): MutableList<JSONObject> {
        synchronized(lock) {
            val f = noticeFile(ctx)
            if (!f.exists()) return mutableListOf()
            return try {
                val arr = JSONArray(f.readText())
                MutableList(arr.length()) { arr.getJSONObject(it) }
            } catch (e: Exception) {
                mutableListOf()
            }
        }
    }

    fun readBody(ctx: Context, id: Long): String = bodyFile(ctx, id).let { if (it.exists()) it.readText() else "" }

    /** 목록만 받아 둔 공지의 본문을 나중에 받았을 때 */
    fun saveBody(ctx: Context, id: Long, html: String) {
        synchronized(lock) {
            bodyFile(ctx, id).writeText(html)
            val list = loadNotices(ctx)
            list.firstOrNull { it.optLong("id") == id }?.let { it.remove("noBody"); saveNotices(ctx, list) }
        }
    }

    /**
     * 보관 규칙 (검색 범위 기준):
     *  - 가장 먼 범위(전체 공지·분류 중 최대) 밖이면 지움
     *  - 본문 파일은 전체 공지 범위 안이거나, 분류 범위 안의 알림 대상·확인 필요일 때만 남김
     */
    private fun saveNotices(ctx: Context, list: List<JSONObject>) {
        val now = System.currentTimeMillis()
        val maxDays = maxRangeDays(ctx)
        val arr = JSONArray()
        val keepBody = HashSet<Long>()
        list.sortedByDescending { it.optLong("id") }.forEach { n ->
            val id = n.optLong("id")
            // 예전 형식(본문이 목록 안에 있음) → 파일로 옮김
            if (n.has("html")) {
                val html = n.optString("html")
                if (html.isNotEmpty()) bodyFile(ctx, id).writeText(html)
                n.remove("html")
            }
            // 항목의 알림 공지는 영원히 보관. 초기화한 공지는 되돌릴 수 있는 하루 동안만 더 보관
            val forever = inMatch(ctx, n, now) ||
                (n.optBoolean("dismissed") && resetUntil(ctx, n.optString("category")) > 0)
            if (!forever && !within(n, maxDays, now)) return@forEach
            arr.put(n)
            if (forever || inAll(ctx, n, now)) keepBody.add(id)
        }
        val tmp = File(ctx.filesDir, "notices.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(noticeFile(ctx))
        bodyDir(ctx).listFiles()?.forEach { f ->
            val id = f.name.removeSuffix(".html").toLongOrNull()
            if (id == null || id !in keepBody) f.delete()
        }
        prefs(ctx).edit().putLong("lg_noticesVersion", now)
            .putLong("lg_aiPendingCount", list.count { it.optBoolean("aiPending") && within(it, maxDays, now) }.toLong()).apply()
    }

    fun addNotices(ctx: Context, items: List<JSONObject>) {
        synchronized(lock) {
            val map = LinkedHashMap<Long, JSONObject>()
            loadNotices(ctx).forEach { map[it.optLong("id")] = it }
            items.forEach { map[it.optLong("id")] = it }
            saveNotices(ctx, map.values.toList())
        }
    }

    /** 범위를 줄였을 때 바로 정리 */
    fun prune(ctx: Context) { synchronized(lock) { saveNotices(ctx, loadNotices(ctx)) } }

    /** 화면용 한 개 (본문 포함) */
    fun getNotice(ctx: Context, id: Long): JSONObject? {
        val n = loadNotices(ctx).firstOrNull { it.optLong("id") == id } ?: return null
        if (!n.has("html")) n.put("html", readBody(ctx, id))
        if (n.optString("html").isBlank()) n.put("noBody", true)
        return n
    }

    fun markRead(ctx: Context, id: Long) {
        synchronized(lock) {
            val list = loadNotices(ctx)
            list.firstOrNull { it.optLong("id") == id }?.put("read", true) ?: return
            saveNotices(ctx, list)
        }
    }

    // ---------- 이미 본 공지 번호 (파일) ----------
    fun knownIds(ctx: Context): MutableSet<Long> {
        val f = knownFile(ctx)
        val raw = if (f.exists()) f.readText() else (prefs(ctx).getString("known", "") ?: "")
        return raw.split(',').mapNotNull { it.trim().toLongOrNull() }.toMutableSet()
    }

    fun addKnown(ctx: Context, ids: Collection<Long>) {
        synchronized(lock) {
            val all = knownIds(ctx).apply { addAll(ids) }.sortedDescending().take(MAX_KNOWN)
            knownFile(ctx).writeText(all.joinToString(","))
            prefs(ctx).edit().remove("known").apply()
        }
    }

    // ---------- 상태 ----------
    fun setStatus(ctx: Context, key: String, value: String) = prefs(ctx).edit().putString("st_$key", value).apply()
    fun getStatus(ctx: Context, key: String): String = prefs(ctx).getString("st_$key", "") ?: ""
    fun setFlag(ctx: Context, key: String, value: Boolean) = prefs(ctx).edit().putBoolean("fl_$key", value).apply()
    fun getFlag(ctx: Context, key: String): Boolean = prefs(ctx).getBoolean("fl_$key", false)

    fun setLong(ctx: Context, key: String, value: Long) = prefs(ctx).edit().putLong("lg_$key", value).apply()
    fun getLong(ctx: Context, key: String): Long = prefs(ctx).getLong("lg_$key", 0L)

    /** 화면 테마: system | light | dark */
    fun themeMode(ctx: Context): String = prefs(ctx).getString("theme", "system") ?: "system"
    fun setThemeMode(ctx: Context, mode: String) = prefs(ctx).edit().putString("theme", mode).apply()

    fun intervalMin(ctx: Context): Int = prefs(ctx).getInt("interval", 15).coerceAtLeast(15)
    fun setIntervalMin(ctx: Context, v: Int) = prefs(ctx).edit().putInt("interval", v.coerceIn(15, 180)).apply()

    // ---------- 알림 분류 목록 ----------
    /** 저장된 분류 목록 (기본 분류 없음: 처음엔 비어 있음) */
    fun categories(ctx: Context): List<Category> {
        val raw = prefs(ctx).getString("categories", null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { Category.parse(arr.optJSONObject(it)) }.distinctBy { it.id }
        } catch (e: Exception) { emptyList() }
    }

    fun setCategories(ctx: Context, list: List<Category>) {
        val arr = JSONArray()
        list.take(Category.MAX_COUNT).forEach { arr.put(it.toJson()) }
        prefs(ctx).edit().putString("categories", arr.toString()).remove("category").apply()
    }

    fun category(ctx: Context, id: String): Category? = categories(ctx).firstOrNull { it.id == id }

    /** 같은 id의 분류를 바꾸거나, 없으면 뒤에 추가 */
    fun putCategory(ctx: Context, c: Category) {
        val list = categories(ctx).toMutableList()
        val i = list.indexOfFirst { it.id == c.id }
        if (i >= 0) list[i] = c else list.add(c)
        setCategories(ctx, list)
    }

    fun removeCategory(ctx: Context, id: String) {
        setCategories(ctx, categories(ctx).filter { it.id != id })
        prefs(ctx).edit().remove("range_$id").apply()
    }

    /** 공지 판단에 쓸 AI: "gemini" | "claude" (둘 다 키가 있을 때만 의미 있음) */
    fun aiPrefer(ctx: Context): String = prefs(ctx).getString("aiPrefer", "gemini") ?: "gemini"
    fun setAiPrefer(ctx: Context, v: String) = prefs(ctx).edit().putString("aiPrefer", if (v == "claude") "claude" else "gemini").apply()

    /** 예전 버전에서 한국어로 남은 기록은 한 번만 비움 (이후 기록은 영어) */
    fun migrateDiag(ctx: Context) {
        if (getFlag(ctx, "diagEnglish")) return
        clearDiag(ctx)
        setFlag(ctx, "diagEnglish", true)
    }

    fun now(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.KOREA).format(Date())

    // ---------- 진단 기록 (비밀번호·OTP 값은 절대 기록하지 않음) ----------
    fun diag(ctx: Context, msg: String) {
        synchronized(lock) {
            val f = diagFile(ctx)
            f.appendText("[${now()}] $msg\n")
            if (f.length() > MAX_DIAG) {
                val text = f.readText()
                f.writeText(text.takeLast(MAX_DIAG / 2))
            }
        }
    }

    fun readDiag(ctx: Context): String = diagFile(ctx).let { if (it.exists()) it.readText() else "" }
    fun clearDiag(ctx: Context) { diagFile(ctx).delete() }
}
