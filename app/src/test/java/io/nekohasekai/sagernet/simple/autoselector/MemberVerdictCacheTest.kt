package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.types.Socks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The core's verdicts on auto-selector members kept by the exact config the core checks (#125). */
class MemberVerdictCacheTest {

    private val ctx = BuildContext()

    private fun socks() = Socks().apply {
        name = "server"
        server = "203.0.113.10"
        serverPort = 1080
    }

    private fun input(socks: Socks, logLevel: String = "warn") = MemberCheckInput.of(socks, null, ctx, logLevel)

    /** A cache that counts the core calls; [answer] is what the core says. */
    private class Core(var answer: String? = null) {
        var calls = 0
        fun check(): String? {
            calls++
            return answer
        }
    }

    private fun MemberVerdictCache.verdict(input: MemberCheckInput, core: Core) = verdict(input.kind, input.json, core::check)

    @Test
    fun changingAMemberFieldChangesTheKey() {
        val before = input(socks())
        val changed = input(socks().apply { serverPort = 1081 })
        val renamedOnly = input(socks().apply { name = "renamed" })
        assertEquals(MemberVerdictCache.KIND_SINGBOX, before.kind)
        assertNotEquals(MemberVerdictCache.key(before.kind, before.json), MemberVerdictCache.key(changed.kind, changed.json))
        // The name is not in what the core checks: the same server keeps its verdict.
        assertEquals(MemberVerdictCache.key(before.kind, before.json), MemberVerdictCache.key(renamedOnly.kind, renamedOnly.json))
    }

    @Test
    fun aGlobalSettingTheCheckCarriesChangesTheKey() {
        val warn = input(socks(), "warn")
        val debug = input(socks(), "debug")
        assertNotEquals(MemberVerdictCache.key(warn.kind, warn.json), MemberVerdictCache.key(debug.kind, debug.json))
    }

    @Test
    fun theKindIsPartOfTheKey() {
        assertNotEquals(MemberVerdictCache.key(MemberVerdictCache.KIND_SINGBOX, "{}"), MemberVerdictCache.key(MemberVerdictCache.KIND_XRAY, "{}"))
    }

    @Test
    fun aRejectedMemberStaysRejectedWithoutAskingTheCoreAgain() {
        val cache = MemberVerdictCache()
        val member = input(socks())
        val core = Core(answer = "bad member")
        assertEquals("bad member", cache.verdict(member, core))
        core.answer = null
        assertEquals("bad member", cache.verdict(member, core))
        assertEquals("bad member", cache.cached(member.kind, member.json)?.error)
        assertEquals(1, core.calls)
    }

    @Test
    fun aValidMemberIsNotCheckedAgainButAChangedOneIs() {
        val cache = MemberVerdictCache()
        val core = Core()
        assertNull(cache.verdict(input(socks()), core))
        assertNull(cache.verdict(input(socks()), core))
        assertEquals(1, core.calls)
        val known = cache.cached(input(socks()).kind, input(socks()).json)
        assertTrue(known != null && known.error == null)

        core.answer = "changed and bad"
        assertEquals("changed and bad", cache.verdict(input(socks().apply { server = "203.0.113.11" }), core))
        assertEquals(2, core.calls)
    }

    @Test
    fun aConfigThatNamesAFileIsAlwaysChecked() {
        val cache = MemberVerdictCache()
        val config = """{"outbounds":[{"type":"socks","tls":{"certificate_path":"/data/cert.pem"}}]}"""
        val core = Core(answer = "no such file")
        assertEquals("no such file", cache.verdict(MemberVerdictCache.KIND_SINGBOX, config, core::check))
        core.answer = null
        assertNull(cache.verdict(MemberVerdictCache.KIND_SINGBOX, config, core::check))
        assertEquals(2, core.calls)
        assertNull(cache.cached(MemberVerdictCache.KIND_SINGBOX, config))
        assertFalse(MemberVerdictCache.cacheable("""{"tls":{"certificateFile":"a.pem"}}"""))
        // The core reads JSON keys in any case.
        assertFalse(MemberVerdictCache.cacheable("""{"tls":{"certificatefile":"a.pem"}}"""))
        assertFalse(MemberVerdictCache.cacheable("""{"tls":{"certificate_PATH":"a.pem"}}"""))
        assertFalse(MemberVerdictCache.cacheable("""{"tls":{"KEYFILE":"a.pem"}}"""))
        assertTrue(MemberVerdictCache.cacheable("""{"certificate_profile":"x"}"""))
        // A boolean under such a key names no file.
        assertTrue(MemberVerdictCache.cacheable("""{"tcp_multi_path":true}"""))
    }

    @Test
    fun theLeastRecentlyUsedVerdictGoesFirst() {
        val cache = MemberVerdictCache(capacity = 2)
        val core = Core()
        cache.verdict(MemberVerdictCache.KIND_SINGBOX, "a", core::check)
        cache.verdict(MemberVerdictCache.KIND_SINGBOX, "b", core::check)
        cache.verdict(MemberVerdictCache.KIND_SINGBOX, "a", core::check) // "a" used again: "b" is now the oldest
        cache.verdict(MemberVerdictCache.KIND_SINGBOX, "c", core::check)
        assertEquals(2, cache.size)
        assertTrue(cache.cached(MemberVerdictCache.KIND_SINGBOX, "a") != null)
        assertNull(cache.cached(MemberVerdictCache.KIND_SINGBOX, "b"))
        assertEquals(3, core.calls)
    }

    @Test
    fun theStructuralBuildIsCheckedAsGiven() {
        val socks = socks()
        val prebuilt = socks.buildChecked(ctx)
        prebuilt.json["marker"] = "from the structural check"
        val input = MemberCheckInput.of(socks, prebuilt, ctx, "warn")
        assertTrue(input.json.contains("from the structural check"))
    }

    @Test
    fun aFailedBuildSettlesTheVerdictWithoutTheCore() {
        val socks = socks()
        val failed = io.nekohasekai.sagernet.outbound.BuildResult(socks.buildChecked(ctx).json, "broken")
        val input = MemberCheckInput.of(socks, failed, ctx, "warn")
        assertTrue(input.settled)
        assertEquals("broken", input.error)
    }
}
