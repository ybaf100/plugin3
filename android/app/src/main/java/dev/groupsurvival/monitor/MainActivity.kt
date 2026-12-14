package dev.groupsurvival.monitor

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { AppTheme { App() } }
    }
}

private val Good = Color(0xFF2EB872)
private val Warn = Color(0xFFE8A33D)
private val Bad = Color(0xFFE5484D)
private val Idle = Color(0xFF8A8F98)

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

private data class Sample(val tps: Double, val heap: Double, val cpu: Double)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App() {
    val context = LocalContext.current
    val prefs = remember { Prefs(context) }
    var showSettings by rememberSaveable { mutableStateOf(!prefs.configured) }
    var configVersion by remember { mutableIntStateOf(0) }

    var poll by remember { mutableStateOf<Poll?>(null) }
    var lastOk by remember { mutableStateOf<ServerStatus?>(null) }
    var lastOkAt by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val history = remember { mutableStateListOf<Sample>() }
    var mc by remember { mutableStateOf<McResult?>(null) }
    var feedback by remember { mutableStateOf(prefs.feedback) }
    var feedbackRead by remember { mutableLongStateOf(prefs.feedbackRead) }

    // 앱이 화면에 보이는 동안 3초마다 새로 읽기
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(configVersion, showSettings) {
        if (showSettings || !prefs.configured) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var round = 0
            while (true) {
                // 도메인 접속 확인은 15초마다 (서버 목록 새로고침과 같은 요청이라 너무 자주 하지 않음)
                if (round++ % 5 == 0 && prefs.mcAddress.isNotBlank()) {
                    launch { mc = withContext(Dispatchers.IO) { McPing.check(context, prefs.mcAddress) } }
                } else if (prefs.mcAddress.isBlank()) {
                    mc = null
                }
                val p = withContext(Dispatchers.IO) { StatusClient.fetch(context, prefs.address, prefs.token) }
                poll = p
                now = System.currentTimeMillis()
                if (p is Poll.Ok) {
                    if (lastOk?.bootId != p.status.bootId) history.clear()
                    lastOk = p.status
                    lastOkAt = now
                    history += Sample(p.status.tps1, p.status.heapUsedPercent, p.status.processCpu * 100)
                    while (history.size > 100) history.removeAt(0)
                    // 새 익명 피드백이 있으면 받아 둠 (앱을 보고 있으니 알림은 안 보냄)
                    if (p.status.feedbackLatest != (feedback.maxOfOrNull { it.id } ?: 0L)) {
                        withContext(Dispatchers.IO) { StatusClient.syncFeedback(prefs, p.status.feedbackLatest) }
                        feedback = prefs.feedback
                        feedbackRead = prefs.feedbackRead
                    }
                }
                delay(3000)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (showSettings) "설정" else "GSS 모니터") },
                navigationIcon = {
                    if (showSettings && prefs.configured) {
                        IconButton(onClick = { showSettings = false }) {
                            Icon(Icons.Filled.ArrowBack, contentDescription = "뒤로")
                        }
                    }
                },
                actions = {
                    if (!showSettings) {
                        IconButton(onClick = { showSettings = true }) {
                            Icon(Icons.Filled.Settings, contentDescription = "설정")
                        }
                    }
                },
            )
        },
    ) { padding ->
        if (showSettings) {
            SettingsScreen(prefs, padding) {
                configVersion++
                poll = null
                mc = null
                lastOk = null
                history.clear()
                feedback = prefs.feedback
                feedbackRead = prefs.feedbackRead
                showSettings = false
            }
        } else {
            Dashboard(prefs, padding, poll, mc, lastOk, lastOkAt, now, history, feedback, feedbackRead) {
                prefs.feedbackRead = feedback.maxOfOrNull { it.id } ?: 0
                feedbackRead = prefs.feedbackRead
            }
        }
    }
}

// ───────────────────────── 대시보드 ─────────────────────────

