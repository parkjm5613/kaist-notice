package app.kaistnotice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 포털 ID·비밀번호·인증 메일(주소·앱 비밀번호)·AI(Claude/Gemini) API 키 저장소.
 * 값은 안드로이드 Keystore(하드웨어 보안 영역)의 AES 키로 암호화해서 앱 전용 저장소에만 둔다.
 * 키 자체는 Keystore 밖으로 꺼낼 수 없고, 앱을 지우면 함께 사라진다.
 */
object Secrets {
    const val PORTAL_ID = "portal_id"
    const val PORTAL_PW = "portal_pw"
    const val MAIL_ADDRESS = "mail_address"
    const val MAIL_PASSWORD = "mail_password"
    const val MAIL_HOST = "mail_host"
    const val CLAUDE_KEY = "claude_key"
    const val GEMINI_KEY = "gemini_key"

    private const val ALIAS = "kaist_notice_secrets_v1"
    private const val PREFS = "secrets"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun put(ctx: Context, name: String, value: String?) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (value.isNullOrEmpty()) {
            prefs.edit().remove(name).apply()
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val enc = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
        prefs.edit().putString(name, enc).apply()
    }

    fun get(ctx: Context, name: String): String? {
        val enc = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(name, null) ?: return null
        return try {
            val (iv, ct) = enc.split(":").let { Base64.decode(it[0], Base64.NO_WRAP) to Base64.decode(it[1], Base64.NO_WRAP) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    fun has(ctx: Context, name: String): Boolean = !get(ctx, name).isNullOrEmpty()

    fun portalConfigured(ctx: Context): Boolean =
        has(ctx, PORTAL_ID) && has(ctx, PORTAL_PW) && has(ctx, MAIL_ADDRESS) && has(ctx, MAIL_PASSWORD)

    fun clearAll(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}
