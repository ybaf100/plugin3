package dev.groupsurvival.monitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.Socket

class McPingTest {
    @Test fun parsesAddress() {
        assertEquals("hwanhee1.com" to null, McPing.parse("hwanhee1.com"))
        assertEquals("mc.example.com" to 25566, McPing.parse("mc.example.com:25566"))
        assertEquals("1.2.3.4" to 25565, McPing.parse(" 1.2.3.4:25565 "))
    }

    /** _minecraft._tcp.hwanhee1.com → 0 0 25565 mc.hwanhee1.com (이름 압축 포함) */
    @Test fun parsesSrvAnswer() {
        val q = Dns.buildQuery("_minecraft._tcp.hwanhee1.com", Dns.TYPE_SRV, 0x1234)
        val resp = q.copyOf().also { it[2] = 0x81.toByte(); it[3] = 0x80.toByte(); it[7] = 1 }.toMutableList()
        // 답: 이름 = 질문 이름 포인터(0xC00C), TYPE SRV, CLASS IN, TTL, RDATA
        val rdata = mutableListOf<Byte>(0, 0, 0, 0, 0x63, 0xDD.toByte()) // priority 0, weight 0, port 25565
        for (label in listOf("mc", "hwanhee1", "com")) { rdata += label.length.toByte(); rdata += label.toByteArray().toList() }
        rdata += 0
        resp += listOf(0xC0.toByte(), 0x0C, 0, 33, 0, 1, 0, 0, 1, 0x2C, 0, rdata.size.toByte())
        resp += rdata
        val srv = Dns.parseSrv(resp.toByteArray())
        assertEquals(listOf(Dns.Srv(0, 0, 25565, "mc.hwanhee1.com")), srv)
    }

    @Test fun motdPlainText() {
        val j = org.json.JSONObject("""{"text":"","extra":[{"text":"오픈 예정 "},{"text":"12월 6일","color":"gold"}]}""")
        assertEquals("오픈 예정 12월 6일", McPing.plain(j))
    }

    /** 이 컴퓨터에서 테스트 서버(25599)가 켜져 있을 때만: 실제 서버 목록 핑 */
    @Test fun pingsLocalServer() {
        val up = runCatching { Socket("127.0.0.1", 25599).close() }.isSuccess
        assumeTrue(up)
        val r = McPing.ping(McPing.Target("127.0.0.1", 25599, false), "localhost")
        assertTrue(r.toString(), r is McResult.Ok)
        println("ping: $r")
    }
}
