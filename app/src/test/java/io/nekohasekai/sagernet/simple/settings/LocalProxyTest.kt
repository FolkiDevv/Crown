package io.nekohasekai.sagernet.simple.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalProxyTest {

    @Test
    fun theCreatedPasswordIsLongAndNeverTheSame() {
        val passwords = List(200) { LocalProxy.createPassword() }
        assertEquals(200, passwords.toSet().size)
        // 20 characters of 55 are over 115 bits.
        assertTrue(passwords.all { it.length == 20 && it.all(Char::isLetterOrDigit) })
        assertTrue(passwords.joinToString("").toSet().size > 50)
    }

    @Test
    fun theLinkCarriesThePasswordOnlyWhileItIsRequired() {
        val proxy = LocalProxy(on = true, port = 2080, user = "me@home", pass = "a:b/c")
        assertEquals("socks5://me%40home:a%3Ab%2Fc@127.0.0.1:2080", proxy.link)
        assertEquals("socks5://127.0.0.1:2080", proxy.copy(password = false).link)
    }

    @Test
    fun onlyARunningProxyWithoutAPasswordIsOpen() {
        assertTrue(LocalProxy(on = true, password = false).open)
        assertFalse(LocalProxy(on = true).open)
        assertFalse(LocalProxy(on = false, password = false).open)
    }

    @Test
    fun thePasswordStaysOutOfLogs() {
        assertFalse("secret" in SettingsUiState(localProxy = LocalProxy(user = "me", pass = "secret")).toString())
    }
}
