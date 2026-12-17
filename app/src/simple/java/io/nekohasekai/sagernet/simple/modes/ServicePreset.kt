package io.nekohasekai.sagernet.simple.modes

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.config.Tags
import org.json.JSONObject

enum class Direction(val outbound: String?) { DEFAULT(null), DIRECT(Tags.DIRECT), VPN(Tags.PROXY) }

/** The catalog is bundled with the APK. The rule-set tag is the stable preference key. */
data class ServicePreset(val title: String, val tag: String) {
    private val key get() = "simple_service_" + tag

    fun save(direction: Direction) = DataStore.configurationStore.putString(key, direction.name)

    companion object {
        private val catalog by lazy {
            app.assets.open("simple/services.json").bufferedReader().use { parse(it.readText()) }
        }

        internal fun parse(text: String): List<ServicePreset> {
            val root = JSONObject(text)
            require(root.getInt("version") == 1)
            val services = root.getJSONArray("services")
            val tags = mutableSetOf<String>()
            val pattern = Regex("geosite-[a-z0-9][a-z0-9-]*")
            return List(services.length()) { index ->
                val item = services.getJSONObject(index)
                val title = item.getString("title").trim()
                val tag = item.getString("tag")
                require(title.isNotEmpty() && pattern.matches(tag) && tags.add(tag)) {
                    "Invalid or duplicate service at index $index"
                }
                ServicePreset(title, tag)
            }
        }

        // Exact snapshot, so a change back to the running choice needs no restart.
        fun snapshot(services: Map<ServicePreset, Direction>): String =
            services.entries.filter { it.value.outbound != null }
                .joinToString(",") { (service, direction) -> service.tag + "=" + direction.outbound }

        fun effective(route: Long) =
            if (route > 0L && route == TrafficModes.managedIds().smartRoute && TrafficModes.mode() != TrafficMode.APPS)
                read() else emptyMap()

        fun read() = catalog.associateWith { service ->
            val value = DataStore.configurationStore.getString(service.key)
            Direction.entries.firstOrNull { it.name == value } ?: Direction.DEFAULT
        }
    }
}
