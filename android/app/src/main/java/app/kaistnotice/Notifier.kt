package app.kaistnotice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject

object Notifier {
    const val CH_MATCH = "match"
    const val CH_STATUS = "status"
    const val CH_WORK = "work"
    const val ID_STATUS = 1
    const val ID_WORK = 2

    fun createChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_MATCH, "공지 알림", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "알림 분류에 맞는 공지"
        })
        nm.createNotificationChannel(NotificationChannel(CH_STATUS, "앱 상태", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "자동 로그인 실패 등"
        })
        nm.createNotificationChannel(NotificationChannel(CH_WORK, "공지 확인 중", NotificationManager.IMPORTANCE_MIN).apply {
            description = "백그라운드 확인 표시"
            setShowBadge(false)
        })
    }

    fun allowed(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun openIntent(ctx: Context, noticeId: Long?, req: Int): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (noticeId != null) putExtra(MainActivity.EXTRA_OPEN_ID, noticeId)
        }
        return PendingIntent.getActivity(ctx, req, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun label(ctx: Context, category: String): String {
        val name = Store.category(ctx, category)?.name ?: "공지"
        val icon = when (category) { Category.WORK_ID -> "💰"; Category.TEACH_ID -> "🧑‍🏫"; else -> "📌" }
        return "$icon $name"
    }

    fun notice(ctx: Context, n: JSONObject) {
        if (!allowed(ctx)) return
        val id = n.optLong("id")
        val info = listOf(n.optString("role"), n.optString("pay"), n.optString("deadline").let { if (it.isBlank()) "" else "마감 $it" })
            .filter { it.isNotBlank() }.joinToString(" · ").ifBlank { n.optString("reason") }
        val notif = NotificationCompat.Builder(ctx, CH_MATCH)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("${label(ctx, n.optString("category"))} | ${n.optString("title")}")
            .setContentText(info)
            .setStyle(NotificationCompat.BigTextStyle().bigText("${n.optString("title")}\n$info\n${n.optString("dept")}"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(openIntent(ctx, id, (id % Int.MAX_VALUE).toInt()))
            .build()
        try { NotificationManagerCompat.from(ctx).notify((id % Int.MAX_VALUE).toInt() + 100, notif) } catch (_: SecurityException) {}
    }

    fun status(ctx: Context, title: String, text: String) {
        if (!allowed(ctx)) return
        val notif = NotificationCompat.Builder(ctx, CH_STATUS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openIntent(ctx, null, 0))
            .build()
        try { NotificationManagerCompat.from(ctx).notify(ID_STATUS, notif) } catch (_: SecurityException) {}
    }

    fun clearStatus(ctx: Context) = NotificationManagerCompat.from(ctx).cancel(ID_STATUS)

    fun working(ctx: Context): Notification =
        NotificationCompat.Builder(ctx, CH_WORK)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("공지 확인 중")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .build()
}
