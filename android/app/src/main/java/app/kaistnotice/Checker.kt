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
    private const val NEW_WINDOW = 50        // 확인할 때 받는 최근 공지 수
    private const val FIRST_RUN_NEW = 10     // 첫 실행에서 '새 공지'로 칠 개수
    /** 과거 공지 채우기: 한 번 확인할 때 쓸 시간과 최대 개수 (작업 시간 제한 10분 안에서) */
    private const val BACKFILL_BUDGET_MS = 240_000L
    private const val BACKFILL_MAX = 300
    /** 과거 공지 채우기에서 한 번에 요청할 목록 크기 */
    private const val LIST_MAX = 500

    suspend fun run(ctx: Context, trigger: String): String = mutex.withLock {
        val app = ctx.applicationContext
        Store.setStatus(app, "running", "1")
        try {
            runLocked(app, trigger)
        } finally {
            Store.setStatus(app, "running", "0")
        }
    }

    /** 공지 하나에 판단 결과를 적음 */
    private fun applyJudgement(n: JSONObject, j: Judgement) {
        n.put("category", j.category)
            .put("paid", j.paid ?: JSONObject.NULL)
            .put("undergradOk", j.undergradOk)
            .put("role", j.role).put("pay", j.pay).put("deadline", j.deadline)
            .put("reason", j.reason).put("by", j.by)
            .put("engine", j.engine).put("review", j.review)
            .put("aiPending", j.aiPending)
            .put("notify", j.notify)
    }

    private fun bodyText(ctx: Context, n: JSONObject): String =
        Portal.htmlToText(n.str("html").ifBlank { Store.readBody(ctx, n.optLong("id")) })

    /**
     * AI 키를 넣었거나 분류를 추가·수정했을 때: 받아 둔 공지(검색 범위 안 전부)를 다시 판단.
     * AI가 있으면 '다시 판단할 것'으로 표시만 하고 최신순으로 조금씩 (한도·작업 시간 때문),
     * 없으면 키워드 규칙으로 바로. 다시 판단으로 알림 대상이 돼도 푸시 알림은 보내지 않음.
     */
    suspend fun rejudge(ctx: Context, why: String = "ai key") = mutex.withLock {
        val app = ctx.applicationContext
        Store.setStatus(app, "rejudging", "1")
        try {
            val list = Store.loadNotices(app)
            val hasAi = Ai.provider(app) != null
            Store.diag(app, "rejudge: start ($why, ${list.size} notices, ai=${Ai.provider(app)?.label ?: "none"})")
            for (n in list) {
                if (hasAi) n.put("aiPending", true).put("rejudged", true)
                else applyJudgement(n, Classifier.classify(app, n.str("board"), n.str("dept"), n.str("title"), bodyText(app, n)))
            }
            Store.addNotices(app, list)
            if (hasAi) catchUpAi(app)          // 최신 것부터 한 번 바로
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
        val maxKnown = known.maxOrNull() ?: 0L
        val newRows = LinkedHashMap<Long, JSONObject>()

        // 최근 공지를 한 번에 넉넉히 받음 (목록의 쪽 번호는 포털이 무시하는 경우가 있어 쓰지 않음)
        val rows = Portal.listRecent(ctx, NEW_WINDOW).sortedByDescending { it.optLong("pstNo") }
        Store.diag(ctx, "check: list rows=${rows.size} maxKnown=$maxKnown")
        for (r in rows) {
            val id = r.optLong("pstNo")
            if (id == 0L || r.str("delYn") == "Y" || id in known) continue
            // 새 공지 = 지금까지 본 것보다 최신. 첫 실행은 최신 몇 개만 (나머지는 과거 공지로 채움)
            if (firstRun) { if (newRows.size < FIRST_RUN_NEW) newRows[id] = r }
            else if (id > maxKnown) newRows[id] = r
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
        // AI를 못 불러 키워드로만 판단한 공지를, AI를 다시 쓸 수 있게 되면 AI로 다시 판단
        try { catchUpAi(ctx) } catch (e: SessionExpired) {} catch (e: Exception) {
            Store.diag(ctx, "ai catch-up: ${e.javaClass.simpleName}: ${e.message}")
        }
        // 새 공지를 다 본 뒤, 남는 시간에 과거 공지도 조금씩 채움 (알림은 보내지 않음)
        try { backfill(ctx) } catch (e: SessionExpired) {
            Store.diag(ctx, "backfill: session expired, will continue next check")
        } catch (e: Exception) {
            Store.diag(ctx, "backfill: ${e.javaClass.simpleName}: ${e.message}")
        }
        return "새 공지 ${processed.size}개 · 알림 ${hits}개"
    }

    private const val CATCH_UP_PER_RUN = 30

    /**
     * 키워드로만 판단된 공지(aiPending)를 AI로 다시 판단. 한도가 풀려 있을 때만, 최신순으로.
     * 다시 판단해서 새로 알림 대상이 된 '새 공지'(과거 채우기가 아닌 것)는 그때 알림을 보냄.
     */
    private fun catchUpAi(ctx: Context) {
        if (Ai.provider(ctx) == null || Ai.blockedUntil(ctx) > 0L) return
        val pending = Store.loadNotices(ctx).filter { it.optBoolean("aiPending") }
            .sortedByDescending { it.optLong("id") }.take(CATCH_UP_PER_RUN)
        if (pending.isEmpty()) return
        val updated = mutableListOf<JSONObject>()
        var notified = 0
        for (n in pending) {
            val j = Classifier.classify(ctx, n.str("board"), n.str("dept"), n.str("title"), bodyText(ctx, n))
            if (j.aiPending) break      // 또 한도에 걸림 → 다음 확인 때 이어서
            val wasNotify = n.optBoolean("notify")
            applyJudgement(n, j)
            n.put("aiPending", false)
            if (j.notify && !wasNotify && !n.optBoolean("past") && !n.optBoolean("rejudged")) {
                n.put("read", false)
                Notifier.notice(ctx, n); notified++
            }
            updated.add(n)
        }
        Store.addNotices(ctx, updated)
        Store.diag(ctx, "ai catch-up: judged=${updated.size}/${pending.size} newlyNotified=$notified")
    }

    /** 목록 한 줄 → 본문을 받아 판단까지 한 공지. 삭제됐거나 본문을 못 받으면 null */
    private fun buildNotice(ctx: Context, id: Long, row: JSONObject, past: Boolean, pre: JSONObject? = null): JSONObject? {
        val d = pre ?: try {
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
            .put("aiPending", j.aiPending)
            .put("notify", j.notify)
            .put("read", past)                 // 과거 공지는 읽은 것으로 (새 공지 점·배지에 안 섞이게)
            .put("past", past)
            .put("fetchedAt", Store.now())
    }

    /**
     * 과거 공지 채우기 (알림 없이): 검색 범위 중 가장 먼 기간까지.
     * 1) 최근 공지 LIST_MAX개 목록에서 아직 없는 것 (최신순)
     * 2) 목록이 기간 끝까지 닿지 않으면, 가장 오래된 공지의 '이전 글' 번호를 따라 내려감
     * 한 번에 BACKFILL_BUDGET_MS 동안만 하고, 어디까지 했는지 기억했다가 다음 확인 때 이어서 함.
     */
    private fun backfill(ctx: Context) {
        val start = System.currentTimeMillis()
        val cutoff = start - Store.maxRangeDays(ctx) * 86_400_000L
        val reached = Store.getLong(ctx, "backfillReached")
        if (reached in 1..cutoff) return                  // 이미 기간 끝까지 받음
        val deadline = start + BACKFILL_BUDGET_MS
        val known = Store.knownIds(ctx)
        val done = mutableListOf<JSONObject>()
        val tried = mutableListOf<Long>()
        var count = 0
        fun flush() {
            if (tried.isEmpty()) return
            Store.addNotices(ctx, done); Store.addKnown(ctx, tried)
            known.addAll(tried); done.clear(); tried.clear()
        }

        // 1) 목록
        val rows = Portal.listRecent(ctx, LIST_MAX)
        val listOldest = rows.map { Store.dateMs(it.str("regDt")) }.filter { it > 0 }.minOrNull()
        val cand = rows.filter {
            val id = it.optLong("pstNo")
            val t = Store.dateMs(it.str("regDt"))
            id != 0L && it.str("delYn") != "Y" && id !in known && (t == 0L || t >= cutoff)
        }.sortedByDescending { it.optLong("pstNo") }
        for (r in cand) {
            if (System.currentTimeMillis() > deadline || count >= BACKFILL_MAX) break
            val id = r.optLong("pstNo")
            tried.add(id); count++
            buildNotice(ctx, id, r, past = true)?.let { done.add(it) }
            if (tried.size >= 20) flush()
        }
        flush()
        val listCount = count
        if (count >= cand.size && listOldest != null && listOldest <= cutoff) {
            Store.setLong(ctx, "backfillReached", listOldest)   // 목록만으로 기간 끝까지 닿음
        } else if (count >= cand.size && System.currentTimeMillis() < deadline) {
            // 2) '이전 글'을 따라 더 과거로
            var cur = Store.getLong(ctx, "backfillCursor").takeIf { it > 0 }
                ?: rows.map { it.optLong("pstNo") }.filter { it > 0 }.minOrNull()
                ?: known.minOrNull() ?: return
            var d = Portal.detail(ctx, cur)
            var steps = 0
            while (d != null && System.currentTimeMillis() < deadline && count < BACKFILL_MAX) {
                steps++
                // 글 번호는 시간순으로 커지므로, 이 글보다 작은 번호가 '이전 글'
                val older = listOf(d.optLong("nextPstNo"), d.optLong("prevPstNo")).filter { it in 1 until cur }.maxOrNull()
                if (older == null) { Store.setLong(ctx, "backfillReached", 1L); break }   // 게시판 끝
                val od = try { Portal.detail(ctx, older) } catch (e: SessionExpired) { throw e } catch (e: Exception) { null }
                cur = older
                val t = Store.dateMs(od?.str("regDt"))
                if (t in 1 until cutoff) { Store.setLong(ctx, "backfillReached", t); break }   // 기간 끝
                if (od != null && older !in known) {
                    tried.add(older); count++
                    buildNotice(ctx, older, JSONObject(), past = true, pre = od)?.let { done.add(it) }
                    if (tried.size >= 20) flush()
                }
                d = od ?: break
            }
            flush()
            Store.setLong(ctx, "backfillCursor", cur)
            Store.diag(ctx, "backfill(chain): cursor=$cur steps=$steps")
        }
        if (count > 0 || listCount > 0) Store.diag(ctx, "backfill: rangeDays=${Store.maxRangeDays(ctx)} listRows=${rows.size} " +
            "listOldest=${listOldest?.let { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(it)) } ?: "-"} " +
            "processed=$count in ${(System.currentTimeMillis() - start) / 1000}s")
    }
}
