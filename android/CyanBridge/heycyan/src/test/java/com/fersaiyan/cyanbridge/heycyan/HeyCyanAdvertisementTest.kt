package com.fersaiyan.cyanbridge.heycyan

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class HeyCyanAdvertisementTest {
    @Test
    fun acceptsKnownServiceWithoutDeviceName() {
        val uuid = UUID.fromString("de5bf728-d711-4e47-af26-65e3012a5dc7")
        assertTrue(HeyCyanAdvertisement.matches(null, listOf(uuid)))
    }

    @Test
    fun acceptsKnownModelIfTheServiceIsMissing() {
        for (name in listOf("M02_1234", "M02S_1234", "A02S_1234", "CY 02_1234")) {
            assertTrue(name, HeyCyanAdvertisement.matches(name, emptyList()))
        }
    }

    @Test
    fun rejectsUnidentifiedAndOtherFamilies() {
        for (name in listOf(null, "MYVU", "Ray-Ban Meta", "headphones", "M02speaker")) {
            assertFalse(name, HeyCyanAdvertisement.matches(name, emptyList()))
        }
    }
}
