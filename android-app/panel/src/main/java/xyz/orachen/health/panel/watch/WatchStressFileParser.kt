package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class WatchStressSample(
    val startMs: Long,
    val endMs: Long,
    val score: Int,
)

internal object WatchStressFileParser {
    private const val HEADER_BYTES = 48
    private const val RECORD_BYTES = 66
    private const val MAX_RECORDS = 4096

    fun parse(data: ByteArray): List<WatchStressSample> {
        if (data.size < HEADER_BYTES + RECORD_BYTES) {
            throw WatchProtocolException("压力文件为空")
        }
        val input = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val declared = input.long
        input.short
        val version = input.short.toInt() and 0xffff
        if (version != 3) throw WatchProtocolException("压力文件版本未适配：$version")
        if (declared < 0 || declared > 16L * 1024 * 1024) {
            throw WatchProtocolException("压力文件头无效")
        }
        input.position(HEADER_BYTES)
        val result = LinkedHashMap<String, WatchStressSample>()
        while (input.remaining() >= RECORD_BYTES) {
            val startSeconds = input.int
            val endSeconds = input.int
            input.int
            val score = input.get().toInt() and 0xff
            input.position(input.position() + 5)
            input.position(input.position() + 12 * 4)
            if (startSeconds <= 0 || endSeconds <= startSeconds || score !in 1..100) continue
            val start = startSeconds.toLong() * 1000L
            val end = endSeconds.toLong() * 1000L
            if (end - start > 2L * 86400_000L) continue
            val sample = WatchStressSample(start, end, score)
            result["$start:$end:$score"] = sample
            if (result.size >= MAX_RECORDS) break
        }
        if (result.isEmpty()) throw WatchProtocolException("压力文件没有有效记录")
        return result.values.toList()
    }
}
