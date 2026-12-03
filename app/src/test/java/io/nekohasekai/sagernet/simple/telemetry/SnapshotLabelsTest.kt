package io.nekohasekai.sagernet.simple.telemetry

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.SettingsRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Every settings key has a label and no label names a key that does not exist (add-proactive-telemetry C5, task 11.3;
 * spec «Снимок настроек», scenario «Новый ключ из upstream без метки»). A key added to [SettingsRegistry] or [Key]
 * without a decision fails here.
 */
class SnapshotLabelsTest {

    /** The value of every `const val` String of [Key], found by reflection, not by a list kept by hand. */
    private fun keyConstants(): Map<String, String> = Key::class.java.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
        .associate { it.name to it.get(null) as String }

    @Test
    fun everyRegistryKeyHasALabel() {
        val missing = SettingsRegistry.all.map { it.key }.filter { it !in SnapshotLabels.REGISTRY }
        assertEquals("SettingsRegistry keys without a snapshot label", emptyList<String>(), missing)
    }

    @Test
    fun noRegistryLabelOnAKeyThatDoesNotExist() {
        val keys = SettingsRegistry.all.map { it.key }.toSet()
        val stale = SnapshotLabels.REGISTRY.keys.filter { it !in keys }
        assertEquals(emptyList<String>(), stale)
    }

    @Test
    fun everyKeyConstantHasALabel() {
        val constants = keyConstants()
        assertTrue("reflection found the constants of Key", constants.size > 40)
        val missing = constants.filterValues { it !in SnapshotLabels.KEYS }
        assertEquals("Key constants without a snapshot label", emptyMap<String, String>(), missing)
    }

    @Test
    fun noKeyLabelOnAConstantThatDoesNotExist() {
        val values = keyConstants().values.toSet()
        val stale = SnapshotLabels.KEYS.keys.filter { it !in values }
        assertEquals(emptyList<String>(), stale)
    }

    @Test
    fun theAndroidOnlyKeysOfTheRegistryTableAreLabelled() {
        val missing = SettingsRegistry.ANDROID_KEYS.filter { SnapshotLabels.ruleOf(it) == null }
        assertEquals(emptyList<String>(), missing)
    }

    @Test
    fun noKeyIsLabelledTwice() {
        val tables = listOf(SnapshotLabels.REGISTRY.keys, SnapshotLabels.KEYS.keys, SnapshotLabels.CROWN.keys)
        val all = tables.flatten()
        assertEquals(all.toSet().size, all.size)
        for (prefix in SnapshotLabels.CROWN_PREFIXES.keys) {
            assertTrue(prefix, all.none { it.startsWith(prefix) })
        }
    }

    @Test
    fun everyRuleIsComplete() {
        for ((key, rule) in SnapshotLabels.REGISTRY + SnapshotLabels.KEYS + SnapshotLabels.CROWN + SnapshotLabels.CROWN_PREFIXES) {
            if (rule.label == SnapshotLabel.MASK) assertNotNull("$key: a masked key says how", rule.mask)
            else assertNull("$key: only masked keys have a mask", rule.mask)
            if (rule.label == SnapshotLabel.SKIP) assertTrue("$key: a skipped key says why", rule.why.isNotBlank())
        }
        // Registry entries decode themselves; the others must say how.
        for ((key, rule) in SnapshotLabels.REGISTRY) assertNull(key, rule.type)
        for ((key, rule) in SnapshotLabels.KEYS + SnapshotLabels.CROWN) {
            if (rule.label != SnapshotLabel.SKIP) assertNotNull("$key: how its text is decoded", rule.type)
        }
    }

