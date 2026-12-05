package dev.groupsurvival.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 백그라운드 감시: 정해진 간격으로 서버 상태를 읽고, 꺼짐·터짐·멈춤·RAM 부족이면 알림 */
class MonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = Prefs(this)
        if (intent?.action == ACTION_STOP) {
            prefs.monitoring = false
            stopSelf()
            return START_NOT_STICKY
        }
        Notifier.ensureChannels(this)
        val notification = Notifier.ongoing(this, "서버 확인 준비 중…")
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifier.ONGOING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Notifier.ONGOING_ID, notification)
        }
        if (!prefs.monitoring || !prefs.configured) {
            stopSelf()
            return START_NOT_STICKY
        }
        updateWakeLock(prefs.keepAwake)
        // 설정이 바뀌었을 수 있으니 다시 시작
        loop?.cancel()
        loop = scope.launch { run() }
        return START_STICKY
    }

    private suspend fun run() {
        while (scope.isActive) {
            val prefs = Prefs(this)
            val poll = StatusClient.fetch(this, prefs.address, prefs.token)
            val (state, actions) = Alerts.next(prefs.alertState, poll, prefs.thresholds(), System.currentTimeMillis())
            prefs.alertState = state
            actions.forEach { Notifier.apply(this, it) }
            Notifier.updateOngoing(this, summary(poll, state))
            delay(prefs.intervalSec * 1000L)
        }
    }

    private fun summary(poll: Poll, state: AlertState): String = when (poll) {
        is Poll.Ok -> {
            val s = poll.status
            val head = if (s.stalled) "⚠ 멈춤" else String.format("TPS %.1f", s.tps1)
            "$head · RAM ${Fmt.gb(s.heapUsed)}/${Fmt.gb(s.heapMax)}GB · CPU ${Fmt.percent(s.processCpu * 100)}"
        }
        is Poll.Fail -> if (state.down) "⚠ 서버 꺼짐: ${poll.reason}" else "응답 없음, 다시 확인 중… (${poll.reason})"
        Poll.Unauthorized -> "⚠ 토큰이 맞지 않음"
        Poll.NoNetwork -> "휴대폰 인터넷 연결 없음 (확인 보류)"
    }

    private fun updateWakeLock(keepAwake: Boolean) {
        if (keepAwake && wakeLock == null) {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GssMonitor::poll").apply {
                setReferenceCounted(false)
                acquire()
            }
        } else if (!keepAwake) {
            wakeLock?.release()
            wakeLock = null
        }
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.release()
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "dev.groupsurvival.monitor.STOP"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, MonitorService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MonitorService::class.java))
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = Prefs(context)
        if (prefs.monitoring && prefs.configured) MonitorService.start(context)
    }
}

object Notifier {
    const val ONGOING_ID = 1
    private const val CH_ONGOING = "ongoing"
    private const val CH_URGENT = "urgent"
    private const val CH_WARNING = "warning"
    private const val CH_INFO = "info"

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(listOf(
            NotificationChannel(CH_ONGOING, "감시 중 표시", NotificationManager.IMPORTANCE_MIN).apply {
                description = "백그라운드 감시가 켜져 있다는 고정 알림"
                setShowBadge(false)
            },
            NotificationChannel(CH_URGENT, "서버 꺼짐·터짐·멈춤", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "서버가 꺼지거나 터지거나 멈췄을 때"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 400, 200, 400, 200, 400)
            },
            NotificationChannel(CH_WARNING, "RAM 부족·토큰 오류", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "RAM 이 얼마 안 남았을 때"
            },
            NotificationChannel(CH_INFO, "복구 알림", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "서버가 다시 켜졌거나 정상으로 돌아왔을 때"
            },
        ))
    }

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun ongoing(context: Context, text: String): Notification {
        val stop = PendingIntent.getService(
            context, 1, Intent(context, MonitorService::class.java).setAction(MonitorService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(context, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("서버 감시 중")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(context))
            .addAction(Notification.Action.Builder(null, "감시 끄기", stop).build())
            .build()
    }

    fun updateOngoing(context: Context, text: String) {
        context.getSystemService(NotificationManager::class.java).notify(ONGOING_ID, ongoing(context, text))
    }

    fun apply(context: Context, action: AlertAction) {
        val nm = context.getSystemService(NotificationManager::class.java)
        when (action) {
            is AlertAction.Cancel -> nm.cancel(action.id)
            is AlertAction.Show -> {
                val channel = when (action.level) {
                    Level.URGENT -> CH_URGENT
                    Level.WARNING -> CH_WARNING
                    Level.INFO -> CH_INFO
                }
                val n = Notification.Builder(context, channel)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(action.title)
                    .setContentText(action.text)
                    .setStyle(Notification.BigTextStyle().bigText(action.text))
                    .setAutoCancel(true)
                    .setWhen(System.currentTimeMillis())
                    .setShowWhen(true)
                    .setContentIntent(openApp(context))
                    .setCategory(if (action.level == Level.URGENT) Notification.CATEGORY_ALARM else Notification.CATEGORY_STATUS)
                    .build()
                nm.notify(action.id, n)
            }
        }
    }
}
