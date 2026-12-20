package xyz.orachen.health.panel.watch

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.LinkedHashMap
import java.util.zip.GZIPOutputStream

internal data class WatchEcgRecord(
    val startMs: Long,
    val endMs: Long,
    val averageHeartRate: Int,
    val sourceResult: Long,
    val sourceVersion: String,
    val waveformMicrovolts: List<Int>,
)

internal data class WatchEcgFile(
    val records: List<WatchEcgRecord>,
    val skipped: Int,
    val declaredSize: Int,
    val fileType: Int,
    val packageName: String,
)

internal object WatchEcgFileParser {
    const val FILE_TYPE = 0x18
    const val FILE_HEADER_BYTES = 32
    const val RECORD_HEADER_BYTES = 56
    const val SAMPLE_COUNT = 15_000
    const val SAMPLE_RATE_HZ = 500
    const val DURATION_SECONDS = 30
    const val MAX_FILE_BYTES = 4 * 1024 * 1024
    const val MAX_RECORDS = 32
    const val MAX_RECORD_BYTES = SAMPLE_COUNT * 4

    private val supportedResults = setOf(0L, 1L, 2L, 4L, 8L, 16L, 32L, 64L, 128L)

    fun parse(
        data: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
    ): WatchEcgFile {
        if (data.size !in FILE_HEADER_BYTES..MAX_FILE_BYTES) {
            throw WatchProtocolException("心电图文件头不完整")
        }
        val input = ByteBuffer.wrap(data)
        val declaredSize = input.int
        val fileType = input.short.toInt() and 0xffff
        val version = input.short.toInt() and 0xffff
        val packageLength = input.get().toInt() and 0xff
        if (version != 0) throw WatchProtocolException("心电图文件版本暂不支持：$version")
        if (input.remaining() < 23) throw WatchProtocolException("心电图文件头不完整")
        if (packageLength > 128 || packageLength > input.remaining() - 23) {
            throw WatchProtocolException("心电图包标识长度无效")
        }
        input.position(input.position() + 23)
        val packageBytes = ByteArray(packageLength)
        input.get(packageBytes)
        val usedPackage = unpaddedLength(packageBytes)
        val packageValue = packageBytes.copyOf(usedPackage)
        if (!printable(packageValue)) throw WatchProtocolException("心电图包标识无效")
        val packageName = String(packageValue, StandardCharsets.UTF_8).trim()

        val records = LinkedHashMap<Long, WatchEcgRecord>()
        var skipped = 0
        while (input.hasRemaining()) {
            if (input.remaining() < RECORD_HEADER_BYTES) {
                throw WatchProtocolException("心电图记录头不完整")
            }
            val startSeconds = Integer.toUnsignedLong(input.int)
            val endSeconds = Integer.toUnsignedLong(input.int)
            val rawLength = Integer.toUnsignedLong(input.int)
            val versionBytes = ByteArray(32)
            input.get(versionBytes)
            val sourceResult = Integer.toUnsignedLong(input.int)
            val averageHeart = input.short.toInt() and 0xffff
            input.short
            input.int
            if (rawLength > MAX_RECORD_BYTES || rawLength > input.remaining()) {
                throw WatchProtocolException("心电图采样长度越界")
            }
            val sampleBytes = rawLength.toInt()
            val cleanVersion = cleanVersion(versionBytes)
            if (
                !validHeader(
                    startSeconds,
                    endSeconds,
                    sourceResult,
                    averageHeart,
                    sampleBytes,
                    cleanVersion,
                    nowMs,
                )
            ) {
                input.position(input.position() + sampleBytes)
                skipped++
                continue
            }
            val samples = ArrayList<Int>(SAMPLE_COUNT)
            var validWaveform = true
            var previous = 0
            for (index in 0 until SAMPLE_COUNT) {
                val raw = input.float
                if (!raw.isFinite()) {
                    validWaveform = false
                    samples += 0
                    continue
                }
                val microvolts = Math.round(raw / 1_000.0).toInt()
                if (kotlin.math.abs(microvolts) > 30_000) validWaveform = false
                val delta = if (index == 0) microvolts else microvolts - previous
                if (kotlin.math.abs(delta) > 32_767) validWaveform = false
                samples += microvolts
                previous = microvolts
            }
            if (!validWaveform) {
                skipped++
                continue
            }
            val startMs = startSeconds * 1000L
            if (records.containsKey(startMs)) {
                skipped++
                continue
            }
            if (records.size >= MAX_RECORDS) {
                throw WatchProtocolException("心电图文件记录超过 $MAX_RECORDS 条")
            }
            records[startMs] = WatchEcgRecord(
                startMs = startMs,
                endMs = endSeconds * 1000L,
                averageHeartRate = averageHeart,
                sourceResult = sourceResult,
                sourceVersion = requireNotNull(cleanVersion),
                waveformMicrovolts = samples,
            )
        }
        return WatchEcgFile(
            records = records.values.toList(),
            skipped = skipped,
            declaredSize = declaredSize,
            fileType = fileType,
            packageName = packageName,
        )
    }

    fun waveformGzipBase64(samplesMicrovolts: List<Int>): String {
        if (samplesMicrovolts.isEmpty() || samplesMicrovolts.size > 120_000) {
            throw WatchProtocolException("心电图波形长度异常")
        }
        val raw = ByteBuffer.allocate(samplesMicrovolts.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        var previous = 0
        for ((index, microvolts) in samplesMicrovolts.withIndex()) {
            if (kotlin.math.abs(microvolts) > 30_000) {
                throw WatchProtocolException("心电图波形采样越界")
            }
            val delta = if (index == 0) microvolts else microvolts - previous
            if (kotlin.math.abs(delta) > 32_767) {
                throw WatchProtocolException("心电图波形差值越界")
            }
            raw.putShort(delta.toShort())
            previous = microvolts
        }
        val compressed = ByteArrayOutputStream()
        GZIPOutputStream(compressed).use { it.write(raw.array()) }
        return Base64.getEncoder().encodeToString(compressed.toByteArray())
    }

    private fun validHeader(
        startSeconds: Long,
        endSeconds: Long,
        sourceResult: Long,
        averageHeart: Int,
        sampleBytes: Int,
        version: String?,
        nowMs: Long,
    ): Boolean {
        if (
            startSeconds == 0L ||
            endSeconds <= startSeconds ||
            endSeconds - startSeconds != DURATION_SECONDS.toLong() ||
            sampleBytes != MAX_RECORD_BYTES ||
            averageHeart !in 1..250 ||
            sourceResult !in supportedResults ||
            version == null
        ) {
            return false
        }
        return endSeconds * 1000L <= nowMs + 60_000L
    }

    private fun cleanVersion(bytes: ByteArray): String? {
        val length = unpaddedLength(bytes)
        val value = String(bytes, 0, length, StandardCharsets.UTF_8).trim()
        return if (value.matches(Regex("[0-9A-Za-z._-]{0,64}"))) value else null
    }

    private fun unpaddedLength(bytes: ByteArray): Int {
        var length = bytes.size
        while (length > 0 && bytes[length - 1].toInt() == 0) length--
        return length
    }

    private fun printable(bytes: ByteArray): Boolean =
        bytes.all { (it.toInt() and 0xff) in 32..126 }
}
