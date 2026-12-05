package dev.groupsurvival.monitor

/** 알림을 한 번만 보내기 위한 상태 (Prefs 에 저장 → 앱이 다시 켜져도 같은 알림을 또 보내지 않음) */
data class AlertState(
    val failCount: Int = 0,
    val down: Boolean = false,
    val authError: Boolean = false,
    val stalled: Boolean = false,
    val heapHigh: Boolean = false,
    val sysLow: Boolean = false,
    val bootId: String? = null,
    val downSince: Long = 0,
)

data class Thresholds(val heapPercent: Int, val sysFreeMb: Int)

enum class Level { URGENT, WARNING, INFO }

sealed interface AlertAction {
    /** id 가 같은 알림은 새 알림이 덮어씀 */
    data class Show(val id: Int, val level: Level, val title: String, val text: String) : AlertAction
    data class Cancel(val id: Int) : AlertAction
}

object AlertIds {
    const val POWER = 10   // 꺼짐 / 다시 켜짐
    const val STALL = 11
    const val HEAP = 12
    const val SYS = 13
    const val AUTH = 14
}

object Alerts {
    /** 연속으로 이만큼 실패하면 꺼진 것으로 봄 (일시적인 끊김은 무시) */
    const val FAILS_FOR_DOWN = 2

    fun next(state: AlertState, poll: Poll, th: Thresholds, now: Long): Pair<AlertState, List<AlertAction>> {
        val out = mutableListOf<AlertAction>()
        var s = state
        when (poll) {
            Poll.NoNetwork -> return state to emptyList()

            Poll.Unauthorized -> {
                s = s.copy(failCount = 0)
                if (!s.authError) {
                    s = s.copy(authError = true)
                    out += AlertAction.Show(AlertIds.AUTH, Level.WARNING, "토큰이 맞지 않음",
                        "서버는 켜져 있지만 앱의 토큰이 틀립니다. 콘솔 gss monitor 로 확인하세요.")
                }
            }

            is Poll.Fail -> {
                s = s.copy(failCount = s.failCount + 1)
                if (s.failCount >= FAILS_FOR_DOWN && !s.down) {
                    s = s.copy(down = true, downSince = now, stalled = false)
                    out += AlertAction.Cancel(AlertIds.STALL)
                    out += AlertAction.Show(AlertIds.POWER, Level.URGENT, "서버 꺼짐",
                        "서버가 응답하지 않습니다: ${poll.reason}")
                }
            }

            is Poll.Ok -> {
                val st = poll.status
                if (s.authError) {
                    s = s.copy(authError = false)
                    out += AlertAction.Cancel(AlertIds.AUTH)
                }
                val restarted = s.bootId != null && s.bootId != st.bootId
                if (restarted) {
                    val (level, title) = when (st.previousShutdown) {
                        "crash" -> Level.URGENT to "서버가 터졌다가 다시 켜짐"
                        "freeze" -> Level.URGENT to "서버가 멈췄다가 다시 켜짐"
                        else -> Level.INFO to "서버 다시 켜짐"
                    }
                    val how = when (st.previousShutdown) {
                        "crash" -> "지난번 종료가 비정상(갑자기 꺼짐)이었습니다."
                        "freeze" -> "지난번에 멈춘 채로 꺼졌습니다."
                        else -> "정상적으로 재시작됐습니다."
                    }
                    val off = if (s.down && s.downSince > 0) " 꺼져 있던 시간: ${Fmt.duration((now - s.downSince) / 1000)}." else ""
                    out += AlertAction.Show(AlertIds.POWER, level, title, "$how$off")
                } else if (s.down) {
                    out += AlertAction.Show(AlertIds.POWER, Level.INFO, "서버 연결 복구",
                        "다시 응답합니다 (재시작은 없었음).")
                }
                s = s.copy(failCount = 0, down = false, downSince = 0, bootId = st.bootId)

                // 메인 스레드 멈춤 (= 서버 렉으로 굳음, 오래 가면 Paper 가 강제 종료)
                if (st.stalled && !s.stalled) {
                    s = s.copy(stalled = true)
                    out += AlertAction.Show(AlertIds.STALL, Level.URGENT, "서버 멈춤",
                        "메인 스레드가 ${st.tickAgoMs / 1000}초째 멈춰 있습니다. 곧 터질 수 있습니다.")
                } else if (!st.stalled && s.stalled) {
                    s = s.copy(stalled = false)
                    out += AlertAction.Show(AlertIds.STALL, Level.INFO, "서버 멈춤 풀림", "다시 정상적으로 돌아갑니다.")
                }

                // 힙 RAM (마인크래프트에 준 RAM)
                val heap = st.heapLivePercent
                if (heap >= th.heapPercent && !s.heapHigh) {
                    s = s.copy(heapHigh = true)
                    out += AlertAction.Show(AlertIds.HEAP, Level.WARNING, "서버 RAM 부족",
                        "마인크래프트 RAM ${Fmt.bytes(if (st.heapAfterGc > 0) st.heapAfterGc else st.heapUsed)} / ${Fmt.bytes(st.heapMax)} " +
                            "(${Fmt.percent(heap)}) 사용 중. 기준 ${th.heapPercent}%")
                } else if (heap < th.heapPercent - 5 && s.heapHigh) {
                    s = s.copy(heapHigh = false)
                    out += AlertAction.Cancel(AlertIds.HEAP)
                }

                // 서버 컴퓨터 전체 남은 RAM
                if (st.sysAvailable >= 0 && th.sysFreeMb > 0) {
                    val freeMb = st.sysAvailable shr 20
                    if (freeMb < th.sysFreeMb && !s.sysLow) {
                        s = s.copy(sysLow = true)
                        out += AlertAction.Show(AlertIds.SYS, Level.WARNING, "서버 컴퓨터 RAM 부족",
                            "남은 RAM ${Fmt.bytes(st.sysAvailable)} / ${Fmt.bytes(st.sysTotal)}. 기준 ${th.sysFreeMb} MB")
                    } else if (freeMb >= th.sysFreeMb + 200 && s.sysLow) {
                        s = s.copy(sysLow = false)
                        out += AlertAction.Cancel(AlertIds.SYS)
                    }
                }
            }
        }
        return s to out
    }
}
