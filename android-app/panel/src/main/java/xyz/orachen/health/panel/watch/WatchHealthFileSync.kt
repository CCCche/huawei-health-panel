package xyz.orachen.health.panel.watch

internal enum class WatchHealthFile(val stream: WatchHealthStream, val label: String) {
    STRESS(WatchHealthStream.STRESS, "自动压力"),
    TRUE_SLEEP(WatchHealthStream.TRUE_SLEEP, "睡眠分期"),
    RRI(WatchHealthStream.RRI, "原始心搏间期"),
}

internal data class WatchHealthFileRetry(val failures: Int, val retryAtMs: Long)

/** One session's changes to per-device, per-file retry state. Coverage is tracked separately. */
internal class WatchHealthFileSync(
    private val nowMs: Long,
    private val manual: Boolean,
    previous: Map<WatchHealthFile, WatchHealthFileRetry> = emptyMap(),
) {
    private val current = previous.toMutableMap()
    private val changed = mutableSetOf<WatchHealthFile>()

    val pending: Set<WatchHealthFile> get() = current.keys.toSet()
    fun updates(): Map<WatchHealthFile, WatchHealthFileRetry?> = changed.associateWith(current::get)

    fun <T> read(file: WatchHealthFile, history: WatchHealthHistory, onFailure: () -> Unit, fetch: () -> T): T? {
        val previous = current[file]
        if (!manual && previous != null && previous.retryAtMs - nowMs in 1..MAX_DELAY_MS) {
            return null
        }
        return try {
            fetch().also {
                history.confirm(file.stream)
                if (current.remove(file) != null) changed.add(file)
            }
        } catch (_: WatchProtocolException) {
            val failures = ((previous?.failures ?: 0) + 1).coerceIn(1, MAX_FAILURES)
            current[file] = WatchHealthFileRetry(failures, nowMs + (FIRST_DELAY_MS shl (failures - 1)))
            changed.add(file)
            onFailure()
            null
        }
    }

    companion object {
        private const val FIRST_DELAY_MS = 30 * 60_000L
        internal const val MAX_FAILURES = 4
        private const val MAX_DELAY_MS = FIRST_DELAY_MS * 8
    }
}

internal enum class WatchFileInitResult {
    ACCEPTED, EMPTY, REJECTED;

    companion object {
        // Legacy empty replies used by ECG and other optional file commands.
        val EMPTY_CODES = setOf(144001, 207)

        fun classify(
            reply: WatchFields,
            emptyCodes: Set<Int>,
            allow144001WithFileFields: Boolean = false,
            healthFile: Boolean = false,
            allow144001WithEmptySize: Boolean = false,
        ): WatchFileInitResult {
            val code = reply.resultCode()
            if (!reply.has(127) || code == 100000) return ACCEPTED
            val emptyFileMarker = code == 144001 && (healthFile || allow144001WithEmptySize) &&
                hasExplicitEmptySize(reply)
            if (healthFile) {
                return if (emptyFileMarker) EMPTY else REJECTED
            }
            return if (code in emptyCodes &&
                ((1..4).none(reply::has) || emptyFileMarker || (allow144001WithFileFields && code == 144001))
            ) EMPTY else REJECTED
        }

        private fun hasExplicitEmptySize(reply: WatchFields): Boolean {
            // Missing or malformed sizes are not the -1 sentinel.
            val size = reply.intValue(4, Int.MIN_VALUE)
            return size == 0 || size == -1
        }
    }
}

internal class WatchFileInitRejected(val deviceCode: Int) :
    WatchProtocolException("设备未确认文件初始化")
