package io.openshm.patcher

import io.openshm.patcher.ui.screens.selftest.phoneBridgeTrust
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class PhoneBridgeTrustTest {
    private val pkg = "io.example.shmbridge.phone"

    @Test
    fun onlyTheExpectedPackageSignedWithOurKeyIsTrusted() {
        assertEquals(null, phoneBridgeTrust(pkg, pkg, signedByUs = true))
        assertNotNull(phoneBridgeTrust(pkg, pkg, signedByUs = false))
        assertNotNull(phoneBridgeTrust("com.example.lookalike", pkg, signedByUs = true))
        assertNotNull(phoneBridgeTrust(null, pkg, signedByUs = false))
        assertNotNull(phoneBridgeTrust(pkg, null, signedByUs = true))
    }
}