@Composable
private fun Dashboard(
    prefs: Prefs, padding: PaddingValues, poll: Poll?, mc: McResult?, status: ServerStatus?, lastOkAt: Long, now: Long,
    history: List<Sample>, feedback: List<FeedbackItem>, feedbackRead: Long, onReadAll: () -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp,
            top = padding.calculateTopPadding() + 4.dp, bottom = padding.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { StatusHeader(poll, mc, status, lastOkAt, now, prefs.tpsLow) }
        if (prefs.mcAddress.isNotBlank()) item { DomainCard(prefs.mcAddress, mc) }
        if (status != null) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Metric(
                        "TPS", String.format("%.1f", status.tps1),
                        "5분 ${String.format("%.1f", status.tps5)} · 15분 ${String.format("%.1f", status.tps15)}",
                        color = when {
                            status.tps1 >= 18 -> Good
                            status.tps1 >= 14 -> Warn
                            else -> Bad
                        },
                        modifier = Modifier.weight(1f),
                    )
                    Metric(
                        "MSPT", String.format("%.1f", status.mspt), "50 넘으면 렉",
                        color = when {
                            status.mspt < 40 -> Good
                            status.mspt < 50 -> Warn
                            else -> Bad
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Metric(
                        "CPU (서버)", Fmt.percent(status.processCpu * 100),
                        "컴퓨터 전체 ${Fmt.percent(status.cpu * 100)} · ${status.cores}코어",
                        modifier = Modifier.weight(1f),
                    )
                    Metric(
                        "가동 시간", Fmt.duration(status.uptimeSec), "스레드 ${status.threads}개",
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            item { MemoryCard(status, prefs) }
            if (history.size >= 2) item { HistoryCard(history) }
        }
        item { FeedbackCard(feedback, feedbackRead, onReadAll) }
        item { MonitoringCard(prefs) }
        item {
            Text(
                "플레이어 이름·인원·위치 같은 플레이어 정보는 서버에서 보내지 않습니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

@Composable
private fun StatusHeader(poll: Poll?, mc: McResult?, status: ServerStatus?, lastOkAt: Long, now: Long, tpsWarn: Int) {
    val (color, title, detail) = when (poll) {
        null -> Triple(Idle, "확인 중…", "")
        is Poll.Fail if mc is McResult.Ok -> Triple(
            Warn, "상태 주소 응답 없음",
            "마인크래프트 접속은 되지만 감시용 상태 주소가 응답하지 않습니다 (${poll.reason})",
        )
        Poll.NoNetwork -> Triple(Idle, "휴대폰 인터넷 없음", "인터넷이 연결되면 다시 확인합니다")
        Poll.Unauthorized -> Triple(Warn, "토큰이 맞지 않음", "서버 콘솔 gss monitor 로 토큰을 확인하세요")
        is Poll.Fail -> Triple(
            Bad, "연결 안 됨",
            poll.reason + if (lastOkAt > 0) " · 마지막 응답 ${Fmt.ago(now - lastOkAt)}" else "",
        )
        is Poll.Ok -> {
            val s = poll.status
            when {
                s.stalled -> Triple(Bad, "멈춤", "메인 스레드가 ${s.tickAgoMs / 1000}초째 멈춰 있음")
                tpsWarn > 0 && s.tps1 < tpsWarn -> Triple(Warn, "느림", String.format("1분 평균 TPS가 %d 미만입니다", tpsWarn))
                else -> Triple(Good, "정상", "")
            }
        }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(14.dp).background(color, CircleShape))
                Spacer(Modifier.width(10.dp))
                Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            }
            if (detail.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (status != null) {
                Spacer(Modifier.height(10.dp))
                InfoLine("서버", "${status.version} · ${Fmt.state(status.state)}")
                InfoLine("지난번 종료", Fmt.previousShutdown(status.previousShutdown),
                    if (status.previousShutdown == "crash" || status.previousShutdown == "freeze") Warn else null)
                InfoLine("마지막 확인", Fmt.ago(now - lastOkAt))
            }
        }
    }
}

@Composable
private fun DomainCard(name: String, mc: McResult?) {
    val (color, title) = when (mc) {
        null -> Idle to "확인 중…"
        is McResult.Ok -> Good to "접속됨"
        is McResult.Fail -> Bad to "접속 안 됨"
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("접속 주소", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(color, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(title, style = MaterialTheme.typography.titleMedium, color = color)
            }
            Spacer(Modifier.height(6.dp))
            when (mc) {
                null -> Unit
                is McResult.Ok -> {
                    InfoLine("응답", "${mc.latencyMs} ms")
                    InfoLine("연결된 곳", mc.target + if (mc.viaSrv) " (SRV)" else "")
                    if (mc.version.isNotBlank()) InfoLine("버전", mc.version)
                    if (mc.motd.isNotBlank()) InfoLine("서버 목록 문구", mc.motd.lines().joinToString(" / ") { it.trim() })
                }
                is McResult.Fail -> {
                    InfoLine("이유", mc.reason, Bad)
                    if (mc.target != null) InfoLine("시도한 곳", mc.target)
                }
            }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String, color: Color? = null) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, Modifier.width(92.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = color ?: MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun Metric(label: String, value: String, sub: String, modifier: Modifier = Modifier, color: Color? = null) {
    Card(modifier = modifier) {
        Column(Modifier.padding(14.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = color ?: MaterialTheme.colorScheme.onSurface)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun MemoryCard(s: ServerStatus, prefs: Prefs) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("RAM", style = MaterialTheme.typography.titleMedium)
            Bar(
                "마인크래프트 (힙)", "${Fmt.bytes(s.heapUsed)} / ${Fmt.bytes(s.heapMax)}",
                s.heapUsedPercent, danger = s.heapLivePercent >= prefs.heapPercent,
            )
            Text(
                "정리(GC) 뒤에도 쓰는 양 ${Fmt.bytes(s.heapAfterGc)} (${Fmt.percent(s.heapLivePercent)}) · 경고 기준 ${prefs.heapPercent}%",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            if (s.sysTotal > 0 && s.sysAvailable >= 0) {
                Bar(
                    "서버 컴퓨터 전체", "남은 ${Fmt.bytes(s.sysAvailable)} / ${Fmt.bytes(s.sysTotal)}",
                    s.sysUsedPercent, danger = (s.sysAvailable shr 20) < prefs.sysFreeMb,
                )
            }
            if (s.diskTotal > 0) {
                val used = (s.diskTotal - s.diskFree) * 100.0 / s.diskTotal
                Bar("디스크", "남은 ${Fmt.bytes(s.diskFree)} / ${Fmt.bytes(s.diskTotal)}", used, danger = s.diskFree < (2L shl 30))
            }
        }
    }
}

@Composable
private fun Bar(label: String, value: String, percent: Double, danger: Boolean) {
    Column {
        Row(Modifier.fillMaxWidth()) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(value, style = MaterialTheme.typography.bodyMedium, color = if (danger) Bad else MaterialTheme.colorScheme.onSurface)
        }
        Spacer(Modifier.height(4.dp))
        LinearProgressIndicator(
            progress = { (percent / 100.0).toFloat().coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(8.dp),
            color = when {
                danger -> Bad
                percent >= 80 -> Warn
                else -> Good
            },
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
            drawStopIndicator = {},
            gapSize = 0.dp,
        )
    }
}

@Composable
private fun HistoryCard(history: List<Sample>) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("최근 ${history.size * 3 / 60}분 ${history.size * 3 % 60}초 (앱을 켠 뒤부터)", style = MaterialTheme.typography.titleMedium)
            Spark("TPS", history.map { it.tps }, 0.0, 20.0, Good, String.format("%.1f", history.last().tps))
            Spark("힙 사용 %", history.map { it.heap }, 0.0, 100.0, Warn, Fmt.percent(history.last().heap))
            Spark("CPU %", history.map { it.cpu }, 0.0, 100.0, MaterialTheme.colorScheme.primary, Fmt.percent(history.last().cpu))
        }
    }
}

@Composable
private fun Spark(label: String, values: List<Double>, min: Double, max: Double, color: Color, now: String) {
    Column {
        Row(Modifier.fillMaxWidth()) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(now, style = MaterialTheme.typography.bodySmall)
        }
        val grid = MaterialTheme.colorScheme.outlineVariant
        Canvas(Modifier.fillMaxWidth().height(44.dp)) {
            drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f)
            if (values.size < 2) return@Canvas
            val step = size.width / (values.size - 1)
            val path = Path()
            values.forEachIndexed { i, v ->
                val y = size.height - ((v.coerceIn(min, max) - min) / (max - min) * size.height).toFloat()
                if (i == 0) path.moveTo(0f, y) else path.lineTo(i * step, y)
            }
            drawPath(path, color, style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round))
        }
    }
}

// ───────────────────────── 익명 피드백 ─────────────────────────

/** 디스코드 봇 DM 으로 온 익명 피드백 (최근 것부터). 보낸 사람은 서버도 모름 */
@Composable
private fun FeedbackCard(items: List<FeedbackItem>, read: Long, onReadAll: () -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val unread = items.count { it.id > read }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("익명 피드백", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (unread > 0) {
                    Text("새 ${unread}개", color = Warn, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
                    TextButton(onClick = onReadAll) { Text("모두 읽음") }
                }
            }
            if (items.isEmpty()) {
                Text("아직 없음. 디스코드에서 봇에게 DM 을 보내면 여기에 보입니다.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val shown = items.asReversed().let { if (expanded) it else it.take(5) }
            shown.forEach { f ->
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("#${f.id}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(6.dp))
                    Text(if (f.bug) "버그" else "피드백", style = MaterialTheme.typography.labelMedium,
                        color = if (f.bug) Bad else MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)
                    if (f.id > read) {
                        Spacer(Modifier.width(6.dp))
                        Box(Modifier.size(8.dp).background(Warn, CircleShape))
                    }
                    Spacer(Modifier.weight(1f))
                    Text(Fmt.clock(f.time), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(f.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 2.dp))
            }
            if (items.size > 5) {
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "접기" else "더 보기 (${items.size}개)") }
            }
            Text("도배하는 사람은 서버 콘솔에서 gss feedback block <번호> 로 차단",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp))
        }
    }
}

