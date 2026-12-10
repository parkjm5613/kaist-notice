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
    /** 과거 공지 채우기(목록만): 한 번 확인할 때 쓸 최대 시간 */
    private const val BACKFILL_BUDGET_MS = 120_000L
    /** 과거 공지 채우기에서 한 쪽에 받을 목록 크기 */
    private const val PAGE_SIZE = 500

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
     * AI 키를 넣었거나 항목을 추가·수정했을 때: 받아 둔 공지(항목 검색 범위 안 전부)를 다시 판단.
     * '판단 대기'로 표시만 하고, AI를 쓸 수 있을 때 최신순으로 차례로 판단 (키워드 판단은 없음).
     * 다시 판단으로 알림 대상이 돼도 푸시 알림은 보내지 않음.
     */
    suspend fun rejudge(ctx: Context, why: String = "ai key", onlyUnjudged: Boolean = false) = mutex.withLock {
        val app = ctx.applicationContext
        Store.setStatus(app, "rejudging", "1")
        try {
            val list = Store.loadNotices(app)
            Store.diag(app, "rejudge: start ($why, ${list.size} notices, ai=${Ai.provider(app)?.label ?: "none"})")
            val aiCut = System.currentTimeMillis() - Store.maxCategoryRangeDays(app) * 86_400_000L
            for (n in list) {
                // 분류 검색 범위 밖(전체 공지에만 보이는 공지)은 판단하지 않음
                if (Store.noticeMs(n).let { it in 1 until aiCut }) continue
                if (onlyUnjudged && n.optString("by") != "list") continue     // 범위를 넓혔을 때: 목록만 받아 둔 공지만
                if (n.optBoolean("dismissed")) continue                           // 초기화한 공지는 다시 보지 않음
                n.put("aiPending", true).put("rejudged", true).put("review", false)
            }
            Store.addNotices(app, list)
            catchUpAi(app)          // AI를 쓸 수 있으면 최신 것부터 바로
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

    /**
     * 한 번만: 예전 버전이 키워드로 판단했거나(rule), AI에 보내지 않고 걸렀거나(filter), '확인 필요'로 둔 공지를
     * 항목 검색 범위 안에서 전부 AI 판단 대기로 돌림 (푸시 알림 없음)
     */
    private fun migrateAiOnly(ctx: Context) {
        if (Store.getFlag(ctx, "aiOnlyMigrated")) return
        val aiCut = System.currentTimeMillis() - Store.maxCategoryRangeDays(ctx) * 86_400_000L
        val list = Store.loadNotices(ctx)
        var n = 0
        if (Store.categories(ctx).isNotEmpty()) for (x in list) {
            if (Store.noticeMs(x).let { it in 1 until aiCut }) continue
            val by = x.optString("by")
            if (by == "rule" || by == "filter" || x.optBoolean("review")) {
                x.put("aiPending", true).put("rejudged", true).put("review", false); n++
            }
        }
        if (n > 0) Store.addNotices(ctx, list)
        Store.setFlag(ctx, "aiOnlyMigrated", true)
        Store.diag(ctx, "migrate: ai-only judging, queued $n notices")
    }

    private fun fetch(ctx: Context): String {
        migrateAiOnly(ctx)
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
        if (processed.isNotEmpty()) Store.diag(ctx, "check: new=${processed.size} notify=$hits waiting=${processed.count { it.optBoolean("aiPending") }}")
        // 과거 공지를 목록만 빠르게 채움 (알림 없음)
        try { backfill(ctx) } catch (e: SessionExpired) {
            Store.diag(ctx, "backfill: session expired, will continue next check")
        } catch (e: Exception) {
            Store.diag(ctx, "backfill: ${e.javaClass.simpleName}: ${e.message}")
        }
        // AI 판단 대기 공지를 AI를 쓸 수 있을 때 판단 (최신순, 시간 안에서)
        try { catchUpAi(ctx) } catch (e: SessionExpired) {} catch (e: Exception) {
            Store.diag(ctx, "ai catch-up: ${e.javaClass.simpleName}: ${e.message}")
        }
        val waiting = processed.count { it.optBoolean("aiPending") }
        return "새 공지 ${processed.size}개 · 알림 ${hits}개" + if (waiting > 0) " · AI 판단 대기 ${waiting}개" else ""
    }

    /** 판단 대기 공지를 한 번 확인할 때 판단하는 시간 (작업 시간 제한 10분 안에서) */
    private const val CATCH_UP_BUDGET_MS = 180_000L

    /**
     * AI를 못 써서 판단을 미뤄 둔 공지(aiPending)를 AI로 판단. AI를 쓸 수 있을 때만, 최신순으로.
     * 사용 한도에 도달하면 그 자리에서 멈추고 다음 확인 때 이어서 함 (빠지는 공지 없음).
     * 새로 알림 대상이 된 '새 공지'(과거 채우기·다시 판단이 아닌 것)는 그때 알림을 보냄.
     */
    private fun catchUpAi(ctx: Context) {
        if (!Ai.ready(ctx) || Store.categories(ctx).isEmpty()) return
        val start = System.currentTimeMillis()
        val aiCut = start - Store.maxCategoryRangeDays(ctx) * 86_400_000L
        // 오류가 거듭 난 공지는 뒤로 (한 공지 때문에 나머지가 막히지 않게)
        val pending = Store.loadNotices(ctx).filter { it.optBoolean("aiPending") && Store.noticeMs(it).let { t -> t == 0L || t >= aiCut } }
            .sortedWith(compareBy<JSONObject> { it.optInt("aiTries") }.thenByDescending { it.optLong("id") })
        if (pending.isEmpty()) { Store.clearInitialCats(ctx); return }      // 판단할 공지가 없으면 최초 탐색도 끝
        val updated = mutableListOf<JSONObject>()
        val initial = Store.initialCats(ctx)      // 최초 탐색 중인 항목: 찾은 공지도 푸시 알림
        var notified = 0; var judged = 0; var failsInRow = 0
        for (n in pending) {
            if (System.currentTimeMillis() - start > CATCH_UP_BUDGET_MS) break
            if (n.optBoolean("noBody") || bodyText(ctx, n).isBlank()) {      // 본문이 없으면(목록만 받았거나 정리됨) 본문부터
                val d = try { Portal.detail(ctx, n.optLong("id")) } catch (e: SessionExpired) { throw e } catch (e: Exception) { null }
                if (d == null) {          // 본문을 못 받음 → 본문 없이 판단하지 않고 다음 확인 때 다시
                    n.put("aiTries", n.optInt("aiTries") + 1); updated.add(n)
                    if (++failsInRow >= 3) break
                    continue
                }
                d.str("pstCn").takeIf { it.isNotBlank() }?.let { n.put("html", it) }
                n.remove("noBody")
            }
            val j = Classifier.classify(ctx, n.str("board"), n.str("dept"), n.str("title"), bodyText(ctx, n))
            if (j.aiPending) {
                if (!Ai.ready(ctx)) break                 // 사용 한도 도달 → 멈춤, 다음 확인 때 이어서
                n.put("aiTries", n.optInt("aiTries") + 1); updated.add(n)
                if (++failsInRow >= 3) break              // 네트워크 문제 등 → 다음 확인 때
                continue
            }
            failsInRow = 0; judged++
            val wasNotify = n.optBoolean("notify")
            applyJudgement(n, j)
            n.put("aiPending", false).remove("aiTries")
            val fresh = !n.optBoolean("past") && !n.optBoolean("rejudged")
            if (j.notify && !wasNotify && (fresh || j.category in initial)) {
                n.put("read", false)
                Notifier.notice(ctx, n); notified++
            }
            updated.add(n)
        }
        Store.addNotices(ctx, updated)
        // 판단 대기가 모두 끝나면 최초 탐색도 끝남
        if (initial.isNotEmpty() && Store.loadNotices(ctx).none { it.optBoolean("aiPending") && Store.noticeMs(it).let { t -> t == 0L || t >= aiCut } }) {
            Store.clearInitialCats(ctx)
            Store.diag(ctx, "ai catch-up: initial search finished for ${initial.size} item(s)")
        }
        Store.diag(ctx, "ai catch-up: judged=$judged/${pending.size} newlyNotified=$notified${if (!Ai.ready(ctx)) " (ai unavailable, paused)" else ""}")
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

    /** 목록 한 줄만으로 만든 공지 (본문·AI 없이, 전체 공지 표시용). 본문은 열 때 받음 */
    private fun lightNotice(r: JSONObject): JSONObject {
        val id = r.optLong("pstNo"); val boardNo = r.optLong("boardNo")
        return JSONObject()
            .put("id", id).put("boardNo", boardNo).put("board", r.str("boardNm"))
            .put("title", r.str("pstTtl")).put("dept", r.str("pstWrtrDeptNm"))
            .put("writer", r.str("pstWrtrNm")).put("date", r.str("regDt"))
            .put("attachments", r.optInt("atchFileCnt", 0))
            .put("url", Portal.viewUrl(boardNo, id))
            .put("category", "none").put("notify", false).put("by", "list").put("reason", "")
            .put("read", true).put("past", true).put("noBody", true)
            .put("fetchedAt", Store.now())
    }

    /**
     * 과거 공지 채우기 (알림 없이), 목록을 500개씩 쪽 단위로 내려가며 목록 정보만 빠르게 받음.
     * 1년 치도 목록 요청 몇 번이면 끝나서 전체 공지가 바로 채워짐 (본문은 열 때 받음).
     * 항목 검색 범위 안의 공지는 'AI 판단 대기'로 넣어 두고, catchUpAi가 본문을 받아 AI로 차례로 판단.
     * 가장 먼 범위에 닿으면 멈추고, 어디까지 했는지 기억했다가 다음 확인 때 이어서 함.
     */
    private fun backfill(ctx: Context) {
        val start = System.currentTimeMillis()
        val day = 86_400_000L
        val aiCut = start - Store.maxCategoryRangeDays(ctx) * day        // 이보다 새 공지만 AI 판단 대기로
        val hasCats = Store.categories(ctx).isNotEmpty()
        val cutoff = start - Store.maxRangeDays(ctx) * day               // 여기까지 받음
        // 예전 버전(이전 글 따라가기)이 남긴 '어디까지 받았는지' 기록은 틀릴 수 있어 한 번 지우고 처음부터
        if (!Store.getFlag(ctx, "backfillPagedV2")) {
            Store.setLong(ctx, "backfillReached", 0L); Store.setLong(ctx, "backfillPage", 1L)
            Store.setFlag(ctx, "backfillPagedV2", true)
            Store.diag(ctx, "backfill: reset progress for paged backfill")
        }
        // backfillReached = 범위 끝을 넘은 첫 공지의 시각. 범위를 넓혀 cutoff가 그보다 예전이 되면 이어서 받음
        val reached = Store.getLong(ctx, "backfillReached")
        if (reached in 1..cutoff) return
        val deadline = start + BACKFILL_BUDGET_MS
        // '이미 본 번호'가 아니라 '지금 갖고 있는 공지'로 판단: 기간을 줄였다가(정리됨) 다시 늘리면 다시 받아야 함
        val known = Store.loadNotices(ctx).map { it.optLong("id") }.toHashSet()
        val done = mutableListOf<JSONObject>()
        val tried = mutableListOf<Long>()
        var queued = 0; var listed = 0
        fun flush() {
            if (tried.isEmpty()) return
            Store.addNotices(ctx, done); Store.addKnown(ctx, tried)
            known.addAll(tried); done.clear(); tried.clear()
        }
        var page = Store.getLong(ctx, "backfillPage").toInt().coerceAtLeast(1)
        var stop = false
        while (!stop && System.currentTimeMillis() < deadline) {
            val rows = Portal.listPaged(ctx, page, PAGE_SIZE).sortedByDescending { it.optLong("pstNo") }
            if (rows.isEmpty()) { Store.setLong(ctx, "backfillReached", cutoff); break }   // 게시판 끝: 지금 범위까지는 다 받음
            var pageDone = true
            for (r in rows) {
                val id = r.optLong("pstNo")
                val t = Store.dateMs(r.str("regDt"))
                if (t in 1 until cutoff) { Store.setLong(ctx, "backfillReached", t); stop = true; break }
                if (id == 0L || r.str("delYn") == "Y" || id in known) continue
                if (System.currentTimeMillis() > deadline) { pageDone = false; stop = true; break }
                if (hasCats && (t == 0L || t >= aiCut)) { done.add(lightNotice(r).put("aiPending", true)); queued++ }
                else { done.add(lightNotice(r)); listed++ }
                tried.add(id)
                if (tried.size >= 200) flush()
            }
            flush()
            if (pageDone && !stop) page++
        }
        flush()
        Store.setLong(ctx, "backfillPage", page.toLong())
        if (queued + listed > 0) Store.diag(ctx, "backfill: page=$page queuedForAi=$queued listOnly=$listed " +
            "aiRange=${Store.maxCategoryRangeDays(ctx)}d allRange=${Store.rangeDays(ctx, "all")}d in ${(System.currentTimeMillis() - start) / 1000}s")
    }
}
