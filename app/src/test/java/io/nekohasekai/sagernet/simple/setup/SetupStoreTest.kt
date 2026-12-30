package io.nekohasekai.sagernet.simple.setup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The place in the wizard outlives the process: each value is read back by a new store. */
class SetupStoreTest {

    private val map = HashMap<String, String>()

    private fun store() = SetupStore(object : SetupStore.Values {
        override fun get(key: String) = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    })

    @Test
    fun aNewInstallStartsAtTheWelcome() {
        assertEquals(SetupStep.WELCOME, store().step)
        assertEquals(TourStep.WAITING, store().tour)
        assertNull(store().permission)
        assertFalse(store().unchecked)
    }

    @Test
    fun thePlaceIsKept() {
        store().apply {
            step = SetupStep.PERMISSIONS
            permission = SetupPermission.INSTALL
            asking = true
            tour = TourStep.SETTINGS
        }
        assertEquals(SetupStep.PERMISSIONS, store().step)
        assertEquals(SetupPermission.INSTALL, store().permission)
        assertTrue(store().asking)
        assertEquals(TourStep.SETTINGS, store().tour)
        store().asking = false
        assertFalse(store().asking)
    }

    @Test
    fun anUnknownStepStartsOver() {
        map["setup_step"] = "GONE"
        assertEquals(SetupStep.WELCOME, store().step)
    }

    @Test
    fun aLinkOfAnotherAppIsKeptUpToTheLimit() {
        store().link = "https://example.com/sub"
        assertEquals("https://example.com/sub", store().link)
        store().link = "x".repeat(SetupStore.MAX_LINK + 1)
        assertNull(store().link)
    }
}
