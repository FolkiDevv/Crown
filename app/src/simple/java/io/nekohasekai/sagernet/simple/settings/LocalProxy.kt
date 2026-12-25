package io.nekohasekai.sagernet.simple.settings

import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SettingsRegistry
import io.nekohasekai.sagernet.outbound.link.LinkCodec
import java.security.SecureRandom

/**
 * «Локальный прокси»: the classic mixed inbound (SOCKS5 and HTTP on one port) on the same keys. Any app on the device can
 * reach its port, one outside the VPN too, and learn the exit address, so this screen turns it on only with a password.
 */
data class LocalProxy(
    val on: Boolean = false,
    /** The proxy-only service mode always listens, so the switch has nothing to turn off. */
    val proxyOnly: Boolean = false,
    val password: Boolean = true,
    /** The classic «Allow access from LAN». */
    val lan: Boolean = false,
    val port: Int = 0,
    val user: String = "",
    val pass: String = "",
) {

    /** Any app may use it. */
    val open: Boolean get() = on && !password

    val link: String
        get() {
            val login = if (password) LinkCodec.percentEncodeAll(user) + ":" + LinkCodec.percentEncodeAll(pass) + "@" else ""
            return "socks5://$login$HOST:$port"
        }

    /** The password stays out of logs. */
    override fun toString(): String = "LocalProxy(on=$on, password=$password, lan=$lan, port=$port)"

    companion object {
        const val HOST = SettingsRegistry.LOOPBACK_ADDRESS

        /** No look-alikes (0 and O, 1, l and I): the login and the password may be typed by hand. */
        private const val LETTERS = "abcdefghjkmnpqrstuvwxyz23456789"
        private const val PASSWORD_CHARS = LETTERS + "ABCDEFGHJKLMNPQRSTUVWXYZ"
        private const val PASSWORD_LENGTH = 20

        /** The settings of [turnOn] that open the port, for the check that no other listener has it. */
        val TURN_ON: Map<String, String> = mapOf(
            SettingsRegistry.DISABLE_MIXED_INBOUND.key to "false",
            SettingsRegistry.RANDOM_INBOUND_PORT.key to "false",
        )

        private val random = SecureRandom()

        private fun text(chars: String, length: Int) = String(CharArray(length) { chars[random.nextInt(chars.length)] })

        fun newUser(): String = "crown-" + text(LETTERS, 4)

        fun createPassword(): String = text(PASSWORD_CHARS, PASSWORD_LENGTH)

        fun stored() = LocalProxy(
            on = !DataStore.mixedInboundDisabled,
            proxyOnly = DataStore.serviceMode == Key.MODE_PROXY,
            password = DataStore.inboundAuth && DataStore.inboundUser.isNotEmpty() && DataStore.inboundPass.isNotEmpty(),
            lan = DataStore.allowLanAccess,
            port = DataStore.inboundSocksPort,
            user = DataStore.inboundUser,
            pass = DataStore.inboundPass,
        )

        /** The port on the screen is the one apps were given, so a change here ends the classic random port. */
        private fun keepPort() {
            DataStore.randomInboundPort = false
        }

        /** A login and a password the user already has are kept. */
        fun requirePassword() {
            if (DataStore.inboundUser.isEmpty() || DataStore.inboundPass.isEmpty()) {
                DataStore.inboundUser = newUser()
                DataStore.inboundPass = createPassword()
            }
            DataStore.inboundAuth = true
            keepPort()
        }

        fun newPassword() {
            DataStore.inboundPass = createPassword()
            keepPort()
        }

        /** The user agreed to open it to the apps of this device, not to the classic LAN access. */
        fun dropPassword() {
            DataStore.inboundAddress = SettingsRegistry.LOOPBACK_ADDRESS
            DataStore.inboundAuth = false
            keepPort()
        }

        /** For this device only and with a password, whatever was set before; the port opens last. */
        fun turnOn() {
            requirePassword()
            DataStore.inboundAddress = SettingsRegistry.LOOPBACK_ADDRESS
            DataStore.disableMixedInbound = false
        }
    }
}
