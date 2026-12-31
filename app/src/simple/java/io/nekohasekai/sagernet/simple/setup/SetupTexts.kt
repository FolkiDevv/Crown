package io.nekohasekai.sagernet.simple.setup

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import io.nekohasekai.sagernet.R

/** What Android shows for a permission, drawn above the button that opens it. */
internal enum class SystemWindow { DIALOG, STACKED_DIALOG, SWITCH }

/** The words of a permission: on its screen of the wizard and in the list of the settings. */
internal class PermissionTexts(
    @param:StringRes val title: Int,
    /** Why, on the wizard's screen. */
    @param:StringRes val why: Int,
    /** What to do in the window of Android. */
    @param:StringRes val cue: Int,
    @param:StringRes val action: Int,
    val window: SystemWindow,
    /** The button to press, or the switch to turn on. */
    @param:StringRes val yes: Int,
    @param:StringRes val no: Int = 0,
    /** In the list: its name, why it is needed, and what happens without it. */
    @param:StringRes val name: Int,
    @param:StringRes val summary: Int,
    @param:StringRes val missing: Int,
)

internal val SetupPermission.texts: PermissionTexts
    get() = when (this) {
        SetupPermission.VPN -> PermissionTexts(
            title = R.string.simple_setup_vpn_title,
            why = R.string.simple_setup_vpn_why,
            cue = R.string.simple_setup_vpn_cue,
            action = R.string.simple_setup_allow,
            window = SystemWindow.DIALOG,
            yes = R.string.simple_ok,
            no = R.string.simple_cancel,
            name = R.string.simple_setup_vpn_name,
            summary = R.string.simple_setup_vpn_why,
            missing = R.string.simple_setup_vpn_why,
        )

        SetupPermission.BACKGROUND -> PermissionTexts(
            title = R.string.simple_setup_background_title,
            why = R.string.simple_setup_background_why,
            cue = R.string.simple_setup_dialog_cue,
            action = R.string.simple_setup_allow,
            window = SystemWindow.DIALOG,
            yes = R.string.simple_setup_allow,
            no = R.string.simple_setup_deny,
            name = R.string.simple_setup_background_name,
            summary = R.string.simple_setup_background_summary,
            missing = R.string.simple_setup_background_missing,
        )

        SetupPermission.AUTOSTART -> PermissionTexts(
            title = R.string.simple_setup_autostart_title,
            why = R.string.simple_setup_autostart_why,
            cue = R.string.simple_setup_autostart_cue,
            action = R.string.simple_setup_open_settings,
            window = SystemWindow.SWITCH,
            yes = R.string.app_name,
            name = R.string.simple_setup_autostart_name,
            summary = R.string.simple_setup_autostart_summary,
            missing = R.string.simple_setup_autostart_missing,
        )

        SetupPermission.INSTALL -> PermissionTexts(
            title = R.string.simple_setup_install_title,
            why = R.string.simple_setup_install_why,
            cue = R.string.simple_setup_install_cue,
            action = R.string.simple_setup_open_settings,
            window = SystemWindow.SWITCH,
            yes = R.string.simple_setup_install_switch,
            name = R.string.simple_setup_install_name,
            summary = R.string.simple_setup_install_summary,
            missing = R.string.simple_setup_install_missing,
        )

        SetupPermission.NOTIFICATIONS -> PermissionTexts(
            title = R.string.simple_setup_notifications_title,
            why = R.string.simple_setup_notifications_why,
            cue = R.string.simple_setup_dialog_cue,
            action = R.string.simple_setup_allow,
            window = SystemWindow.STACKED_DIALOG,
            yes = R.string.simple_setup_allow,
            no = R.string.simple_setup_dont_allow,
            name = R.string.simple_setup_notifications_name,
            summary = R.string.simple_setup_notifications_summary,
            missing = R.string.simple_setup_notifications_missing,
        )
    }

/** The maker's name for «телефон Xiaomi»: only the autostart texts take it. */
internal val vendor: String get() = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }

/** A text of a permission, with the maker (1) and this app as the launcher names it (2) where the text has them. */
@Composable
internal fun permissionText(@StringRes text: Int): String = stringResource(text, vendor, stringResource(R.string.app_name))

@Composable
internal fun SetupPermission.icon(): Painter = when (this) {
    SetupPermission.VPN -> painterResource(R.drawable.simple_ic_key)
    SetupPermission.BACKGROUND -> painterResource(R.drawable.simple_ic_battery)
    SetupPermission.AUTOSTART -> rememberVectorPainter(Icons.Filled.PlayArrow)
    SetupPermission.INSTALL -> painterResource(R.drawable.simple_ic_system_update)
    SetupPermission.NOTIFICATIONS -> rememberVectorPainter(Icons.Filled.Notifications)
}
