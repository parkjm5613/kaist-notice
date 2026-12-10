package app.kaistnotice

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

/** reason: 화면에 보일 한국어 / code: 기록용 영어 */
data class LoginResult(val ok: Boolean, val reason: String, val badCredentials: Boolean = false, val code: String = "")

/**
 * WebView로 KAIST SSO 로그인을 자동 진행한다. (메인 스레드에서 호출)
 * 흐름(CS350_KaistEvents 참고): 포털 공지 페이지 → 'SSO 로그인' 버튼 → ID/PW 탭
 *   → 2차 인증 '외부 메일' 선택 → 인증번호 발송 → 메일(IMAP)에서 번호 읽기 → 입력 → 새 기기 등록 → 포털
 *
 * 안전장치
 * - 계정 정보는 kaist.ac.kr 도메인 페이지에만 입력. 다른 도메인으로는 이동 자체를 막는다.
 * - ID/PW 제출은 1회만. 비밀번호 오류가 보이면 즉시 중단(계정 잠금 방지).
 * - 메일 로그인이 거부되면 중단(메일 계정 잠금 방지).
 * - 진단 기록에는 입력값을 남기지 않는다.
 */
class LoginDriver(private val ctx: Context, private val web: WebView) {

    private var lastAlert = ""

    private fun log(msg: String) = Store.diag(ctx, "[login] $msg")

