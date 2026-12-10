package app.kaistnotice

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class SessionExpired(msg: String = "portal session expired") : Exception(msg)
class DeletedPost : Exception("deleted post")

/**
 * KAIST 포털 공지 API.
 * 구조 출처: SPARCS new-ara-api (apps/kaist/portal/crawler.py),
 *           CS350_KaistEvents (backend/src/kaist_sync.py) — 2026-12 기준.
 */
object Portal {
    const val BASE = "https://portal.kaist.ac.kr"
    const val BOARD_PAGE = "$BASE/kaist/portal/board/ntc/0"

    fun listUrl(page: Int) = "$BASE/wz/api/board/recents?menuNo=21&pageIndex=$page"
    /** 최근 공지 n개를 한 번에 (recordCountPerPage는 다른 공개 프로젝트가 쓰는 방식) */
    fun recentUrl(n: Int) = "$BASE/wz/api/board/recents?menuNo=21&pageIndex=1&recordCountPerPage=$n"
    fun detailUrl(id: Long) = "$BASE/wz/api/board/recents/$id"
    fun viewUrl(boardNo: Long, id: Long) = "$BASE/kaist/portal/board/ntc/$boardNo#$id"

    /** authProbe=true(목록 API): 4xx/5xx JSON 응답도 '로그인 안 됨'으로 본다. 포털은 세션이 없을 때 500을 돌려준다. */
    private fun get(ctx: Context, url: String, authProbe: Boolean = false): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = false // 로그인 페이지로 튕기면 = 세션 만료
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("User-Agent", WebSettings.getDefaultUserAgent(ctx))
            conn.setRequestProperty("Referer", BOARD_PAGE)
            CookieManager.getInstance().getCookie(BASE)?.let { conn.setRequestProperty("Cookie", it) }
            val code = conn.responseCode
            if (code in 300..399 || code == 401 || code == 403) throw SessionExpired("HTTP $code")
            val ct = conn.contentType ?: ""
            val body = (if (code >= 400) conn.errorStream else conn.inputStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (!ct.contains("json", ignoreCase = true)) {
                if (body.contains("서비스 이용에 불편을 드려 죄송합니다")) throw DeletedPost()
                throw SessionExpired("non-JSON response (HTTP $code)")
            }
            if (code >= 400) {
                Store.diag(ctx, "portal: HTTP $code (${url.substringAfter("/wz/api/")}): ${body.take(200).replace('\n', ' ')}")
                if (authProbe) throw SessionExpired("HTTP $code")
                throw RuntimeException("portal HTTP $code")
            }
            return body
        } finally {
            conn.disconnect()
        }
    }

    /** 공지 목록 한 페이지 (10개). 오래된 순서가 아니라 최신 순서. */
    /** 쪽 단위 목록 (쪽 번호와 한 쪽 크기 모두 포털이 지원함: 2026-12 확인) */
    fun listPaged(ctx: Context, page: Int, size: Int): List<JSONObject> {
        val root = JSONObject(get(ctx, "$BASE/wz/api/board/recents?menuNo=21&pageIndex=$page&recordCountPerPage=$size", authProbe = true))
        val arr: JSONArray = root.optJSONArray("data") ?: JSONArray()
        return List(arr.length()) { arr.getJSONObject(it) }
    }

    fun listRecent(ctx: Context, n: Int): List<JSONObject> {
        val root = JSONObject(get(ctx, recentUrl(n), authProbe = true))
        val arr: JSONArray = root.optJSONArray("data") ?: JSONArray()
        return List(arr.length()) { arr.getJSONObject(it) }
    }

    fun listPage(ctx: Context, page: Int): List<JSONObject> {
        val root = JSONObject(get(ctx, listUrl(page), authProbe = true))
        val arr: JSONArray = root.optJSONArray("data") ?: JSONArray()
        return List(arr.length()) { arr.getJSONObject(it) }
    }

    /** 공지 본문. 삭제된 글이면 null */
    fun detail(ctx: Context, id: Long): JSONObject? = try {
        val root = JSONObject(get(ctx, detailUrl(id)))
        root.optJSONObject("data") ?: root
    } catch (e: DeletedPost) {
        null
    }

    /** 세션이 살아 있는지 (목록 1페이지가 JSON으로 오면 OK) */
    fun sessionAlive(ctx: Context): Boolean = try {
        listPage(ctx, 1); true
    } catch (e: SessionExpired) {
        false
    }

    fun htmlToText(html: String): String = html
        .replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
        .replace(Regex("(?i)<br\\s*/?>|</(p|div|tr|li|h\\d)>"), "\n")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\\n\\s*\\n+"), "\n")
        .trim()
}
