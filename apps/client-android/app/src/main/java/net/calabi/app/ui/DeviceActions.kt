package net.calabi.app.ui

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.launch
import net.calabi.app.BuildConfig
import net.calabi.app.R
import net.calabi.app.rdp.RdpActivity
import org.json.JSONObject

/**
 * Classifies a transport endpoint ("ip:port" or "[ipv6]:port") as private LAN
 * (RFC 1918 / IPv6 ULA) vs public, or null when blank or a hostname. Pure — no DNS.
 */
internal fun isPrivateEndpoint(endpoint: String): Boolean? {
    val raw = endpoint.trim()
    if (raw.isEmpty()) return null
    val host = when {
        raw.startsWith("[") -> {
            val end = raw.indexOf(']')
            if (end <= 1) return null
            raw.substring(1, end)
        }
        raw.count { it == ':' } == 1 -> raw.substringBefore(':')
        else -> raw
    }.substringBefore('%')
    if (host.isEmpty()) return null

    if (':' in host) {
        if (!host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' }) return null
        if (host.startsWith("::")) return false
        val first = host.substringBefore(':').toIntOrNull(16) ?: return null
        return first in 0xfc00..0xfdff
    }

    val parts = host.split('.')
    if (parts.size != 4) return null
    val octets = IntArray(4)
    for (i in 0 until 4) {
        val v = parts[i].toIntOrNull() ?: return null
        if (v !in 0..255) return null
        octets[i] = v
    }
    return octets[0] == 10 ||
        (octets[0] == 172 && octets[1] in 16..31) ||
        (octets[0] == 192 && octets[1] == 168)
}

/** Formats microsecond RTT with 0.1 ms precision below 10 ms so sub-ms LAN paths stay visible. */
internal fun formatRttMicros(micros: Long): String? {
    if (micros <= 0) return null
    return if (micros < 10_000L) {
        String.format(Locale.US, "%.1f ms", micros / 1000.0)
    } else {
        "${micros / 1000L} ms"
    }
}

/** Opened by the whole device row; addresses have their own explicit copy action. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceActionsSheet(device: Device, fileDisabledReason: Int?, onDismiss: () -> Unit, onFiles: () -> Unit) {
    val context = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Palette.ground,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(device.name, style = Styles.section)
            Text(stringResource(if (device.online) R.string.device_online else R.string.device_offline), style = Styles.row)
            Group {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(device.overlay, style = Styles.monoValue)
                    if (device.ownerEmail.isNotBlank()) Text(device.ownerEmail, style = Styles.hint)
                }
                ActionRow(stringResource(R.string.mobile_copy_address), icon = R.drawable.ic_copy,
                    onClick = { copyToClipboard(context, device.overlay) })
            }
            if (device.online && (device.path != null || device.endpoint.isNotBlank())) {
                DevicePathCard(device)
            }
            val windowsKey = device.remoteLoginKey ?: device.remoteWinKey
            if (windowsKey != null) {
                PrimaryButton(stringResource(R.string.remote_login), enabled = device.online, onClick = {
                    onDismiss()
                    context.startActivity(net.calabi.app.macremote.RemoteModes.windowsIntent(context, device.overlay, windowsKey,
                        device.name, rdp = device.remoteLoginKey != null, frame = device.remoteWinKey != null))
                })
            } else if (device.remoteMacKey != null) {
                PrimaryButton(stringResource(R.string.remote_login), enabled = device.online, onClick = {
                    onDismiss()
                    context.startActivity(Intent(context, net.calabi.app.macremote.MacRemoteActivity::class.java)
                        .putExtra("overlay", device.overlay)
                        .putExtra("device_key", device.remoteMacKey)
                        .putExtra("device_name", device.name))
                })
            }
            if (BuildConfig.FILE_TRANSFER_ENABLED) {
                val label = stringResource(R.string.files_new_send)
                OutlinedButton(onClick = onFiles, enabled = fileDisabledReason == null, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(if (fileDisabledReason == null) label else stringResource(R.string.files_send_unavailable, label, stringResource(fileDisabledReason)))
                }
            }
        }
    }
}

@Composable
private fun DevicePathCard(device: Device) {
    val context = LocalContext.current
    val isDirect = device.path == "direct"
    val isRelay = device.path == "relay"
    val scope = if (isDirect) isPrivateEndpoint(device.endpoint) else null
    val rttText = formatRttMicros(if (isDirect) device.rttMicros else device.relayRttMicros)
    val baseLabel = when {
        isDirect -> stringResource(R.string.path_direct)
        isRelay -> stringResource(R.string.path_relay)
        else -> stringResource(R.string.device_online)
    }
    val summary = buildList {
        add(baseLabel)
        when (scope) {
            true -> add(stringResource(R.string.path_scope_lan))
            false -> add(stringResource(R.string.path_scope_public))
            null -> Unit
        }
        if (rttText != null) add(rttText)
    }.joinToString(" · ")

    Group {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(stringResource(R.string.device_path_label), style = Styles.hint)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Dot(if (isRelay) Palette.relayDot else Palette.accent, 7.dp)
                    Text(
                        summary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isRelay) Palette.relayText else Palette.accent,
                    )
                }
            }
            if (device.endpoint.isNotBlank()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { copyToClipboard(context, device.endpoint) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(stringResource(R.string.device_endpoint_label), style = Styles.hint)
                    Spacer(Modifier.width(12.dp))
                    Text(device.endpoint, style = Styles.monoValue.copy(fontSize = 13.sp))
                }
            }
        }
    }
}

/** Shared by Home and Settings so saving, errors and repeat-tap protection agree. */
@Composable
fun SubnetRoutesSwitch(model: AppModel) {
    val failure = stringResource(R.string.settings_save_failed)
    val onMessage = stringResource(R.string.mobile_saved)
    val offMessage = stringResource(R.string.mobile_saved)
    SwitchRow(stringResource(R.string.settings_accept_routes), stringResource(R.string.settings_accept_routes_hint),
        checked = model.acceptRoutes, enabled = !model.actions.busy, onCheckedChange = { next ->
            model.actions.run(failure, if (next) onMessage else offMessage,
                operation = { model.saveSettings(JSONObject().put("accept_routes", next)) })
        })
}
