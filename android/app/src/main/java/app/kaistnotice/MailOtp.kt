package app.kaistnotice

import android.content.Context
import com.sun.mail.imap.IMAPFolder
import java.util.Properties
import javax.mail.Address
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.UIDFolder
import javax.mail.internet.InternetAddress
import javax.mail.Store as MailStore

/**
 * KAIST SSO 2차 인증 '외부 메일' 인증번호를 IMAP으로 읽는다.
 * 흐름은 CS350_KaistEvents(connection.py)의 ImapOtpReader와 같다:
 *   발송 '직전'에 폴더별 마지막 UID를 기준점으로 잡고 → 그 뒤에 온 KAIST 메일에서 인증번호를 찾는다.
 * 네트워크를 쓰므로 반드시 백그라운드 스레드에서 호출.
 */
class MailOtpReader(private val ctx: Context) {
    private val address = Secrets.get(ctx, Secrets.MAIL_ADDRESS) ?: ""
    private val password = Secrets.get(ctx, Secrets.MAIL_PASSWORD) ?: ""
    private val host = Secrets.get(ctx, Secrets.MAIL_HOST)?.ifBlank { null } ?: hostFor(address)
    private var store: MailStore? = null
    private val baselines = LinkedHashMap<String, Long>()

    companion object {
        private val CODE_NEAR_KEYWORD = Regex("(?:인증\\s*번호|인증\\s*코드|verification\\s*code|code)[^0-9]{0,40}(\\d{4,8})", RegexOption.IGNORE_CASE)
        private val SIX_DIGITS = Regex("(?<!\\d)\\d{6}(?!\\d)")

        /** 메일 주소 도메인으로 IMAP 서버 추정 */
        fun hostFor(address: String): String? = when (address.substringAfter('@', "").lowercase()) {
            "gmail.com", "googlemail.com" -> "imap.gmail.com"
            "naver.com" -> "imap.naver.com"
            "daum.net", "hanmail.net" -> "imap.daum.net"
            "kakao.com" -> "imap.kakao.com"
            "nate.com" -> "imap.nate.com"
            "outlook.com", "hotmail.com", "live.com" -> "outlook.office365.com"
            else -> null
        }

        fun findCode(text: String): String? =
            CODE_NEAR_KEYWORD.find(text)?.groupValues?.get(1) ?: SIX_DIGITS.find(text)?.value
    }

    private fun connect(): MailStore {
        require(address.isNotBlank() && password.isNotBlank()) { "인증 메일 정보가 없습니다" }
        val h = host ?: throw IllegalStateException("IMAP 서버를 알 수 없는 메일입니다. 설정에서 IMAP 서버를 입력하세요.")
        val props = Properties().apply {
            put("mail.store.protocol", "imaps")
            put("mail.imaps.host", h)
            put("mail.imaps.port", "993")
            put("mail.imaps.ssl.enable", "true")
            put("mail.imaps.ssl.checkserveridentity", "true")
            put("mail.imaps.connectiontimeout", "15000")
            put("mail.imaps.timeout", "20000")
        }
        val s = Session.getInstance(props).getStore("imaps")
        s.connect(h, 993, address, password)
        return s
    }

    /** 연결 확인용 (설정 화면 '메일 연결 확인') */
    fun test(): String {
        val s = connect()
        try {
            val inbox = s.getFolder("INBOX")
            inbox.open(Folder.READ_ONLY)
            val n = inbox.messageCount
            inbox.close(false)
            return "연결 성공 · 받은편지함 ${n}통"
        } finally {
            s.close()
        }
    }

    private fun lastUid(f: Folder): Long {
        if (f.messageCount == 0) return 0
        return (f as UIDFolder).getUID(f.getMessage(f.messageCount))
    }

    /** 감시할 폴더: 받은편지함 + 스팸함(\Junk) */
    private fun watchFolders(s: MailStore): List<String> {
        val names = mutableListOf("INBOX")
        try {
            for (f in s.defaultFolder.list("*")) {
                val attrs = (f as? IMAPFolder)?.attributes ?: continue
                if (attrs.any { it.equals("\\Junk", true) || it.equals("\\Spam", true) }) names.add(f.fullName)
            }
        } catch (_: Exception) {}
        return names.distinct()
    }

    /** 인증번호 발송 '직전'에 호출 */
    fun open() {
        val s = connect()
        store = s
        baselines.clear()
        for (name in watchFolders(s)) {
            try {
                val f = s.getFolder(name)
                f.open(Folder.READ_ONLY)
                baselines[name] = lastUid(f)
                f.close(false)
            } catch (_: Exception) {}
        }
        Store.diag(ctx, "[mail] watching folders: ${baselines.keys.joinToString()}")
    }

    private fun textOf(p: Part): String = when {
        p.isMimeType("text/plain") -> p.content?.toString() ?: ""
        p.isMimeType("text/html") -> Portal.htmlToText(p.content?.toString() ?: "")
        p.isMimeType("multipart/*") -> {
            val mp = p.content as Multipart
            (0 until mp.count).joinToString(" ") { textOf(mp.getBodyPart(it)) }
        }
        else -> ""
    }

    private fun codeFrom(m: Message): String? {
        val from = InternetAddress.toString(m.from ?: emptyArray<Address>()) ?: ""
        val subject = m.subject ?: ""
        if (!(from + " " + subject).contains("kaist", ignoreCase = true)) return null
        return findCode(subject + " " + textOf(m))
    }

    /** 새로 온 KAIST 메일에서 인증번호를 찾을 때까지 대기. 못 찾으면 null */
    fun waitForCode(timeoutMs: Long = 120_000, pollMs: Long = 3_000): String? {
        val s = store ?: return null
        val end = System.currentTimeMillis() + timeoutMs
        val checked = HashSet<String>()
        while (System.currentTimeMillis() < end) {
            for ((name, base) in baselines) {
                var f: Folder? = null
                try {
                    f = s.getFolder(name)
                    f.open(Folder.READ_WRITE) // 일부 서버(네이버)는 폴더를 다시 열어야 새 메일이 보임
                    val uf = f as UIDFolder
                    val msgs = uf.getMessagesByUID(base + 1, UIDFolder.LASTUID)
                        .filter { uf.getUID(it) > base }
                        .sortedByDescending { uf.getUID(it) } // 재발송된 경우 최신 번호가 유효
                    for (m in msgs) {
                        val key = "$name:${uf.getUID(m)}"
                        if (!checked.add(key)) continue
                        val code = codeFrom(m)
                        if (code != null) {
                            try { m.setFlag(Flags.Flag.SEEN, true) } catch (_: Exception) {}
                            Store.diag(ctx, "[mail] code mail found in $name")
                            return code
                        }
                    }
                } catch (e: Exception) {
                    Store.diag(ctx, "[mail] poll failed for $name: ${e.message}")
                } finally {
                    try { if (f?.isOpen == true) f.close(false) } catch (_: Exception) {}
                }
            }
            Thread.sleep(pollMs)
        }
        Store.diag(ctx, "[mail] no code mail within ${timeoutMs / 1000}s")
        return null
    }

    fun close() {
        try { store?.close() } catch (_: Exception) {}
        store = null
    }
}
