package dev.groupsurvival.monitor

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 백그라운드 감시: 정해진 간격으로 서버 상태를 읽고, 꺼짐·터짐·멈춤·RAM 부족이면 알림.
 *
 * 배터리: CPU 를 계속 깨워 두지 않음. 확인할 때만 짧게(시간 제한 있는) 깨우고,
 * 화면이 꺼져 있으면 알람(AlarmManager)으로 다음 확인 때 깨움. 화면이 꺼져 있으면 간격을 늘림.
 */
class MonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null

    /** 알람·화면 켜짐 → 기다리던 것을 끝내고 바로 확인 */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var lastPollAt = 0L
    @Volatile private var activeIntervalSec = 30

    /** 화면이 오래 꺼져 있다가 켜지면 바로 새로 확인 (고정 알림이 오래된 값을 보이지 않게) */
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (SystemClock.elapsedRealtime() - lastPollAt >= activeIntervalSec * 1000L) wake.trySend(Unit)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOn, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(screenOn, filter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = Prefs(this)
        if (intent?.action == ACTION_STOP) {
            prefs.monitoring = false
            stopSelf()
            return START_NOT_STICKY
        }
        Notifier.ensureChannels(this)
        val notification = Notifier.ongoing(this, Notifier.Live("서버 확인 중", "서버 확인 준비 중…", "확인 중"))
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifier.ONGOING_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Notifier.ONGOING_ID, notification)
        }
        if (!prefs.monitoring || !prefs.configured) {
            releasePoll()
            stopSelf()
            return START_NOT_STICKY
        }
        // 설정이 바뀌었을 수 있으니 다시 시작
        loop?.cancel()
        loop = scope.launch { run() }
        return START_STICKY
    }

    private suspend fun run() {
        var lastMcAt = -1L
        var lastLive: Notifier.Live? = null
        while (currentCoroutineContext().isActive) {
            holdForPoll(this)
            val prefs = Prefs(this)
            val delayMs = try {
                val poll = StatusClient.fetch(this, prefs.address, prefs.token)
                val mcName = prefs.mcAddress
                val prev = prefs.alertState
                val now = SystemClock.elapsedRealtime()
                val sinceMc = if (lastMcAt < 0) Long.MAX_VALUE else now - lastMcAt
                val mc = if (mcName.isNotBlank() && Schedule.needsMcCheck(prev, poll, sinceMc)) {
                    lastMcAt = now
                    McPing.check(this, mcName)
                } else null
                val (state, actions) = Alerts.next(prev, poll, prefs.thresholds(), System.currentTimeMillis(), mc, mcName)
                prefs.alertState = state
                actions.forEach { Notifier.apply(this, it) }
                if (poll is Poll.Ok) {
                    val fresh = StatusClient.syncFeedback(prefs, poll.status.feedbackLatest)
                    if (fresh.isNotEmpty() && prefs.feedbackAlerts) Notifier.feedback(this, fresh)
                }
                // 내용이 같으면 알림을 다시 그리지 않음
                val live = summary(poll, state, mc, mcName)
                if (live != lastLive) {
                    Notifier.updateOngoing(this, live)
                    lastLive = live
                }
                lastPollAt = SystemClock.elapsedRealtime()
                activeIntervalSec = prefs.intervalSec
                val interactive = getSystemService(PowerManager::class.java).isInteractive
                val next = Schedule.nextDelaySec(interactive, prefs.intervalSec, prefs.idleIntervalSec, state) * 1000L
                if (prefs.keepAwake) scheduleAlarm(this, next) else cancelAlarm(this)
                next
            } finally {
                releasePoll()
            }
            withTimeoutOrNull(delayMs) { wake.receive() }
        }
    }

    /** 고정 알림 (제목, 내용, 상태 표시줄 칩에 들어갈 짧은 글자) */
    private fun summary(poll: Poll, state: AlertState, mc: McResult?, mcName: String): Notifier.Live = when {
        state.domainDown -> Notifier.Live("⚠ $mcName 접속 안 됨", (mc as? McResult.Fail)?.reason ?: "도메인으로 접속이 안 됩니다", "접속")
        state.apiOnlyDown && poll is Poll.Fail -> Notifier.Live("상태 주소 응답 없음",
            "$mcName 접속은 됨 · ${poll.reason}", "감시")
        else -> summary(poll, state)
    }

    private fun summary(poll: Poll, state: AlertState): Notifier.Live = when (poll) {
        is Poll.Ok -> {
            val s = poll.status
            val detail = String.format("TPS %.1f", s.tps1) +
                " · RAM ${Fmt.gb(s.heapUsed)}/${Fmt.gb(s.heapMax)}GB · CPU ${Fmt.percent(s.processCpu * 100)}"
            when {
                s.stalled -> Notifier.Live("⚠ 서버 멈춤", "${s.tickAgoMs / 1000}초째 멈춤 · $detail", "멈춤")
                state.heapHigh || state.sysLow -> Notifier.Live("⚠ 서버 RAM 부족", detail, "RAM")
                state.tpsLow -> Notifier.Live("⚠ 서버 느림", detail, String.format("TPS %.1f", s.tps1))
                else -> Notifier.Live("서버 정상", detail, String.format("TPS %d", s.tps1.toInt()))
            }
        }
        is Poll.Fail ->
            if (state.down) Notifier.Live("⚠ 서버 꺼짐", poll.reason, "꺼짐")
            else Notifier.Live("서버 응답 없음", "다시 확인 중… (${poll.reason})", "확인 중")
        Poll.Unauthorized -> Notifier.Live("⚠ 토큰이 맞지 않음", "앱 설정의 토큰을 확인하세요", "토큰")
        Poll.NoNetwork -> Notifier.Live("서버 감시 대기", "휴대폰 인터넷 연결 없음 (확인 보류)", "대기")
    }

    override fun onDestroy() {
        instance = null
        runCatching { unregisterReceiver(screenOn) }
        cancelAlarm(this)
        scope.cancel()
        releasePoll()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "dev.groupsurvival.monitor.STOP"

        /** 확인 한 번에 CPU 를 깨워 두는 최대 시간 (보통은 몇 초 만에 풀림) */
        private const val POLL_LOCK_MS = 60_000L

        @Volatile private var instance: MonitorService? = null
        private var pollLock: PowerManager.WakeLock? = null

        @Synchronized
        private fun lock(context: Context): PowerManager.WakeLock = pollLock
            ?: context.applicationContext.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GssMonitor::poll")
                .apply { setReferenceCounted(false) }
                .also { pollLock = it }

        /** 확인하는 동안만 CPU 를 깨워 둠 (시간 제한이 있어 혹시 못 풀어도 저절로 풀림) */
        fun holdForPoll(context: Context) = lock(context).acquire(POLL_LOCK_MS)

        @Synchronized
        fun releasePoll() {
            pollLock?.let { if (it.isHeld) it.release() }
        }

        /** 다음 확인 알람. 정확한 알람이 허용 안 되면 조금 늦을 수 있는 알람 */
        fun scheduleAlarm(context: Context, delayMs: Long) {
            val am = context.getSystemService(AlarmManager::class.java)
            val at = SystemClock.elapsedRealtime() + delayMs
            val pi = alarmIntent(context)
            val exact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
            val ok = exact && runCatching { am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi) }.isSuccess
            if (!ok) am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        }

        fun cancelAlarm(context: Context) {
            context.getSystemService(AlarmManager::class.java).cancel(alarmIntent(context))
        }

        private fun alarmIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context, 2, Intent(context, PollAlarmReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** 알람이 울림: CPU 를 깨워 둔 채로 바로 확인 */
        fun onAlarm(context: Context) {
            holdForPoll(context)
            val service = instance
            if (service != null) {
                service.wake.trySend(Unit)
                return
            }
            val prefs = Prefs(context)
            if (prefs.monitoring && prefs.configured) runCatching { start(context) }.onFailure { releasePoll() }
            else releasePoll()
        }

        fun start(context: Context) {
            context.startForegroundService(Intent(context, MonitorService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MonitorService::class.java))
        }
    }
}

