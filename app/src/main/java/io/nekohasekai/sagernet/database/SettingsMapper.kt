package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.OutboundFactory
import io.nekohasekai.sagernet.outbound.config.GeneratorSettings
import io.nekohasekai.sagernet.outbound.config.MemberCheck
import io.nekohasekai.sagernet.outbound.config.RoutingInput
import io.nekohasekai.sagernet.outbound.config.SelectorGroup
import io.nekohasekai.sagernet.outbound.config.SelectorMember
import io.nekohasekai.sagernet.outbound.config.SelectorStore
import io.nekohasekai.sagernet.outbound.types.AutoSelector
import io.nekohasekai.sagernet.route.RouteDns
import io.nekohasekai.sagernet.route.RouteProfile
import io.nekohasekai.sagernet.simple.autoselector.MemberCheckInput
import io.nekohasekai.sagernet.simple.autoselector.MemberVerdictCache
import io.nekohasekai.sagernet.simple.guard.OwnerGuard
import io.throneproj.mobile.Mobile
import java.util.concurrent.Callable
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * DataStore -> the config generator's settings and build-time globals, and RouteManager / the profile tables -> its
 * routing input. The UI process (config export) and the :bg process (running instances, URL / speed tests) map them
 * identically, except that only :bg, where the core is loaded, lets the core check auto-selector members.
 * Every desktop key maps onto the field that names it; the Android-only inputs are the service mode, the per-app
 * lists and the system HTTP proxy switch and bypass list.
 */
object SettingsMapper {

    /**
     * [profile] (by default that of current_route_id, the first profile when it is gone), the rule-set list, the
     * tracked groups of auto-selectors and, in :bg, the core's member check.
     */
    fun routingInput(profile: RouteProfile = RouteManager.current()): RoutingInput = RoutingInput(
        profile,
        RouteManager.catalog(),
        selectorStore(),
        if (SagerNet.application.isBgProcess) CoreMemberCheck else null,
        // Crown (#104): «Авто» switches to the whitelist rules by clash mode, without a rebuild.
        io.nekohasekai.sagernet.simple.modes.AutoRegime.overlayFor(profile.id),
        io.nekohasekai.sagernet.simple.modes.ServicePreset.effective(profile.id),
    )

    /** GroupsRepo / ProfilesRepo for the auto-selector plan; each group is read once per store. */
    fun selectorStore(): SelectorStore = DatabaseSelectorStore()

    /** The core half of IsValid where the core is loaded (:bg), else null. */
    fun memberCheck(): MemberCheck? = if (SagerNet.application.isBgProcess) CoreMemberCheck else null

    /** The outbound layer's lookups into the database (autoselector.cpp:9-15 DisplayAddress); once per process. */
    fun installOutboundHooks() {
        AutoSelector.groupNames = AutoSelector.GroupNames { gid -> SagerDatabase.groupDao.getById(gid)?.displayName() }
    }

