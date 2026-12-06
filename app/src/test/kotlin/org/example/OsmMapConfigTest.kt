package org.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OsmMapConfigTest {

    @Test
    fun tileSourceUsesCustomUserAgentInsteadOfNormalizedPackageName() {
        val policy = OSM_TILE_SOURCE.tileSourcePolicy

        // Must NOT normalize User-Agent, otherwise osmdroid overrides OSM_USER_AGENT with "org.example/1"
        assertFalse(policy.normalizesUserAgent())
        assertTrue(policy.acceptsUserAgent(OSM_USER_AGENT))
        assertFalse(policy.acceptsUserAgent("osmdroid"))
        assertFalse(policy.acceptsUserAgent(""))

        // Preserve OSM Tile Usage Policy concurrency & bulk restrictions
        assertEquals(2, policy.maxConcurrent)
        assertFalse(policy.acceptsBulkDownload())
        assertFalse(policy.acceptsPreventive())
        assertEquals("https://tile.openstreetmap.org/", OSM_TILE_SOURCE.baseUrl)
    }
}
