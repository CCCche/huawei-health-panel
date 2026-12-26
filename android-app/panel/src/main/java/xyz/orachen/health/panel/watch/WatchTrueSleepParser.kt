package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class WatchTrueSleepNight(
    val startMs: Long,
    val endMs: Long,
    val stages: List<WatchSleepSegment>,
    val sleepScore: Int?,
    val avgHeartRate: Int?,
    val avgOxygen: Int?,
    val avgHrv: Int?,
    val avgBreathRate: Int?,
    val details: Map<String, Long> = emptyMap(),
)

internal object WatchTrueSleepParser {
    const val DICTIONARY_CLASS = 700013
    private const val MAX_SEQUENCES = 512
    private const val MAX_DETAIL_BYTES = 8 * 1024 * 1024

    private data class Stage(val startMs: Long, val endMs: Long, val stage: String)

    private data class Candidate(
        val startMs: Long,
        val endMs: Long,
        val stages: List<Stage>,
        val summary: Summary,
    )

    private class Summary {
        val details = linkedMapOf<String, Long>()
        var fallAsleep = -1L
        var bed = -1L
        var wakeup = -1L
        var validData = -1
        var score = -1
        var avgHeart = -1
        var minHeart = -1
        var maxHeart = -1
        var avgOxygen = -1
        var minOxygen = -1
        var maxOxygen = -1
        var avgBreath = -1
        var minBreath = -1
        var maxBreath = -1
        var avgHrv = -1
        var minHrv = -1
        var maxHrv = -1
        var present = false
    }

    fun parse(file: ByteArray, supportsBedTime: Boolean): List<WatchTrueSleepNight> {
        if (file.size < 32) throw WatchProtocolException("真睡眠文件过短")
        val input = ByteBuffer.wrap(file).order(ByteOrder.BIG_ENDIAN)
        val dataSize = input.int
        val dictionaryClass = input.int
        input.short
        input.short
        input.position(input.position() + 20)
        if (dataSize <= 0) throw WatchProtocolException("真睡眠文件长度无效")
        if (dictionaryClass != 0 && dictionaryClass != DICTIONARY_CLASS) {
            throw WatchProtocolException("真睡眠字典编号不匹配")
        }

        val candidates = ArrayList<Candidate>()
        while (input.remaining() >= 32 && candidates.size < MAX_SEQUENCES) {
            val startSeconds = input.int.toLong() and 0xffffffffL
            val endSeconds = input.int.toLong() and 0xffffffffL
            val dataVersion = input.get().toInt() and 0xff
            val summaryType = input.get().toInt() and 0xff
            val summaryLength = input.short.toInt() and 0xffff
            val detailLength = input.int
            input.position(input.position() + 16)
            if (summaryLength > input.remaining()) {
                throw WatchProtocolException("真睡眠摘要长度越界")
            }
            val summaryBytes = ByteArray(summaryLength)
            input.get(summaryBytes)
            if (detailLength < 0 ||
                detailLength > MAX_DETAIL_BYTES ||
                detailLength > input.remaining()
            ) {
                throw WatchProtocolException("真睡眠明细长度越界")
            }
            val detailBytes = ByteArray(detailLength)
            input.get(detailBytes)

            val summary = if (summaryType == 2) parseSummary(summaryBytes) else Summary()
            val stageOrigin = when {
                supportsBedTime && summary.validData >= 0 && summary.bed > 0 -> summary.bed
                summary.fallAsleep > 0 -> summary.fallAsleep
                else -> startSeconds
            }
            val stages = if (dataVersion == 1 && detailBytes.isNotEmpty()) {
                parseStages(detailBytes, stageOrigin)
            } else {
                emptyList()
            }
            val first = if (stages.isEmpty()) {
                if (summary.fallAsleep > 0) summary.fallAsleep else startSeconds
            } else {
                stages.first().startMs / 1000L
            }
            val last = if (stages.isEmpty()) {
                if (summary.wakeup > 0) summary.wakeup else endSeconds
            } else {
                stages.last().endMs / 1000L
            }
            if (first <= 0 || last <= first || last - first > 86400L) continue
            candidates += Candidate(
                startMs = first * 1000L,
                endMs = last * 1000L,
                stages = stages,
                summary = summary,
            )
        }

        candidates.sortByDescending { it.endMs - it.startMs }
        val accepted = ArrayList<Candidate>()
        for (candidate in candidates) {
            if (accepted.none { candidate.startMs < it.endMs && it.startMs < candidate.endMs }) {
                accepted += candidate
            }
        }
        accepted.sortBy { it.startMs }
        return accepted.map { night ->
            WatchTrueSleepNight(
                startMs = night.startMs,
                endMs = night.endMs,
                stages = night.stages.map {
                    WatchSleepSegment(it.startMs, it.endMs, it.stage)
                },
                sleepScore = night.summary.score.takeIf { it in 1..100 },
                avgHeartRate = night.summary.avgHeart.takeIf { it in 1..250 },
                avgOxygen = night.summary.avgOxygen.takeIf { it in 1..100 },
                avgHrv = night.summary.avgHrv.takeIf { it in 1..200 },
                avgBreathRate = night.summary.avgBreath.takeIf { it in 6..50 },
                details = with(night.summary) {
                    buildMap {
                        putAll(details)
                        if (supportsBedTime && bed > 0) put("bed_ms", bed * 1000)
                        if (fallAsleep > 0) put("fall_asleep_ms", fallAsleep * 1000)
                        if (wakeup > 0) put("wakeup_ms", wakeup * 1000)
                        if (minHeart > 0) put("min_hr", minHeart.toLong())
                        if (maxHeart > 0) put("max_hr", maxHeart.toLong())
                        if (minOxygen > 0) put("min_spo2", minOxygen.toLong())
                        if (maxOxygen > 0) put("max_spo2", maxOxygen.toLong())
                        if (minBreath > 0) put("min_breath", minBreath.toLong())
                        if (maxBreath > 0) put("max_breath", maxBreath.toLong())
                        if (minHrv > 0) put("min_hrv", minHrv.toLong())
                        if (maxHrv > 0) put("max_hrv", maxHrv.toLong())
                    }
                },
            )
        }
    }

