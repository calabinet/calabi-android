package net.calabi.app.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.calabi.app.BuildConfig
import net.calabi.app.CoreClient
import net.calabi.app.R
import net.calabi.app.rdp.*
import org.json.JSONObject
import java.time.Instant

/** History is useful while disconnected, but opening a device requires current core authority. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RemoteScreen(model: AppModel) {
    val context = LocalContext.current
    val store = remember { RdpRecentStore(context) }
    var records by remember { mutableStateOf(emptyList<RdpRecent>()) }
    var rdpTargets by remember { mutableStateOf(emptyList<JSONObject>()) }
    var macTargets by remember { mutableStateOf(emptyList<JSONObject>()) }
    var winTargets by remember { mutableStateOf(emptyList<JSONObject>()) }
    var identity by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var storageFailed by remember { mutableStateOf(false) }
    var serviceFailed by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<RdpRecent?>(null) }
    var removing by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val gridState = rememberLazyGridState()
    LaunchedEffect(model.mode, model.server, model.activeOrgId, model.email, revision) {
        loading = true; records = emptyList(); rdpTargets = emptyList(); macTargets = emptyList(); winTargets = emptyList(); identity = null
        while (true) {
            val state = CoreClient.call("GET", "/v1/state")
            val current = if (state.ok) RdpCredentialStore.scope(state.json(), BuildConfig.BFF_URL) else null
            if (identity != current) { pending = null; records = emptyList(); rdpTargets = emptyList(); macTargets = emptyList(); winTargets = emptyList() }
            identity = current
            val loaded = withContext(Dispatchers.IO) { runCatching { if (current != null) store.load(current) else emptyList() } }
            records = loaded.getOrDefault(emptyList())
            val connected = current != null && state.json().optBoolean("connected")
            val rdpResp = if (connected) CoreClient.call("GET", "/v1/remote/rdp/targets") else null
            val macResp = if (connected) CoreClient.call("GET", "/v1/remote/mac/targets") else null
            val winItems = if (connected) CoreClient.call("GET", "/v1/remote/win-native/targets").json().optJSONArray("items") else null
            winTargets = if (winItems != null) (0 until winItems.length()).map { winItems.getJSONObject(it) } else emptyList()
            val rdpItems = rdpResp?.json()?.optJSONArray("items")
            val macItems = macResp?.json()?.optJSONArray("items")
            rdpTargets = if (rdpResp?.ok == true && rdpItems != null) (0 until rdpItems.length()).map { rdpItems.getJSONObject(it) } else emptyList()
            macTargets = if (macResp?.ok == true && macItems != null) (0 until macItems.length()).map { macItems.getJSONObject(it) } else emptyList()
            storageFailed = loaded.isFailure
            serviceFailed = !state.ok || rdpResp?.ok == false || (rdpResp?.ok == true && rdpItems == null)
            loading = false
            delay(2000)
        }
    }
    val problem = when {
        storageFailed -> R.string.remote_recent_failed
        serviceFailed -> R.string.remote_service_failed
        else -> null
    }
    FixedPage(stringResource(R.string.remote_tab)) {
        LazyVerticalGrid(columns = GridCells.Fixed(if (LocalDensity.current.fontScale >= 1.3f) 1 else 2),
            modifier = Modifier.fillMaxSize(), state = gridState, contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) { SectionLabel(stringResource(R.string.remote_recent)) }
            if (problem != null) item(span = { GridItemSpan(maxLineSpan) }) {
                InlineNotice(stringResource(problem), tone = NoticeTone.Error, actionIcon = R.drawable.ic_refresh,
                    actionLabel = stringResource(R.string.rdp_retry), onAction = { revision++ })
            }
            if (loading) item(span = { GridItemSpan(maxLineSpan) }) { Loading() }
            else if (records.isEmpty() && problem == null) item(span = { GridItemSpan(maxLineSpan) }) {
                Group { Column(Modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Glyph(R.drawable.ic_monitor, Palette.muted, 28.dp)
                    Text(stringResource(R.string.remote_recent_empty), style = Styles.hint)
                } }
            }
            items(records, key = { "${it.kind}/${it.deviceKey}/${it.port}" }) { record ->
                val isMac = record.kind == "mac"
                val isFrame = record.kind == "win"
                val target = (if (isMac) macTargets else if (isFrame) winTargets else rdpTargets).find { it.optString("device_key") == record.deviceKey }
                // Missing RDP identity can mean Windows Remote Desktop is off.
                // Only opening the Office login page should make the live query.
                val canCheck = !isMac && !isFrame && target?.optString("reason") == "certificate_unavailable"
                val available = model.connected && (target?.optBoolean("available") == true || canCheck) && identity != null
                val name = target?.optString("name")?.ifBlank { null } ?: record.name
                val overlay = target?.optString("overlay")?.ifBlank { null } ?: record.overlay
                val open = {
                    if (isMac) {
                        context.startActivity(
                            Intent(context, net.calabi.app.macremote.MacRemoteActivity::class.java)
                                .putExtra("overlay", overlay)
                                .putExtra("device_key", record.deviceKey)
                                .putExtra("device_name", name)
                                .putExtra("credential_scope", identity),
                        )
                    } else if (isFrame) {
                        context.startActivity(net.calabi.app.macremote.RemoteModes.frameIntent(context, overlay, record.deviceKey, name)
                            .putExtra("credential_scope", identity))
                    } else {
                        context.startActivity(
                            Intent(context, RdpActivity::class.java).putExtra("overlay", overlay)
                                .putExtra("device_key", record.deviceKey).putExtra("credential_scope", identity).putExtra("port", record.port),
                        )
                    }
                }
                Group {
                    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Palette.ink)
                        .clickable(enabled = available, role = Role.Button, onClick = open), contentAlignment = Alignment.Center) {
                        RemotePreview(store, identity, record, name)
                        if (!available) Box(Modifier.matchParentSize().background(Palette.ink.copy(alpha = 0.22f)))
                        Row(Modifier.align(Alignment.BottomStart).padding(8.dp)
                            .background(if (available) Palette.accentSoft else Palette.surface.copy(alpha = 0.94f), androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Dot(if (available) Palette.accent else Palette.muted, 5.dp)
                            Text(stringResource(if (available) R.string.remote_recent_available else R.string.remote_recent_unavailable),
                                color = if (available) Palette.accent else Palette.muted,
                                style = Styles.hint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Box(Modifier.align(Alignment.TopEnd).size(48.dp), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(28.dp).background(Palette.surface, CircleShape))
                            CircleButton(R.drawable.ic_close, stringResource(R.string.remote_recent_remove)) { pending = record }
                        }
                    }
                    Column(Modifier.fillMaxWidth().clickable(enabled = available, role = Role.Button, onClick = open).padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(name, style = Styles.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(overlay, style = Styles.mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (!isMac && !isFrame) Text(stringResource(R.string.rdp_port) + " " + record.port, style = Styles.hint, maxLines = 1)
                            }
                            Text(formatRecent(context, Instant.ofEpochMilli(record.usedAt)), style = Styles.hint)
                            if (model.connected && !available) Text(stringResource(RdpErrors.reason(target?.optString("reason").orEmpty())), style = Styles.hint)
                    }
                }
            }
        }
    }
    val operationScope = rememberCoroutineScope()
    pending?.let { record ->
        AlertDialog(onDismissRequest = { if (!removing) pending = null },
            title = { Text(stringResource(R.string.remote_recent_remove)) },
            text = { Text(stringResource(R.string.remote_recent_remove_hint)) },
            confirmButton = { TextButton(enabled = !removing, onClick = {
                val scope = identity ?: return@TextButton
                removing = true
                operationScope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { store.remove(scope, record) } }
                    removing = false
                    if (result.isSuccess) { pending = null; records = records.filterNot { it.deviceKey == record.deviceKey && it.port == record.port && it.kind == record.kind } }
                    else storageFailed = true
                }
            }) { Text(stringResource(R.string.files_remove)) } },
            dismissButton = { TextButton(enabled = !removing, onClick = { pending = null }) { Text(stringResource(R.string.settings_cancel)) } })
    }
}


@Composable
private fun RemotePreview(store: RdpRecentStore, identity: String?, record: RdpRecent, name: String) {
    var image by remember(identity, record) { mutableStateOf<Bitmap?>(null) }
    // A session saves newer pictures without changing its record: read again when the file does.
    LaunchedEffect(identity, record) {
        var read = -1L
        while (true) {
            val scope = identity ?: break
            val saved = withContext(Dispatchers.IO) { runCatching { store.previewFile(scope, record).lastModified() }.getOrDefault(0L) }
            if (saved != read) {
                read = saved
                image = withContext(Dispatchers.IO) { runCatching { store.loadPreview(scope, record) }.getOrNull() }
            }
            delay(2000)
        }
    }
    val preview = image
    if (preview != null) Image(preview.asImageBitmap(), contentDescription = stringResource(R.string.remote_recent_preview, name),
        modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    else Column(Modifier.fillMaxSize().background(Palette.sunken), verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally) {
        Glyph(if (record.kind == "mac") R.drawable.ic_laptop else R.drawable.ic_monitor, Palette.muted, 36.dp)
        Spacer(Modifier.height(10.dp))
        Text(stringResource(R.string.remote_recent_no_preview), style = Styles.hint)
    }
}
