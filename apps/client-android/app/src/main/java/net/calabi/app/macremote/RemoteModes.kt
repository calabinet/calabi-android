package net.calabi.app.macremote

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import net.calabi.app.CoreClient
import net.calabi.app.R
import net.calabi.app.rdp.RdpActivity
import net.calabi.app.ui.Glyph
import net.calabi.app.ui.Palette
import net.calabi.app.ui.StatusBadge
import net.calabi.app.ui.Styles

/**
 * Remote login to a Windows computer has two ways in: the office one (RDP) and the high frame rate
 * one (this package's session). They are one entry; the way last chosen is kept per device.
 */
internal object RemoteModes {
    private fun prefs(context: Context) = context.getSharedPreferences("remote-login-modes", Context.MODE_PRIVATE)

    fun remember(context: Context, deviceKey: String, frame: Boolean) =
        prefs(context).edit().putBoolean(deviceKey, frame).apply()

    /** The sign-in screen for a Windows computer. [rdp] and [frame] say which ways it takes. */
    fun windowsIntent(context: Context, overlay: String, deviceKey: String, name: String, rdp: Boolean, frame: Boolean): Intent =
        if (frame && (!rdp || prefs(context).getBoolean(deviceKey, false))) frameIntent(context, overlay, deviceKey, name)
        else officeIntent(context, overlay, deviceKey)

    fun officeIntent(context: Context, overlay: String, deviceKey: String): Intent =
        Intent(context, RdpActivity::class.java).putExtra("overlay", overlay).putExtra("device_key", deviceKey)

    fun frameIntent(context: Context, overlay: String, deviceKey: String, name: String): Intent =
        Intent(context, MacRemoteActivity::class.java).putExtra("overlay", overlay)
            .putExtra("device_key", deviceKey).putExtra("device_name", name).putExtra("windows", true)
}

/** Which computer a sign-in screen is for: first on every one of them, whichever way in is chosen. */
@Composable
internal fun RemoteDeviceHeader(name: String, overlay: String, windows: Boolean, needsMesh: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = RoundedCornerShape(14.dp), color = Palette.accentSoft) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Glyph(if (windows) R.drawable.ic_monitor else R.drawable.ic_laptop, Palette.accent, 24.dp)
            }
        }
        Column(Modifier.weight(1f)) {
            Text(name, style = Styles.section)
            Text(overlay, style = Styles.mono)
        }
        if (needsMesh) StatusBadge(stringResource(R.string.remote_mesh_disconnected), modifier = Modifier.widthIn(max = 128.dp))
    }
}

/** The choice of the way in, under the computer on a Windows sign-in screen; nothing when the computer takes one way only. */
@Composable
internal fun RemoteModeSwitch(overlay: String, frame: Boolean, enabled: Boolean) {
    val context = LocalContext.current
    var other by remember(overlay, frame) { mutableStateOf<Pair<String, String>?>(null) }
    LaunchedEffect(overlay, frame) {
        val path = if (frame) "/v1/remote/rdp/targets" else "/v1/remote/win-native/targets"
        val items = CoreClient.call("GET", path).json().optJSONArray("items") ?: return@LaunchedEffect
        other = (0 until items.length()).map { items.getJSONObject(it) }
            .firstOrNull { it.optString("overlay") == overlay && (it.optBoolean("available") || (frame && it.optString("reason") == "certificate_unavailable")) }
            ?.let { it.optString("device_key") to it.optString("name") }
    }
    val (deviceKey, name) = other ?: return
    fun switch() {
        RemoteModes.remember(context, deviceKey, !frame)
        context.startActivity(
            if (frame) RemoteModes.officeIntent(context, overlay, deviceKey)
            else RemoteModes.frameIntent(context, overlay, deviceKey, name),
        )
        (context as? Activity)?.finish()
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(false to R.string.win_remote_mode_office, true to R.string.win_remote_mode_frame).forEach { (value, label) ->
                FilterChip(
                    selected = frame == value,
                    enabled = enabled,
                    onClick = { if (frame != value) switch() },
                    label = { Text(stringResource(label)) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        Text(stringResource(if (frame) R.string.win_remote_mode_frame_note else R.string.win_remote_mode_office_note), style = Styles.hint)
    }
}

/** The options of a sign-in screen, as one tight group; both ways in use it so that switching moves nothing. */
@Composable
internal fun RemoteOptions(content: @Composable ColumnScope.() -> Unit) {
    // Otherwise the button beside an option makes its row taller than the rest.
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides OPTION_HEIGHT) {
        Column(content = content)
    }
}

/** One option: its words can be tapped as well as its box. */
@Composable
internal fun RemoteOption(
    label: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
    trailing: @Composable () -> Unit = {},
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).heightIn(min = OPTION_HEIGHT)
                .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = onChange),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = checked, enabled = enabled, onCheckedChange = null, modifier = Modifier.padding(horizontal = 12.dp))
            Text(label)
        }
        trailing()
    }
}

private val OPTION_HEIGHT = 40.dp
