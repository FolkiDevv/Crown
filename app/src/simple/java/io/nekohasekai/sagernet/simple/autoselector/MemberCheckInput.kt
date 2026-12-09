package io.nekohasekai.sagernet.simple.autoselector

import io.nekohasekai.sagernet.outbound.BuildContext
import io.nekohasekai.sagernet.outbound.BuildResult
import io.nekohasekai.sagernet.outbound.Outbound
import io.nekohasekai.sagernet.outbound.OutboundChecks
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.outbound.types.Custom

/**
 * Crown (touch point 36, #125): what the core checks for one auto-selector member (IsValid, generate.cpp:2466-2525)
 * in SettingsMapper.CoreMemberCheck: a sing-box member alone in `outbounds` / `endpoints` with the log level, an Xray
 * one alone in an Xray config, a custom Xray full config without its inbounds. [json] is the exact text the core gets
 * and the key of [MemberVerdictCache]. When the build already settles the verdict, [json] is empty and [error] holds it.
 */
class MemberCheckInput private constructor(
    @JvmField val error: String?,
    @JvmField val kind: String,
    @JvmField val json: String,
    /** A custom Xray full config: a missing geo asset is no reason to reject it, and its verdict is not kept. */
    @JvmField val fullConfig: Boolean,
) {
    val settled: Boolean get() = json.isEmpty()

    companion object {
        /** The verdict without the core: null = valid, else the reason. */
        fun settled(error: String?) = MemberCheckInput(error, "", "", false)

        /** [outbound]'s check; [prebuilt]: its Build / BuildXray under [ctx] from the structural check, if there was one. */
        fun of(outbound: Outbound, prebuilt: BuildResult?, ctx: BuildContext, logLevel: String): MemberCheckInput = when {
            outbound.isXrayFullConfig() -> {
                val config = (outbound as Custom).configObject()
                config.remove("inbounds")
                MemberCheckInput(null, MemberVerdictCache.KIND_XRAY, config.toCompact(), true)
            }

            outbound.isXray() -> {
                val built = prebuilt ?: outbound.buildXray(ctx)
                if (!built.ok) settled(built.error)
                else MemberCheckInput(null, MemberVerdictCache.KIND_XRAY, jsonObjectOf("outbounds" to JsonArray.of(built.json)).toCompact(), false)
            }

            else -> {
                val built = prebuilt ?: outbound.buildChecked(ctx)
                when {
                    // A bad global fragment setting fails every fragmenting member alike: not the member's fault.
                    !built.ok && built.error == OutboundChecks.fragmentSettingsError(ctx) -> settled(null)
                    !built.ok -> settled(built.error)
                    else -> {
                        val key = if (outbound.isEndpoint()) "endpoints" else "outbounds"
                        val config = jsonObjectOf(key to JsonArray.of(built.json), "log" to jsonObjectOf("level" to logLevel))
                        MemberCheckInput(null, MemberVerdictCache.KIND_SINGBOX, config.toCompact(), false)
                    }
                }
            }
        }
    }
}