    /** The DNS fields come from [dns], the routing profile's own DNS (RouteDns::Current), when given. */
    fun generatorSettings(dns: RouteDns? = null): GeneratorSettings {
        val mixedEnabled = !DataStore.mixedInboundDisabled
        val clashApi = DataStore.coreBoxClashApi
        val routeDns = dns ?: RouteDnsSettings.global()
        return GeneratorSettings(
            logLevel = DataStore.logLevel,
            ntpEnabled = DataStore.enableNtp,
            ntpServer = DataStore.ntpServerAddress,
            ntpServerPort = DataStore.ntpServerPort,
            ntpInterval = DataStore.ntpInterval,
            ntpOutbound = DataStore.ntpOutbound,
            useMozillaCerts = DataStore.useMozillaCerts,
            dnsInPort = DataStore.coreDnsInPort,
            mixedInboundEnabled = mixedEnabled,
            inboundAddress = DataStore.inboundAddress.ifBlank { SettingsRegistry.LOOPBACK_ADDRESS },
            mixedPort = DataStore.inboundSocksPort,
            mixedAuth = DataStore.inboundAuth,
            mixedUsername = DataStore.inboundUser,
            mixedPassword = DataStore.inboundPass,
            customInboundJson = DataStore.customInbound,
            vpnMode = DataStore.serviceMode == Key.MODE_VPN,
            tunMtu = DataStore.vpnMtu,
            // strict_route is fixed on Android (decision D7).
            tunStrictRoute = true,
            tunIPv4Cidr = DataStore.vpnTunIpv4Cidr,
            tunIPv6Cidr = DataStore.vpnTunIpv6Cidr,
            ipv6Enabled = DataStore.vpnIpv6,
            bypassLan = !DataStore.disablePrivateRangeBypass,
            privateRanges = DataStore.vpnPrivateRanges,
            perAppEnabled = DataStore.proxyApps,
            perAppBypass = DataStore.bypass,
            perAppPackages = GeneratorSettings.splitLines(DataStore.individual),
            ownerGuard = OwnerGuard.isNeeded(
                perAppList = DataStore.proxyApps && DataStore.individual.isNotBlank(),
                profiles = SagerNet.user.userProfiles.size,
            ),
            httpProxyEnabled = DataStore.appendHttpProxy,
            httpProxyBypassDomains = GeneratorSettings.splitLines(DataStore.httpProxyBypass),
            remoteDns = routeDns.remoteDns,
            remoteDnsDisableIpv6 = routeDns.remoteDnsDisableIpv6,
            directDns = routeDns.directDns,
            underlyingDns = DataStore.coreBoxUnderlyingDns,
            dnsCacheCapacity = DataStore.dnsCacheCapacity,
            dnsDisableCache = DataStore.dnsDisableCache,
            dnsDisableExpire = DataStore.dnsDisableExpire,
            dnsPersistCache = DataStore.dnsPersistCache,
            dnsReverseMapping = DataStore.dnsReverseMapping,
            dnsObject = DataStore.dnsObject,
            dnsFinalOut = routeDns.dnsFinalOut,
            dnsOptimistic = DataStore.dnsOptimistic,
            dnsOptimisticTimeout = DataStore.dnsOptimisticTimeout,
            dnsQueryTimeout = DataStore.dnsQueryTimeout,
            dnsUseHosts = DataStore.dnsUseHosts,
            dnsPredefinedEnable = DataStore.dnsPredefinedEnable,
            dnsPredefinedRules = DataStore.dnsPredefinedRules,
            fakeDns = routeDns.fakeDns,
            fakeIpDisableIpv6 = routeDns.fakeIpDisableIpv6,
            resolveDomainStrategy = DataStore.domainStrategy,
            rulesetMirror = DataStore.rulesetMirror,
            adblockEnable = DataStore.adblockEnable,
            enableDnsRouting = routeDns.enableDnsRouting,
            enableTunRouting = DataStore.enableTunRouting,
            trafficStats = DataStore.enableStats,
            apiPort = DataStore.coreBoxApiPort,
            apiSecret = DataStore.coreBoxApiSecret,
            clashApiEnabled = clashApi > 0,
            clashApiListen = DataStore.coreBoxClashListenAddr,
            clashApiPort = if (clashApi > 0) clashApi else -clashApi,
            clashApiSecret = DataStore.coreBoxClashApiSecret,
            xrayLogLevel = DataStore.xrayLogLevel,
            testUrl = DataStore.testUrl,
            directTestUrl = DataStore.directTestUrl,
            exitThrough = DataStore.exitThrough,
            warpMode = DataStore.warpMode,
            warpEp = DataStore.warpEp,
            warpPrivateKey = DataStore.warpPrivateKey,
            warpPublicKey = DataStore.warpPublicKey,
            warpIfcAddrs = DataStore.warpIfcAddrs,
            warpReserved = DataStore.warpReserved,
            warpAmneziaPackets = DataStore.warpAmneziaPackets,
            warpMasqueEp = DataStore.warpMasqueEp,
            warpMasquePrivateKey = DataStore.warpMasquePrivateKey,
            warpMasquePeerPublicKey = DataStore.warpMasquePeerPublicKey,
            warpMasqueIfcAddrs = DataStore.warpMasqueIfcAddrs,
            warpMasqueSni = DataStore.warpMasqueSni,
            warpMasqueHttpMode = DataStore.warpMasqueHttpMode,
            // Crown: the telemetry backend through the proxy (add-proactive-telemetry D6).
            telemetryHost = io.nekohasekai.sagernet.simple.telemetry.Telemetry.backendHost(),
        )
    }

