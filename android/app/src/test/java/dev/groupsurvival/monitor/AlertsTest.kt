package dev.groupsurvival.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertsTest {
    private val th = Thresholds(heapPercent = 85, sysFreeMb = 500)

    private fun status(
        boot: String = "a", prev: String = "normal", stalled: Boolean = false,
        heapAfterGc: Long = 1L shl 30, sysAvail: Long = 4L shl 30, tps: Double = 20.0,
    ) = ServerStatus.parse(
        """{"bootId":"$boot","previousShutdown":"$prev","stalled":$stalled,"tickAgoMs":${if (stalled) 12000 else 30},
           "tps":[$tps,20,20],"mspt":2,"heap":{"used":${2L shl 30},"max":${4L shl 30},"afterGc":$heapAfterGc},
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

    @Test fun tpsLowOnceThenRecoverWithMargin() {
        val st = Alerts.next(AlertState(), Poll.Ok(status()), th, 0).first
        val (s1, a1) = Alerts.next(st, Poll.Ok(status(tps = 17.5)), th, 1)
        assertEquals(listOf("서버 TPS 낮음"), titles(a1))
        val (s2, a2) = Alerts.next(s1, Poll.Ok(status(tps = 16.0)), th, 2)
        assertTrue(a2.isEmpty())
        val (s3, a3) = Alerts.next(s2, Poll.Ok(status(tps = 18.5)), th, 3)
        assertTrue(a3.isEmpty()); assertTrue(s3.tpsLow)
        val (s4, a4) = Alerts.next(s3, Poll.Ok(status(tps = 19.2)), th, 4)
        assertEquals(listOf("서버 TPS 회복"), titles(a4)); assertTrue(!s4.tpsLow)
        // 18 딱 맞으면 알림 없음, 0 이면 끔
        assertTrue(Alerts.next(s4, Poll.Ok(status(tps = 18.0)), th, 5).second.isEmpty())
        assertTrue(Alerts.next(st, Poll.Ok(status(tps = 5.0)), th.copy(tps = 0.0), 6).second.isEmpty())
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

    private val ok = McResult.Ok(30, "Paper", "", "mc.hwanhee1.com:25565", true)
    private val bad = McResult.Fail("연결 거부됨", "mc.hwanhee1.com:25565")

    @Test fun domainDownWhileServerUp() {
        var st = Alerts.next(AlertState(), Poll.Ok(status()), th, 0, ok, "hwanhee1.com").first
        val (s1, a1) = Alerts.next(st, Poll.Ok(status()), th, 1, bad, "hwanhee1.com")
        assertTrue(a1.isEmpty())
        val (s2, a2) = Alerts.next(s1, Poll.Ok(status()), th, 2, bad, "hwanhee1.com")
        assertEquals(listOf("hwanhee1.com 접속 안 됨"), titles(a2))
        val (_, a3) = Alerts.next(s2, Poll.Ok(status()), th, 3, ok, "hwanhee1.com")
        assertEquals(listOf("hwanhee1.com 접속 복구"), titles(a3))
    }

    @Test fun bothFailIsServerDownOnly() {
        val st = Alerts.next(AlertState(), Poll.Ok(status()), th, 0, ok, "d").first
        val s1 = Alerts.next(st, Poll.Fail("x"), th, 1, bad, "d").first
        val (s2, a2) = Alerts.next(s1, Poll.Fail("x"), th, 2, bad, "d")
        assertEquals(listOf("서버 꺼짐"), titles(a2))
        assertTrue(!s2.domainDown)
    }

    @Test fun apiFailsButDomainWorks() {
        val st = Alerts.next(AlertState(), Poll.Ok(status()), th, 0, ok, "d").first
        val s1 = Alerts.next(st, Poll.Fail("x"), th, 1, ok, "d").first
        val (s2, a2) = Alerts.next(s1, Poll.Fail("x"), th, 2, ok, "d")
        assertEquals(listOf("상태 주소 응답 없음"), titles(a2))
        assertTrue(!s2.down)
        val (_, a3) = Alerts.next(s2, Poll.Ok(status()), th, 3, ok, "d")
        assertEquals(listOf(AlertAction.Cancel(AlertIds.API)), a3)
    }

    @Test fun downThenDomainBackFirst() {
        val st = Alerts.next(AlertState(), Poll.Ok(status()), th, 0, ok, "d").first
        var s = Alerts.next(st, Poll.Fail("x"), th, 1, bad, "d").first
        s = Alerts.next(s, Poll.Fail("x"), th, 2, bad, "d").first
        assertTrue(s.down)
        val (s3, a3) = Alerts.next(s, Poll.Fail("x"), th, 3, ok, "d")
        assertEquals(listOf("서버 접속 복구", "상태 주소 응답 없음"), titles(a3))
        assertTrue(!s3.down && s3.apiOnlyDown)
    }
}
