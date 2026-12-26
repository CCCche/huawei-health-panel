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

    data class StudyState(
        val active: Boolean,
        val detail: Int,
    )

    fun enableCollection(): WatchFields = setting(type = 1, status = 1)

    fun studyStatus(): WatchFields = setting(type = 4, status = 0)

    fun highTemperatureAlert(): WatchFields =
        setting(type = 2, status = 1, value = 372)

    /**
     * Parses the watch's response to [studyStatus]. Field 1 identifies the setting
     * (4 = temperature study), field 2 is 0/1 and field 3 is a two-byte detail value.
     * Huawei Health handles this as a data response rather than a plain ACK.
     */
    fun parseStudy(response: WatchFields): StudyState? {
        if (response.intValue(1, -1) != 4) return null
        val status = response.unsigned(2, -1)
        if (status !in 0..1) return null
        val detail = response.bytesOrEmpty(3)
        if (detail.size != 2) return null
        return StudyState(
            active = status == 1,
            detail = ((detail[0].toInt() and 0xff) shl 8) or
                (detail[1].toInt() and 0xff),
        )
    }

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
