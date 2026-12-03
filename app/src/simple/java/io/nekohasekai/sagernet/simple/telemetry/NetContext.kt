package io.nekohasekai.sagernet.simple.telemetry

import org.json.JSONObject

/**
 * The network context of every event (spec «Конверт пакета и события», openapi `NetContext`): the kind of the physical
 * network, MCC-MNC of the network only for `cellular`, and the SIM's MCC-MNC only when roaming. No SSID, IP or
 * operator name, by construction. Pure; [TelemetryNet] reads the device.
 */
data class NetContext(val type: String, val mccMnc: String? = null, val simMccMnc: String? = null) {

    fun json(): JSONObject = JSONObject().put("type", type).apply {
        mccMnc?.let { put("mcc_mnc", it) }
        simMccMnc?.let { put("sim_mcc_mnc", it) }
    }

    companion object {
        const val WIFI = "wifi"
        const val CELLULAR = "cellular"
        const val ETHERNET = "ethernet"
        const val OTHER = "other"
        const val NONE = "none"

        @JvmField
        val NO_NETWORK = NetContext(NONE)

        /**
         * The context of a network with these transports (the VPN transport is never one of them: a VPN alone is
         * [OTHER]); [present] false is [NONE]. The telephony values are read only for `cellular`, and the SIM only when
         * [roaming] says so; a value that is not 5 or 6 digits is left out.
         */
        @JvmStatic
        fun of(
            present: Boolean,
            wifi: Boolean,
            cellular: Boolean,
            ethernet: Boolean,
            networkOperator: () -> String?,
            simOperator: () -> String?,
            roaming: () -> Boolean,
        ): NetContext {
            if (!present) return NO_NETWORK
            val type = when {
                wifi -> WIFI
                ethernet -> ETHERNET
                cellular -> CELLULAR
                else -> OTHER
            }
            if (type != CELLULAR) return NetContext(type)
            val sim = if (roaming()) mccMnc(simOperator()) else null
            return NetContext(CELLULAR, mccMnc(networkOperator()), sim)
        }

        /** `25001` → `250-01`; null unless [raw] is 5 or 6 ASCII digits (TelephonyManager gives MCC and MNC together). */
        @JvmStatic
        fun mccMnc(raw: String?): String? {
            val digits = raw?.trim() ?: return null
            if (digits.length != 5 && digits.length != 6) return null
            if (!digits.all { it in '0'..'9' }) return null
            return digits.substring(0, 3) + "-" + digits.substring(3)
        }
    }
}
