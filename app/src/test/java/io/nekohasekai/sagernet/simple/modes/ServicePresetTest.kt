package io.nekohasekai.sagernet.simple.modes

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServicePresetTest {
    @Test
    fun bundledServicesAreValid() {
        val catalog = ServicePreset.parse(File("src/simple/assets/simple/services.json").readText())
        assertTrue(catalog.isNotEmpty())
    }

    @Test
    fun catalogDefinesOrderAndTagsIdentifyActiveRules() {
        val services = ServicePreset.parse(
            """{"version":1,"services":[{"title":"Z","tag":"geosite-z"},{"title":"A","tag":"geosite-a"}]}"""
        )
        assertEquals(listOf("Z", "A"), services.map { it.title })
        val first = ServicePreset.snapshot(mapOf(services.first() to Direction.VPN))
        assertNotEquals(first, ServicePreset.snapshot(mapOf(services.last() to Direction.VPN)))
        assertEquals(first, ServicePreset.snapshot(mapOf(services.first().copy(title = "New") to Direction.VPN)))
        assertEquals("", ServicePreset.snapshot(services.associateWith { Direction.DEFAULT }))
    }

    @Test
    fun adBlockChangesTheRunningSnapshotEvenWithoutPresets() {
        assertEquals("", RunningCore.routingSnapshot(emptyMap(), false))
        assertNotEquals("", RunningCore.routingSnapshot(emptyMap(), true))
    }

    @Test(expected = IllegalArgumentException::class)
    fun duplicatePreferenceKeysAreRejected() {
        ServicePreset.parse(
            """{"version":1,"services":[{"title":"Z","tag":"geosite-a"},{"title":"A","tag":"geosite-a"}]}"""
        )
    }
}
