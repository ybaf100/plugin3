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
    /** 도메인(마인크래프트 접속 주소) 연속 실패 횟수 */
    val mcFailCount: Int = 0,
    /** 서버는 켜져 있는데 도메인으로 접속이 안 됨 */
    val domainDown: Boolean = false,
    /** 도메인으로 접속은 되는데 상태 주소(감시용 포트)만 응답 없음 */
    val apiOnlyDown: Boolean = false,
    /** 1분 평균 TPS 가 기준 아래 */
    val tpsLow: Boolean = false,
)

/** tps: 1분 평균 TPS 가 이보다 낮으면 알림 (0 = 끔) */
data class Thresholds(val heapPercent: Int, val sysFreeMb: Int, val tps: Double = 18.0)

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
    const val DOMAIN = 15
    const val API = 16
    const val TPS = 17
}

object Alerts {
    /** 연속으로 이만큼 실패하면 안 되는 것으로 봄 (일시적인 끊김은 무시) */
    const val FAILS_FOR_DOWN = 2

    /** TPS 가 기준 + 이만큼 위로 올라와야 회복으로 봄 (기준 근처에서 알림이 계속 오가지 않게) */
    const val TPS_RECOVER_MARGIN = 1.0

    /**
     * @param mc 도메인 접속 확인 결과 (도메인을 안 정했으면 null)
     * @param mcName 알림에 보일 도메인 이름
     */
    fun next(
        state: AlertState, poll: Poll, th: Thresholds, now: Long,
        mc: McResult? = null, mcName: String = "도메인",
    ): Pair<AlertState, List<AlertAction>> {
        // 휴대폰 인터넷이 없으면 아무것도 판단하지 않음
        if (poll == Poll.NoNetwork) return state to emptyList()
        val out = mutableListOf<AlertAction>()
        var s = state.copy(
            failCount = if (poll is Poll.Fail) state.failCount + 1 else 0,
            mcFailCount = if (mc is McResult.Fail) state.mcFailCount + 1 else 0,
        )
        val apiReachable = poll is Poll.Ok || poll == Poll.Unauthorized
        val apiBad = s.failCount >= FAILS_FOR_DOWN
        val mcBad = mc != null && s.mcFailCount >= FAILS_FOR_DOWN
        val mcOk = mc is McResult.Ok
        val mcReason = (mc as? McResult.Fail)?.reason

        // ── 서버 꺼짐: 상태 주소도, 도메인 접속도 안 됨 (도메인을 안 정했으면 상태 주소만으로 판단)
        if (apiBad && (mc == null || mcBad) && !s.down) {
            s = s.copy(down = true, downSince = now, stalled = false, domainDown = false, apiOnlyDown = false)
            out += AlertAction.Cancel(AlertIds.STALL)
            out += AlertAction.Cancel(AlertIds.DOMAIN)
            out += AlertAction.Cancel(AlertIds.API)
            val why = (poll as? Poll.Fail)?.reason ?: ""
            out += AlertAction.Show(AlertIds.POWER, Level.URGENT, "서버 꺼짐",
                "서버가 응답하지 않습니다: $why" + if (mc != null) " · $mcName 접속도 안 됨" else "")
        }

        // ── 꺼졌던 서버에 도메인으로는 다시 접속되는데 상태 주소만 아직 응답 없음
        if (s.down && apiBad && mcOk) {
            s = s.copy(down = false, downSince = 0, apiOnlyDown = true)
            out += AlertAction.Show(AlertIds.POWER, Level.INFO, "서버 접속 복구", "$mcName 으로 다시 접속됩니다.")
            out += apiOnlyAlert(poll, mcName)
        } else if (apiBad && mcOk && !s.down && !s.apiOnlyDown) {
            // ── 도메인 접속은 되는데 상태 주소만 응답 없음 (감시 포트가 막혔거나 플러그인 문제)
            s = s.copy(apiOnlyDown = true)
            out += apiOnlyAlert(poll, mcName)
        } else if (!apiBad && s.apiOnlyDown) {
            s = s.copy(apiOnlyDown = false)
            out += AlertAction.Cancel(AlertIds.API)
        }

        // ── 서버는 켜져 있는데 도메인으로 접속이 안 됨 (DNS, 포트포워딩, 방화벽)
        if (apiReachable && mcBad && !s.domainDown) {
            s = s.copy(domainDown = true)
            out += AlertAction.Show(AlertIds.DOMAIN, Level.URGENT, "$mcName 접속 안 됨",
                "서버는 켜져 있지만 $mcName 으로 접속이 안 됩니다: $mcReason. 도메인(DNS)이나 포트 설정을 확인하세요.")
        } else if (s.domainDown && mcOk) {
            s = s.copy(domainDown = false)
            out += AlertAction.Show(AlertIds.DOMAIN, Level.INFO, "$mcName 접속 복구", "$mcName 으로 다시 접속됩니다.")
        } else if (s.domainDown && mc == null) {
            s = s.copy(domainDown = false)
            out += AlertAction.Cancel(AlertIds.DOMAIN)
        }

        when (poll) {
            Poll.NoNetwork, is Poll.Fail -> Unit

            Poll.Unauthorized -> {
                if (s.down) {
                    s = s.copy(down = false, downSince = 0)
                    out += AlertAction.Show(AlertIds.POWER, Level.INFO, "서버 연결 복구", "다시 응답합니다.")
                }
                if (!s.authError) {
                    s = s.copy(authError = true)
                    out += AlertAction.Show(AlertIds.AUTH, Level.WARNING, "토큰이 맞지 않음",
                        "서버는 켜져 있지만 앱의 토큰이 틀립니다. 콘솔 gss monitor 로 확인하세요.")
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
                s = s.copy(down = false, downSince = 0, bootId = st.bootId)

                // 메인 스레드 멈춤 (= 서버 렉으로 굳음, 오래 가면 Paper 가 강제 종료)
                if (st.stalled && !s.stalled) {
                    s = s.copy(stalled = true)
                    out += AlertAction.Show(AlertIds.STALL, Level.URGENT, "서버 멈춤",
                        "메인 스레드가 ${st.tickAgoMs / 1000}초째 멈춰 있습니다. 곧 터질 수 있습니다.")
                } else if (!st.stalled && s.stalled) {
                    s = s.copy(stalled = false)
                    out += AlertAction.Show(AlertIds.STALL, Level.INFO, "서버 멈춤 풀림", "다시 정상적으로 돌아갑니다.")
                }

                // 1분 평균 TPS
                if (th.tps > 0 && st.tps1 < th.tps && !s.tpsLow) {
                    s = s.copy(tpsLow = true)
                    out += AlertAction.Show(AlertIds.TPS, Level.WARNING, "서버 TPS 낮음",
                        String.format(java.util.Locale.ROOT, "1분 평균 TPS %.1f (기준 %.0f 미만) · MSPT %.1f", st.tps1, th.tps, st.mspt))
                } else if (s.tpsLow && (th.tps <= 0 || st.tps1 >= minOf(20.0, th.tps + TPS_RECOVER_MARGIN))) {
                    s = s.copy(tpsLow = false)
                    out += AlertAction.Show(AlertIds.TPS, Level.INFO, "서버 TPS 회복",
                        String.format(java.util.Locale.ROOT, "1분 평균 TPS %.1f", st.tps1))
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

    private fun apiOnlyAlert(poll: Poll, mcName: String) = AlertAction.Show(
        AlertIds.API, Level.WARNING, "상태 주소 응답 없음",
        "$mcName 으로 마인크래프트 접속은 되지만 감시용 상태 주소가 응답하지 않습니다" +
            ((poll as? Poll.Fail)?.reason?.let { ": $it" } ?: "") + ". RAM·멈춤 감시가 안 되는 상태입니다.",
    )
}
