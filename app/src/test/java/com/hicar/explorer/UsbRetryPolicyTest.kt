package com.hicar.explorer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbRetryPolicyTest {
    @Test fun failedSessionPausesUntilReenumerationOrUserRestart() {
        val policy = UsbRetryPolicy()
        val phone = "/dev/bus/usb/002/012"
        assertTrue(policy.failed(phone))
        assertTrue(policy.failed(phone))
        assertFalse(policy.failed(phone))
        assertFalse(policy.canAttempt(phone))
        // Unplugging or changing USB mode creates a new enumeration path.
        assertTrue(policy.canAttempt("/dev/bus/usb/002/013"))
        // Explicitly restarting USB creates a fresh service and retry policy.
        assertTrue(UsbRetryPolicy().canAttempt(phone))
    }

    @Test fun newConnectionGetsItsOwnFailureBudget() {
        val policy = UsbRetryPolicy(maximumFailures = 1)
        assertFalse(policy.failed("old"))
        assertFalse(policy.failed("new"))
        assertFalse(policy.canAttempt("new"))
        policy.connected()
        assertTrue(policy.canAttempt("new"))
    }
}
