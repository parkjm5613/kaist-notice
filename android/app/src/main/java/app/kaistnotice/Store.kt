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
    /** 전체 공지: 가장 최근 100개만 */
    const val MAX_ALL = 100
    /** 알림 탭: 분류마다 가장 최근 10개만 (전체 100개에서 밀려나도 이 10개는 남김) */
    const val PER_CATEGORY = 10
    private const val MAX_KNOWN = 5000
    private const val MAX_DIAG = 60_000

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("state", Context.MODE_PRIVATE)
    private fun noticeFile(ctx: Context) = File(ctx.filesDir, "notices.json")
    private fun diagFile(ctx: Context) = File(ctx.filesDir, "diag.txt")
    private val lock = Any()

    // ---------- 공지 ----------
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

    private fun saveNotices(ctx: Context, list: List<JSONObject>) {
        // 최근 100개 + 분류마다 알림 대상(확인 필요 포함) 최근 10개. 새 공지가 들어오면 가장 오래된 것부터 밀려남
        val sorted = list.sortedByDescending { it.optLong("id") }
        val keepIds = sorted.take(MAX_ALL).map { it.optLong("id") }.toMutableSet()
        sorted.filter { it.optBoolean("notify") || it.optBoolean("review") }
            .groupBy { it.optString("category") }
            .values.forEach { g -> g.take(PER_CATEGORY).forEach { keepIds.add(it.optLong("id")) } }
        val arr = JSONArray()
        sorted.filter { it.optLong("id") in keepIds }.forEach { arr.put(it) }
        val tmp = File(ctx.filesDir, "notices.json.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(noticeFile(ctx))
    }

    fun addNotices(ctx: Context, items: List<JSONObject>) {
        synchronized(lock) {
            val map = LinkedHashMap<Long, JSONObject>()
            loadNotices(ctx).forEach { map[it.optLong("id")] = it }
            items.forEach { map[it.optLong("id")] = it }
            saveNotices(ctx, map.values.toList())
        }
    }

    fun getNotice(ctx: Context, id: Long): JSONObject? = loadNotices(ctx).firstOrNull { it.optLong("id") == id }

    fun markRead(ctx: Context, id: Long) {
        synchronized(lock) {
            val list = loadNotices(ctx)
            list.firstOrNull { it.optLong("id") == id }?.put("read", true) ?: return
            saveNotices(ctx, list)
        }
    }

    // ---------- 이미 본 공지 번호 ----------
    fun knownIds(ctx: Context): MutableSet<Long> =
        (prefs(ctx).getString("known", "") ?: "").split(',').mapNotNull { it.toLongOrNull() }.toMutableSet()

    fun addKnown(ctx: Context, ids: Collection<Long>) {
        val all = knownIds(ctx).apply { addAll(ids) }.sortedDescending().take(MAX_KNOWN)
        prefs(ctx).edit().putString("known", all.joinToString(",")).apply()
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
    /** 저장된 분류 목록 (없으면 기본: 교내 근로, 교육 활동). 예전 버전의 '교육 활동' 단일 설정도 옮겨 옴 */
    fun categories(ctx: Context): List<Category> {
        val p = prefs(ctx)
        val raw = p.getString("categories", null)
        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                val list = (0 until arr.length()).mapNotNull { Category.parse(arr.optJSONObject(it)) }
                    .distinctBy { it.id }
                if (list.isNotEmpty()) return list
            } catch (e: Exception) {}
        }
        val oldTeach = p.getString("category", null)?.let {
            try { Category.parse(JSONObject(it).put("id", Category.TEACH_ID), Category.TEACH) } catch (e: Exception) { null }
        }
        return listOf(Category.WORK, oldTeach ?: Category.TEACH)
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
        val list = categories(ctx).filter { it.id != id }
        if (list.isNotEmpty()) setCategories(ctx, list)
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
