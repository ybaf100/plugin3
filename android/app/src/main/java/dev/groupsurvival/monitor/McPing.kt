package dev.groupsurvival.monitor

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.os.Build
import android.os.CancellationSignal
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 플레이어가 쓰는 주소(도메인)로 마인크래프트 서버 목록 핑이 되는지 */
sealed interface McResult {
    /** target = 실제로 접속한 곳 (SRV 를 따라간 주소) */
    data class Ok(val latencyMs: Long, val version: String, val motd: String, val target: String, val viaSrv: Boolean) : McResult
    data class Fail(val reason: String, val target: String?) : McResult
}

/**
 * 마인크래프트 클라이언트가 서버 목록에서 하는 것과 같은 확인:
 * 1) 포트를 안 적었으면 _minecraft._tcp.<도메인> SRV 레코드 조회 (없으면 도메인:25565)
 * 2) 핸드셰이크 + 상태 요청 → 응답(JSON)의 버전과 MOTD 만 읽음 (플레이어 목록은 읽지 않음)
 */
object McPing {
    private const val TIMEOUT_MS = 6000

    data class Target(val host: String, val port: Int, val viaSrv: Boolean) {
        override fun toString() = "$host:$port"
    }

    /** "도메인", "도메인:포트", "IP:포트" */
    fun parse(address: String): Pair<String, Int?> {
        val a = address.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        val colon = a.lastIndexOf(':')
        if (colon > 0 && a.indexOf(':') == colon) {
            val port = a.substring(colon + 1).toIntOrNull()
            if (port != null && port in 1..65535) return a.substring(0, colon) to port
        }
        return a to null
    }

    fun check(context: Context, address: String): McResult {
        val (host, port) = parse(address)
        if (host.isBlank()) return McResult.Fail("주소가 비어 있음", null)
        val target = if (port != null) Target(host, port, false) else {
            val srv = try {
                lookupSrv(context, "_minecraft._tcp.$host")
            } catch (e: Exception) {
                null
            }
            if (srv != null) Target(srv.target, srv.port, true) else Target(host, 25565, false)
        }
        return ping(target, host)
    }

    fun ping(target: Target, handshakeHost: String): McResult {
        val start = System.nanoTime()
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(target.host, target.port), TIMEOUT_MS)
                socket.soTimeout = TIMEOUT_MS
                val out = socket.getOutputStream()
                // 핸드셰이크 (프로토콜 -1 = 상태 확인용, 다음 상태 1 = status) + 상태 요청
                val hs = ByteArrayOutputStream().apply {
                    writeVarInt(0x00)
                    writeVarInt(-1)
                    val h = handshakeHost.toByteArray(Charsets.UTF_8)
                    writeVarInt(h.size); write(h)
                    write(target.port shr 8 and 0xFF); write(target.port and 0xFF)
                    writeVarInt(1)
                }.toByteArray()
                val packet = ByteArrayOutputStream().apply {
                    writeVarInt(hs.size); write(hs)
                    writeVarInt(1); writeVarInt(0x00)
                }.toByteArray()
                out.write(packet)
                out.flush()

