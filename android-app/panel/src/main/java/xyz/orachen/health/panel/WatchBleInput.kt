package xyz.orachen.health.panel

import java.io.IOException
import java.io.InputStream
import java.util.Objects
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Turns independent GATT notifications into one ordered byte stream, without blocking callbacks. */
internal class WatchBleInput(private val capacity: Int = 256 * 1024) : InputStream() {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val chunks = ArrayDeque<ByteArray>()
    private var offset = 0
    private var size = 0
    private var failure: IOException? = null

    fun offer(bytes: ByteArray): Boolean = lock.withLock {
        if (failure != null || bytes.size > capacity - size) return false
        if (bytes.isNotEmpty()) {
            chunks.addLast(bytes.copyOf())
            size += bytes.size
            changed.signalAll()
        }
        true
    }

    fun fail(error: IOException) = lock.withLock {
        if (failure == null) failure = error
        size = 0
        offset = 0
        chunks.clear()
        changed.signalAll()
    }

    override fun available(): Int = lock.withLock {
        failure?.let { throw it }
        size
    }

    override fun read(): Int = lock.withLock {
        awaitBytes()
        val value = chunks.first()[offset].toInt() and 0xff
        consume(1)
        value
    }

    override fun read(buffer: ByteArray, start: Int, length: Int): Int = lock.withLock {
        Objects.checkFromIndexSize(start, length, buffer.size)
        if (length == 0) return 0
        awaitBytes()
        val count = minOf(length, size)
        var copied = 0
        while (copied < count) {
            val first = chunks.first()
            val take = minOf(count - copied, first.size - offset)
            first.copyInto(buffer, start + copied, offset, offset + take)
            consume(take)
            copied += take
        }
        count
    }

    private fun awaitBytes() {
        while (size == 0) {
            failure?.let { throw it }
            try {
                changed.await()
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("等待低功耗蓝牙数据时被中断", error)
            }
        }
    }

    private fun consume(count: Int) {
        size -= count
        offset += count
        if (offset == chunks.first().size) {
            chunks.removeFirst()
            offset = 0
        }
    }

    override fun close() = fail(IOException("低功耗蓝牙连接已关闭"))
}
