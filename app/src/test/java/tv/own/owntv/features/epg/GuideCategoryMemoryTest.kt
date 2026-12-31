package tv.own.owntv.features.epg

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideCategoryMemoryTest {
    @Test fun `a saved category comes back only while the profile's list offers it`() {
        assertTrue(GuideCategoryMemory.restorable("cat:7", listOf("cat:1", "cat:7")))
        assertFalse(GuideCategoryMemory.restorable("cat:9", listOf("cat:1", "cat:7")))
        assertFalse(GuideCategoryMemory.restorable("", listOf("")))
        assertFalse(GuideCategoryMemory.restorable(null, listOf("cat:1")))
    }
}