    @Test
    fun secretsAreNeverSent() {
        val secrets = listOf(
            Key.WEBDAV_PASSWORD, Key.WEBDAV_USERNAME, SettingsRegistry.INBOUND_PASS.key, SettingsRegistry.INBOUND_USER.key,
            SettingsRegistry.CORE_BOX_API_SECRET.key, SettingsRegistry.CORE_BOX_CLASH_API_SECRET.key,
            SettingsRegistry.WARP_PRIVATE_KEY.key, SettingsRegistry.WARP_MASQUE_PRIVATE_KEY.key,
            SettingsRegistry.SUB_CUSTOM_HWID_PARAMS.key,
        )
        for (key in secrets) assertEquals(key, SnapshotMask.SECRET, SnapshotLabels.ruleOf(key)?.mask)
        for (key in listOf(Key.DEVICE_ID, Key.HWID_FALLBACK, Key.SERVICE_ERROR)) {
            assertEquals(key, SnapshotLabel.SKIP, SnapshotLabels.ruleOf(key)?.label)
        }
    }

    @Test
    fun anUnknownKeyHasNoRule() {
        assertNull(SnapshotLabels.ruleOf("some_key_from_a_future_version"))
        assertEquals(SnapshotLabel.SKIP, SnapshotLabels.ruleOf("simple_sub_mark_42")?.label)
    }

    /** Every key the before-check found in the settings table of a real device (C2 build, own and foreign groups). */
    @Test
    fun theKeysOfARealDeviceAllHaveALabel() {
        val seen = listOf("appTLSVersion", "appendHttpProxy", "backup_parts", "bypassMode", "core_box_api_secret", "current_group", "current_route_id", "custom_inbound", "deviceId", "deviceName", "direct_dns", "direct_dns_history", "inbound_auth", "inbound_pass", "inbound_socks_port", "inbound_user", "individual", "log_level", "nightTheme", "profileCurrent", "profileId", "proxyApps", "remember_id", "remote_dns", "remote_dns_history", "runningProfiles", "runningRoute", "serviceError", "serviceErrorDns", "serviceErrorGeo", "serviceErrorRuleSets", "simple_apps_selected", "simple_auto_recheck_at", "simple_external_control", "simple_managed_auto", "simple_managed_auto_tuning", "simple_managed_auto_whitelist", "simple_managed_auto_whitelist_tuning", "simple_managed_route_smart", "simple_managed_route_whitelist", "simple_mode", "simple_mode_rev", "simple_network_since", "simple_regime", "simple_service_starts", "sub_auto_update", "sub_custom_hwid_params", "sub_respect_server_interval", "sub_send_hwid", "useSystemTheme", "user_agent2", "vpn_mtu", "webdavPassword", "webdavPath", "webdavServer", "webdavUsername")
        assertEquals(emptyList<String>(), seen.filter { SnapshotLabels.ruleOf(it) == null })
    }

    /** C7: the closed `remote` list. Every key is labelled; none is a forbidden one (D7: no security, listeners or secrets). */
    @Test
    fun theRemoteListIsClosedAndHoldsNothingForbidden() {
        assertEquals(emptyList<String>(), SnapshotLabels.REMOTE.keys.filter { SnapshotLabels.ruleOf(it) == null })
        assertEquals(
            setOf("traffic_mode", "split_tunnel", "remote_dns", "direct_dns", "mtu", "vpn_ipv6", "sub_auto_update"),
            SnapshotLabels.REMOTE.values.toSet(),
        )
        assertEquals(RemoteChangeCheck.SETTINGS_KEYS.toSet(), SnapshotLabels.REMOTE.values.toSet())
        val forbidden = listOf(
            SettingsRegistry.NET_INSECURE.key, SettingsRegistry.INBOUND_ADDRESS.key,
            SettingsRegistry.CORE_BOX_CLASH_API.key, SettingsRegistry.CORE_BOX_CLASH_API_SECRET.key,
            "allowAccess", "appendHttpProxy", "custom_inbound", "inbound_auth", "inbound_pass", "inbound_user",
            "inbound_socks_port", "simple_external_control", "serviceMode", "webdavPassword", "core_box_api_secret",
        )
        assertEquals(emptyList<String>(), SnapshotLabels.REMOTE.keys.filter { it in forbidden })
        val words = listOf("insecure", "skip", "cert", "secret", "password", "inbound", "listen", "port", "allow", "external", "control", "auth", "webdav")
        assertEquals(emptyList<String>(), SnapshotLabels.REMOTE.keys.filter { key -> words.any { key.contains(it, ignoreCase = true) } })
    }
}
