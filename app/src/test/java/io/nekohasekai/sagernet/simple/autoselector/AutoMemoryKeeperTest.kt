package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.simple.modes.Managed
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/** What «Авто» learned over a restart of the process (ADR 0014). */
class AutoMemoryKeeperTest {

    private val store = object : AutoMemoryKeeper.Store {
        var bytes: ByteArray? = null
        var writes = 0
        var broken = false

        override fun read(maxBytes: Int): ByteArray? = if (broken) throw IOException("no disk") else bytes

        override fun write(memory: ByteArray) {
            if (broken) throw IOException("no disk")
            bytes = memory
            writes++
        }
    }

    private var revision = 0L
    private var memory = ByteArray(0)
    private val asked = ArrayList<Long>()
    private val keeper = AutoMemoryKeeper(
        query = { known ->
            asked += known
            revision to if (revision == 0L || revision == known) ByteArray(0) else memory
        },
        file = store,
    )

    private fun learned(text: String) {
        revision++
        memory = text.toByteArray()
    }

    @Test
    fun aNewProcessWithNothingLearnedKeepsTheFile() {
        store.bytes = "kept".toByteArray()
        assertArrayEquals("kept".toByteArray(), keeper.read())
        keeper.keep(0, atOnce = true)
        assertArrayEquals("kept".toByteArray(), store.bytes)
        assertEquals(0, store.writes)
    }

    @Test
    fun onlyWhatIsNewIsWritten() {
        learned("one")
        keeper.keep(0, atOnce = false)
        keeper.keep(20_000, atOnce = false)
        assertEquals(1, store.writes)
        learned("two")
        keeper.keep(40_000, atOnce = false)
        assertEquals("two", store.bytes?.decodeToString())
        assertEquals(listOf(0L, 1L, 1L), asked)
    }

    /** The status is read every 2 s while someone looks: the core is asked less often, but always at the close. */
    @Test
    fun theCoreIsAskedNowAndThenAndAtTheClose() {
        learned("one")
        for (second in 0L..14L) keeper.keep(second * 1000, atOnce = false)
        assertEquals(1, asked.size)
        learned("two")
        keeper.keep(14_500, atOnce = true)
        assertEquals("two", store.bytes?.decodeToString())
        keeper.keep(29_000, atOnce = false)
        assertEquals(2, asked.size)
        keeper.keep(29_500, atOnce = false)
        assertEquals(3, asked.size)
    }

    /** A write that failed is tried again: the file still has the revision before. */
    @Test
    fun aFailedWriteIsTriedAgain() {
        learned("one")
        store.broken = true
        assertThrows(IOException::class.java) { keeper.keep(0, atOnce = true) }
        assertEquals(0, keeper.read().size)
        store.broken = false
        keeper.keep(20_000, atOnce = false)
        assertEquals("one", store.bytes?.decodeToString())
        assertEquals(listOf(0L, 0L), asked)
    }

    /** The names in the memory are the desktop's; a selector of the user's own does not learn. */
    @Test
    fun theSelectorsCrownBuildsHaveAName() {
        val managed = Managed(smartRoute = 1, whitelistRoute = 2, auto = 10, autoWhitelist = 11, country = 0)
        assertEquals("auto", AutoMemory.nameOf(10, managed))
        assertEquals("auto for whitelists", AutoMemory.nameOf(11, managed))
        assertEquals("country", AutoMemory.nameOf(12, managed.copy(country = 12)))
        assertNull(AutoMemory.nameOf(13, managed))
        assertNull(AutoMemory.nameOf(0, managed)) // no country selector yet
    }
}
