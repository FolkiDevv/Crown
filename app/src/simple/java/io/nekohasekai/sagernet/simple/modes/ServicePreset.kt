package io.nekohasekai.sagernet.simple.modes

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.outbound.config.Tags

enum class Direction(val outbound: String?) { DEFAULT(null), DIRECT(Tags.DIRECT), VPN(Tags.PROXY) }

enum class ServicePreset(val title: String, val tag: String) {
    STEAM("Steam", "geosite-steam"),
    EPIC("Epic Games", "geosite-epicgames"),
    XBOX("Xbox", "geosite-xbox"),
    PLAYSTATION("PlayStation", "geosite-playstation");

    private val key get() = "simple_service_" + tag

    fun save(direction: Direction) = DataStore.configurationStore.putString(key, direction.name)

    companion object {
        // Exact snapshot, so a change back to the running choice needs no restart.
        fun snapshot(services: Map<ServicePreset, Direction>): String =
            entries.joinToString(",") { services[it]?.outbound.orEmpty() }

        fun effective(route: Long) =
            if (route > 0L && route == TrafficModes.managedIds().smartRoute && TrafficModes.mode() != TrafficMode.APPS)
                read() else emptyMap()

        fun read() = entries.associateWith { service ->
            val value = DataStore.configurationStore.getString(service.key)
            Direction.entries.firstOrNull { it.name == value } ?: Direction.DEFAULT
        }
    }
}