// ───────────────────────── 백그라운드 감시 ─────────────────────────

@Composable
private fun MonitoringCard(prefs: Prefs) {
    val context = LocalContext.current
    var on by remember { mutableStateOf(prefs.monitoring) }
    val pm = context.getSystemService(PowerManager::class.java)
    var batteryOk by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(context.packageName)) }
    var liveAllowed by remember { mutableStateOf(Notifier.liveUpdateAllowed(context)) }
    val am = context.getSystemService(AlarmManager::class.java)
    fun exactAllowed() = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
    var exactOk by remember { mutableStateOf(exactAllowed()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(Unit) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            batteryOk = pm.isIgnoringBatteryOptimizations(context.packageName)
            liveAllowed = Notifier.liveUpdateAllowed(context)
            exactOk = exactAllowed()
        }
    }

    fun enable() {
        val old = prefs.alertState
        prefs.alertState = AlertState(bootId = old.bootId)
        prefs.monitoring = true
        MonitorService.start(context)
        on = true
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        enable()
        if (!granted) {
            android.widget.Toast.makeText(context, "알림 권한이 없으면 경고가 오지 않습니다", android.widget.Toast.LENGTH_LONG).show()
        }
    }

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("백그라운드 감시", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (on) "${prefs.intervalSec}초마다 확인 중 (화면 꺼짐 때 ${maxOf(prefs.intervalSec, prefs.idleIntervalSec)}초)"
                        else "꺼짐 (알림이 오지 않음)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(checked = on, onCheckedChange = { want ->
                    if (want) {
                        if (Build.VERSION.SDK_INT >= 33 &&
                            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) {
                            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            enable()
                        }
                    } else {
                        prefs.monitoring = false
                        MonitorService.stop(context)
                        on = false
                    }
                })
            }
            Text(
                "알림: 서버 꺼짐 · 터짐(비정상 종료 후 재시작) · 멈춤 · TPS 낮음 · RAM 부족",
                style = MaterialTheme.typography.bodySmall,
            )
            if (!batteryOk) {
                Text(
                    "휴대폰이 배터리 절약으로 감시를 멈출 수 있습니다. 아래 버튼으로 이 앱을 배터리 최적화에서 빼 주세요.",
                    style = MaterialTheme.typography.bodySmall, color = Bad,
                )
                Button(onClick = {
                    @Suppress("BatteryLife")
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                    runCatching { context.startActivity(intent) }
                }) { Text("배터리 최적화에서 빼기") }
            }
            if (prefs.keepAwake && !exactOk && Build.VERSION.SDK_INT >= 31) {
                Text(
                    "화면이 꺼져 있을 때 확인 시각이 조금씩 늦어질 수 있습니다. \"알람 및 리마인더\"를 허용하면 정해진 간격대로 확인합니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(onClick = {
                    val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
                    runCatching { context.startActivity(intent) }
                }) { Text("알람 및 리마인더 허용") }
            }
            if (prefs.liveUpdate) {
                Text(
                    when (liveAllowed) {
                        null -> "실시간 현황(Now Bar)은 Android 16 / One UI 8 이상에서만 됩니다."
                        false -> "이 앱의 실시간 알림이 꺼져 있어 Now Bar·상태 표시줄 칩에 안 뜹니다."
                        true -> "감시를 켜면 Now Bar·상태 표시줄 칩에 서버 상태가 뜹니다. 갤럭시에서 안 뜨면 개발자 옵션의 \"모든 앱의 실시간 알림\"을 켜 보세요."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (liveAllowed == false) Bad else MaterialTheme.colorScheme.onSecondaryContainer,
                )
                if (liveAllowed == false && Build.VERSION.SDK_INT >= 36) {
                    Button(onClick = {
                        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        runCatching { context.startActivity(intent) }.onFailure {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                            }
                        }
                    }) { Text("실시간 알림 켜기") }
                }
            }
            OutlinedButton(onClick = {
                Notifier.ensureChannels(context)
                Notifier.apply(context, AlertAction.Show(99, Level.URGENT, "테스트 알림", "서버가 꺼지면 이렇게 알림이 옵니다."))
            }) { Text("알림 테스트") }
        }
    }
}

