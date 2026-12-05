package dev.groupsurvival.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertsTest {
    private val th = Thresholds(heapPercent = 85, sysFreeMb = 500)

    private fun status(
        boot: String = "a", prev: String = "normal", stalled: Boolean = false,
        heapAfterGc: Long = 1L shl 30, sysAvail: Long = 4L shl 30,
    ) = ServerStatus.parse(
        """{"bootId":"$boot","previousShutdown":"$prev","stalled":$stalled,"tickAgoMs":${if (stalled) 12000 else 30},
           "tps":[20,20,20],"mspt":2,"heap":{"used":${2L shl 30},"max":${4L shl 30},"afterGc":$heapAfterGc},
           "system":{"total":${8L shl 30},"available":$sysAvail,"cpu":0.1,"processCpu":0.05,"cores":4}}"""
    )

    private fun titles(a: List<AlertAction>) = a.filterIsInstance<AlertAction.Show>().map { it.title }

    @Test fun parsesStatus() {
        val s = status()
        assertEquals("a", s.bootId)
        assertEquals(25.0, s.heapLivePercent, 0.01)
        assertEquals(20.0, s.tps1, 0.0)
    }

    @Test fun downNeedsTwoFailsAndAlertsOnce() {
        var st = Alerts.next(AlertState(), Poll.Ok(status()), th, 0).first
        val (s1, a1) = Alerts.next(st, Poll.Fail("x"), th, 1000)
        assertTrue(a1.isEmpty())
        val (s2, a2) = Alerts.next(s1, Poll.Fail("x"), th, 2000)
        assertEquals(listOf("서버 꺼짐"), titles(a2))
        val (s3, a3) = Alerts.next(s2, Poll.Fail("x"), th, 3000)
        assertTrue(a3.isEmpty())
        st = s3
        // 비정상 종료 후 다시 켜짐
        val (_, a4) = Alerts.next(st, Poll.Ok(status(boot = "b", prev = "crash")), th, 63000)
        assertEquals(listOf("서버가 터졌다가 다시 켜짐"), titles(a4))
    }

    @Test fun noNetworkIsIgnored() {
        val st = Alerts.next(AlertState(), Poll.Ok(status()), th, 0).first
        var s = st
        repeat(5) { s = Alerts.next(s, Poll.NoNetwork, th, 0).first }
        assertEquals(st, s)
    }

    @Test fun quickRestartWithoutDowntimeStillReported() {
        val st = Alerts.next(AlertState(), Poll.Ok(status()), th, 0).first
        val (_, a) = Alerts.next(st, Poll.Ok(status(boot = "b", prev = "normal")), th, 1)
        assertEquals(listOf("서버 다시 켜짐"), titles(a))
    }

    @Test fun firstContactDoesNotAlertRestart() {
        val (_, a) = Alerts.next(AlertState(), Poll.Ok(status(prev = "crash")), th, 0)
        assertTrue(titles(a).isEmpty())
    }

    @Test fun stallAndRecovery() {
        val st = Alerts.next(AlertState(), Poll.Ok(status()), th, 0).first
        val (s1, a1) = Alerts.next(st, Poll.Ok(status(stalled = true)), th, 1)
        assertEquals(listOf("서버 멈춤"), titles(a1))
        val (_, a2) = Alerts.next(s1, Poll.Ok(status(stalled = true)), th, 2)
        assertTrue(a2.isEmpty())
        val (_, a3) = Alerts.next(s1, Poll.Ok(status()), th, 3)
        assertEquals(listOf("서버 멈춤 풀림"), titles(a3))
    }

    @Test fun heapWithHysteresis() {
        val st = Alerts.next(AlertState(), Poll.Ok(status()), th, 0).first
        val high = (4L shl 30) * 90 / 100
        val (s1, a1) = Alerts.next(st, Poll.Ok(status(heapAfterGc = high)), th, 1)
        assertEquals(listOf("서버 RAM 부족"), titles(a1))
        val (s2, a2) = Alerts.next(s1, Poll.Ok(status(heapAfterGc = (4L shl 30) * 82 / 100)), th, 2)
        assertTrue(a2.isEmpty()); assertTrue(s2.heapHigh)
        val (s3, a3) = Alerts.next(s2, Poll.Ok(status(heapAfterGc = (4L shl 30) * 70 / 100)), th, 3)
        assertEquals(listOf(AlertAction.Cancel(AlertIds.HEAP)), a3); assertTrue(!s3.heapHigh)
    }

    @Test fun systemRamLow() {
        val st = Alerts.next(AlertState(), Poll.Ok(status()), th, 0).first
        val (_, a) = Alerts.next(st, Poll.Ok(status(sysAvail = 300L shl 20)), th, 1)
        assertEquals(listOf("서버 컴퓨터 RAM 부족"), titles(a))
    }

    @Test fun urlBuilding() {
        assertEquals("http://1.2.3.4:25580/status", StatusClient.url("1.2.3.4:25580"))
        assertEquals("http://a.b:1/status", StatusClient.url("http://a.b:1/"))
        assertEquals("https://x/y", StatusClient.url("https://x/y"))
    }
}
