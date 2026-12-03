package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * An ANR dump in the native-only form (add-proactive-telemetry C3b, after.md Note 2): `:bg` stuck before ART could
 * dump Java stacks, so no `tid=1` header, only `"name" sysTid=N` threads with `#NN pc` frames. `anr-bg-native-only.txt`
 * is cut from the real dump of the `after` phase (Android 17 emulator): the main thread, one other thread and a second
 * `:bg`-named thread, install path replaced.
 */
class TelemetryAnrNativeTest {

    private val pkg = "dev.folki.crown.debug"
    private val current = TelemetryExits.Current(vc = 20, core = "8c91ac4c", abi = "x86_64")

    private fun resource(name: String): ByteArray {
        val stream = javaClass.getResourceAsStream("/telemetry/$name")
        assertNotNull(stream)
        return stream!!.use { it.readBytes() }
    }

    @Test
    fun theMainThreadIsTheOneWhoseSysTidIsThePid() {
        val description = "[BIND APPLICATION ANR] bg anr: Process ProcessRecord{1 28891:$pkg:bg/u0a257} failed to complete startup"
        val record = ExitRecord(
            "$pkg:bg", 28891, TelemetryExits.REASON_ANR, 0, 400, 1_800_000_000_000L,
            description = description, trace = { resource("anr-bg-native-only.txt") },
        )
        val event = TelemetryExits.eventOf(record, "bg", current, emptyList(), { it })
        assertNotNull(event)
        val f = event!!.fields
        assertEquals("anr", f.getString("kind"))
        assertEquals("other", f.getString("anr_type"))
        // No thread states in this form.
        assertFalse(f.has("main_state"))
        val frames = f.getJSONArray("frames")
        assertEquals(1, frames.length())
        val frame = frames.getJSONObject(0)
        assertEquals("libthrone.so", frame.getString("module"))
        assertEquals("0x26e30e1", frame.getString("rel_pc"))
        assertEquals("55fca3a954a41052f749509004ff004184c3b34f", frame.getString("build_id"))
        assertFalse(frame.has("function"))
    }

    @Test
    fun aNativeOnlyDumpWithoutTheMainThreadGivesNoFrames() {
        val text = String(resource("anr-bg-native-only.txt"), Charsets.UTF_8).replace("sysTid=28891", "sysTid=28890")
        val fields = JSONObject()
        TelemetryExits.anrFields(text, null, fields)
        assertEquals("other", fields.getString("anr_type"))
        assertFalse(fields.has("frames"))
    }

    @Test
    fun nativeFramesWithFunctionAndOffset() {
        val text = """
            ----- pid 4242 at 2026-12-03 11:16:00.245001200+0300 -----
            Cmd line: x:bg

            "x:bg" sysTid=4242
                #00 pc 0000000000059978  /apex/com.android.runtime/lib64/bionic/libc.so (syscall+24) (BuildId: aa76614279c09bc4bbbbbec6ba4a811e)
                #01 pc 0000000000000000  /system/lib64/libfoo.so

            ----- end 4242 -----
        """.trimIndent()
        val fields = JSONObject()
        TelemetryExits.anrFields(text, null, fields)
        val frames = fields.getJSONArray("frames")
        assertEquals(2, frames.length())
        val libc = frames.getJSONObject(0)
        assertEquals("libc.so", libc.getString("module"))
        assertEquals("0x59978", libc.getString("rel_pc"))
        assertEquals("syscall", libc.getString("function"))
        assertEquals(24L, libc.getLong("offset"))
        assertEquals("aa76614279c09bc4bbbbbec6ba4a811e", libc.getString("build_id"))
        assertEquals("0x0", frames.getJSONObject(1).getString("rel_pc"))
    }
}
