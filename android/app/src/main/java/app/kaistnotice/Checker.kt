package app.kaistnotice

import android.content.Context
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

private fun JSONObject.str(k: String): String = if (isNull(k)) "" else optString(k, "")

/** 한 번의 확인: 세션 확인 → (필요 시 자동 로그인) → 새 공지 수집·판단·저장·알림 */
object Checker {
    private val mutex = Mutex()
    private const val MAX_PAGES = 5
    /** 과거 공지를 목록 몇 쪽 깊이까지 채울지 */
    private const val BACKFILL_DEPTH = 15
    /** 한 번 확인할 때 과거 공지를 최대 몇 개 처리할지 (AI 무료 한도·작업 시간 고려) */
    private const val BACKFILL_PER_RUN = 30

    suspend fun run(ctx: Context, trigger: String): String = mutex.withLock {
        val app = ctx.applicationContext
        Store.setStatus(app, "running", "1")
        try {
            runLocked(app, trigger)
        } finally {
            Store.setStatus(app, "running", "0")
        }
    }

    /**
     * AI 키를 처음 넣었을 때: 이미 받아 둔 최근 공지를 AI로 다시 판단 (푸시 알림은 보내지 않음).
     * 확인 작업과 겹치지 않도록 같은 잠금 안에서 실행.
     */
    suspend fun rejudge(ctx: Context, limit: Int = 40) = mutex.withLock {
        val app = ctx.applicationContext
        if (Ai.provider(app) == null) return@withLock
        Store.setStatus(app, "rejudging", "1")
        try {
            val recent = Store.loadNotices(app).sortedByDescending { it.optLong("id") }.take(limit)
            Store.diag(app, "rejudge: start (${recent.size} notices, ${Ai.provider(app)?.label})")
            val updated = mutableListOf<JSONObject>()
            for (n in recent) {
                val text = Portal.htmlToText(n.str("html"))
                val j = Classifier.classify(app, n.str("board"), n.str("dept"), n.str("title"), text)
                n.put("category", j.category)
                    .put("paid", j.paid ?: JSONObject.NULL)
                    .put("undergradOk", j.undergradOk)
                    .put("role", j.role).put("pay", j.pay).put("deadline", j.deadline)
                    .put("reason", j.reason).put("by", j.by)
                    .put("engine", j.engine).put("review", j.review)
                    .put("notify", j.notify)
                updated.add(n)
            }
            Store.addNotices(app, updated)
            Store.diag(app, "rejudge: done (notify=${updated.count { it.optBoolean("notify") }}, review=${updated.count { it.optBoolean("review") }})")
        } catch (e: Exception) {
            Store.diag(app, "rejudge: failed: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            Store.setStatus(app, "rejudging", "0")
        }
    }

    private suspend fun runLocked(app: Context, trigger: String): String {
        Store.setStatus(app, "lastAttempt", Store.now())
        if (!Secrets.portalConfigured(app)) {
            Store.setStatus(app, "state", "setup")
            return "계정 정보 미설정"
        }
        val result = try {
            withContext(Dispatchers.IO) { fetch(app) }
        } catch (e: SessionExpired) {
            Store.setStatus(app, "session", "expired")
            if (Store.getFlag(app, "loginBlocked")) {
                Store.setStatus(app, "state", "blocked")
                return "로그인 정보 확인 필요"
            }
            // 방금 로그인에 성공했는데도 '로그인 안 됨'이면 포털 쪽 문제 → 로그인 반복(인증 메일 폭탄) 방지
            if (System.currentTimeMillis() - Store.getLong(app, "lastLoginOk") < 20 * 60_000L) {
                Store.setStatus(app, "state", "error")
                Store.setStatus(app, "lastError", "${Store.now()} portal still rejects session right after login (${e.message})")
                Store.diag(app, "check: session error again within 20 min of login, skip re-login: ${e.message}")
                return "포털 응답 오류"
            }
            val login = headlessLogin(app)
            if (login.ok) Store.setLong(app, "lastLoginOk", System.currentTimeMillis())
            Store.setStatus(app, "lastLogin", "${Store.now()} ${if (login.ok) "성공" else "실패: ${login.reason}"}")
            Store.diag(app, "check: login ${if (login.ok) "ok" else "failed: ${login.code.ifBlank { "unknown" }}"}")
            if (!login.ok) {
                if (login.badCredentials) Store.setFlag(app, "loginBlocked", true)
                Store.setStatus(app, "state", "loginFailed")
                if (!Store.getFlag(app, "loginFailNotified")) {
                    Store.setFlag(app, "loginFailNotified", true)
                    Notifier.status(app, "자동 로그인 실패",
                        if (login.badCredentials) "${login.reason} · 앱 > 설정 > 계정에서 다시 저장하면 재개됩니다."
                        else "앱 > 설정 > '로그인 과정 보기'로 확인하고 진단 정보를 보내 주세요. (${login.reason})")
                }
                return "로그인 실패: ${login.reason}"
            }
            try {
                withContext(Dispatchers.IO) { fetch(app) }
            } catch (e2: Exception) {
                Store.setStatus(app, "state", "error")
                Store.diag(app, "check: fetch failed after login: ${e2.message}")
                return "오류: ${e2.message}"
            }
        } catch (e: Exception) {
            Store.setStatus(app, "state", "error")
            Store.setStatus(app, "lastError", "${Store.now()} ${e.javaClass.simpleName}: ${e.message}")
            Store.diag(app, "check: fetch error (trigger=$trigger): ${e.javaClass.simpleName}: ${e.message}")
            return "오류: ${e.message}"
        }
        Store.setStatus(app, "state", "ok")
        Store.setStatus(app, "session", "ok")
        Store.setStatus(app, "lastCheck", Store.now())
        Store.setStatus(app, "lastResult", result)
        Store.setFlag(app, "loginFailNotified", false)
        Notifier.clearStatus(app)
        return result
    }

    private suspend fun headlessLogin(ctx: Context): LoginResult = withContext(Dispatchers.Main) {
        val web = WebView(ctx)
        web.layout(0, 0, 1080, 2200)
        try {
            LoginDriver(ctx, web).run()
        } catch (e: Exception) {
            LoginResult(false, "예외: ${e.message}", code = "exception: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            web.stopLoading()
            web.destroy()
        }
    }

    private fun fetch(ctx: Context): String {
        val known = Store.knownIds(ctx)
        val firstRun = known.isEmpty()
        val newRows = LinkedHashMap<Long, JSONObject>()

        pages@ for (page in 1..(if (firstRun) 1 else MAX_PAGES)) {
            val rows = Portal.listPage(ctx, page)
            if (rows.isEmpty()) break
            for (r in rows) {
                val id = r.optLong("pstNo")
                if (id == 0L || r.str("delYn") == "Y") continue
                if (id in known) {
                    if (r.str("ntcYn") == "Y") continue // 상단 고정 공지는 건너뛰고 계속
                    break@pages
                }
                newRows.putIfAbsent(id, r)
            }
        }

        val processed = mutableListOf<JSONObject>()
        var hits = 0
        for ((id, row) in newRows.entries.reversed()) { // 오래된 것부터
            val n = buildNotice(ctx, id, row, past = false) ?: continue
            processed.add(n)
            if (n.optBoolean("notify")) { hits++; Notifier.notice(ctx, n) }
        }
        Store.addNotices(ctx, processed)
        Store.addKnown(ctx, newRows.keys)
        if (processed.isNotEmpty()) Store.diag(ctx, "check: new=${processed.size} notify=$hits review=${processed.count { it.optBoolean("review") }}")
        // 새 공지를 다 본 뒤, 남는 시간에 과거 공지도 조금씩 채움 (알림은 보내지 않음)
        try { backfill(ctx) } catch (e: SessionExpired) {
            Store.diag(ctx, "backfill: session expired, will continue next check")
        } catch (e: Exception) {
            Store.diag(ctx, "backfill: ${e.javaClass.simpleName}: ${e.message}")
        }
        return "새 공지 ${processed.size}개 · 알림 ${hits}개"
    }

    /** 목록 한 줄 → 본문을 받아 판단까지 한 공지. 삭제됐거나 본문을 못 받으면 null */
    private fun buildNotice(ctx: Context, id: Long, row: JSONObject, past: Boolean): JSONObject? {
        val d = try {
            Portal.detail(ctx, id)
        } catch (e: SessionExpired) {
            throw e
        } catch (e: Exception) {
            Store.diag(ctx, "check: detail fetch failed id=$id: ${e.message}")
            null
        } ?: return null
        val title = d.str("pstTtl").ifBlank { row.str("pstTtl") }
        val html = d.str("pstCn")
        val text = Portal.htmlToText(html)
        val board = d.optJSONObject("board")?.str("boardNm")?.ifBlank { null } ?: row.str("boardNm")
        val boardNo = d.optLong("boardNo", row.optLong("boardNo"))
        val dept = d.str("pstWrtrDeptNm").ifBlank { row.str("pstWrtrDeptNm") }
        val j = Classifier.classify(ctx, board, dept, title, text)
        return JSONObject()
            .put("id", id).put("boardNo", boardNo).put("board", board)
            .put("title", title).put("dept", dept)
            .put("writer", d.str("pstWrtrNm").ifBlank { row.str("pstWrtrNm") })
            .put("date", d.str("regDt").ifBlank { row.str("regDt") })
            .put("attachments", d.optInt("atchFileCnt", row.optInt("atchFileCnt", 0)))
            .put("html", html)
            .put("url", Portal.viewUrl(boardNo, id))
            .put("category", j.category)
            .put("paid", j.paid ?: JSONObject.NULL)
            .put("undergradOk", j.undergradOk)
            .put("role", j.role).put("pay", j.pay).put("deadline", j.deadline)
            .put("reason", j.reason).put("by", j.by)
            .put("engine", j.engine).put("review", j.review)
            .put("notify", j.notify)
            .put("read", past)                 // 과거 공지는 읽은 것으로 (새 공지 점·배지에 안 섞이게)
            .put("past", past)
            .put("fetchedAt", Store.now())
    }

    /**
     * 과거 공지 채우기: 목록을 1쪽부터 BACKFILL_DEPTH쪽까지 내려가며 아직 없는 공지를 받아 판단.
     * 한 번에 BACKFILL_PER_RUN개까지만 하고, 어디까지 했는지 기억했다가 다음 확인 때 이어서 함.
     */
    private fun backfill(ctx: Context) {
        var page = Store.getLong(ctx, "backfillPage").toInt().coerceAtLeast(1)
        if (page > BACKFILL_DEPTH) return
        val known = Store.knownIds(ctx)
        val todo = LinkedHashMap<Long, JSONObject>()
        while (page <= BACKFILL_DEPTH && todo.size < BACKFILL_PER_RUN) {
            val rows = Portal.listPage(ctx, page)
            if (rows.isEmpty()) { page = BACKFILL_DEPTH + 1; break }
            var pageDone = true
            for (r in rows) {
                val id = r.optLong("pstNo")
                if (id == 0L || r.str("delYn") == "Y" || id in known || todo.containsKey(id)) continue
                if (todo.size >= BACKFILL_PER_RUN) { pageDone = false; break }
                todo[id] = r
            }
            if (pageDone) page++ else break
        }
        Store.setLong(ctx, "backfillPage", page.toLong())
        if (todo.isEmpty()) return
        val done = mutableListOf<JSONObject>()
        val tried = mutableListOf<Long>()
        for ((id, row) in todo) {
            tried.add(id)
            buildNotice(ctx, id, row, past = true)?.let { done.add(it) }
        }
        Store.addNotices(ctx, done)
        Store.addKnown(ctx, tried)
        Store.diag(ctx, "backfill: up to page ${page.coerceAtMost(BACKFILL_DEPTH)}/$BACKFILL_DEPTH added=${done.size} " +
            "notify=${done.count { it.optBoolean("notify") }} review=${done.count { it.optBoolean("review") }}")
    }
}
