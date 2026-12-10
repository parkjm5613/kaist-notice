package app.kaistnotice

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * 15분 주기 확인.
 * 1) setAndAllowWhileIdle 알람: 절전(Doze) 중에도 울림 (앱당 최대 15분에 1번)
 * 2) 알람이 울리면 '긴급(expedited)' 작업으로 바로 실행
 * 3) WorkManager 주기 작업: 알람이 어떤 이유로 끊겨도 되살리는 예비 장치
 */
object Scheduler {
    private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun schedule(ctx: Context) {
        scheduleAlarm(ctx)
        val periodic = PeriodicWorkRequestBuilder<CheckWorker>(Store.intervalMin(ctx).toLong(), TimeUnit.MINUTES)
            .setConstraints(network)
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork("periodic", ExistingPeriodicWorkPolicy.UPDATE, periodic)
    }

    fun scheduleAlarm(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(
            ctx, 1, Intent(ctx, AlarmReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val at = System.currentTimeMillis() + Store.intervalMin(ctx) * 60_000L
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        Store.setStatus(ctx, "nextAlarm", java.text.SimpleDateFormat("HH:mm", java.util.Locale.KOREA).format(java.util.Date(at)))
    }

    fun runNow(ctx: Context, trigger: String) {
        val req = OneTimeWorkRequestBuilder<CheckWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setConstraints(network)
            .addTag(trigger)
            .build()
        // 설정을 바꾼 경우(기간 늘림 등)는 지금 도는 확인이 있으면 끝난 뒤 한 번 더 (바뀐 설정으로)
        val policy = if (trigger == "range" || trigger == "ai key") ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(ctx).enqueueUniqueWork("check-now", policy, req)
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        Scheduler.runNow(context, "alarm")
        Scheduler.scheduleAlarm(context)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        Scheduler.schedule(context)
        Scheduler.runNow(context, "boot")
    }
}

class CheckWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        Checker.run(applicationContext, tags.firstOrNull { it == "alarm" || it == "boot" || it == "manual" } ?: "periodic")
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val n = Notifier.working(applicationContext)
        return if (Build.VERSION.SDK_INT >= 29)
            ForegroundInfo(Notifier.ID_WORK, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(Notifier.ID_WORK, n)
    }
}