    private fun parseStages(details: ByteArray, originSeconds: Long): List<Stage> {
        if (details.size % 4 != 0 || originSeconds <= 0) return emptyList()
        val input = ByteBuffer.wrap(details).order(ByteOrder.LITTLE_ENDIAN)
        val stages = ArrayList<Stage>()
        var seconds = originSeconds
        while (input.remaining() >= 8) {
            val duration = input.int
            val status = input.get().toInt() and 0xff
            input.position(input.position() + 3)
            if (duration <= 0 || duration % 60 != 0 || duration > 86400) continue
            val stage = when (status) {
                1 -> "light"
                2 -> "rem"
                3 -> "deep"
                4 -> "awake"
                5 -> "nap"
                else -> continue
            }
            val start = seconds * 1000L
            val end = (seconds + duration.toLong()) * 1000L
            seconds += duration.toLong()
            if (start <= 0 || end <= start) continue
            val previous = stages.lastOrNull()
            if (previous != null &&
                previous.stage == stage &&
                previous.endMs == start
            ) {
                stages[stages.lastIndex] = previous.copy(endMs = end)
            } else {
                stages += Stage(start, end, stage)
            }
        }
        return stages
    }

    private fun parseSummary(bytes: ByteArray): Summary {
        val summary = Summary()
        if (bytes.isNotEmpty()) walk(bytes, 0, summary)
        return summary
    }

    private fun walk(bytes: ByteArray, depth: Int, summary: Summary) {
        if (depth > 8 || bytes.isEmpty()) return
        val records = try {
            WatchWire.records(bytes)
        } catch (_: WatchProtocolException) {
            return
        }
        for (container in records) {
            if (container.tag and 0x80 == 0) continue
            val item = try {
                WatchFields.parse(container.value)
            } catch (_: WatchProtocolException) {
                null
            }
            if (item != null && item.has(3) && item.has(4) && item.has(5)) {
                updateSummary(
                    summary,
                    fieldInteger(item, 3, -1),
                    fieldInteger(item, 4, -1),
                    item.bytesOrEmpty(5),
                )
                continue
            }
            walk(container.value, depth + 1, summary)
        }
    }