/** 화면이 꺼져 있을 때 다음 확인 시각에 휴대폰을 깨우는 알람 */
class PollAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = MonitorService.onAlarm(context)
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = Prefs(context)
        if (prefs.monitoring && prefs.configured) MonitorService.start(context)
    }
}

object Notifier {
    const val ONGOING_ID = 1
    /** 실시간 업데이트는 중요도 '최소' 채널에서는 안 되므로 '낮음' 채널 (소리·진동 없음) */
    private const val CH_ONGOING = "status"
    private const val OLD_CH_ONGOING = "ongoing"
    private const val CH_URGENT = "urgent"
    private const val CH_WARNING = "warning"
    private const val CH_INFO = "info"
    private const val CH_FEEDBACK = "feedback"
    const val FEEDBACK_ID = 18

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.deleteNotificationChannel(OLD_CH_ONGOING)
        nm.createNotificationChannels(listOf(
            NotificationChannel(CH_ONGOING, "감시 중 표시 (실시간 현황)", NotificationManager.IMPORTANCE_LOW).apply {
                description = "서버 상태를 계속 보여 주는 고정 알림. 갤럭시 Now Bar·상태 표시줄 칩에도 표시"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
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
            NotificationChannel(CH_FEEDBACK, "익명 피드백", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "디스코드 봇 DM 으로 피드백·버그 제보가 왔을 때"
            },
        ))
    }

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** 고정 알림 내용. chip = 상태 표시줄 칩·Now Bar 에 들어가는 아주 짧은 글자 */
    data class Live(val title: String, val text: String, val chip: String)

