package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NiuMacDiscoveryTest {
    @Test
    fun parsesMacDiscoveryReply() {
        assertEquals(
            NiuMacEndpoint("192.168.184.223", 11119),
            NiuMacDiscovery.parse("NIU_FXPRO_MAC_SIM 192.168.184.223 11119\n"),
        )
    }

    @Test
    fun rejectsSpoofedOrMalformedReplies() {
        assertNull(NiuMacDiscovery.parse("OTHER 192.168.1.2 11119"))
        assertNull(NiuMacDiscovery.parse("NIU_FXPRO_MAC_SIM 8.8.8.8 11119"))
        assertNull(NiuMacDiscovery.parse("NIU_FXPRO_MAC_SIM 192.168.1.2 nope"))
    }
}
