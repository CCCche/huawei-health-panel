package xyz.orachen.health.panel

import xyz.orachen.health.panel.watch.WatchCrypto
import xyz.orachen.health.panel.watch.WatchFields
import xyz.orachen.health.panel.watch.WatchSession
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

internal data class WatchNoticeItem(
    val key: String,
    val packageName: String,
    val channel: String,
    val category: String,
    val id: Int,
    val postedMs: Long,
    val title: String,
    val body: String,
    val quiet: Boolean,
    val stagedAtElapsedMs: Long = 0L,
    val originallyQuiet: Boolean = quiet,
    val stagingEligible: Boolean = false,
)

internal interface WatchNoticeSink {
    fun post(fields: WatchFields)
    fun remove(fields: WatchFields)
}

internal object WatchNotificationSilence {
    fun phoneNotificationSilent(
        rankingImportance: Int,
        ambient: Boolean,
        hasChannel: Boolean,
        channelImportance: Int,
        channelHasSound: Boolean,
        channelShouldVibrate: Boolean,
    ): Boolean {
        if (ambient) return true
        if (rankingImportance <= 2) return true
        if (!hasChannel) return false
        if (channelImportance <= 2) return true
        return !channelHasSound && !channelShouldVibrate
    }
}

internal object WatchNotificationEncoding {
    fun limit(value: String, budget: Int): String {
        var cursor = 0
        var used = 0
        while (cursor < value.length) {
            val codePoint = value.codePointAt(cursor)
            val bytes = when {
                codePoint < 128 -> 1
                codePoint < 2048 -> 2
                codePoint < 65536 -> 3
                else -> 4
            }
            if (used + bytes > budget) break
            used += bytes
            cursor += Character.charCount(codePoint)
        }
        return value.substring(0, cursor)
    }

    fun encodePost(
        wireKey: String,
        serial: Int,
        packageName: String,
        channel: String,
        category: String,
        id: Int,
        postedMs: Long,
        title: String,
        body: String,
        quiet: Boolean,
    ): WatchFields {
        val elements = WatchCrypto.concat(
            text(3, title),
            text(2, ""),
            text(1, body),
        )
        val fields = WatchFields()
            .put(1, byteArrayOf(0, serial.toByte()))
            .number(2, 127)
            .number(3, if (quiet) 0 else 1)
            .put(
                0x84,
                WatchFields().put(0x8c, elements).encode(),
            )
            .put(17, packageName.toByteArray(StandardCharsets.UTF_8))
        if (category.isNotEmpty()) {
            fields.put(18, category.toByteArray(StandardCharsets.UTF_8))
        }
        return fields
            .put(19, byteArrayOf(0, if (quiet) 0 else 15))
            .put(21, integer((postedMs / 1000L).toInt()))
            .put(25, wireKey.toByteArray(StandardCharsets.UTF_8))
            .put(26, integer(id))
            .put(27, channel.toByteArray(StandardCharsets.UTF_8))
    }

    fun encodeDeletion(
        wireKey: String,
        packageName: String,
        channel: String,
        category: String,
        id: Int,
    ): WatchFields {
        val fields = WatchFields()
            .number(1, 127)
            .put(2, packageName.toByteArray(StandardCharsets.UTF_8))
            .put(3, wireKey.toByteArray(StandardCharsets.UTF_8))
            .put(4, integer(id))
            .put(5, channel.toByteArray(StandardCharsets.UTF_8))
        if (category.isNotEmpty()) {
            fields.put(6, category.toByteArray(StandardCharsets.UTF_8))
        }
        return fields
    }

    private fun text(type: Int, value: String): ByteArray {
        val item = WatchFields().number(14, type).number(15, 2)
        if (value.isNotEmpty()) item.put(16, value.toByteArray(StandardCharsets.UTF_8))
        return WatchFields().put(0x8d, item.encode()).encode()
    }

    private fun integer(value: Int): ByteArray =
        ByteBuffer.allocate(4).putInt(value).array()
}

