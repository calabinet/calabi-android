package net.calabi.app.ui

import android.net.Uri
import android.os.CancellationSignal
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.calabi.app.CalabiApp
import net.calabi.app.CoreClient
import net.calabi.app.R
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private fun JSONObject.objects(key: String): List<JSONObject> = optJSONArray(key)?.let { a ->
    (0 until a.length()).mapNotNull { a.optJSONObject(it) }
}.orEmpty()

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FileTransfersScreen(initialPeer: String?, shared: List<Uri>, onShareTaken: () -> Unit, onSendOpened: () -> Unit, devices: List<Device>, reviewIncoming: Boolean, onReviewOpened: () -> Unit, onSendPageChanged: (Boolean) -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf(JSONObject()) }
    var snapshotLoaded by remember { mutableStateOf(false) }
    var peer by rememberSaveable { mutableStateOf(initialPeer.orEmpty()) }
    var selected by rememberSaveable { mutableStateOf(setOf<String>()) }
    var busy by remember { mutableStateOf(false) }
    var actionBusy by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val sendScroll = rememberScrollState()
    var message by rememberSaveable { mutableStateOf("") }
    val receivedFiles = remember { ReceivedFiles.cache }
    var preparingDocument by remember { mutableStateOf<String?>(null) }
    var savingReceivedId by rememberSaveable { mutableStateOf<String?>(null) }
    val saveReceived = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val receivedId = savingReceivedId
        savingReceivedId = null
        val uri = result.data?.data
        if (result.resultCode == android.app.Activity.RESULT_OK && receivedId != null && uri != null) {
            busy = true
            scope.launch {
                try {
                    receivedFiles.saveAs(receivedId, uri)
                    message = context.getString(R.string.filetest_saved)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { message = context.getString(R.string.files_open_unavailable) }
                finally { busy = false }
            }
        }
    }
    var removing by remember { mutableStateOf<JSONObject?>(null) }
    var identityOperation by remember { mutableStateOf<String?>(null) }
    var sendPage by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(sendPage) { onSendPageChanged(sendPage) }
    DisposableEffect(Unit) { onDispose { onSendPageChanged(false) } }

    var choosingPeer by rememberSaveable { mutableStateOf(false) }
    val closeSend = { if (choosingPeer && peer.isNotBlank()) choosingPeer = false else sendPage = false }
    BackHandler(enabled = sendPage && removing == null, onBack = closeSend)

    var search by rememberSaveable { mutableStateOf("") }
    var direction by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(reviewIncoming) {
        if (reviewIncoming) {
            search = ""
            direction = 1
            sendPage = false
            onReviewOpened()
        }
    }
    LaunchedEffect(initialPeer) {
        if (initialPeer != null) {
            peer = initialPeer
            choosingPeer = initialPeer.isBlank()
            sendPage = true
            onSendOpened()
        }
    }
    val preparingCancelled = remember { AtomicBoolean(false) }
    val preparationSignal = remember { AtomicReference<CancellationSignal?>(null) }
    val failed = stringResource(R.string.filetest_failed)
    suspend fun refresh() {
        val result = CoreClient.call("GET", "/v1/files")
        snapshot = result.json().apply { if (!result.ok) put("error", result.error(failed)) }
        snapshotLoaded = true
    }
    suspend fun action(body: JSONObject): Boolean {
        if (actionBusy) return false
        actionBusy = true
        try {
            val result = CoreClient.call("POST", "/v1/files/action", body)
            message = if (result.ok) "" else fileErrorText(context, result.error(failed))
            if (result.ok && body.optString("action") == "forget_source") selected = selected - body.optString("id")
            if (result.ok && body.optString("action") == "forget_receive") {
                receivedFiles.forget(body.optString("id"))
            }
            refresh()
            return result.ok
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { message = failed; return false }
        finally { actionBusy = false }
    }
    fun runAction(name: String, id: String) { scope.launch { action(JSONObject().put("action", name).put("id", id)) } }
    suspend fun stage(uris: List<Uri>) {
        if (uris.isEmpty() || busy) return
        busy = true
        preparingCancelled.set(false)
        val signal = CancellationSignal()
        preparationSignal.set(signal)
        try {
            require(uris.size <= 32)
            val ids = withContext(Dispatchers.IO) {
                uris.map { uri ->
                    check(!preparingCancelled.get()) { context.getString(R.string.files_cancelled) }
                    require(uri.scheme == "content")
                    var name = "document"
                    var size = -1L
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null, signal)?.use { c ->
                        if (c.moveToFirst()) {
                            val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val s = c.getColumnIndex(OpenableColumns.SIZE)
                            if (n >= 0) name = c.getString(n) ?: name
                            if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                        }
                    }
                    check(!preparingCancelled.get()) { context.getString(R.string.files_cancelled) }
                    val fd = context.contentResolver.openFileDescriptor(uri, "r", signal) ?: error(failed)
                    fd.use { CalabiApp.instance.core.stageFile(it.detachFd(), name, size) }
                }
            }
            selected = selected + ids.toSet()
            message = ""
        } catch (e: Exception) { message = fileErrorText(context, e.message ?: failed) }
        finally { preparationSignal.compareAndSet(signal, null); busy = false; refresh() }
    }
    LaunchedEffect(Unit) { while (true) { refresh(); delay(1000) } }
    LaunchedEffect(shared, snapshot.optBoolean("available")) {
        if (shared.isNotEmpty() && snapshot.optBoolean("available")) { sendPage = true; stage(shared); onShareTaken() }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> scope.launch { stage(uris) } }
    val available = snapshot.optBoolean("available")
    val identityNeedsRepair = snapshot.optJSONObject("identity")?.optBoolean("needs_repair") == true
    val reconnectNotice = isFileReconnectState(available, snapshot.optString("error"),
        listOf("received", "jobs", "sources").any { (snapshot.optJSONArray(it)?.length() ?: 0) > 0 })
    val peers = snapshot.objects("peers").sortedWith(compareBy({ it.optString("name") }, { it.optString("ip") }))
    val staged = snapshot.objects("sources").sortedWith(compareByDescending<JSONObject> { it.optLong("created_unix_ms") }.thenBy { it.optString("id") })
    val received = snapshot.objects("received").sortedWith(compareByDescending<JSONObject> { it.optJSONObject("transfer")?.optLong("created_unix_ms") ?: 0L }.then(compareBy(
        { it.optString("device_key") }, { it.optJSONObject("transfer")?.optString("batch").orEmpty() },
        { it.optJSONObject("transfer")?.optString("name").orEmpty() }, { it.optJSONObject("transfer")?.optString("id").orEmpty() },
    )))
    val jobs = snapshot.objects("jobs").sortedWith(compareByDescending<JSONObject> { it.optLong("created_unix_ms") }.thenBy { it.optString("id") })
    val incomingGroups = received.groupBy { it.optString("device_key") + "/" + it.optJSONObject("transfer")?.optString("batch") }
    fun deviceName(ip: String) = peers.firstOrNull { it.optString("ip") == ip }?.optString("name")?.takeIf { it.isNotBlank() }
        ?: devices.firstOrNull { it.overlay == ip }?.name?.takeIf { it.isNotBlank() } ?: ip
    fun deviceIcon(ip: String) = devices.firstOrNull { it.overlay == ip }?.os?.let(::osIcon) ?: R.drawable.ic_laptop
    val snapshotError = snapshot.optString("error").let {
        if (reconnectNotice) stringResource(R.string.files_reconnect) else fileErrorText(context, it)
    }
    fun fileMatches(file: JSONObject, ip: String): Boolean = matchesListSearch(search, file.optString("name"), ip, deviceName(ip))
    val visibleGroups = if (direction == 2) emptyMap() else incomingGroups.filterValues { group -> group.any { fileMatches(it.optJSONObject("transfer") ?: JSONObject(), it.optString("ip")) } }
    val visibleJobs = if (direction == 1) emptyList() else jobs.filter { job ->
        fileMatches(job.optJSONObject("progress")?.optJSONObject("transfer") ?: JSONObject(), job.optString("peer_ip")) ||
            staged.any { source -> job.optJSONArray("sources")?.let { ids -> (0 until ids.length()).any { ids.optString(it) == source.optString("id") } } == true && fileMatches(source, job.optString("peer_ip")) }
    }

    if (!sendPage) FixedPage(stringResource(R.string.files_center)) {
        LazyColumn(
            Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 20.dp),
        ) {
            item("actions") {
                val receiving = snapshot.optBoolean("receiving_requested", snapshot.optBoolean("receiving"))
                val largeText = LocalConfiguration.current.fontScale >= 1.3f
                val sendButton: @Composable (Modifier) -> Unit = { modifier ->
                    Button(modifier = modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(12.dp), enabled = available && !busy && !actionBusy,
                        onClick = { choosingPeer = peer.isBlank(); sendPage = true }) {
                        Glyph(R.drawable.ic_share, androidx.compose.ui.graphics.Color.White, 18.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.files_new_send))
                    }
                }
                val receiveSwitch: @Composable () -> Unit = {
                    Switch(checked = receiving, enabled = (available || receiving) && !busy && !actionBusy,
                        modifier = Modifier.semantics { contentDescription = context.getString(R.string.files_receiving) },
                        colors = calabiSwitchColors(), onCheckedChange = { enabled ->
                            scope.launch { action(JSONObject().put("action", "receiving").put("enabled", enabled)) }
                        })
                }
                BoxWithConstraints(Modifier.padding(bottom = 14.dp).fillMaxWidth().background(Palette.surface, RoundedCornerShape(22.dp)).padding(12.dp)) {
                    if (largeText || maxWidth < 280.dp) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            sendButton(Modifier.fillMaxWidth())
                            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(stringResource(R.string.files_receiving), style = Styles.row, modifier = Modifier.weight(1f))
                                receiveSwitch()
                            }
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            sendButton(Modifier.weight(1f))
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(stringResource(R.string.files_incoming), style = Styles.row)
                                receiveSwitch()
                            }
                        }
                    }
                }
            }
            if (message.isNotBlank() || (snapshotLoaded && !available && !reconnectNotice) || (snapshot.optString("error").isNotBlank() && !reconnectNotice)) {
                item("error") {
                    if (identityNeedsRepair) InlineNotice(stringResource(R.string.files_identity_unavailable), tone = NoticeTone.Error,
                        actionIcon = R.drawable.ic_refresh, actionLabel = stringResource(R.string.files_identity_reset),
                        onAction = { identityOperation = "reset" }, modifier = Modifier.padding(bottom = 12.dp))
                    else InlineNotice(message.ifBlank { snapshotError.ifBlank { context.getString(R.string.files_unavailable) } }, tone = NoticeTone.Error, modifier = Modifier.padding(bottom = 12.dp))
                }
            }
            item("tabs") {
                Column(Modifier.fillMaxWidth().background(Palette.surface, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)).padding(start = 12.dp, end = 12.dp, top = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ListSearchInput(search, { search = it }, stringResource(R.string.list_search_files))
                    ListFilterTabs(listOf(stringResource(R.string.files_all_directions), stringResource(R.string.files_incoming), stringResource(R.string.files_outgoing)), direction) { direction = it }
                }
            }
            if (visibleGroups.isEmpty() && visibleJobs.isEmpty()) item("empty") {
                Column(Modifier.fillMaxWidth().background(Palette.surface).padding(horizontal = 16.dp, vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Glyph(R.drawable.ic_transfer, Palette.muted, 28.dp)
                    Text(stringResource(if (search.isNotBlank()) R.string.list_search_no_matches else R.string.files_empty_records), style = Styles.hint)
                }
            }
            visibleGroups.forEach { (batchKey, group) ->
                item("receive/$batchKey") {
                    val waiting = group.mapNotNull { it.optJSONObject("transfer") }.filter { it.optString("state") == "waiting" }
                    Column(Modifier.fillMaxWidth().background(Palette.surface)) {
                        RowDivider()
                        TransferHeading(false, stringResource(R.string.files_from, deviceName(group.first().optString("ip"))))
                        group.forEach { row -> row.optJSONObject("transfer")?.let { transfer ->
                            val state = transfer.optString("state")
                            val id = transfer.optString("id")
                            RowDivider()
                            TransferRecord(transfer, state, transfer.optString("error"), opening = preparingDocument == id) {
                                if (state == "completed") {
                                    fun openDocument(share: Boolean) {
                                        if (busy || actionBusy) return
                                        busy = true; preparingDocument = id; message = ""
                                        scope.launch {
                                            try {
                                                val result = receivedFiles.launch(context, id, share)
                                                val feedback = if (result == R.string.files_open_no_app) {
                                                    receivedFiles.openInDownloads(context, id) { document ->
                                                        savingReceivedId = id
                                                        try { saveReceived.launch(receivedSaveIntent(document)) }
                                                        catch (e: Exception) { savingReceivedId = null; throw e }
                                                    }
                                                } else result
                                                message = feedback?.let(context::getString).orEmpty()
                                            }
                                            finally { busy = false; preparingDocument = null }
                                        }
                                    }
                                    TextButton(enabled = !busy && !actionBusy, onClick = { openDocument(false) }) { Text(stringResource(R.string.action_open)) }
                                    TextButton(enabled = !busy && !actionBusy, onClick = { openDocument(true) }) { Text(stringResource(R.string.action_share)) }
                                }
                                if (state in listOf("receiving", "accepted", "waiting_sender")) {
                                    TextButton(enabled = !busy && transfer.optBoolean("pause_supported"), onClick = { runAction("pause_receive", id) }) { Text(stringResource(R.string.files_pause)) }
                                }
                                if (state == "paused") TextButton(enabled = !busy && available, onClick = { runAction("resume_receive", id) }) { Text(stringResource(R.string.files_resume)) }
                                if (state in listOf("receiving", "accepted", "waiting_sender", "paused")) TextButton(enabled = !busy && !actionBusy, onClick = { runAction("cancel_receive", id) }) { Text(stringResource(R.string.filetest_stop)) }
                                if (state in terminalFileStates) TextButton(enabled = !busy && !actionBusy, onClick = { removing = JSONObject().put("action", "forget_receive").put("id", id) }) { Text(stringResource(R.string.files_remove)) }
                            }
                        } }
                        if (waiting.isNotEmpty()) {
                            val completeOffer = group.size >= waiting.first().optInt("batch_count", 1)
                            if (!completeOffer) Text(stringResource(R.string.files_offer_loading), style = Styles.hint, modifier = Modifier.padding(horizontal = 16.dp))
                            FlowRow(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = { scope.launch { action(JSONObject().put("action", "decide").put("ids", JSONArray(waiting.map { it.optString("id") })).put("accept", false)) } }) { Text(stringResource(R.string.filetest_reject)) }
                                Button(enabled = available && completeOffer, onClick = { scope.launch { action(JSONObject().put("action", "decide").put("ids", JSONArray(waiting.map { it.optString("id") })).put("accept", true)) } }) { Text(pluralStringResource(R.plurals.files_accept_count, waiting.size, waiting.size)) }
                            }
                        }
                    }
                }
            }
            items(visibleJobs, key = { "send/" + it.optString("id") }) { job ->
                val id = job.optString("id")
                val state = job.optString("state")
                val file = job.optJSONObject("progress")?.optJSONObject("transfer") ?: JSONObject()
                Column(Modifier.fillMaxWidth().background(Palette.surface)) {
                    RowDivider()
                    TransferHeading(true, stringResource(R.string.files_to, deviceName(job.optString("peer_ip"))))
                    RowDivider()
                    TransferRecord(file, state, job.optString("error"), job) {
                        if (state == "sending") TextButton(enabled = !busy && !actionBusy, onClick = { runAction("pause", id) }) { Text(stringResource(R.string.files_pause)) }
                        if (state == "paused") TextButton(enabled = available, onClick = { scope.launch { action(JSONObject().put("action", "resume").put("id", id).put("peer", job.optString("peer_ip"))) } }) { Text(stringResource(if (job.optString("error").isNotBlank()) R.string.files_retry else R.string.files_resume)) }
                        if (state == "sending" || state == "paused") TextButton(enabled = !busy && !actionBusy, onClick = { runAction("cancel", id) }) { Text(stringResource(R.string.filetest_stop)) }
                        else TextButton(enabled = !busy && !actionBusy, onClick = { removing = JSONObject().put("action", "forget_job").put("id", id) }) { Text(stringResource(R.string.files_remove)) }
                    }
                }
            }
            item("records-bottom") {
                Spacer(Modifier.fillMaxWidth().height(12.dp).background(Palette.surface, RoundedCornerShape(bottomStart = 22.dp, bottomEnd = 22.dp)))
            }
        }
    }
    if (sendPage) {
        Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PageHeading(stringResource(R.string.files_new_send), onBack = closeSend)
            Column(Modifier.weight(1f).verticalScroll(sendScroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val target = peers.firstOrNull { it.optString("ip") == peer }
            if (!choosingPeer && peer.isNotBlank()) {
                Group {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Glyph(deviceIcon(peer), Palette.muted, 24.dp)
                        Column(Modifier.weight(1f)) {
                            Text(deviceName(peer), style = Styles.rowTitle)
                            Text(peer, style = Styles.mono)
                            if (target?.optBoolean("receiving") != true) PeerReceptionStatus(false)
                        }
                        CircleButton(R.drawable.ic_transfer, stringResource(R.string.files_change_device)) { choosingPeer = true }
                    }
                }
            } else {
                Text(stringResource(R.string.files_device), style = Styles.sectionLabel)
                if (peers.isEmpty()) Text(stringResource(R.string.files_no_devices), style = Styles.hint)
                Group {
                    peers.forEachIndexed { index, p ->
                        if (index > 0) RowDivider()
                        Row(Modifier.fillMaxWidth().clickable(enabled = p.optBoolean("receiving")) { peer = p.optString("ip"); choosingPeer = false }.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Glyph(deviceIcon(p.optString("ip")), Palette.muted, 24.dp)
                            Column(Modifier.weight(1f)) {
                                Text(p.optString("name").ifBlank { p.optString("ip") }, style = Styles.rowTitle)
                                Text(p.optString("ip"), style = Styles.mono)
                                PeerReceptionStatus(p.optBoolean("receiving"))
                            }
                            if (p.optBoolean("receiving")) Glyph(R.drawable.ic_chevron_right, Palette.muted)
                        }
                    }
                }
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(R.string.files_selected), style = Styles.sectionLabel)
                TextButton(enabled = available && !busy && !actionBusy, onClick = { picker.launch(arrayOf("*/*")) }) { Text(stringResource(R.string.files_choose)) }
            }
            val preparing = (busy && preparationSignal.get() != null) || snapshot.optBoolean("preparing")
            if (preparing) {
                LinearProgressIndicator(Modifier.fillMaxWidth(), color = Palette.accent, trackColor = Palette.line)
                Text(stringResource(R.string.files_preparing_hint), style = Styles.hint)
                TextButton(onClick = { preparingCancelled.set(true); preparationSignal.get()?.cancel(); scope.launch { action(JSONObject().put("action", "cancel_preparing")) } }) { Text(stringResource(R.string.filetest_stop)) }
            }
            if (staged.isEmpty() && !preparing) Text(stringResource(R.string.files_empty_selection), style = Styles.hint, modifier = Modifier.padding(vertical = 24.dp))
            Group {
                staged.forEachIndexed { index, file ->
                    val id = file.optString("id")
                    if (index > 0) RowDivider()
                    Row(Modifier.fillMaxWidth().padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = selected.contains(id), enabled = !busy && !actionBusy, onCheckedChange = { selected = if (it) selected + id else selected - id })
                        Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
                            Text(file.optString("name"), style = Styles.row, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(fileBytes(file.optLong("size")), style = Styles.hint)
                        }
                        TextButton(enabled = !busy && !actionBusy, onClick = { removing = JSONObject().put("action", "forget_source").put("id", id) }) { Text(stringResource(R.string.files_remove)) }
                    }
                }
            }
            }
            if (busy || actionBusy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Palette.accent, trackColor = Palette.line)
            if (!available && !reconnectNotice && snapshotError.isNotBlank()) InlineNotice(snapshotError, tone = NoticeTone.Error)
            Text(stringResource(R.string.files_selection_summary, selected.size, fileBytes(staged.filter { it.optString("id") in selected }.sumOf { it.optLong("size") })), style = Styles.hint)
            if (message.isNotBlank()) InlineNotice(message, tone = NoticeTone.Error)
            Button(
                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp), shape = RoundedCornerShape(14.dp), enabled = available && !busy && !actionBusy && selected.isNotEmpty() && peers.any { it.optString("ip") == peer && it.optBoolean("receiving") } && !choosingPeer,
                onClick = { scope.launch {
                    if (busy) return@launch
                    busy = true
                    try {
                        if (action(JSONObject().put("action", "send").put("peer", peer).put("ids", JSONArray(selected.sorted())))) {
                            selected = emptySet(); sendPage = false; search = ""; direction = 2
                        }
                    } finally { busy = false }
                } },
            ) { Text(if (reconnectNotice) stringResource(R.string.files_send_unavailable, pluralStringResource(R.plurals.files_send, selected.size, selected.size), stringResource(R.string.state_stopped)) else pluralStringResource(R.plurals.files_send, selected.size, selected.size)) }
            Spacer(Modifier.height(12.dp))
        }
    }
    removing?.let { body -> AlertDialog(onDismissRequest = { removing = null }, title = { Text(stringResource(R.string.files_remove)) }, text = { Text(stringResource(R.string.files_remove_confirm)) }, confirmButton = { TextButton(enabled = !busy && !actionBusy, onClick = { removing = null; scope.launch { action(body) } }) { Text(stringResource(R.string.files_remove)) } }, dismissButton = { TextButton(enabled = !busy && !actionBusy, onClick = { removing = null }) { Text(stringResource(R.string.settings_cancel)) } }) }
    identityOperation?.let { operation -> AlertDialog(onDismissRequest = { identityOperation = null }, title = { Text(stringResource(R.string.files_identity_reset)) }, text = { Text(stringResource(R.string.files_identity_confirm)) }, confirmButton = { TextButton(onClick = { identityOperation = null; scope.launch { busy = true; try { action(JSONObject().put("action", "identity_$operation").put("confirmed", true)) } finally { busy = false } } }) { Text(stringResource(R.string.files_identity_reset)) } }, dismissButton = { TextButton(onClick = { identityOperation = null }) { Text(stringResource(R.string.settings_cancel)) } }) }
}

