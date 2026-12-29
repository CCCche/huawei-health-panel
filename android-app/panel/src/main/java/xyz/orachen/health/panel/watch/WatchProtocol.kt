package xyz.orachen.health.panel.watch

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.LinkedHashMap

internal open class WatchProtocolException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Authentication failed because HP's stored watch binding is invalid or no longer accepted. */
internal class WatchAuthenticationException(message: String) : WatchProtocolException(message)
internal class WatchFrameException(message: String) : WatchProtocolException(message)

/**
 * A tagged field list used by the Huawei watch link.
 *
 * Field identifiers and payloads are facts defined by the wire protocol. This implementation
 * deliberately keeps the structure small and local to Health Panel.
 */
internal class WatchFields {
    private val values = LinkedHashMap<Int, ByteArray>()

    fun put(id: Int, value: ByteArray) = apply {
        require(id in 0..255) { "字段编号越界：$id" }
        values[id] = value.copyOf()
    }

    fun put(id: Int) = put(id, ByteArray(0))

    fun number(id: Int, value: Int) = put(id, byteArrayOf((value and 0xff).toByte()))

    fun integer(id: Int, value: Int) = put(
        id,
        ByteBuffer.allocate(4).putInt(value).array(),
    )

    fun has(id: Int): Boolean = values.containsKey(id)

    fun unsigned(id: Int, fallback: Int): Int {
        val value = values[id] ?: return fallback
        if (value.size !in 1..2) {
            throw WatchProtocolException("字段 $id 的长度不符合无符号整数格式")
        }
        return if (value.size == 1) {
            value[0].toInt() and 0xff
        } else {
            ((value[0].toInt() and 0xff) shl 8) or (value[1].toInt() and 0xff)
        }
    }

    fun intValue(id: Int, fallback: Int): Int {
        val value = values[id] ?: return fallback
        return if (value.size == 4) ByteBuffer.wrap(value).int else fallback
    }

    fun requireBytes(id: Int): ByteArray =
        values[id]?.takeIf { it.isNotEmpty() }?.copyOf()
            ?: throw WatchProtocolException("手表应答缺少字段 $id")

    fun bytesOrEmpty(id: Int): ByteArray = values[id]?.copyOf() ?: ByteArray(0)

    fun encode(): ByteArray {
        val result = ByteArrayOutputStream()
        for ((id, value) in values) {
            result.write(id)
            val length = value.size
            if (length < 0 || length > 0x3fffff) {
                throw WatchProtocolException("字段 $id 过长")
            }
            if (length >= 16384) result.write(0x80 or (length ushr 14))
            if (length >= 128) result.write(0x80 or ((length ushr 7) and 0x7f))
            result.write(length and 0x7f)
            result.write(value)
        }
        return result.toByteArray()
    }

    fun resultCode(): Int = intValue(127, -1)

    companion object {
        fun parse(bytes: ByteArray): WatchFields {
            val result = WatchFields()
            var cursor = 0
            while (cursor < bytes.size) {
                val id = bytes[cursor++].toInt() and 0xff
                if (id == 0 && cursor == bytes.size) break
                var length = 0
                var part: Int
                do {
                    if (cursor >= bytes.size || length > 0x1fffff) {
                        throw WatchProtocolException("字段长度损坏")
                    }
                    part = bytes[cursor++].toInt() and 0xff
                    length = (length shl 7) or (part and 0x7f)
                } while (part and 0x80 != 0)
                if (length < 0 || length > bytes.size - cursor) {
                    throw WatchProtocolException("字段内容越过报文边界")
                }
                if (result.values.containsKey(id)) {
                    throw WatchProtocolException("报文中字段 $id 重复")
                }
                result.values[id] = bytes.copyOfRange(cursor, cursor + length)
                cursor += length
            }
            return result
        }
    }
}

internal data class WatchRecord(val tag: Int, val value: ByteArray)

internal object WatchWire {
    private const val HEADER = 0x5a
    private const val MAX_MESSAGE_BYTES = 65535
    private const val MAX_FRAGMENTS = 256