    /**
     * DataStore -> BuildContext: the preset globals and the domain strategies, with direct_dns_disable_ipv6 from [dns],
     * the routing profile's own DNS, when given. TLS spoof is never mapped (decision D8).
     */
    fun buildContext(dns: RouteDns? = null): BuildContext = BuildContext(
        skipCert = DataStore.skipCert,
        utlsFingerprint = DataStore.utlsFingerprint,
        muxDefaultOn = DataStore.muxDefaultOn,
        muxProtocol = DataStore.muxProtocol,
        muxMode = DataStore.muxMode,
        muxConcurrency = DataStore.muxConcurrency,
        muxMaxConnections = DataStore.muxMaxConnections,
        muxMinStreams = DataStore.muxMinStreams,
        muxPadding = DataStore.muxPadding,
        muxBrutal = DataStore.muxBrutal,
        muxBrutalUpMbps = DataStore.muxBrutalUpMbps,
        muxBrutalDownMbps = DataStore.muxBrutalDownMbps,
        fragmentImplementation = DataStore.fragmentImplementation,
        fragmentDefaultOn = DataStore.fragmentDefaultOn,
        fragmentSize = DataStore.fragmentSize.ifBlank { SettingsRegistry.FRAGMENT_SIZE.default },
        fragmentSleep = DataStore.fragmentSleep.ifBlank { SettingsRegistry.FRAGMENT_SLEEP.default },
        tlsTricksDefaultOn = DataStore.tlsTricksDefaultOn,
        h2IdleTimeout = DataStore.h2IdleTimeout,
        h2KeepAlivePeriod = DataStore.h2KeepAlivePeriod,
        h2StreamReceiveWindow = DataStore.h2StreamReceiveWindow,
        h2ConnectionReceiveWindow = DataStore.h2ConnectionReceiveWindow,
        h2MaxConcurrentStreams = DataStore.h2MaxConcurrentStreams,
        quicInitialPacketSize = DataStore.quicInitialPacketSize,
        quicDisablePathMtuDiscovery = DataStore.quicDisablePathMtuDiscovery,
        xrayMuxConcurrency = DataStore.xrayMuxConcurrency,
        xrayMuxMaxConnections = DataStore.xrayMuxMaxConnections,
        xrayMuxXudpConcurrency = DataStore.xrayMuxXudpConcurrency,
        xrayMuxXudpProxyUDP443 = DataStore.xrayMuxXudpProxyUdp443,
        xrayMuxDefaultOn = DataStore.xrayMuxDefaultOn,
        xrayUseSystemCA = DataStore.xrayUseSystemCa,
        defaultDomainStrategy = DataStore.outboundDomainStrategy,
        directDnsDisableIpv6 = dns?.directDnsDisableIpv6 ?: DataStore.directDnsDisableIpv6,
        useDnsObject = DataStore.useDnsObject,
        routeOwnsDns = dns != null,
    )

    /** xray_vless_preference for link and subscription imports (utils.cpp:50-70). */
    fun xrayVlessPreference(): OutboundFactory.XrayVlessPreference =
        OutboundFactory.XrayVlessPreference.entries.getOrNull(DataStore.xrayVlessPreference)
            ?: OutboundFactory.DEFAULT_XRAY_VLESS_PREFERENCE

    private class DatabaseSelectorStore : SelectorStore {
        private val groups = HashMap<Long, SelectorGroup?>()

        override fun group(gid: Long): SelectorGroup? {
            if (groups.containsKey(gid)) return groups[gid]
            return load(gid).also { groups[gid] = it }
        }

        // Crown (touch point 37): the managed «Авто» counts only results of the network now; read once per store.
        private val cutoffs = HashMap<Long, Long>()

