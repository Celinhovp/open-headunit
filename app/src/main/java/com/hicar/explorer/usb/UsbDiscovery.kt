package com.hicar.explorer.usb

/** Huawei accessory extension, verified on the phone and public f_accessory.c. */
internal object UsbDiscovery {
    fun frame(mac: ByteArray): ByteArray {
        require(mac.size == 6 && mac.any { it != 0.toByte() })
        val body = byteArrayOf(1, 3, 0, 4, 0x92.toByte(), 2, 1, 0, 3, 6) + mac +
            byteArrayOf(4, 6) + mac + byteArrayOf(5, 5) + "HiCar".toByteArray(Charsets.US_ASCII)
        return "hwnearby".toByteArray(Charsets.US_ASCII) + byteArrayOf(
            (16 + body.size).toByte(), 0, 1, 0, 0, 1, 1, 0) + body
    }
}