    private fun updateSummary(summary: Summary, id: Int, type: Int, value: ByteArray) {
        val integer = longValue(type, value, -1L)
        val decimal = doubleValue(type, value, -1.0)
        fun detail(key: String, limit: Long) {
            if (integer in 0..limit) summary.details[key] = integer
        }
        when (id) {
            700013973 -> if (integer in 1..Int.MAX_VALUE.toLong()) summary.details["rising_ms"] = integer * 1000
            700013232 -> detail("efficiency", 100)
            700013254 -> detail("data_quality", 100)
            700013679 -> detail("deep_part_score", 100)
            700013721 -> detail("snore_freq", 1000)
            700013713 -> detail("latency_min", 1440)
            700013635 -> detail("wake_count", 1000)
            700013759 -> detail("rdi", 100)
            700013686 -> summary.fallAsleep = valid(integer, 0, Int.MAX_VALUE.toLong(), summary.fallAsleep)
            700013298 -> summary.bed = valid(integer, 0, Int.MAX_VALUE.toLong(), summary.bed)
            700013156 -> summary.wakeup = valid(integer, 0, Int.MAX_VALUE.toLong(), summary.wakeup)
            700013786 -> summary.validData = valid(integer, 0, Int.MAX_VALUE.toLong(), summary.validData.toLong()).toInt()
            700013245 -> summary.score = valid(integer, 0, 100, summary.score.toLong()).toInt()
            700013580 -> summary.avgHeart = valid(integer, 0, 250, summary.avgHeart.toLong()).toInt()
            700013436 -> summary.minHeart = valid(integer, 0, 250, summary.minHeart.toLong()).toInt()
            700013502 -> summary.maxHeart = valid(integer, 0, 250, summary.maxHeart.toLong()).toInt()
            700013468 -> summary.avgOxygen = valid(Math.round(decimal).toLong(), 0, 100, summary.avgOxygen.toLong()).toInt()
            700013340 -> summary.minOxygen = valid(Math.round(decimal).toLong(), 0, 100, summary.minOxygen.toLong()).toInt()
            700013026 -> summary.maxOxygen = valid(Math.round(decimal).toLong(), 0, 100, summary.maxOxygen.toLong()).toInt()
            700013886 -> summary.avgBreath = valid(integer, 0, 80, summary.avgBreath.toLong()).toInt()
            700013646 -> summary.minBreath = valid(integer, 0, 80, summary.minBreath.toLong()).toInt()
            700013492 -> summary.maxBreath = valid(integer, 0, 80, summary.maxBreath.toLong()).toInt()
            700013878 -> summary.avgHrv = valid(integer, 0, 200, summary.avgHrv.toLong()).toInt()
            700013305 -> summary.minHrv = valid(integer, 0, 200, summary.minHrv.toLong()).toInt()
            700013355 -> summary.maxHrv = valid(integer, 0, 200, summary.maxHrv.toLong()).toInt()
        }
        if (id in 700013000 until 700014000 && integer >= 0) summary.present = true
    }

    private fun valid(value: Long, minimum: Long, maximum: Long, fallback: Long): Long =
        if (value in minimum..maximum) value else fallback

    private fun longValue(type: Int, value: ByteArray, fallback: Long): Long {
        if (value.isEmpty() || value.size > 8) return fallback
        if (type == 6) {
            return try {
                Double.fromBits(unsigned(value)).toLong()
            } catch (_: RuntimeException) {
                fallback
            }
        }
        if (type in 1..4) {
            val parsed = unsigned(value)
            return if (parsed == 0xbf800000L) fallback else parsed
        }
        return fallback
    }

    private fun doubleValue(type: Int, value: ByteArray, fallback: Double): Double {
        if (value.isEmpty() || value.size > 8) return fallback
        if (type == 6) {
            return try {
                Double.fromBits(unsigned(value))
            } catch (_: RuntimeException) {
                fallback
            }
        }
        val parsed = longValue(type, value, fallback.toLong())
        return if (parsed == fallback.toLong()) fallback else parsed.toDouble()
    }

    private fun unsigned(value: ByteArray): Long {
        var result = 0L
        for (byte in value) result = (result shl 8) or (byte.toLong() and 0xff)
        return result
    }

    private fun fieldInteger(fields: WatchFields, tag: Int, fallback: Int): Int {
        val value = fields.bytesOrEmpty(tag)
        return if (value.size in 1..4) unsigned(value).toInt() else fallback
    }
}