    @SuppressLint("SetJavaScriptEnabled")
    private fun setup() {
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.javaScriptCanOpenWindowsAutomatically = false
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                lastAlert = message ?: ""
                log("js alert: $lastAlert")
                result?.confirm(); return true
            }
            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                log("js confirm: ${message ?: ""}")
                result?.confirm(); return true
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val host = request?.url?.host ?: return true
                val allowed = host == "kaist.ac.kr" || host.endsWith(".kaist.ac.kr")
                if (!allowed) log("blocked non-KAIST host: $host")
                return !allowed
            }
        }
    }

    private suspend fun eval(js: String): String = suspendCancellableCoroutine { cont ->
        web.evaluateJavascript(js) { r ->
            val v = if (r == null || r == "null") "" else try { JSONArray("[$r]").get(0).toString() } catch (e: Exception) { r }
            if (cont.isActive) cont.resume(v)
        }
    }

    private fun onKaist(): Boolean {
        val host = Uri.parse(web.url ?: "").host ?: return false
        return host == "kaist.ac.kr" || host.endsWith(".kaist.ac.kr")
    }

    suspend fun run(timeoutMs: Long = 240_000): LoginResult {
        val id = Secrets.get(ctx, Secrets.PORTAL_ID)
        val pw = Secrets.get(ctx, Secrets.PORTAL_PW)
        if (id.isNullOrBlank() || pw.isNullOrBlank() || !Secrets.portalConfigured(ctx)) return LoginResult(false, "계정 정보 미설정", code = "not configured")

        setup()
        log("start")
        web.loadUrl(Portal.BOARD_PAGE)

        var ssoClicks = 0
        var idpwSubmits = 0
        var mailRounds = 0
        var deviceClicks = 0
        val end = System.currentTimeMillis() + timeoutMs

        while (System.currentTimeMillis() < end) {
            delay(1500)
            if (!onKaist()) continue
            val probe = try { JSONObject(eval(PROBE_JS)) } catch (e: Exception) { continue }
            val type = probe.optString("type")
            val err = probe.optString("err")

            when (type) {
                "portal" -> {
                    CookieManager.getInstance().flush()
                    val alive = withContext(Dispatchers.IO) { Portal.sessionAlive(ctx) }
                    if (alive) { log("success"); return LoginResult(true, "로그인 성공", code = "ok") }
                }
                "portal-login" -> {
                    if (ssoClicks < 3) { ssoClicks++; eval("document.querySelector('#btn-sso-login').click()"); log("clicked SSO login button") }
                }
                "sso-login" -> {
                    if (idpwSubmits >= 1) {
                        val msg = (err + " " + lastAlert).trim()
                        if (msg.isNotEmpty() && Regex("비밀번호|아이디|일치|잠금|오류|password", RegexOption.IGNORE_CASE).containsMatchIn(msg)) {
                            log("ID/PW rejected: $msg")
                            return LoginResult(false, "아이디/비밀번호 오류: $msg", badCredentials = true, code = "bad credentials (page says: $msg)")
                        }
                        continue // 제출 후 이동 대기
                    }
                    idpwSubmits++
                    log("ID/PW filled: ${eval("($FILL_IDPW_JS)(${JSONObject.quote(id)}, ${JSONObject.quote(pw)})")}")
                }
                "second" -> {
                    if (mailRounds >= 2) return snapshotFail("메일 인증 2회 실패: ${(err + " " + lastAlert).trim()}", "email 2FA failed twice (page says: ${(err + " " + lastAlert).trim()})")
                    mailRounds++
                    val r = secondFactorByMail()
                    if (r != null) return r // 치명적 실패
                }
                "device" -> {
                    deviceClicks++
                    if (deviceClicks <= 2) log("device page -> register: ${eval("(function(){var a=document.querySelector(\"a[href='javascript:setDevice();']\");if(a){a.click();return 'register'}return 'none'})()")}")
                    else log("device page -> skip: ${eval("(function(){var a=document.querySelector(\"a[href='javascript:nextProc();']\");if(a){a.click();return 'skip'}return 'none'})()")}")
                }
            }
        }
        return snapshotFail("시간 초과", "timeout")
    }

    /**
     * 2차 인증: 외부 메일로 인증번호 받기.
     * 성공적으로 번호를 입력했으면 null(다음 화면으로 진행), 되돌릴 수 없는 실패면 LoginResult.
     */
    private suspend fun secondFactorByMail(): LoginResult? {
        val reader = MailOtpReader(ctx)
        try {
            // 발송 '직전'에 기준점을 잡아야 예전 인증메일을 잘못 읽지 않음
            try {
                withContext(Dispatchers.IO) { reader.open() }
            } catch (e: Exception) {
                log("mail: IMAP connect failed: ${e.message}")
                val auth = e is javax.mail.AuthenticationFailedException
                return LoginResult(false, if (auth) "인증 메일 로그인 실패 (메일 주소·앱 비밀번호 확인)" else "인증 메일 접속 실패: ${e.message}",
                    badCredentials = auth, code = if (auth) "IMAP auth failed" else "IMAP connect failed: ${e.message}")
            }
            log("2FA: choose email -> ${eval(CHOOSE_MAIL_JS)}")
            delay(1000)
            log("2FA: send code -> ${eval(SEND_JS)}")

            // 입력칸이 보일 때까지 최대 15초
            var ready = false
            repeat(15) {
                if (!ready) {
                    ready = eval(INPUT_VISIBLE_JS) == "yes"
                    if (!ready) delay(1000)
                }
            }
            if (!ready) { log("2FA: code input not found"); return snapshotFail("인증번호 입력칸 없음", "2FA code input not found") }

            val code = withContext(Dispatchers.IO) { reader.waitForCode() }
                ?: return snapshotFail("인증번호 메일이 오지 않음 (KAIST에 등록된 외부 메일과 같은지 확인)", "no 2FA code mail arrived")
            log("2FA: code filled -> ${eval("($FILL_CODE_JS)(${JSONObject.quote(code)})")}")
            return null
        } finally {
            withContext(Dispatchers.IO) { reader.close() }
        }
    }

    private suspend fun snapshotFail(reason: String, code: String): LoginResult {
        val snap = try { eval(SNAPSHOT_JS) } catch (e: Exception) { "snapshot failed: ${e.message}" }
        log("FAIL: $code\n--- page snapshot (input values excluded) ---\n$snap\n---")
        return LoginResult(false, reason, code = code)
    }

    companion object {
        /** 현재 페이지 종류 판별 */
        private val PROBE_JS = """
        (function(){
          var h=location.hostname, u=location.href;
          var err=(document.querySelector('#resultMsg')||{}).innerText||'';
          if(document.querySelector('#btn-sso-login')) return JSON.stringify({type:'portal-login'});
          if(document.querySelector('#login_id')) return JSON.stringify({type:'sso-login', err:err});
          if(document.querySelector("a[href='javascript:setDevice();']")) return JSON.stringify({type:'device'});
          if(/second/i.test(u)) return JSON.stringify({type:'second', err:err});
          if(h==='portal.kaist.ac.kr' && !/login|passni/i.test(u)) return JSON.stringify({type:'portal'});
          return JSON.stringify({type:'unknown', url:u});
        })()
        """.trimIndent()

        private val FILL_IDPW_JS = """
        function(id,pw){
          var tab=document.querySelector("a[href='#loginTab02']");
          var idEl=document.querySelector('#login_id');
          if(tab && (!idEl || idEl.offsetParent===null)) tab.click();
          idEl=document.querySelector('#login_id'); var pwEl=document.querySelector('#login_pwd');
          if(!idEl||!pwEl) return 'no-fields';
          function set(el,v){el.focus(); el.value=v; el.dispatchEvent(new Event('input',{bubbles:true})); el.dispatchEvent(new Event('change',{bubbles:true}));}
          set(idEl,id); set(pwEl,pw);
          var btn=document.querySelector('#loginTab02 a.btn_login')||document.querySelector('a.btn_login,button.btn_login');
          if(!btn) return 'no-button';
          btn.click(); return 'submitted';
        }
        """.trimIndent()

        /** 2차 인증 방식 중 '외부 메일' 선택 */
        private val CHOOSE_MAIL_JS = """
        (function(){
          function vis(e){return !!e && e.offsetParent!==null;}
          var d=document.querySelector('input#email, input[value="email" i]');
          if(d){d.click(); return 'radio';}
          var c=[].slice.call(document.querySelectorAll('label,a,li,button,span')).filter(vis);
          var o=c.find(function(e){var t=(e.innerText||'').trim(); return t.length>0 && t.length<30 && /외부|이메일|e-?mail/i.test(t);});
          if(o){o.click(); return 'text:'+o.innerText.trim().slice(0,20);}
          return 'no-mail-option';
        })()
        """.trimIndent()

        /** '인증번호 발송/전송' 버튼 (선택만으로 발송되는 구조면 없음) */
        private val SEND_JS = """
        (function(){
          function vis(e){return !!e && e.offsetParent!==null;}
          var b=[].slice.call(document.querySelectorAll('a,button,input[type=button]')).filter(vis);
          var order=[/인증\s*번호\s*(발송|전송)/, /발송/, /전송/];
          for(var i=0;i<order.length;i++){
            var x=b.find(function(e){return order[i].test((e.innerText||e.value||'').trim());});
            if(x){x.click(); return 'clicked:'+(x.innerText||x.value).trim().slice(0,15);}
          }
          return 'no-send-button';
        })()
        """.trimIndent()

        private val INPUT_VISIBLE_JS = """
        (function(){
          function vis(e){return !!e && e.offsetParent!==null;}
          var i=[].slice.call(document.querySelectorAll('#crtfc_no, input[name=crtfc_no], input[id*=crtfc i], input[name*=auth i][type=text]')).find(vis);
          return i ? 'yes' : 'no';
        })()
        """.trimIndent()

        private val FILL_CODE_JS = """
        function(code){
          function vis(e){return !!e && e.offsetParent!==null;}
          var input=[].slice.call(document.querySelectorAll('#crtfc_no, input[name=crtfc_no], input[id*=crtfc i], input[name*=auth i][type=text]')).find(vis);
          if(!input) return 'no-input';
          input.focus(); input.value=code;
          input.dispatchEvent(new Event('input',{bubbles:true})); input.dispatchEvent(new Event('change',{bubbles:true}));
          var b=[].slice.call(document.querySelectorAll('a,button,input[type=button],input[type=submit]')).filter(vis);
          var ok=b.find(function(x){var t=(x.innerText||x.value||'').trim(); return /확인/.test(t) && !/발송/.test(t);})
               || b.find(function(x){var t=(x.innerText||x.value||'').trim(); return /인증/.test(t) && !/발송|전송/.test(t);})
               || document.querySelector('a.btn_login');
          if(ok){ok.click(); return 'submitted';}
          input.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',keyCode:13,bubbles:true}));
          return 'submitted-enter';
        }
        """.trimIndent()

        /** 실패 시 화면 구조 기록 (입력값 제외) */
        private val SNAPSHOT_JS = """
        (function(){
          function vis(e){return !!e && e.offsetParent!==null;}
          var els=[].slice.call(document.querySelectorAll('input,button,a,label,select')).filter(vis).slice(0,50).map(function(e){
            return e.tagName.toLowerCase()+(e.id?'#'+e.id:'')+(e.name?'[name='+e.name+']':'')+(e.type?'[type='+e.type+']':'')+' "'+((e.innerText||'').trim().slice(0,30))+'"';
          });
          return 'URL: '+location.href+'\n제목: '+document.title+'\n본문: '+(document.body?document.body.innerText.slice(0,1200):'')+'\n요소:\n'+els.join('\n');
        })()
        """.trimIndent()
    }
}