    fun ongoing(context: Context, live: Live): Notification {
        val stop = PendingIntent.getService(
            context, 1, Intent(context, MonitorService::class.java).setAction(MonitorService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(context, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(live.title)
            .setContentText(live.text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openApp(context))
            .addAction(Notification.Action.Builder(null, "감시 끄기", stop).build())
        if (Prefs(context).liveUpdate) {
            // 실시간 업데이트(Live Updates) 요청: Android 16 QPR1+ 에서 상태 표시줄 칩, One UI 8+ 에서 Now Bar.
            // 예전 안드로이드에서는 그냥 무시되는 값
            builder.extras.putBoolean("android.requestPromotedOngoing", true)
            if (Build.VERSION.SDK_INT >= 36) builder.setShortCriticalText(live.chip)
        }
        return builder.build()
    }

    fun updateOngoing(context: Context, live: Live) {
        context.getSystemService(NotificationManager::class.java).notify(ONGOING_ID, ongoing(context, live))
    }

    /** 사용자가 이 앱의 실시간 업데이트를 꺼 두지 않았는지 (Android 16 미만이면 null = 해당 없음) */
    fun liveUpdateAllowed(context: Context): Boolean? =
        if (Build.VERSION.SDK_INT >= 36) context.getSystemService(NotificationManager::class.java).canPostPromotedNotifications()
        else null

    /** 새 익명 피드백 알림 (여러 개면 하나로 묶음) */
    fun feedback(context: Context, items: List<FeedbackItem>) {
        val bugs = items.count { it.bug }
        val title = when {
            items.size == 1 && bugs == 1 -> "🐞 새 버그 제보"
            items.size == 1 -> "📨 새 피드백"
            bugs > 0 -> "📨 새 피드백 ${items.size}개 (버그 ${bugs}개)"
            else -> "📨 새 피드백 ${items.size}개"
        }
        val text = items.takeLast(5).joinToString("\n") { (if (it.bug) "[버그] " else "") + it.text.replace('\n', ' ') }
        val n = Notification.Builder(context, CH_FEEDBACK)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(items.last().text.replace('\n', ' '))
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setShowWhen(true)
            .setContentIntent(openApp(context))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(FEEDBACK_ID, n)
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
