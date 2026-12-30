package io.nekohasekai.sagernet.simple.setup

/** A permission the wizard asks for, in its order (simple-ui "Мастер первого запуска"). */
enum class SetupPermission(
    /** The app does not go on without it. */
    val required: Boolean,
    /** The connect button asks for it back first when it was taken away. */
    val toConnect: Boolean,
) {
    VPN(required = true, toConnect = true),
    BACKGROUND(required = true, toConnect = true),

    /** The vendor's own autostart switch; the app cannot read it, so the user says whether it is on. */
    AUTOSTART(required = true, toConnect = false),
    INSTALL(required = true, toConnect = false),
    NOTIFICATIONS(required = false, toConnect = false),
}

/** Where the wizard is; stored by name ([SetupStore]). */
enum class SetupStep { WELCOME, PERMISSIONS, SERVER, CHECK, DONE, FINISHED }

/** The hints over the real screens after the wizard; stored by name ([SetupStore]). */
enum class TourStep {
    /** Not shown yet: starts once there is a server. */
    WAITING,
    POWER,
    SETTINGS,
    REPAIR,
    SEEN;

    val shown: Boolean get() = this == POWER || this == SETTINGS || this == REPAIR
}

/** Which permission screen comes next. No Android types: JVM unit tests cover it. */
object SetupPlan {

    /**
     * The screen after [current] (null: the first one): the next of [needed] not [granted] yet. At the end a required
     * one that is still missing comes back (taken away meanwhile); null when the step is over.
     */
    fun next(needed: List<SetupPermission>, granted: Set<SetupPermission>, current: SetupPermission?): SetupPermission? {
        val after = if (current == null) needed else needed.filter { it > current }
        return after.firstOrNull { it !in granted } ?: missing(needed, granted).firstOrNull()
    }

    /** The screen before [current], granted or not; null on the first one. */
    fun previous(needed: List<SetupPermission>, current: SetupPermission): SetupPermission? =
        needed.lastOrNull { it < current }

    /** The required ones not given. */
    fun missing(needed: List<SetupPermission>, granted: Set<SetupPermission>): List<SetupPermission> =
        needed.filter { it.required && it !in granted }
}
