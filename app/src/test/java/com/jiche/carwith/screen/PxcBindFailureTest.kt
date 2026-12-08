package com.jiche.carwith.screen

import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.BindException

class PxcBindFailureTest {
    @Test
    fun separatesPortConflictsFromAnExpiredHotspotAddress() {
        assertEquals(
            PxcBindFailure.PORT_IN_USE,
            PxcBindFailure.classify(
                java.io.IOException(BindException("bind failed: EADDRINUSE")),
            ),
        )
        assertEquals(
            PxcBindFailure.ADDRESS_UNAVAILABLE,
            PxcBindFailure.classify(
                BindException("bind failed: EADDRNOTAVAIL (Cannot assign requested address)"),
            ),
        )
        assertEquals(
            PxcBindFailure.OTHER,
            PxcBindFailure.classify(BindException("Permission denied")),
        )
        // A plain message without a BindException stays unclassified: the device-side
        // ErrnoException branch is covered by the real socket path.
        assertEquals(
            PxcBindFailure.OTHER,
            PxcBindFailure.classify(java.io.IOException("Address already in use")),
        )
    }
}
