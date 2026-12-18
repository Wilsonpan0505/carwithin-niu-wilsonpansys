package com.example.carwithin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID

class NiuBleScannerFilterTest {
    @Test
    fun acceptsServiceUuidWhenMacAdvertisementHasNoLocalName() {
        assertEquals(
            "NIU Link",
            resolveNiuBleName("", listOf(NIU_LINK_SERVICE_UUID)),
        )
    }

    @Test
    fun acceptsMacManufacturerMarkerWhenNameAndUuidAreOmitted() {
        assertEquals(
            "NIU Link (Mac)",
            resolveNiuBleName("", emptyList(), "NIU_FXPRO_MAC_SIM".toByteArray()),
        )
    }

    @Test
    fun acceptsTheRealInstrumentNameAndRejectsUnrelatedDevices() {
        assertEquals(
            "NIU Link 946B",
            resolveNiuBleName("NIU Link 946B", emptyList()),
        )
        assertNull(
            resolveNiuBleName(
                "Some Speaker",
                listOf(UUID.fromString("0000110b-0000-1000-8000-00805f9b34fb")),
                "not-niu".toByteArray(),
            ),
        )
    }
}
