package net.calabi.app.rdp

import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.calabi.app.CalabiApp
import net.calabi.app.R
import net.calabi.app.CoreClient
import org.json.JSONObject

private data class ClipboardDocument(val offer: String, val index: Int, val name: String)

@Composable
internal fun RdpFileCopy(session: RdpSession, visible: Boolean, chooseMime: String? = null,
    onChooseLaunched: () -> Unit = {}, dismiss: () -> Unit) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val core = CalabiApp.instance.core
    val scope = rememberCoroutineScope()
    val interactive by session.interactive.collectAsState()
    var files by remember(session) { mutableStateOf(emptyList<ClipboardDocument>()) }
    var ready by remember(session) { mutableStateOf(false) }
    var busy by remember(session) { mutableStateOf(false) }
    var message by remember(session) { mutableIntStateOf(0) }
    var destination by remember(session) { mutableStateOf<ClipboardDocument?>(null) }
    var selectedFile by remember(session) { mutableStateOf<android.net.Uri?>(null) }
    var directSend by remember(session) { mutableStateOf(false) }
    var deliveryOffer by remember(session) { mutableStateOf("") }
    var deliveredName by remember(session) { mutableStateOf("") }
    var deliveredBytes by remember(session) { mutableLongStateOf(0) }
    var deliverySize by remember(session) { mutableLongStateOf(0) }
    var cancelPending by remember(session) { mutableStateOf(false) }
    var selectedName by remember(session) { mutableStateOf("") }
    var selectedSize by remember(session) { mutableLongStateOf(0) }
    var preparedBytes by remember(session) { mutableLongStateOf(0) }
    var preparationSize by remember(session) { mutableLongStateOf(0) }
    var progressVisible by remember(session) { mutableStateOf(false) }
    LaunchedEffect(visible) {
        if (visible && chooseMime == null && !busy) directSend = false
    }
    suspend fun deliveryAction(action: String, offer: String = ""): JSONObject {
        val result = CoreClient.call("POST", "/v1/files/action", JSONObject().put("action", action)
            .put("ticket", session.ticket).put("id", offer))
        check(result.ok) { "Remote save unavailable" }
        return result.json()
    }

    // Renew even when the file dialog is closed so Windows can paste an offered file.
    LaunchedEffect(session) {
        while (isActive) {
            val snapshot = if (session.state.value.first == 1) withContext(Dispatchers.IO) {
                runCatching { JSONObject(core.rdpCopyPoll(session.ticket)) }.getOrNull()
            } else null
            ready = snapshot != null
            if (snapshot?.optBoolean("preparing") == true) {
                preparedBytes = snapshot.optLong("prepared_bytes")
                preparationSize = snapshot.optLong("preparation_size")
            }
            val offer = snapshot?.optString("offer").orEmpty()
            val entries = snapshot?.optJSONArray("files")
            files = if (offer.isEmpty() || entries == null) emptyList() else buildList {
                for (index in 0 until entries.length()) {
                    val name = entries.optJSONObject(index)?.optString("name").orEmpty()
                    if (name.isNotEmpty()) add(ClipboardDocument(offer, index, name))
                }
            }
            delay(if (busy && directSend) 400 else if (ready) 2000 else 4000)
        }
    }

    fun offerFile(uri: android.net.Uri) {
        if (!busy && session.interactive.value && session.state.value.first == 1) {
            busy = true
            message = 0
            val deliver = directSend
            deliveryOffer = ""; deliveredName = ""; deliveredBytes = 0; deliverySize = 0; cancelPending = false
            preparedBytes = 0; preparationSize = selectedSize
            if (deliver) progressVisible = true
            scope.launch {
                val sent = withContext(Dispatchers.IO) {
                    runCatching {
                        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                            if (it.moveToFirst()) it.getString(0) else null
                        } ?: error("Missing document name")
                        val file = resolver.openFileDescriptor(uri, "r") ?: error("Cannot open document")
                        file.use { core.rdpCopyOffer(session.ticket, name, it.detachFd()) }
                    }.isSuccess
                }
                try {
                    if (!sent) message = R.string.rdp_file_copy_failed
                    else if (!deliver) message = R.string.rdp_file_copy_offered
                    else {
                        var status = deliveryAction("rdp_copy_deliver")
                        deliveryOffer = status.getString("offer")
                        while (true) {
                            deliveredBytes = status.optLong("bytes")
                            deliverySize = status.optLong("size")
                            when (status.getString("state")) {
                                "completed" -> { deliveredName = status.getString("name"); message = R.string.rdp_send_saved; break }
                                "cancelled" -> { message = R.string.files_cancelled; break }
                                "failed" -> { message = R.string.rdp_file_copy_failed; break }
                                "receiving" -> Unit
                                else -> error("Invalid delivery state")
                            }
                            delay(400)
                            status = deliveryAction("rdp_copy_delivery_status", deliveryOffer)
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) {
                    val final = if (deliveryOffer.isNotEmpty()) runCatching {
                        deliveryAction("rdp_copy_delivery_cancel", deliveryOffer)
                    }.getOrNull() else null
                    if (final?.optString("state") == "completed") {
                        deliveredName = final.optString("name"); message = R.string.rdp_send_saved
                    } else message = R.string.rdp_file_copy_failed
                } finally { busy = false; deliveryOffer = "" }
            }
        }
    }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        selectedName = ""; selectedSize = 0; selectedFile = uri
    }
    LaunchedEffect(selectedFile) {
        val uri = selectedFile ?: return@LaunchedEffect
        val info = withContext(Dispatchers.IO) {
            runCatching { resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) to (if (it.isNull(1)) 0L else it.getLong(1)) else null
            } }.getOrNull()
        }
        selectedName = info?.first.orEmpty(); selectedSize = info?.second ?: 0
    }
    // Picker results can arrive before foreground authorization has completed.
    LaunchedEffect(selectedFile, interactive, visible) {
        val uri = selectedFile
        if (!visible) selectedFile = null
        else if (uri != null && interactive && !directSend) { selectedFile = null; offerFile(uri) }
    }
    LaunchedEffect(chooseMime, visible, ready, interactive, busy) {
        if (visible && chooseMime != null && ready && interactive && !busy) {
            onChooseLaunched()
            directSend = true
            message = 0
            progressVisible = false
            choose.launch(arrayOf(chooseMime))
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val selected = destination
        destination = null
        if (uri != null && selected != null && !busy) {
            busy = true
            message = 0
            scope.launch {
                val saved = withContext(Dispatchers.IO) {
                    val result = runCatching {
                        val file = resolver.openFileDescriptor(uri, "wt") ?: error("Cannot open destination")
                        file.use { core.rdpCopySave(session.ticket, selected.offer, selected.index, it.detachFd()) }
                    }.isSuccess
                    if (!result) runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                    result
                }
                message = if (saved) R.string.rdp_file_copy_saved else R.string.rdp_file_copy_failed
                busy = false
            }
        }
    }

    if (visible) AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(if (directSend) R.string.rdp_send_files else R.string.rdp_file_copy)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(if (!ready) R.string.rdp_file_copy_waiting else if (directSend) R.string.rdp_send_download_hint else R.string.rdp_file_copy_hint))
                OutlinedButton(enabled = ready && interactive && !busy, onClick = { choose.launch(arrayOf("*/*")) }) {
                    Text(stringResource(R.string.rdp_file_copy_choose))
                }
                if (directSend && selectedName.isNotEmpty()) {
                    Text(selectedName, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (selectedSize > 0) Text(android.text.format.Formatter.formatFileSize(context, selectedSize))
                }
                for (file in if (directSend) emptyList() else files) OutlinedButton(enabled = ready && interactive && !busy, onClick = {
                    destination = file
                    save.launch(file.name)
                }) { Text(file.name) }
                if (busy) {
                    Text(stringResource(R.string.rdp_file_copy_busy))
                    if (directSend && deliveryOffer.isNotEmpty()) {
                        LinearProgressIndicator(progress = { if (deliverySize > 0) (deliveredBytes.toFloat() / deliverySize).coerceIn(0f, 1f) else 0f }, modifier = Modifier.fillMaxWidth())
                        Text("${android.text.format.Formatter.formatFileSize(context, deliveredBytes)} / ${android.text.format.Formatter.formatFileSize(context, deliverySize)}")
                        TextButton(enabled = !cancelPending, onClick = {
                            cancelPending = true
                            val offer = deliveryOffer
                            scope.launch { if (runCatching { deliveryAction("rdp_copy_delivery_cancel", offer) }.isFailure) cancelPending = false }
                        }) { Text(stringResource(R.string.settings_cancel)) }
                    }
                } else if (message == R.string.rdp_send_saved) Text(stringResource(message, deliveredName))
                else if (message != 0) Text(stringResource(message))
            }
        },
        confirmButton = {
            if (directSend) TextButton(enabled = selectedFile != null && selectedName.isNotEmpty() && interactive && ready && !busy,
                onClick = { val uri = selectedFile; selectedFile = null; if (uri != null) { offerFile(uri); dismiss() } }) {
                Text(stringResource(R.string.rdp_send))
            } else TextButton(onClick = dismiss) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = { if (directSend) TextButton(onClick = dismiss) { Text(stringResource(R.string.settings_cancel)) } },
    )
    LaunchedEffect(busy, message) {
        if (!busy && message != 0) { delay(5000); progressVisible = false }
    }
    if (progressVisible && directSend) Popup(alignment = Alignment.TopStart,
        properties = PopupProperties(focusable = false, dismissOnBackPress = false, dismissOnClickOutside = false)) {
        Surface(modifier = Modifier.padding(12.dp).widthIn(max = 300.dp), shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
            color = net.calabi.app.ui.Palette.surface, shadowElevation = 8.dp) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(selectedName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (busy) {
                    val preparing = deliveryOffer.isEmpty()
                    val bytes = if (preparing) preparedBytes else deliveredBytes
                    val size = if (preparing) preparationSize else deliverySize
                    Text(stringResource(if (preparing) R.string.rdp_send_preparing else R.string.rdp_file_copy_busy))
                    if (size > 0) {
                        LinearProgressIndicator(progress = { (bytes.toFloat() / size).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        Text("${android.text.format.Formatter.formatFileSize(context, bytes)} / ${android.text.format.Formatter.formatFileSize(context, size)}")
                    } else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Row {
                        if (!preparing) TextButton(enabled = !cancelPending, onClick = {
                            cancelPending = true; val offer = deliveryOffer
                            scope.launch { if (runCatching { deliveryAction("rdp_copy_delivery_cancel", offer) }.isFailure) cancelPending = false }
                        }) { Text(stringResource(R.string.settings_cancel)) }
                        TextButton(onClick = { progressVisible = false }) { Text(stringResource(R.string.rdp_send_hide_progress)) }
                    }
                } else if (message == R.string.rdp_send_saved) Text(stringResource(message, deliveredName))
                else if (message != 0) Text(stringResource(message))
            }
        }
    }
}
