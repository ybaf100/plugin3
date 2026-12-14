package dev.groupsurvival.monitor

/**
 * 백그라운드 확인을 언제 할지 (배터리).
 * 확인할 때마다 휴대폰 통신 모듈이 깨어나 몇 초씩 전기를 많이 쓰므로, 문제가 없을 때는 드물게,
 * 문제가 보이기 시작하면 빨리 다시 확인해서 알림이 늦지 않게 함.
 */
object Schedule {
    /** 실패가 한 번 보이면 확정(연속 Alerts.FAILS_FOR_DOWN 번)될 때까지 이 간격으로 다시 확인 */
    const val RETRY_SEC = 15

    /** 도메인(마인크래프트 접속 주소) 확인: 아무 문제 없을 때는 이 간격마다만 */
    const val MC_EVERY_MS = 5 * 60_000L

    /**
     * 다음 확인까지 기다릴 시간 (초).
     * @param state Alerts.next 를 거친 새 상태
     */
    fun nextDelaySec(screenOn: Boolean, intervalSec: Int, idleIntervalSec: Int, state: AlertState): Int {
        val base = if (screenOn) intervalSec else maxOf(intervalSec, idleIntervalSec)
        val unconfirmed = state.failCount in 1 until Alerts.FAILS_FOR_DOWN ||
            state.mcFailCount in 1 until Alerts.FAILS_FOR_DOWN
        return if (unconfirmed) minOf(base, RETRY_SEC) else base
    }

    /**
     * 이번에 도메인 접속 확인(McPing)도 할지.
     * 건너뛰면 Alerts.next 에 mc = null 로 넘어가므로, 그게 "도메인 안 정함"과 같은 뜻이 되는 경우
     * (상태 주소 실패, 도메인 쪽에 문제가 남아 있음)에는 꼭 확인함.
     * @param state 이번 확인 전 상태
     * @param sinceLastMs 마지막 도메인 확인 뒤 지난 시간 (한 번도 안 했으면 Long.MAX_VALUE)
     */
    fun needsMcCheck(state: AlertState, poll: Poll, sinceLastMs: Long): Boolean = when {
        poll == Poll.NoNetwork -> false
        poll is Poll.Fail -> true
        state.mcFailCount > 0 || state.domainDown || state.apiOnlyDown -> true
        else -> sinceLastMs >= MC_EVERY_MS
    }
}
