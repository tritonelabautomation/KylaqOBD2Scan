package com.example.tyre

/**
 * One broadcast of a JK Tyre / Treel tyre sensor.
 *
 * Data format from tpms-libre (MIT, (c) 2026 Vasantha Ganesh Kanniappan). The sensors send an iBeacon frame
 * under Apple's company id, readable by every phone nearby:
 *
 *   02 15 | ff x15, e0 | 3 bytes sensor id | pressure in psi | temperature in C + 110
 */
data class TyreReading(
    val sensorId: String,
    val psi: Int,
    /** Null when the sensor sent no valid temperature. */
    val celsius: Int?
) {
    companion object {
        const val COMPANY_ID = 0x004C
        private const val LENGTH = 23
        private const val TEMPERATURE_OFFSET = 110
        private const val LOWEST_VALID_TEMPERATURE = 65

        /** Bytes that every frame of such a sensor starts with. */
        val PREFIX: ByteArray = byteArrayOf(0x02, 0x15) + ByteArray(15) { 0xFF.toByte() } + 0xE0.toByte()

        /** @param frame data under [COMPANY_ID], without the id. Null when it is not from a tyre sensor. */
        fun decode(frame: ByteArray?): TyreReading? {
            if (frame == null || frame.size != LENGTH) return null
            if (PREFIX.indices.any { frame[it] != PREFIX[it] }) return null
            val b = { i: Int -> frame[i].toInt() and 0xFF }
            return TyreReading(
                sensorId = "%02x%02x%02x".format(b(18), b(19), b(20)),
                psi = b(21),
                celsius = b(22).takeIf { it > LOWEST_VALID_TEMPERATURE }?.minus(TEMPERATURE_OFFSET)
            )
        }
    }
}
