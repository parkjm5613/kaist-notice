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

data class LoginResult(val ok: Boolean, val reason: String, val badCredentials: Boolean = false)

/**
 * WebView로 KAIST SSO 로그인을 자동 진행한다. (메인 스레드에서 호출)
 * 흐름(CS350_KaistEvents 참고): 포털 공지 페이지 → 'SSO 로그인' 버튼 → ID/PW 탭 → 2차 인증(Google OTP) → 새 기기 등록 → 포털
 *
 * 안전장치
 * - 계정 정보는 kaist.ac.kr 도메인 페이지에만 입력한다. 다른 도메인으로는 이동 자체를 막는다.
 * - ID/PW 제출은 1회만. 비밀번호 오류가 보이면 즉시 중단(계정 잠금 방지).
 * - 진단 기록에는 입력값을 남기지 않는다.
 */
class LoginDriver(private val ctx: Context, private val web: WebView) {

    private var lastAlert = ""

    private fun log(msg: String) = Store.diag(ctx, "[로그인] $msg")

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
                log("알림창: $lastAlert")
                result?.confirm(); return true
            }
            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                log("확인창: ${message ?: ""}")
                result?.confirm(); return true
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val host = request?.url?.host ?: return true
                val allowed = host == "kaist.ac.kr" || host.endsWith(".kaist.ac.kr")
                if (!allowed) log("KAIST 밖 주소 차단: $host")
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

    suspend fun run(timeoutMs: Long = 150_000): LoginResult {
        val c = Secrets.get(ctx, Secrets.PORTAL_ID)
        val p = Secrets.get(ctx, Secrets.PORTAL_PW)
        val otp = Secrets.get(ctx, Secrets.OTP_SECRET)
        if (c.isNullOrBlank() || p.isNullOrBlank() || otp.isNullOrBlank()) return LoginResult(false, "계정 정보 미설정")

        setup()
        log("시작")
        web.loadUrl(Portal.BOARD_PAGE)

        var ssoClicks = 0
        var idpwSubmits = 0
        var otpChoose = 0
        var otpSubmits = 0
        var deviceClicks = 0
        var lastOtpCode = ""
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
                    if (alive) { log("성공"); return LoginResult(true, "로그인 성공") }
                }
                "portal-login" -> {
                    if (ssoClicks < 3) { ssoClicks++; eval("document.querySelector('#btn-sso-login').click()"); log("SSO 로그인 버튼") }
                }
                "sso-login" -> {
                    if (idpwSubmits >= 1) {
                        val msg = (err + " " + lastAlert).trim()
                        if (msg.isNotEmpty() && Regex("비밀번호|아이디|일치|잠금|오류|password", RegexOption.IGNORE_CASE).containsMatchIn(msg)) {
                            log("ID/PW 거부: $msg")
                            return LoginResult(false, "아이디/비밀번호 오류: $msg", badCredentials = true)
                        }
                        continue // 제출 후 이동 대기
                    }
                    idpwSubmits++
                    val r = eval("($FILL_IDPW_JS)(${JSONObject.quote(c)}, ${JSONObject.quote(p)})")
                    log("ID/PW 입력: $r")
                }
                "second" -> {
                    if (otpChoose == 0) { // 기본 선택이 이메일일 수 있으므로 항상 OTP를 먼저 고름
                        otpChoose++
                        log("OTP 방식 선택: ${eval(CHOOSE_OTP_JS)}")
                        continue
                    }
                    val code = Totp.code(otp)
                    if (code == lastOtpCode) continue // 같은 코드로 재시도하지 않음
                    if (otpSubmits >= 3) return snapshotFail("OTP 3회 실패: ${(err + " " + lastAlert).trim()}")
                    if (Totp.secondsLeft() < 4) continue // 코드가 곧 바뀌면 기다림
                    otpSubmits++
                    lastOtpCode = code
                    log("OTP 입력 ${otpSubmits}회: ${eval("($FILL_OTP_JS)(${JSONObject.quote(code)})")}")
                }
                "device" -> {
                    deviceClicks++
                    if (deviceClicks <= 2) log("새 기기 등록: ${eval("(function(){var a=document.querySelector(\"a[href='javascript:setDevice();']\");if(a){a.click();return 'register'}return 'none'})()")}")
                    else log("기기 등록 건너뜀: ${eval("(function(){var a=document.querySelector(\"a[href='javascript:nextProc();']\");if(a){a.click();return 'skip'}return 'none'})()")}")
                }
            }
        }
        return snapshotFail("시간 초과")
    }

    private suspend fun snapshotFail(reason: String): LoginResult {
        val snap = try { eval(SNAPSHOT_JS) } catch (e: Exception) { "스냅샷 실패" }
        log("실패: $reason\n--- 화면 정보 (입력값 제외) ---\n$snap\n---")
        return LoginResult(false, reason)
    }

    companion object {
        /** 현재 페이지 종류 판별 */
        private val PROBE_JS = """
        (function(){
          function vis(e){return !!e && e.offsetParent!==null;}
          var h=location.hostname, u=location.href;
          var err=(document.querySelector('#resultMsg')||{}).innerText||'';
          if(document.querySelector('#btn-sso-login')) return JSON.stringify({type:'portal-login'});
          if(document.querySelector('#login_id')) return JSON.stringify({type:'sso-login', err:err});
          if(document.querySelector("a[href='javascript:setDevice();']")) return JSON.stringify({type:'device'});
          if(/second/i.test(u) || document.querySelector('#crtfc_no')){
            var inp=document.querySelector('#crtfc_no, input[name=crtfc_no]');
            return JSON.stringify({type:'second', err:err, needChoose: !vis(inp)});
          }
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

        /** 2차 인증 방식 중 OTP(Google OTP) 선택 */
        private val CHOOSE_OTP_JS = """
        (function(){
          function vis(e){return !!e && e.offsetParent!==null;}
          var direct=document.querySelector('input[type=radio][id*=otp i], input[type=radio][value*=otp i]');
          if(direct){direct.click(); return 'radio:'+(direct.id||direct.value);}
          var c=[].slice.call(document.querySelectorAll('label,a,li,button,span,div')).filter(vis);
          var o=c.find(function(e){var t=(e.innerText||'').trim(); return t.length>0 && t.length<40 && /otp|구글|google/i.test(t) && !/메일|mail|sms|문자|발송/i.test(t);});
          if(o){o.click(); return 'text:'+o.innerText.trim().slice(0,20);}
          return 'no-otp-option';
        })()
        """.trimIndent()

        private val FILL_OTP_JS = """
        function(code){
          function vis(e){return !!e && e.offsetParent!==null;}
          var input=[].slice.call(document.querySelectorAll('#crtfc_no, input[name=crtfc_no], input[id*=otp i], input[name*=otp i], input[id*=crtfc i], input[type=tel], input[type=number]')).find(vis);
          if(!input) return 'no-input';
          input.focus(); input.value=code;
          input.dispatchEvent(new Event('input',{bubbles:true})); input.dispatchEvent(new Event('change',{bubbles:true}));
          var b=[].slice.call(document.querySelectorAll('a,button,input[type=button],input[type=submit]')).filter(vis);
          var ok=b.find(function(x){var t=(x.innerText||x.value||'').trim(); return /^(확인|인증|인증하기|로그인|Confirm|Login)$/i.test(t);})
               || b.find(function(x){var t=(x.innerText||x.value||'').trim(); return /확인|인증/.test(t) && !/발송|전송|취소|재/.test(t);});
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