private fun fileBytes(n: Long): String = when { n >= 1L shl 30 -> "%.2f GiB".format(n.toDouble() / (1L shl 30)); n >= 1L shl 20 -> "%.1f MiB".format(n.toDouble() / (1L shl 20)); n >= 1024 -> "%.1f KiB".format(n / 1024.0); else -> "$n B" }
internal fun formatTransferTime(unixMs: Long, nowMs: Long = System.currentTimeMillis(), zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
    if (unixMs <= 0L) return ""
    val nowCal = java.util.Calendar.getInstance(zone).apply { timeInMillis = nowMs }
    val cal = java.util.Calendar.getInstance(zone).apply { timeInMillis = unixMs }
    val pattern = if (cal.get(java.util.Calendar.YEAR) == nowCal.get(java.util.Calendar.YEAR)) "MM-dd HH:mm" else "yyyy-MM-dd HH:mm"
    return java.text.SimpleDateFormat(pattern, java.util.Locale.US).apply { timeZone = zone }.format(cal.time)
}
@Composable
private fun PeerReceptionStatus(receiving: Boolean) {
    if (receiving) {
        Text(stringResource(R.string.files_peer_ready), style = Styles.hint)
    } else {
        Text(stringResource(R.string.files_peer_disabled), color = Palette.muted,
            style = Styles.hint.copy(fontWeight = FontWeight.Medium),
            modifier = Modifier.padding(top = 4.dp).background(Palette.sunken, RoundedCornerShape(6.dp))
                .padding(horizontal = 7.dp, vertical = 3.dp))
    }
}

