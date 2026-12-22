package io.nekohasekai.sagernet.simple.modes

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.outbound.config.Tags
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonObject
import io.nekohasekai.sagernet.outbound.json.JsonValues
import io.nekohasekai.sagernet.outbound.json.jsonObjectOf
import io.nekohasekai.sagernet.route.RuleSetCatalog
import io.nekohasekai.sagernet.route.RuleSets
import org.json.JSONObject

enum class Direction(val outbound: String?) { DEFAULT(null), DIRECT(Tags.DIRECT), VPN(Tags.PROXY) }

/** The catalog is bundled with the APK. The rule-set tag is the stable preference key. */
data class ServicePreset(
    val title: String,
    val tag: String,
    val default: Direction = Direction.DEFAULT,
    val exclude: List<String> = emptyList(),
) {
    // Match the same domains for DNS and traffic. Exclusions also apply when the
    // narrower service has no override and must fall through to the profile.
    fun match(): JsonObject {
        val include = jsonObjectOf("rule_set" to tag)
        if (exclude.isEmpty()) return include
        val except = jsonObjectOf("rule_set" to JsonValues.stringArray(exclude), "invert" to true)
        return jsonObjectOf("type" to "logical", "mode" to "and", "rules" to JsonArray.of(include, except))
    }

    fun route(outbound: String) = match().merge(jsonObjectOf("action" to "route", "outbound" to outbound))

    fun register(sets: MutableMap<String, String>, catalog: RuleSetCatalog, mirror: Int) {
        for (name in exclude + tag) {
            val url = catalog.urlOf(name) ?: continue
            sets.putIfAbsent(name, RuleSets.mirrorLink(url, mirror))
        }
    }

    fun available(catalog: RuleSetCatalog) = catalog.urlOf(tag) != null && exclude.all { catalog.urlOf(it) != null }

    fun direction(stored: String?) = Direction.entries.firstOrNull { it.name == stored } ?: default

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
                val excluded = if (item.has("exclude")) item.getJSONArray("exclude") else null
                val exclude = excluded?.let { array -> List(array.length()) { array.getString(it) } }.orEmpty()
                require(exclude.all { it != tag && pattern.matches(it) })
                ServicePreset(title, tag, Direction.valueOf(item.optString("default", "DEFAULT")), exclude)
            }
        }

        // Exact snapshot, so a change back to the running choice needs no restart.
        fun snapshot(services: Map<ServicePreset, Direction>): String =
            services.entries.filter { it.value.outbound != null }
                .joinToString(",") { (service, direction) -> service.tag + ":" + service.exclude.joinToString("+") + "=" + direction.outbound }

        fun effective(route: Long) =
            if (route > 0L && route == TrafficModes.managedIds().smartRoute && TrafficModes.mode() != TrafficMode.APPS)
                read() else emptyMap()

        fun read() = catalog.associateWith { service ->
            val value = DataStore.configurationStore.getString(service.key)
            service.direction(value)
        }
    }
}
