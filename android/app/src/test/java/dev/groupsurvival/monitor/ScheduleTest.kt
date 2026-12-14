package dev.groupsurvival.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleTest {
    private val ok = Poll.Ok(ServerStatus.parse("""{"bootId":"a","tps":[20,20,20]}"""))

    @Test fun screenOffUsesLongerInterval() {
        assertEquals(30, Schedule.nextDelaySec(true, 30, 120, AlertState()))
        assertEquals(120, Schedule.nextDelaySec(false, 30, 120, AlertState()))
        // 확인 간격이 더 길면 그것을 씀
        assertEquals(300, Schedule.nextDelaySec(false, 300, 120, AlertState()))
    }

    @Test fun retriesQuicklyUntilFailureIsConfirmed() {
        assertEquals(Schedule.RETRY_SEC, Schedule.nextDelaySec(false, 30, 120, AlertState(failCount = 1)))
        assertEquals(Schedule.RETRY_SEC, Schedule.nextDelaySec(false, 30, 120, AlertState(mcFailCount = 1)))
        // 꺼짐이 확정된 뒤에는 원래 간격
        assertEquals(120, Schedule.nextDelaySec(false, 30, 120, AlertState(failCount = 2, down = true)))
        // 간격이 이미 더 짧으면 그대로
        assertEquals(10, Schedule.nextDelaySec(true, 10, 120, AlertState(failCount = 1)))
    }

    @Test fun domainCheckOnlyWhenNeeded() {
        assertFalse(Schedule.needsMcCheck(AlertState(), ok, 60_000))
        assertTrue(Schedule.needsMcCheck(AlertState(), ok, Schedule.MC_EVERY_MS))
        assertTrue(Schedule.needsMcCheck(AlertState(), ok, Long.MAX_VALUE))
        assertTrue(Schedule.needsMcCheck(AlertState(), Poll.Fail("x"), 0))
        assertTrue(Schedule.needsMcCheck(AlertState(mcFailCount = 1), ok, 0))
        assertTrue(Schedule.needsMcCheck(AlertState(domainDown = true), ok, 0))
        assertFalse(Schedule.needsMcCheck(AlertState(), Poll.NoNetwork, Long.MAX_VALUE))
    }

    /** 도메인 확인을 건너뛴 회차(mc = null)가 도메인 상태를 지우거나 꺼짐으로 잘못 보지 않는지 */
    @Test fun skippingDomainCheckKeepsAlertsCorrect() {
        val th = Thresholds(heapPercent = 85, sysFreeMb = 0, tps = 0.0)
        var st = Alerts.next(AlertState(), ok, th, 0, McResult.Ok(10, "", "", "h:1", false), "h").first
        // 문제 없을 때 건너뜀 → 아무 알림 없음
        val (s1, a1) = Alerts.next(st, ok, th, 1, null, "h")
        assertTrue(a1.isEmpty())
        st = s1
        // 상태 주소 실패면 꼭 도메인도 확인하므로 꺼짐 판단은 두 가지를 다 봄
        assertTrue(Schedule.needsMcCheck(st, Poll.Fail("x"), 0))
    }
}