// ───────────────────────── 설정 ─────────────────────────

@Composable
private fun SettingsScreen(prefs: Prefs, padding: PaddingValues, onSaved: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf(prefs.address) }
    var token by rememberSaveable { mutableStateOf(prefs.token) }
    var mcAddress by rememberSaveable { mutableStateOf(prefs.mcAddress) }
    var showToken by rememberSaveable { mutableStateOf(false) }
    var interval by rememberSaveable { mutableStateOf(prefs.intervalSec.toString()) }
    var idleInterval by rememberSaveable { mutableStateOf(prefs.idleIntervalSec.toString()) }
    var heap by rememberSaveable { mutableStateOf(prefs.heapPercent.toString()) }
    var sys by rememberSaveable { mutableStateOf(prefs.sysFreeMb.toString()) }
    var tps by rememberSaveable { mutableStateOf(prefs.tpsLow.toString()) }
    var keepAwake by rememberSaveable { mutableStateOf(prefs.keepAwake) }
    var liveUpdate by rememberSaveable { mutableStateOf(prefs.liveUpdate) }
    var feedbackAlerts by rememberSaveable { mutableStateOf(prefs.feedbackAlerts) }
    var testResult by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp,
            top = padding.calculateTopPadding() + 4.dp, bottom = padding.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                "서버 콘솔에서 gss monitor 를 치면 포트와 토큰이 나옵니다.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            OutlinedTextField(
                value = address, onValueChange = { address = it },
                label = { Text("서버 주소") }, placeholder = { Text("예: 123.45.67.89:25580") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
        }
        item {
            OutlinedTextField(
                value = token, onValueChange = { token = it },
                label = { Text("토큰") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showToken = !showToken }) { Text(if (showToken) "숨기기" else "보기") }
                },
            )
        }
        item {
            OutlinedTextField(
                value = mcAddress, onValueChange = { mcAddress = it },
                label = { Text("마인크래프트 접속 주소") }, placeholder = { Text("예: hwanhee1.com") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                supportingText = { Text("플레이어가 접속하는 주소. 이 주소로 접속되는지도 감시 (비우면 안 함)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = {
                    testResult = "확인 중…"
                    scope.launch {
                        val p = withContext(Dispatchers.IO) { StatusClient.fetch(context, address, token.trim()) }
                        val api = when (p) {
                            is Poll.Ok -> "상태 주소: 성공 · ${p.status.version}"
                            is Poll.Fail -> "상태 주소: 실패 (${p.reason})"
                            Poll.Unauthorized -> "상태 주소: 실패 (토큰이 틀림)"
                            Poll.NoNetwork -> "휴대폰 인터넷 없음"
                        }
                        val domain = if (mcAddress.isBlank()) "" else {
                            when (val m = withContext(Dispatchers.IO) { McPing.check(context, mcAddress) }) {
                                is McResult.Ok -> "\n${mcAddress.trim()}: 접속됨 · ${m.latencyMs} ms"
                                is McResult.Fail -> "\n${mcAddress.trim()}: 실패 (${m.reason})"
                            }
                        }
                        testResult = api + domain
                    }
                }, enabled = address.isNotBlank() && token.isNotBlank()) { Text("연결 테스트") }
                Text(testResult, style = MaterialTheme.typography.bodySmall)
            }
        }
        item { HorizontalDivider() }
        item {
            NumberField("확인 간격 (초)", interval, "화면이 켜져 있을 때 이 간격으로 확인 (10~600). 짧을수록 빨리 알지만 배터리를 더 씀") { interval = it }
        }
        item {
            NumberField("화면 꺼짐 때 확인 간격 (초)", idleInterval,
                "화면이 꺼져 있을 때 이 간격으로 확인 (30~900). 한 번 실패하면 ${Schedule.RETRY_SEC}초 뒤 다시 확인해서 꺼짐 알림은 크게 늦지 않음") { idleInterval = it }
        }
        item {
            NumberField("마인크래프트 RAM 경고 (%)", heap, "정리(GC) 뒤에도 최대 RAM의 이만큼 이상 쓰면 알림 (50~99)") { heap = it }
        }
        item {
            NumberField("TPS 경고 기준", tps, "1분 평균 TPS가 이보다 낮으면 알림, 1 이상 다시 오르면 회복 알림 (0 = 끔, 최대 20)") { tps = it }
        }
        item {
            NumberField("서버 컴퓨터 남은 RAM 경고 (MB)", sys, "서버 컴퓨터 전체 남은 RAM이 이보다 적으면 알림 (0 = 끔)") { sys = it }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("화면이 꺼져도 정확하게 확인", style = MaterialTheme.typography.bodyLarge)
                    Text("확인할 때만 알람으로 잠깐 깨움. 끄면 화면이 꺼져 있을 때 알림이 많이 늦게 올 수 있음",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = keepAwake, onCheckedChange = { keepAwake = it })
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("실시간 현황 (Now Bar)", style = MaterialTheme.typography.bodyLarge)
                    Text("감시 중 알림을 갤럭시 Now Bar·잠금화면·상태 표시줄 칩에 표시 (Android 16 / One UI 8 이상)",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = liveUpdate, onCheckedChange = { liveUpdate = it })
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("익명 피드백 알림", style = MaterialTheme.typography.bodyLarge)
                    Text("디스코드 봇 DM 으로 피드백·버그 제보가 오면 알림 (감시가 켜져 있을 때)",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = feedbackAlerts, onCheckedChange = { feedbackAlerts = it })
            }
        }
        item {
            Button(
                onClick = {
                    val changedServer = address.trim() != prefs.address || token.trim() != prefs.token
                    prefs.address = address
                    prefs.token = token
                    if (mcAddress.trim() != prefs.mcAddress) {
                        prefs.mcAddress = mcAddress
                        prefs.alertState = prefs.alertState.copy(mcFailCount = 0, domainDown = false, apiOnlyDown = false)
                    }
                    interval.toIntOrNull()?.let { prefs.intervalSec = it }
                    idleInterval.toIntOrNull()?.let { prefs.idleIntervalSec = it }
                    heap.toIntOrNull()?.let { prefs.heapPercent = it }
                    sys.toIntOrNull()?.let { prefs.sysFreeMb = it }
                    tps.toIntOrNull()?.let { prefs.tpsLow = it }
                    prefs.keepAwake = keepAwake
                    prefs.liveUpdate = liveUpdate
                    prefs.feedbackAlerts = feedbackAlerts
                    if (changedServer) {
                        prefs.alertState = AlertState()
                        prefs.feedback = emptyList() // 다른 서버의 피드백은 비움
                        prefs.feedbackNotified = -1
                        prefs.feedbackRead = 0
                    }
                    if (prefs.monitoring) MonitorService.start(context)
                    onSaved()
                },
                enabled = address.isNotBlank() && token.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("저장") }
        }
    }
}

@Composable
private fun NumberField(label: String, value: String, help: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = { v -> onChange(v.filter { it.isDigit() }.take(5)) },
        label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        supportingText = { Text(help) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}
