package xyz.orachen.health.panel.watch

/**
 * Huawei music control service 0x25.
 *
 * Phone -> watch MusicInfo (0x25/0x02, encrypted) and watch -> phone Control button
 * (0x25/0x03, unencrypted raw TLV) follow the layout shared with Gadgetbridge's MusicControl.
 */
internal object WatchMusicProtocol {
    const val SERVICE = 0x25
    const val COMMAND_STATUS = 0x01
    const val COMMAND_INFO = 0x02
    const val COMMAND_CONTROL = 0x03
    const val SUCCESS_CODE = 0x000186A0

    const val PLAY_STATE_NONE = 0
    const val PLAY_STATE_STOPPED = 1
    const val PLAY_STATE_PAUSED = 2
    const val PLAY_STATE_PLAYING = 3

    internal enum class Button(val code: Int) {
        PLAY(1),
        PAUSE(2),
        PREVIOUS(3),
        NEXT(4),
        VOLUME_UP(5),
        VOLUME_DOWN(6),
        ;

        companion object {
            fun fromCode(code: Int): Button? = entries.firstOrNull { it.code == code }
        }
    }

    internal data class ControlAction(
        val button: Button?,
        val rawCode: Int,
        val volume: Int?,
    )

    fun musicInfoFields(
        artist: String,
        title: String,
        playState: Int,
        maxVolume: Int,
        currentVolume: Int,
    ): WatchFields = WatchFields()
        .put(1, cleanText(artist, 120).toByteArray(Charsets.UTF_8))
        .put(2, cleanText(title, 160).toByteArray(Charsets.UTF_8))
        .number(3, playState)
        .number(4, maxVolume.coerceIn(0, 255))
        .number(5, currentVolume.coerceIn(0, 255))

    fun ackFields(): WatchFields = WatchFields().integer(127, SUCCESS_CODE)

    fun parseControl(payload: ByteArray): ControlAction? {
        val fields = runCatching { WatchFields.parse(payload) }.getOrNull() ?: return null
        val code = fields.bytesOrEmpty(1).firstOrNull()?.toInt()?.and(0xff) ?: return null
        val volume = fields.bytesOrEmpty(2).firstOrNull()?.toInt()?.and(0xff)
        return ControlAction(Button.fromCode(code), code, volume)
    }

    private fun cleanText(raw: String, maxLength: Int): String {
        val builder = StringBuilder(minOf(raw.length, maxLength))
        for (ch in raw) {
            val value = if (ch.code < 0x20 || ch.code == 0x7f) ' ' else ch
            builder.append(value)
            if (builder.length >= maxLength) break
        }
        return builder.toString().trim()
    }
}