    fun crc16(bytes: ByteArray, length: Int = bytes.size): Int {
        require(length in 0..bytes.size)
        var crc = 0
        for (index in 0 until length) {
            crc = crc xor ((bytes[index].toInt() and 0xff) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) {
                    ((crc shl 1) xor 0x1021) and 0xffff
                } else {
                    (crc shl 1) and 0xffff
                }
            }
        }
        return crc
    }

    fun write(output: OutputStream, negotiatedSlice: Int, packet: ByteArray) {
        if (negotiatedSlice !in 16..65535) {
            throw WatchProtocolException("协商的分片长度无效：$negotiatedSlice")
        }
        if (packet.size !in 2..MAX_MESSAGE_BYTES) {
            throw WatchProtocolException("待发送报文长度无效：${packet.size}")
        }
        val chunkSize = negotiatedSlice - 7
        if (packet.size > chunkSize * MAX_FRAGMENTS) {
            throw WatchProtocolException("待发送报文需要过多蓝牙分片")
        }
        val fragmented = packet.size > chunkSize
        var offset = 0
        var sequence = 0
        while (offset < packet.size) {
            val count = minOf(chunkSize, packet.size - offset)
            val flag = when {
                !fragmented -> 0
                offset == 0 -> 1
                offset + count == packet.size -> 3
                else -> 2
            }
            val bodyLength = count + if (fragmented) 2 else 1
            val frame = ByteBuffer.allocate(bodyLength + 5)
                .put(HEADER.toByte())
                .putShort(bodyLength.toShort())
                .put(flag.toByte())
            if (fragmented) frame.put(sequence.toByte())
            frame.put(packet, offset, count)
            val checksum = crc16(frame.array(), frame.position())
            frame.putShort(checksum.toShort())
            output.write(frame.array())
            offset += count
            sequence++
        }
        output.flush()
    }

    @Throws(IOException::class)
    fun read(input: DataInputStream, firstByteTimeoutMs: Int = 0): ByteArray {
        val message = ByteArrayOutputStream()
        if (firstByteTimeoutMs > 0) {
            val deadlineNanos = System.nanoTime() + firstByteTimeoutMs * 1_000_000L
            while (input.available() == 0) {
                if (System.nanoTime() >= deadlineNanos) {
                    throw SocketTimeoutException("等待蓝牙数据超时")
                }
                try {
                    Thread.sleep(10)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("等待蓝牙数据时被中断", error)
                }
            }
        }
        for (expectedSequence in 0 until MAX_FRAGMENTS) {
            val marker = try {
                input.readUnsignedByte()
            } catch (error: EOFException) {
                throw error
            }
            if (marker != HEADER) throw WatchFrameException("未知的蓝牙帧头：$marker")
            val bodyLength = input.readUnsignedShort()
            if (bodyLength < 3) throw WatchFrameException("蓝牙帧长度无效：$bodyLength")
            val frame = ByteBuffer.allocate(bodyLength + 3)
                .put(HEADER.toByte())
                .putShort(bodyLength.toShort())
                .array()
            input.readFully(frame, 3, bodyLength)
            val suppliedCrc = input.readUnsignedShort()
            if (crc16(frame) != suppliedCrc) {
                throw WatchFrameException("蓝牙帧 CRC 校验失败")
            }
            val flag = frame[3].toInt() and 0xff
            if (expectedSequence == 0) {
                if (flag > 1) throw WatchFrameException("蓝牙帧的首片标记无效")
            } else if (flag != 2 && flag != 3) {
                throw WatchFrameException("蓝牙分片顺序无效")
            }
            if (flag != 0) {
                val sequence = frame[4].toInt() and 0xff
                if (sequence != expectedSequence) {
                    throw WatchFrameException("蓝牙分片序号不连续")
                }
            }
            val dataOffset = if (flag == 0) 4 else 5
            val dataLength = bodyLength - (if (flag == 0) 1 else 2)
            if (dataLength < 0 || message.size() + dataLength > 65536) {
                throw WatchFrameException("蓝牙报文超过安全长度")
            }
            message.write(frame, dataOffset, dataLength)
            if (flag == 0 || flag == 3) return message.toByteArray()
        }
        throw WatchFrameException("蓝牙分片数量超过上限")
    }

    fun records(bytes: ByteArray): List<WatchRecord> {
        val result = ArrayList<WatchRecord>()
        var cursor = 0
        while (cursor < bytes.size) {
            val tag = bytes[cursor++].toInt() and 0xff
            var length = 0
            var part: Int
            do {
                if (cursor >= bytes.size || length > MAX_MESSAGE_BYTES) {
                    throw WatchProtocolException("嵌套记录长度损坏")
                }
                part = bytes[cursor++].toInt() and 0xff
                length = (length shl 7) or (part and 0x7f)
            } while (part and 0x80 != 0)
            if (length < 0 || length > bytes.size - cursor) {
                throw WatchProtocolException("嵌套记录越过报文边界")
            }
            result += WatchRecord(tag, bytes.copyOfRange(cursor, cursor + length))
            cursor += length
        }
        return result
    }
}
