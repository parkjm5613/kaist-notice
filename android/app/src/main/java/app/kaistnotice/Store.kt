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
    private const val MAX_NOTICES = 400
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
        // 알림 대상은 오래 보관, 나머지는 최근 것만
        val sorted = list.sortedByDescending { it.optLong("id") }
        val keep = sorted.filter { it.optBoolean("notify") } +
            sorted.filter { !it.optBoolean("notify") }.take(MAX_NOTICES)
        val arr = JSONArray()
        keep.sortedByDescending { it.optLong("id") }.forEach { arr.put(it) }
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

    /** 두 번째 알림 분류 (Claude 대화로 바꾼 값, 없으면 기본 '교육 활동') */
    fun category(ctx: Context): Category {
        val raw = prefs(ctx).getString("category", null) ?: return Category.DEFAULT
        return try { Category.parse(JSONObject(raw)) ?: Category.DEFAULT } catch (e: Exception) { Category.DEFAULT }
    }
    fun setCategory(ctx: Context, c: Category) {
        if (c.isDefault) resetCategory(ctx) else prefs(ctx).edit().putString("category", c.toJson().toString()).apply()
    }
    fun resetCategory(ctx: Context) = prefs(ctx).edit().remove("category").apply()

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
