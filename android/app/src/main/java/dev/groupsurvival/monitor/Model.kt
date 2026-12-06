package dev.groupsurvival.monitor

import org.json.JSONObject

/** 플러그인 /status 응답. 플레이어 정보는 들어 있지 않음 */
data class ServerStatus(
    val bootId: String,
    val time: Long,
    val uptimeSec: Long,
    val previousShutdown: String,
    val version: String,
    val state: String,
    val tickAgoMs: Long,
    val stalled: Boolean,
    val tps1: Double,
    val tps5: Double,
    val tps15: Double,
    val mspt: Double,
    val heapUsed: Long,
    val heapMax: Long,
    val heapAfterGc: Long,
    val sysTotal: Long,
    val sysAvailable: Long,
    val cpu: Double,
    val processCpu: Double,
    val cores: Int,
    val diskFree: Long,
    val diskTotal: Long,
    val threads: Int,
    val chunks: Int,
    val entities: Int,
    /** 마지막 익명 피드백 번호 (예전 플러그인이면 0) */
    val feedbackLatest: Long = 0,
) {
    /** GC 뒤에도 남는 힙 비율 (실제로 쓰는 양). GC 정보가 없으면 지금 사용량 */
    val heapLivePercent: Double
        get() = if (heapMax <= 0) 0.0 else (if (heapAfterGc > 0) heapAfterGc else heapUsed) * 100.0 / heapMax

    val heapUsedPercent: Double
        get() = if (heapMax <= 0) 0.0 else heapUsed * 100.0 / heapMax

    val sysUsedPercent: Double
        get() = if (sysTotal <= 0 || sysAvailable < 0) 0.0 else (sysTotal - sysAvailable) * 100.0 / sysTotal

    companion object {
        fun parse(text: String): ServerStatus {
            val j = JSONObject(text)
            val tps = j.optJSONArray("tps")
            val heap = j.optJSONObject("heap") ?: JSONObject()
            val sys = j.optJSONObject("system") ?: JSONObject()
            val disk = j.optJSONObject("disk") ?: JSONObject()
            val world = j.optJSONObject("world") ?: JSONObject()
            return ServerStatus(
                bootId = j.optString("bootId"),
                time = j.optLong("time"),
                uptimeSec = j.optLong("uptimeSec"),
                previousShutdown = j.optString("previousShutdown", "normal"),
                version = j.optString("version"),
                state = j.optString("state", "running"),
                tickAgoMs = j.optLong("tickAgoMs"),
                stalled = j.optBoolean("stalled"),
                tps1 = tps?.optDouble(0, 0.0) ?: 0.0,
                tps5 = tps?.optDouble(1, 0.0) ?: 0.0,
                tps15 = tps?.optDouble(2, 0.0) ?: 0.0,
                mspt = j.optDouble("mspt", 0.0),
                heapUsed = heap.optLong("used"),
                heapMax = heap.optLong("max"),
                heapAfterGc = heap.optLong("afterGc"),
                sysTotal = sys.optLong("total", -1),
                sysAvailable = sys.optLong("available", -1),
                cpu = sys.optDouble("cpu", -1.0),
                processCpu = sys.optDouble("processCpu", -1.0),
                cores = sys.optInt("cores"),
                diskFree = disk.optLong("free", -1),
                diskTotal = disk.optLong("total", -1),
                threads = j.optInt("threads"),
                chunks = world.optInt("chunks"),
                entities = world.optInt("entities"),
                feedbackLatest = j.optLong("feedbackLatest", 0),
            )
        }
    }
}

/** 디스코드 DM 으로 온 익명 피드백 (보낸 사람 정보 없음) */
data class FeedbackItem(val id: Long, val time: Long, val bug: Boolean, val text: String) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("time", time).put("kind", if (bug) "bug" else "feedback").put("text", text)

    companion object {
        fun fromJson(o: JSONObject) = FeedbackItem(o.optLong("id"), o.optLong("time"), o.optString("kind") == "bug", o.optString("text"))

        /** /feedback 응답 또는 저장해 둔 목록 ({"items":[...]}) */
        fun parseList(text: String): List<FeedbackItem> {
            val arr = JSONObject(text).optJSONArray("items") ?: return emptyList()
            return (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }
        }

        fun listJson(items: List<FeedbackItem>): String =
            JSONObject().put("items", org.json.JSONArray().apply { items.forEach { put(it.toJson()) } }).toString()

        /**
         * 받아 둔 목록에 새로 받은 것을 합침 (번호순, 최근 keep 개).
         * 서버의 마지막 번호가 받아 둔 것보다 작으면 서버 기록이 지워진 것 → 받아 둔 목록을 비움
         */
        fun merge(cached: List<FeedbackItem>, fresh: List<FeedbackItem>, latest: Long, keep: Int = 100): List<FeedbackItem> {
            val base = if (cached.isNotEmpty() && latest < cached.maxOf { it.id }) emptyList() else cached
            return (base + fresh).associateBy { it.id }.values.sortedBy { it.id }.takeLast(keep)
        }
    }
}

sealed interface Poll {
    data class Ok(val status: ServerStatus) : Poll
    /** 서버에 닿지 않음 (꺼짐, 포트 막힘, 시간 초과 등) */
    data class Fail(val reason: String) : Poll
    /** 토큰이 틀림 (서버는 켜져 있음) */
    data object Unauthorized : Poll
    /** 휴대폰 인터넷이 없음 → 판단 보류 */
    data object NoNetwork : Poll
}

object Fmt {
    fun bytes(b: Long): String = when {
        b < 0 -> "-"
        b >= 1L shl 30 -> String.format("%.1f GB", b / (1L shl 30).toDouble())
        else -> String.format("%d MB", b shr 20)
    }

    fun gb(b: Long): String = if (b < 0) "-" else String.format("%.1f", b / (1L shl 30).toDouble())

    fun percent(v: Double): String = if (v < 0) "-" else String.format("%.0f%%", v)

    fun duration(sec: Long): String {
        val d = sec / 86400
        val h = sec % 86400 / 3600
        val m = sec % 3600 / 60
        return when {
            d > 0 -> "${d}일 ${h}시간"
            h > 0 -> "${h}시간 ${m}분"
            m > 0 -> "${m}분"
            else -> "${sec}초"
        }
    }

    fun ago(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 5 -> "방금"
            s < 60 -> "${s}초 전"
            s < 3600 -> "${s / 60}분 전"
            else -> "${s / 3600}시간 전"
        }
    }

    fun state(s: String): String = when (s) {
        "maintenance" -> "점검 중"
        "before_open" -> "오픈 전"
        else -> "운영 중"
    }

    fun clock(ms: Long): String =
        java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.KOREA).format(java.util.Date(ms))

    fun previousShutdown(s: String): String = when (s) {
        "crash" -> "비정상 (갑자기 꺼짐)"
        "freeze" -> "비정상 (멈춘 채로 꺼짐)"
        "first" -> "기록 없음"
        else -> "정상"
    }
}
