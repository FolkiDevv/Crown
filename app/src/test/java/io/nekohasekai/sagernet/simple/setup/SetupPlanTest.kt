package io.nekohasekai.sagernet.simple.setup

import io.nekohasekai.sagernet.simple.setup.SetupPermission.BACKGROUND
import io.nekohasekai.sagernet.simple.setup.SetupPermission.INSTALL
import io.nekohasekai.sagernet.simple.setup.SetupPermission.NOTIFICATIONS
import io.nekohasekai.sagernet.simple.setup.SetupPermission.VPN
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The order of the permission screens (simple-ui "Мастер первого запуска"). */
class SetupPlanTest {

    private val needed = listOf(VPN, BACKGROUND, INSTALL, NOTIFICATIONS)

    @Test
    fun givenPermissionsHaveNoScreen() {
        assertEquals(VPN, SetupPlan.next(needed, emptySet(), null))
        assertEquals(BACKGROUND, SetupPlan.next(needed, setOf(VPN), null))
        assertEquals(INSTALL, SetupPlan.next(needed, setOf(VPN, BACKGROUND), VPN))
        assertNull(SetupPlan.next(needed, needed.toSet(), VPN))
    }

    @Test
    fun aRequiredPermissionTakenAwayComesBackAtTheEnd() {
        assertEquals(BACKGROUND, SetupPlan.next(needed, setOf(VPN, INSTALL, NOTIFICATIONS), NOTIFICATIONS))
    }

    @Test
    fun anOptionalOneDoesNotHoldTheUser() {
        val skipped = setOf(VPN, BACKGROUND, INSTALL) + NOTIFICATIONS
        assertNull(SetupPlan.next(needed, skipped, NOTIFICATIONS))
        assertEquals(emptyList<SetupPermission>(), SetupPlan.missing(needed, setOf(VPN, BACKGROUND, INSTALL)))
    }

    @Test
    fun aPermissionThisDeviceDoesNotAskForIsNotMissing() {
        assertEquals(listOf(INSTALL), SetupPlan.missing(listOf(VPN, INSTALL), setOf(VPN)))
        // The one shown is no longer needed: the next one after its place.
        assertEquals(INSTALL, SetupPlan.next(listOf(VPN, INSTALL), setOf(VPN), BACKGROUND))
    }

    @Test
    fun backGoesThroughTheGivenOnesToo() {
        assertEquals(BACKGROUND, SetupPlan.previous(needed, INSTALL))
        assertNull(SetupPlan.previous(needed, VPN))
    }
}