        override fun staleBefore(selectorId: Long, now: Long): Long =
            cutoffs.getOrPut(selectorId) { io.nekohasekai.sagernet.simple.SimpleHooks.warmCutoff(selectorId, now) }

        // Crown (touch point 39): the selectors Crown builds run on the core's own type.
        override fun crownAuto(selectorId: Long): Boolean = io.nekohasekai.sagernet.simple.SimpleHooks.crownAutoSelector(selectorId)

        private fun load(gid: Long): SelectorGroup? {
            val group = (if (gid > 0) SagerDatabase.groupDao.getById(gid) else null) ?: return null
            val members = SagerDatabase.proxyDao.getByGroup(gid).map {
                SelectorMember(it.id, it.outbound, it.latency, it.latencyAt, it.testCountry.orEmpty())
            }
            val landing = group.landingProxyId.takeIf { it > 0 } ?: -1L
            val front = group.frontProxyId.takeIf { it > 0 } ?: -1L
            fun outbound(id: Long): Outbound? = if (id > 0) SagerDatabase.proxyDao.getById(id)?.outbound else null
            return SelectorGroup(group.id, group.name, landing, front, outbound(landing), outbound(front), members)
        }
    }

    /**
     * IsValid (generate.cpp:2466-2525) on the loaded core, ten members at a time like invalidProfileIDs: a sing-box
     * member alone in `outbounds` / `endpoints` with the log level, an Xray one alone in an Xray config, a custom Xray
     * full config without its inbounds (a missing geo asset is left to fail at start, where it can be named).
     * Crown (touch point 36, #125): the configs ([MemberCheckInput]) the core already judged in this process come from
     * [verdicts], a member the structural check built is not built again, and the threads are made once per process.
     */
    private object CoreMemberCheck : MemberCheck {
        private val verdicts = MemberVerdictCache()

        // Idle threads end: the check runs on a start or a rebuild, not in between.
        private val pool by lazy {
            val count = AtomicInteger()
            ThreadPoolExecutor(10, 10, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
                Thread(task, "member-check-${count.incrementAndGet()}").apply { isDaemon = true }
            }.apply { allowCoreThreadTimeOut(true) }
        }

        override fun rejected(members: List<Pair<Long, Outbound>>, ctx: BuildContext): Map<Long, String> =
            rejected(members, ctx, emptyMap())

        override fun rejected(
            members: List<Pair<Long, Outbound>>, ctx: BuildContext, built: Map<Long, BuildResult>,
        ): Map<Long, String> {
            if (members.isEmpty()) return emptyMap()
            val logLevel = DataStore.logLevel
            val answers = members.map { (id, outbound) ->
                val input = try {
                    MemberCheckInput.of(outbound, built[id], ctx, logLevel)
                } catch (e: Exception) {
                    MemberCheckInput.settled(e.message ?: e.toString())
                }
                verdictOf(input)
            }
            val rejected = LinkedHashMap<Long, String>()
            for ((index, answer) in answers.withIndex()) answer()?.let { rejected[members[index].first] = it }
            return rejected
        }

        /** The verdict on [input] once it is asked for: settled by the build, kept, or from the core on the pool. */
        private fun verdictOf(input: MemberCheckInput): () -> String? {
            if (input.settled) return { input.error }
            // A custom Xray full config can name asset files in many ways: the core checks it every time.
            if (input.fullConfig) {
                val core = pool.submit(Callable { coreError(input) })
                return { core.get() }
            }
            verdicts.cached(input.kind, input.json)?.let { known -> return { known.error } }
            val core = pool.submit(Callable { verdicts.verdict(input.kind, input.json) { coreError(input) } })
            return { core.get() }
        }

        private fun coreError(input: MemberCheckInput): String? = try {
            if (input.kind == MemberVerdictCache.KIND_XRAY) Mobile.checkXrayConfig(input.json) else Mobile.checkConfig(input.json)
            null
        } catch (e: Exception) {
            if (input.fullConfig) {
                val message = e.message.orEmpty()
                if (message.contains("geoip.dat") || message.contains("geosite.dat")) null else message
            } else {
                e.message ?: e.toString()
            }
        }
    }
}
