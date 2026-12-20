package xyz.orachen.health.panel.watch

/**
 * Requests continuous wrist/skin temperature collection from a capable Huawei wearable.
 *
 * Some firmware exposes the temperature-study switch (capability 67); other firmware uses the
 * direct collection switch. Both are sent through the fitness service so subsequent 400012
 * dictionary reads contain measured values.
 */
internal object WatchTemperatureProtocol {
    const val SERVICE = 0x07
    const val COMMAND = 0x2a

    fun enableCollection(): WatchFields = setting(type = 1, status = 1)

    fun studyStatus(): WatchFields = setting(type = 4, status = 0)

    fun highTemperatureAlert(): WatchFields =
        setting(type = 2, status = 1, value = 372)

    private fun setting(type: Int, status: Int, value: Int = 0): WatchFields {
        val fields = WatchFields()
            .integer(0x01, type)
            .number(0x02, status)
        if (value != 0) {
            fields.put(
                0x03,
                byteArrayOf(
                    ((value ushr 8) and 0xff).toByte(),
                    (value and 0xff).toByte(),
                ),
            )
        }
        return fields
    }
}
