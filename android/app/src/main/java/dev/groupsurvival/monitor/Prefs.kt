package dev.groupsurvival.monitor

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

class Prefs(context: Context) {
    private val sp: SharedPreferences = context.getSharedPreferences("gss", Context.MODE_PRIVATE)

    var address: String
        get() = sp.getString("address", "") ?: ""
        set(v) = sp.edit().putString("address", v.trim()).apply()

    /** 플레이어가 접속하는 마인크래프트 주소 (도메인). 비우면 도메인 접속 확인 안 함 */
    var mcAddress: String
        get() = sp.getString("mcAddress", "hwanhee1.com") ?: ""
        set(v) = sp.edit().putString("mcAddress", v.trim()).apply()

    var token: String
        get() = sp.getString("token", "") ?: ""
        set(v) = sp.edit().putString("token", v.trim()).apply()

    /** 백그라운드 확인 간격 (초) */
    var intervalSec: Int
        get() = sp.getInt("interval", 30)
        set(v) = sp.edit().putInt("interval", v.coerceIn(10, 600)).apply()

    /** 힙 RAM 경고 기준 (GC 뒤에도 남는 양, 최대 힙 대비 %) */
    var heapPercent: Int
        get() = sp.getInt("heapPercent", 85)
        set(v) = sp.edit().putInt("heapPercent", v.coerceIn(50, 99)).apply()

    /** 서버 컴퓨터 남은 RAM 경고 기준 (MB) */
    var sysFreeMb: Int
        get() = sp.getInt("sysFreeMb", 500)
        set(v) = sp.edit().putInt("sysFreeMb", v.coerceIn(0, 65536)).apply()

    /** 1분 평균 TPS 경고 기준 (0 = 끔) */
    var tpsLow: Int
        get() = sp.getInt("tpsLow", 18)
        set(v) = sp.edit().putInt("tpsLow", v.coerceIn(0, 20)).apply()

    var monitoring: Boolean
        get() = sp.getBoolean("monitoring", false)
        set(v) = sp.edit().putBoolean("monitoring", v).apply()

    /** 화면이 꺼져도 간격대로 확인 (CPU 를 깨워 둠 → 배터리를 조금 더 씀) */
    var keepAwake: Boolean
        get() = sp.getBoolean("keepAwake", true)
        set(v) = sp.edit().putBoolean("keepAwake", v).apply()

    /** 감시 알림을 실시간 업데이트로 올려 달라고 요청 (갤럭시 Now Bar, 상태 표시줄 칩) */
    var liveUpdate: Boolean
        get() = sp.getBoolean("liveUpdate", true)
        set(v) = sp.edit().putBoolean("liveUpdate", v).apply()

    var alertState: AlertState
        get() = AlertState(
            failCount = sp.getInt("a.fail", 0),
            down = sp.getBoolean("a.down", false),
            authError = sp.getBoolean("a.auth", false),
            stalled = sp.getBoolean("a.stalled", false),
            heapHigh = sp.getBoolean("a.heap", false),
            sysLow = sp.getBoolean("a.sys", false),
            bootId = sp.getString("a.boot", null),
            downSince = sp.getLong("a.downSince", 0),
            mcFailCount = sp.getInt("a.mcFail", 0),
            domainDown = sp.getBoolean("a.domain", false),
            apiOnlyDown = sp.getBoolean("a.apiOnly", false),
            tpsLow = sp.getBoolean("a.tps", false),
        )
        set(v) = sp.edit()
            .putInt("a.fail", v.failCount)
            .putBoolean("a.down", v.down)
            .putBoolean("a.auth", v.authError)
            .putBoolean("a.stalled", v.stalled)
            .putBoolean("a.heap", v.heapHigh)
            .putBoolean("a.sys", v.sysLow)
            .putString("a.boot", v.bootId)
            .putLong("a.downSince", v.downSince)
            .putInt("a.mcFail", v.mcFailCount)
            .putBoolean("a.domain", v.domainDown)
            .putBoolean("a.apiOnly", v.apiOnlyDown)
            .putBoolean("a.tps", v.tpsLow)
            .apply()

    val configured: Boolean get() = address.isNotBlank() && token.isNotBlank()

    fun thresholds() = Thresholds(heapPercent = heapPercent, sysFreeMb = sysFreeMb, tps = tpsLow.toDouble())
}

object StatusClient {
    fun url(address: String): String {
        var a = address.trim().trimEnd('/')
        if (!a.startsWith("http://") && !a.startsWith("https://")) a = "http://$a"
        val afterScheme = a.substringAfter("://")
        if (!afterScheme.contains('/')) a += "/status"
        return a
    }

    /** 휴대폰이 인터넷에 제대로 연결돼 있는지 (안드로이드가 확인한 연결) */
    fun hasInternet(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /**
     * 네트워크 작업이라 메인 스레드에서 부르면 안 됨.
     * 먼저 서버에 물어보고, 실패했을 때 휴대폰 인터넷이 없으면 "서버 꺼짐"이 아니라 NoNetwork (판단 보류).
     * (같은 와이파이 안의 서버처럼 "인터넷 확인"이 안 되는 연결에서도 성공하면 그대로 씀)
     */
    fun fetch(context: Context, address: String, token: String): Poll {
        val result = request(address, token)
        return if (result is Poll.Fail && !hasInternet(context)) Poll.NoNetwork else result
    }

    private fun request(address: String, token: String): Poll {
        val conn = try {
            URL(url(address)).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return Poll.Fail("주소가 잘못됨")
        }
        return try {
            conn.connectTimeout = 6000
            conn.readTimeout = 6000
            conn.useCaches = false
            conn.setRequestProperty("Authorization", "Bearer $token")
            when (val code = conn.responseCode) {
                200 -> Poll.Ok(ServerStatus.parse(conn.inputStream.bufferedReader().use { it.readText() }))
                401 -> Poll.Unauthorized
                404 -> Poll.Fail("주소는 열렸지만 GSS 모니터가 아님 (404)")
                else -> Poll.Fail("응답 코드 $code")
            }
        } catch (e: ConnectException) {
            Poll.Fail("연결 거부됨 (서버 꺼짐 또는 포트 막힘)")
        } catch (e: SocketTimeoutException) {
            Poll.Fail("응답 시간 초과")
        } catch (e: UnknownHostException) {
            Poll.Fail("주소를 찾을 수 없음")
        } catch (e: IOException) {
            Poll.Fail("연결 실패 (${e.javaClass.simpleName})")
        } catch (e: org.json.JSONException) {
            Poll.Fail("응답을 읽을 수 없음")
        } finally {
            conn.disconnect()
        }
    }
}