internal class WatchNotificationBridge(
    private val elapsedNow: () -> Long = { SystemClock.elapsedRealtime() },
    private val random: (Int) -> ByteArray = WatchCrypto.random,
) {
    private companion object {
        const val STAGING_TTL_MS = 60_000L
        const val MAX_STAGED = 5
    }

    private data class Sent(
        val wireKey: String,
        val packageName: String,
        val channel: String,
        val category: String,
        val id: Int,
        val postedMs: Long,
    )

    private val pending = LinkedHashMap<String, WatchNoticeItem>()
    private val sent = LinkedHashMap<String, Sent>()
    private val removals = LinkedHashMap<String, Long>()
    private var nextSerial = (random(1)[0].toInt() and 0xff).coerceAtLeast(1)

    @Synchronized
    fun hasWork(): Boolean {
        if (pending.values.any { it.stagingEligible }) {
            pruneStagedLocked(elapsedNow())
        }
        return pending.isNotEmpty() || removals.isNotEmpty()
    }

    @Synchronized
    fun retainPackages(allowed: (String) -> Boolean): Boolean {
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            if (!allowed(iterator.next().value.packageName)) iterator.remove()
        }
        var changed = false
        val now = System.currentTimeMillis()
        for ((key, sentItem) in sent) {
            if (!allowed(sentItem.packageName) && !removals.containsKey(key)) {
                removals[key] = maxOf(now, sentItem.postedMs)
                changed = true
            }
        }
        return changed
    }

    @Synchronized
    fun enqueue(raw: WatchNoticeItem): Boolean {
        if (raw.packageName.isBlank() || raw.key.isBlank()) return false
        val now = if (raw.stagingEligible) elapsedNow() else 0L
        if (raw.stagingEligible || pending.values.any { it.stagingEligible }) {
            pruneStagedLocked(now)
        }
        val existing = pending[raw.key]
        if (existing != null && existing.postedMs > raw.postedMs) return false
        pending.remove(raw.key)
        pending[raw.key] = raw.copy(
            title = WatchNotificationEncoding.limit(raw.title, 96),
            body = WatchNotificationEncoding.limit(raw.body, 480),
            stagedAtElapsedMs = if (raw.stagingEligible) {
                raw.stagedAtElapsedMs.takeIf { it > 0L } ?: now
            } else {
                raw.stagedAtElapsedMs
            },
        )
        if (raw.stagingEligible) {
            while (pending.count { it.value.stagingEligible } > MAX_STAGED) {
                val oldest = pending.entries.firstOrNull { it.value.stagingEligible } ?: break
                pending.remove(oldest.key)
            }
        }
        removals.remove(raw.key)
        return true
    }

    @Synchronized
    fun removed(key: String, postedMs: Long): Boolean {
        pending.remove(key)
        val active = sent[key]
        if (active == null || active.postedMs > postedMs) return false
        removals[key] = postedMs
        return true
    }

    @Synchronized
    fun discardUnsupported() {
        pending.clear()
        removals.clear()
        sent.clear()
    }

    @Synchronized
    fun deliver(sink: WatchNoticeSink, allowQuiet: Boolean = true): Int {
        if (pending.values.any { it.stagingEligible }) {
            pruneStagedLocked(elapsedNow())
        }
        var delivered = 0
        val removalIterator = removals.entries.iterator()
        while (removalIterator.hasNext()) {
            val (key, _) = removalIterator.next()
            val active = sent[key]
            if (active == null) {
                removalIterator.remove()
                continue
            }
            sink.remove(
                WatchNotificationEncoding.encodeDeletion(
                    active.wireKey,
                    active.packageName,
                    active.channel,
                    active.category,
                    active.id,
                ),
            )
            sent.remove(key)
            removalIterator.remove()
            delivered++
        }

        val hasStaged = pending.values.any { it.stagingEligible }
        val replayVibratingKey = if (hasStaged) {
            pending.values.lastOrNull { it.stagingEligible && !it.originallyQuiet }?.key
        } else {
            null
        }
        val postIterator = pending.entries.iterator()
        while (postIterator.hasNext()) {
            val item = postIterator.next().value
            val previous = sent[item.key]
            if (previous != null) {
                sink.remove(
                    WatchNotificationEncoding.encodeDeletion(
                        previous.wireKey,
                        previous.packageName,
                        previous.channel,
                        previous.category,
                        previous.id,
                    ),
                )
                sent.remove(item.key)
            }
            if (item.quiet && !allowQuiet) {
                postIterator.remove()
                continue
            }
            nextSerial = nextSerial % 255 + 1
            val wireKey = "hp-" + WatchCrypto.hex(random(12))
            sink.post(
                WatchNotificationEncoding.encodePost(
                    wireKey = wireKey,
                    serial = nextSerial,
                    packageName = item.packageName,
                    channel = item.channel,
                    category = item.category,
                    id = item.id,
                    postedMs = item.postedMs,
                    title = item.title,
                    body = item.body,
                    quiet = if (hasStaged) item.key != replayVibratingKey else item.quiet,
                ),
            )
            sent[item.key] = Sent(
                wireKey,
                item.packageName,
                item.channel,
                item.category,
                item.id,
                item.postedMs,
            )
            postIterator.remove()
            delivered++
            if (sent.size > 128) sent.remove(sent.keys.first())
        }
        return delivered
    }

    private fun pruneStagedLocked(nowElapsedMs: Long) {
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next().value
            if (!item.stagingEligible) continue
            val age = nowElapsedMs - item.stagedAtElapsedMs
            if (age < 0L || age > STAGING_TTL_MS) iterator.remove()
        }
    }
}

internal object WatchNotificationQueue {
    val bridge = WatchNotificationBridge()
    val burstThrottle = WatchNotificationBurstPolicy()
}

internal class WatchSessionNoticeSink(
    private val session: WatchSession,
) : WatchNoticeSink {
    override fun post(fields: WatchFields) = session.write(2, 1, fields)
    override fun remove(fields: WatchFields) = session.write(2, 6, fields)
}

internal fun WatchSession.deliverWatchNotifications(): Boolean {
    if (!WatchNotificationQueue.bridge.hasWork()) return false
    if (!enableNotifications()) {
        WatchNotificationQueue.bridge.discardUnsupported()
        return false
    }
    WatchNotificationQueue.bridge.deliver(
        WatchSessionNoticeSink(this),
        allowQuiet = supportsSilentNotifications(),
    )
    return true
}