                val input = DataInputStream(socket.getInputStream())
                val length = input.readVarInt()
                if (length <= 0 || length > 1 shl 21) return McResult.Fail("응답이 마인크래프트 서버가 아님", target.toString())
                val id = input.readVarInt()
                if (id != 0x00) return McResult.Fail("응답이 마인크래프트 서버가 아님", target.toString())
                val jsonLength = input.readVarInt()
                if (jsonLength <= 0 || jsonLength > length) return McResult.Fail("응답이 마인크래프트 서버가 아님", target.toString())
                val bytes = ByteArray(jsonLength)
                input.readFully(bytes)
                val latency = (System.nanoTime() - start) / 1_000_000
                val json = JSONObject(String(bytes, Charsets.UTF_8))
                val version = json.optJSONObject("version")?.optString("name").orEmpty()
                val motd = plain(json.opt("description")).replace(Regex("§."), "").trim()
                return McResult.Ok(latency, version, motd, target.toString(), target.viaSrv)
            }
        } catch (e: UnknownHostException) {
            return McResult.Fail("주소를 찾을 수 없음 (DNS)", target.toString())
        } catch (e: ConnectException) {
            return McResult.Fail("연결 거부됨 (서버 꺼짐 또는 포트 막힘)", target.toString())
        } catch (e: SocketTimeoutException) {
            return McResult.Fail("응답 시간 초과", target.toString())
        } catch (e: EOFException) {
            return McResult.Fail("연결이 중간에 끊김", target.toString())
        } catch (e: IOException) {
            return McResult.Fail("연결 실패 (${e.javaClass.simpleName})", target.toString())
        } catch (e: org.json.JSONException) {
            return McResult.Fail("응답을 읽을 수 없음", target.toString())
        }
    }

    /** MOTD(텍스트 컴포넌트)를 글자만 */
    fun plain(component: Any?): String = when (component) {
        null, JSONObject.NULL -> ""
        is String -> component
        is JSONArray -> (0 until component.length()).joinToString("") { plain(component.opt(it)) }
        is JSONObject -> component.optString("text") + plain(component.optJSONArray("extra"))
        else -> component.toString()
    }

    // ───────────────────────── SRV 조회 ─────────────────────────

    private fun lookupSrv(context: Context, name: String): Dns.Srv? {
        val response = if (Build.VERSION.SDK_INT >= 29) rawQuery(name) else udpQuery(context, name)
        return response?.let { Dns.parseSrv(it).minWithOrNull(compareBy({ s -> s.priority }, { s -> -s.weight })) }
    }

    /** Android 10+: 시스템 DNS (개인 DNS 설정도 따름) */
    private fun rawQuery(name: String): ByteArray? {
        val result = AtomicReference<ByteArray?>()
        val latch = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val cancel = CancellationSignal()
        try {
            DnsResolver.getInstance().rawQuery(
                null, name, DnsResolver.CLASS_IN, Dns.TYPE_SRV, DnsResolver.FLAG_EMPTY, executor, cancel,
                object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) {
                        result.set(answer); latch.countDown()
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        latch.countDown()
                    }
                },
            )
            if (!latch.await(5, TimeUnit.SECONDS)) cancel.cancel()
        } finally {
            executor.shutdown()
        }
        return result.get()
    }

    /** Android 9 이하: 지금 연결된 네트워크의 DNS 서버에 직접 물어봄 */
    private fun udpQuery(context: Context, name: String): ByteArray? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val servers = cm.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty()
        val id = (System.nanoTime() and 0xFFFF).toInt()
        val query = Dns.buildQuery(name, Dns.TYPE_SRV, id)
        for (server in servers) {
            try {
                DatagramSocket().use { socket ->
                    socket.soTimeout = 3000
                    socket.send(DatagramPacket(query, query.size, server, 53))
                    val buf = ByteArray(1500)
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    return buf.copyOf(packet.length)
                }
            } catch (e: IOException) {
                continue
            }
        }
        return null
    }

    private fun ByteArrayOutputStream.writeVarInt(value: Int) {
        var v = value
        while (true) {
            if (v and 0x7F.inv() == 0) {
                write(v); return
            }
            write(v and 0x7F or 0x80)
            v = v ushr 7
        }
    }

    private fun DataInputStream.readVarInt(): Int {
        var result = 0
        for (i in 0 until 5) {
            val b = readUnsignedByte()
            result = result or (b and 0x7F shl 7 * i)
            if (b and 0x80 == 0) return result
        }
        throw IOException("VarInt 가 너무 김")
    }
}

/** 아주 작은 DNS 메시지 만들기/읽기 (SRV 만) */
object Dns {
    const val TYPE_SRV = 33

    data class Srv(val priority: Int, val weight: Int, val port: Int, val target: String)

    fun buildQuery(name: String, type: Int, id: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) {
            out.write(v shr 8 and 0xFF); out.write(v and 0xFF)
        }
        u16(id); u16(0x0100) // 재귀 요청
        u16(1); u16(0); u16(0); u16(0)
        for (label in name.trimEnd('.').split('.')) {
            val b = label.toByteArray(Charsets.US_ASCII)
            out.write(b.size); out.write(b)
        }
        out.write(0)
        u16(type); u16(1)
        return out.toByteArray()
    }

    fun parseSrv(msg: ByteArray): List<Srv> {
        fun u16(p: Int) = (msg[p].toInt() and 0xFF shl 8) or (msg[p + 1].toInt() and 0xFF)
        if (msg.size < 12) return emptyList()
        val rcode = msg[3].toInt() and 0x0F
        if (rcode != 0) return emptyList()
        val qd = u16(4)
        val an = u16(6)
        var p = 12
        repeat(qd) { p = skipName(msg, p) + 4 }
        val result = mutableListOf<Srv>()
        repeat(an) {
            p = skipName(msg, p)
            val type = u16(p)
            val rdLength = u16(p + 8)
            val rd = p + 10
            if (type == TYPE_SRV && rdLength >= 7) {
                result += Srv(u16(rd), u16(rd + 2), u16(rd + 4), readName(msg, rd + 6))
            }
            p = rd + rdLength
        }
        return result
    }

    private fun skipName(msg: ByteArray, start: Int): Int {
        var p = start
        while (true) {
            val len = msg[p].toInt() and 0xFF
            if (len == 0) return p + 1
            if (len and 0xC0 == 0xC0) return p + 2
            p += len + 1
        }
    }

    private fun readName(msg: ByteArray, start: Int): String {
        val labels = mutableListOf<String>()
        var p = start
        var jumps = 0
        while (jumps < 20) {
            val len = msg[p].toInt() and 0xFF
            if (len == 0) break
            if (len and 0xC0 == 0xC0) {
                p = ((len and 0x3F) shl 8) or (msg[p + 1].toInt() and 0xFF)
                jumps++
                continue
            }
            labels += String(msg, p + 1, len, Charsets.US_ASCII)
            p += len + 1
        }
        return labels.joinToString(".")
    }
}
