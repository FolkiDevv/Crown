package io.nekohasekai.sagernet.simple.setup

import android.content.Context
import io.nekohasekai.sagernet.simple.SimpleUi

/**
 * The progress of the wizard and of the hints, so a closed app or an ended process goes on from the same place. In the
 * preferences of the simple interface, which no backup carries to another device: there the permissions are asked again.
 */
class SetupStore(private val values: Values) {

    /** The key-value storage: SharedPreferences on the device, a map in tests. */
    interface Values {
        fun get(key: String): String?
        fun put(key: String, value: String?)
    }

    var step: SetupStep
        get() = values.get(KEY_STEP)?.let { name -> SetupStep.entries.firstOrNull { it.name == name } } ?: SetupStep.WELCOME
        set(value) = values.put(KEY_STEP, value.name)

    /** The permission screen shown last. */
    var permission: SetupPermission?
        get() = values.get(KEY_PERMISSION)?.let { name -> SetupPermission.entries.firstOrNull { it.name == name } }
        set(value) = values.put(KEY_PERMISSION, value?.name)

    /** Android was asked for the permission shown; some of the answers end the app's processes at once. */
    var asking: Boolean by flag("setup_asking")

    /** The user said the vendor's autostart switch is on, or that there is none. */
    var autostartAnswered: Boolean by flag("setup_autostart_answered")

    /** The vendor's autostart screen was opened and its question is not answered yet. */
    var autostartOpened: Boolean by flag("setup_autostart_opened")

    /** The connection check was put off: home shows a card until it passes. */
    var unchecked: Boolean by flag("setup_unchecked")

    /** «Подключаться при включении устройства» was turned on by the last screen; the user's own choice stays after it. */
    var autoConnectSet: Boolean by flag("setup_auto_connect_set")

    var tour: TourStep
        get() = values.get(KEY_TOUR)?.let { name -> TourStep.entries.firstOrNull { it.name == name } } ?: TourStep.WAITING
        set(value) = values.put(KEY_TOUR, value.name)

    /** The link the app was opened with before the server step; it is confirmed there. */
    var link: String?
        get() = values.get(KEY_LINK)
        set(value) = values.put(KEY_LINK, value?.takeIf { it.length <= MAX_LINK })

    private fun flag(key: String) = object : kotlin.properties.ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) = values.get(key) != null
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Boolean) =
            values.put(key, if (value) "1" else null)
    }

    companion object {
        private const val KEY_STEP = "setup_step"
        private const val KEY_PERMISSION = "setup_permission"
        private const val KEY_TOUR = "setup_tour"
        private const val KEY_LINK = "setup_link"

        /** Another app chooses the text: a longer one is not kept in the preferences. */
        const val MAX_LINK = 100_000

        fun of(context: Context): SetupStore {
            val prefs = context.applicationContext.getSharedPreferences(SimpleUi.PREFS, Context.MODE_PRIVATE)
            return SetupStore(object : Values {
                override fun get(key: String) = prefs.getString(key, null)
                override fun put(key: String, value: String?) = prefs.edit().putString(key, value).apply()
            })
        }
    }
}
