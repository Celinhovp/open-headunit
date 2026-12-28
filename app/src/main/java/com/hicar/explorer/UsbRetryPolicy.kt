package com.hicar.explorer

/** A failed phone session cannot be repaired by endlessly reclaiming its interfaces. */
internal class UsbRetryPolicy(private val maximumFailures: Int = 3) {
    private var failedDevice: String? = null
    private var failures = 0

    init { require(maximumFailures > 0) }

    @Synchronized
    fun canAttempt(device: String): Boolean = device != failedDevice || failures < maximumFailures

    @Synchronized
    fun failed(device: String): Boolean {
        if (device != failedDevice) {
            failedDevice = device
            failures = 0
        }
        failures = minOf(maximumFailures, failures + 1)
        return failures < maximumFailures
    }

    @Synchronized
    fun connected() {
        failedDevice = null
        failures = 0
    }
}
