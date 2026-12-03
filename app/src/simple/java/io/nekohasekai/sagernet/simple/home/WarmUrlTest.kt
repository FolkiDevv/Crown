package io.nekohasekai.sagernet.simple.home

import io.nekohasekai.sagernet.bg.CoreRuntime
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorRuntime
import io.nekohasekai.sagernet.bg.autoselector.AutoSelectorStatus
import io.nekohasekai.sagernet.bg.proto.CoreConfigs
import io.nekohasekai.sagernet.bg.test.TestProbe
import io.nekohasekai.sagernet.bg.test.TestTags
import io.nekohasekai.sagernet.bg.test.isSkipReason
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.completeWith
import io.nekohasekai.sagernet.outbound.config.PortLease
import io.nekohasekai.sagernet.outbound.types.Chain
import io.nekohasekai.sagernet.outbound.types.Custom
import io.throneproj.mobile.Mobile
import io.throneproj.mobile.URLTestHandler
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The delay the home screen shows while connected (`:bg`, ISagerNetService.urlTestWarm): the duplicate of urlTestCurrent
 * with `testCurrent = false`, so it is measured the way the server list measures it. The core then builds its own probe
 * box from the test config of the running server, sends the request twice and times the second one over the connection
 * the first opened (probe.BatchURLTest `twice`). urlTestCurrent sends one request through the running instance, whose
 * time includes every handshake, several times the list's number for the same server.
 *
 * Shown only, never stored and kept out of the telemetry; the health of the connection stays with urlTestCurrent.
 */
object WarmUrlTest {

    /**
     * The delay in ms of the server [runningProfileId] runs: itself, or the pick of the auto-selector it is; null when
     * it is not measured this way: [holdsTunnel], an auto-selector behind chain hops, a profile the test build skips
     * (extra core, a chain with such a hop). Throws when it cannot be measured now (no pick yet, a failed test).
     */
    suspend fun run(runningProfileId: Long, url: String, timeoutMs: Int): Int? {
        val profileId = target(runningProfileId) ?: return null
        if (holdsTunnel(profileId)) return null
        PortLease().use { ports ->
            val generated = CoreConfigs.buildTest(listOf(profileId), ports)
            if (!generated.ok) error(generated.error ?: "config generation failed")
            generated.skipped[profileId]?.let { if (isSkipReason(it)) return null else error(it) }
            val probe = TestProbe.plan(generated).singleOrNull() ?: error("nothing to test")
            val request = probe.request().apply {
                this.url = url
                this.timeoutMs = timeoutMs
                maxConcurrency = 1
            }
            val latency = AtomicInteger(-1)
            val failure = AtomicReference<String?>(null)
            // The probe reports under the tags a server list check of the same server would: they take turns.
            TestTags.holding(probe.reportedTags()) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    Mobile.startURLTest(null, CoreRuntime.platform, request, object : URLTestHandler {
                        override fun onResult(tag: String?, latencyMs: Int, error: String?, inconclusive: Boolean) {
                            if (error.isNullOrEmpty()) latency.set(latencyMs) else failure.set(error)
                        }

                        override fun onVPNStatus(tag: String?, connected: Boolean, state: String?, err: String?) = Unit

                        override fun onDone() {
                            continuation.completeWith(Result.success(Unit))
                        }
                    })
                }
            }
            val result = latency.get()
            if (failure.get() != null || result <= 0) error(failure.get() ?: "url test produced no result")
            return result
        }
    }

    /**
     * Whether the path of [profileId] (itself, its chain hops, its group's landing and front proxy) has an endpoint:
     * WireGuard, AmneziaWG, MASQUE, OpenVPN, OpenConnect. A probe box opens a second session of it with the same keys
     * or sign-in, which every 30 s could take the peer over from the running tunnel or end its session. A sing-box full
     * config counts too: it may declare any of them.
     */
    private fun holdsTunnel(profileId: Long): Boolean {
        val profile = ProfileManager.getProfile(profileId) ?: return false
        return tunnelOnPath(profile, SagerDatabase.groupDao.getById(profile.groupId), ProfileManager::getProfile)
    }

    /** [holdsTunnel] over [profile] of [group], the other profiles read with [lookup]. */
    internal fun tunnelOnPath(profile: ProxyEntity, group: ProxyGroup?, lookup: (Long) -> ProxyEntity?): Boolean {
        val path = buildList {
            add(profile)
            (profile.outbound as? Chain)?.list?.mapNotNullTo(this, lookup)
            listOfNotNull(group?.landingProxyId, group?.frontProxyId).filter { it > 0L }.mapNotNullTo(this, lookup)
        }
        return path.any { it.isEndpoint() || (it.outbound as? Custom)?.isFullConfig() == true }
    }

    /** The auto-selector's pick when [runningProfileId] is one, else the profile itself; null: not measured this way. */
    private fun target(runningProfileId: Long): Long? {
        val status = AutoSelectorStatus.parse(AutoSelectorRuntime.statusJson(false))
        if (!status.active) return runningProfileId
        // A chain with an auto-selector hop: its pick alone says nothing about the whole path.
        if (status.selectorId != runningProfileId) return null
        return status.selectedId.takeIf { it > 0L } ?: error("no server picked yet")
    }
}