@Composable private fun fileState(state: String): String = stringResource(when (state) { "waiting" -> R.string.files_waiting; "verifying", "committing" -> R.string.files_verifying; "accepted" -> R.string.files_accepted_waiting; "hashing" -> R.string.files_hashing; "connecting" -> R.string.files_connecting; "receiving", "sending" -> R.string.files_transferring; "completed" -> R.string.files_completed; "paused" -> R.string.files_paused; "receiver_paused" -> R.string.files_receiver_paused; "waiting_sender" -> R.string.files_waiting_sender; "interrupted" -> R.string.files_interrupted; "receiver_cancelled" -> R.string.files_receiver_cancelled; "receiver_rejected" -> R.string.files_receiver_rejected; "receiver_failed" -> R.string.files_receiver_failed; "sender_cancelled" -> R.string.files_sender_cancelled; "cancel_pending" -> R.string.files_cancel_pending; "cancelled" -> R.string.files_cancelled; "failed" -> R.string.files_failed; else -> R.string.files_preparing })

private val terminalFileStates = setOf("completed", "cancelled", "failed")

@Composable
private fun TransferHeading(outgoing: Boolean, peer: String) {
    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(if (outgoing) R.string.files_outgoing else R.string.files_incoming),
            style = Styles.rowTitle, color = if (outgoing) Palette.accent else Palette.ink,
            modifier = Modifier.background(Palette.sunken, RoundedCornerShape(6.dp)).padding(horizontal = 10.dp, vertical = 6.dp))
        Text(peer, style = Styles.hint, modifier = Modifier.weight(1f))
    }
}
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TransferRecord(file: JSONObject, state: String, error: String, metrics: JSONObject = file, opening: Boolean = false, actions: @Composable FlowRowScope.() -> Unit) {
    val phase = file.optString("state")
    val preparation = if (state == "sending") metrics.optJSONObject("progress")?.optJSONObject("preparation") else null
    val displayState = when {
        state == "cancelled" && metrics.optString("stop_reason").isNotBlank() -> metrics.optString("stop_reason")
        metrics.optBoolean("cancel_pending") -> "cancel_pending"
        state == "paused" && error.isNotBlank() -> "interrupted"
        preparation?.optString("phase") in setOf("hashing", "connecting") -> preparation!!.optString("phase")
        state == "sending" && phase == "paused" -> "receiver_paused"
        state == "sending" && phase in setOf("preparing", "waiting", "verifying", "committing") -> phase
        else -> state
    }
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).background(Palette.sunken, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) { Glyph(R.drawable.ic_file, Palette.muted) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(file.optString("name").ifBlank { stringResource(R.string.files_preparing) }, style = Styles.rowTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val ts = file.optLong("completed_unix_ms").takeIf { it > 0L }
                    ?: file.optLong("created_unix_ms").takeIf { it > 0L }
                    ?: metrics.optLong("created_unix_ms")
                val formattedTime = formatTransferTime(ts)
                Text(if (formattedTime.isNotEmpty()) "${fileState(displayState)} · $formattedTime" else fileState(displayState), style = Styles.hint)
            }
        }
        if (opening) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Palette.accent, trackColor = Palette.line)
            Text(stringResource(R.string.files_preparing), style = Styles.hint)
        }
        val size = file.optLong("size")
        val offset = file.optLong("offset")
        if (displayState in setOf("preparing", "verifying", "committing", "hashing", "connecting")) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Palette.accent, trackColor = Palette.line)
        } else if (state !in terminalFileStates && displayState != "waiting") {
            LinearProgressIndicator(progress = { if (size > 0) (offset.toDouble() / size).toFloat().coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth(), color = Palette.accent, trackColor = Palette.line)
        }
        Text("${fileBytes(offset)} / ${fileBytes(size)}", style = Styles.mono)
        val rate = metrics.optLong("rate_bps", file.optLong("rate_bps"))
        if (rate > 0 && displayState in setOf("sending", "receiving", "accepted")) Text(stringResource(R.string.files_rate_eta, fileBytes(rate), metrics.optLong("remaining_seconds", file.optLong("remaining_seconds"))), style = Styles.hint)
        if (error.isNotBlank() && state != "cancelled" && !metrics.optBoolean("cancel_pending")) InlineNotice(fileErrorText(LocalContext.current, error), tone = NoticeTone.Error)
        if (metrics === file && state in setOf("receiving", "accepted", "waiting_sender") && !file.optBoolean("pause_supported")) InlineNotice(stringResource(R.string.files_update_sender), tone = NoticeTone.Warning)
        if (metrics.optBoolean("cancel_pending") && metrics.optString("stop_reason").isNotBlank()) InlineNotice(stringResource(R.string.files_cancel_pending))
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalArrangement = Arrangement.spacedBy(4.dp), content = actions)
    }
}
