package net.calabi.app.macremote

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.calabi.app.R
import net.calabi.app.rdp.RdpClipboardImage
import net.calabi.app.ui.Palette
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

internal enum class MacTransferPhase { IDLE, PREPARING, SENDING, DONE, CANCELLED, FAILED }

internal data class MacTransferState(
    val seq: Long = 0L,
    val offerId: String = "",
    val isImage: Boolean = false,
    val phase: MacTransferPhase = MacTransferPhase.IDLE,
    val fileName: String = "",
    val savedName: String = "",
    val doneBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val reason: String = "",
)

/**
 * Manages phone -> Mac image paste (`mode = "paste_image"`) and direct file send
 * (`mode = "download"` into `~/Downloads/Calabi`) over Mac remote control's file frames.
 */
internal class MacFileSender(
    private val sendFrame: (ByteArray) -> Unit,
) : Closeable {
    private interface ChunkSource : Closeable {
        val size: Long
        fun readAt(offset: Long, count: Int, out: ByteArray): Int
    }

    private class MemorySource(private val data: ByteArray) : ChunkSource {
        override val size: Long get() = data.size.toLong()
        override fun readAt(offset: Long, count: Int, out: ByteArray): Int {
            if (offset < 0 || offset > data.size) return -1
            val n = minOf(count, (data.size - offset.toInt()).coerceAtLeast(0))
            if (n > 0) System.arraycopy(data, offset.toInt(), out, 0, n)
            return n
        }

        override fun close() {
            data.fill(0)
        }
    }

    private class FdSource(
        private val pfd: ParcelFileDescriptor,
        private val fis: FileInputStream,
        override val size: Long,
    ) : ChunkSource {
        private val channel = fis.channel
        override fun readAt(offset: Long, count: Int, out: ByteArray): Int {
            val buf = ByteBuffer.wrap(out, 0, count)
            var pos = offset
            var total = 0
            while (total < count) {
                val n = channel.read(buf, pos)
                if (n <= 0) break
                total += n
                pos += n
            }
            return total
        }

        override fun close() {
            runCatching { fis.close() }
            runCatching { pfd.close() }
        }
    }

    private class TempFileSource(
        private val file: File,
        private val raf: RandomAccessFile,
        override val size: Long,
    ) : ChunkSource {
        override fun readAt(offset: Long, count: Int, out: ByteArray): Int {
            raf.seek(offset)
            var total = 0
            while (total < count) {
                val n = raf.read(out, total, count - total)
                if (n <= 0) break
                total += n
            }
            return total
        }

        override fun close() {
            runCatching { raf.close() }
            runCatching { file.delete() }
        }
    }

    private val io = Executors.newSingleThreadExecutor { Thread(it, "calabi-mac-file").apply { isDaemon = true } }
    private val rng = SecureRandom()
    private val seqGen = AtomicLong(0L)
    private val lock = Any()
    private var activeOfferId: String = ""
    private var activeSource: ChunkSource? = null
    private var closed = false

    private val mutableState = MutableStateFlow(MacTransferState())
    val state = mutableState.asStateFlow()

    private fun nextOfferId(): String {
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyz"
        val bytes = ByteArray(12)
        rng.nextBytes(bytes)
        val sb = StringBuilder(12)
        for (b in bytes) sb.append(alphabet[(b.toInt() and 0xff) % alphabet.length])
        return sb.toString()
    }

    private fun releaseLocked() {
        activeOfferId = ""
        val src = activeSource
        activeSource = null
        runCatching { src?.close() }
    }

    private fun updateState(
        offerId: String,
        isImage: Boolean,
        phase: MacTransferPhase,
        fileName: String,
        savedName: String = "",
        doneBytes: Long = 0L,
        totalBytes: Long = 0L,
        reason: String = "",
    ) {
        mutableState.value = MacTransferState(
            seq = seqGen.incrementAndGet(),
            offerId = offerId,
            isImage = isImage,
            phase = phase,
            fileName = fileName,
            savedName = savedName,
            doneBytes = doneBytes,
            totalBytes = totalBytes,
            reason = reason,
        )
    }

    /** Reads and validates an image URI, encodes PNG (<= 8 MiB), and offers it as `paste_image`. */
    fun startPasteImage(resolver: ContentResolver, uri: Uri) {
        io.execute {
            val offerId = nextOfferId()
            synchronized(lock) {
                if (closed) return@execute
                val prev = activeOfferId
                releaseLocked()
                if (prev.isNotEmpty()) sendFrame(MacProtocol.fileCancelFrame(prev))
                activeOfferId = offerId
            }
            updateState(offerId, isImage = true, phase = MacTransferPhase.PREPARING, fileName = "image.png")
            val png = try {
                readImageAsPng(resolver, uri)
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Exception) {
                null
            }
            if (png == null || png.isEmpty()) {
                synchronized(lock) {
                    if (activeOfferId == offerId) releaseLocked()
                }
                updateState(offerId, isImage = true, phase = MacTransferPhase.FAILED, fileName = "image.png", reason = "invalid_image")
                return@execute
            }
            val src = MemorySource(png)
            val sendNow = synchronized(lock) {
                if (closed || activeOfferId != offerId) {
                    src.close()
                    false
                } else {
                    activeSource = src
                    true
                }
            }
            if (!sendNow) return@execute
            updateState(
                offerId = offerId,
                isImage = true,
                phase = MacTransferPhase.SENDING,
                fileName = "image.png",
                totalBytes = src.size,
            )
            sendFrame(MacProtocol.fileOfferFrame(offerId, "image.png", src.size, "paste_image"))
        }
    }

    /**
     * The Windows way of pasting an image: the PNG goes onto the computer's clipboard in one frame,
     * then [pressPaste] presses Ctrl+V there.
     */
    fun pasteClipboardImage(resolver: ContentResolver, uri: Uri, pressPaste: () -> Unit) {
        io.execute {
            val offerId = nextOfferId()
            val png = try {
                readImageAsPng(resolver, uri)
            } catch (_: OutOfMemoryError) {
                null
            } catch (_: Exception) {
                null
            }
            if (synchronized(lock) { closed }) return@execute
            if (png == null || png.isEmpty()) {
                updateState(offerId, isImage = true, phase = MacTransferPhase.FAILED, fileName = "image.png", reason = "invalid_image")
                return@execute
            }
            sendFrame(MacProtocol.encodeFrame(MacProtocol.TYPE_CLIPBOARD_IMAGE, png))
            pressPaste()
        }
    }

    /** Opens a document URI (<= 100 MiB) and offers it as `download` (saved into `~/Downloads/Calabi`). */
    fun startSendFile(context: Context, uri: Uri, displayName: String, expectedSize: Long) {
        io.execute {
            val safeName = displayName.ifBlank { "file" }
            val offerId = nextOfferId()
            synchronized(lock) {
                if (closed) return@execute
                val prev = activeOfferId
                releaseLocked()
                if (prev.isNotEmpty()) sendFrame(MacProtocol.fileCancelFrame(prev))
                activeOfferId = offerId
            }
            updateState(
                offerId = offerId,
                isImage = false,
                phase = MacTransferPhase.PREPARING,
                fileName = safeName,
                totalBytes = expectedSize.coerceAtLeast(0L),
            )
            val source = runCatching { openDocumentSource(context, uri) }.getOrNull()
            if (source == null || source.size < 0L || source.size > MacProtocol.FILE_MAX_BYTES) {
                runCatching { source?.close() }
                synchronized(lock) {
                    if (activeOfferId == offerId) releaseLocked()
                }
                updateState(
                    offerId = offerId,
                    isImage = false,
                    phase = MacTransferPhase.FAILED,
                    fileName = safeName,
                    reason = if (source != null && source.size > MacProtocol.FILE_MAX_BYTES) "too_large" else "read",
                )
                return@execute
            }
            val sendNow = synchronized(lock) {
                if (closed || activeOfferId != offerId) {
                    source.close()
                    false
                } else {
                    activeSource = source
                    true
                }
            }
            if (!sendNow) return@execute
            updateState(
                offerId = offerId,
                isImage = false,
                phase = MacTransferPhase.SENDING,
                fileName = safeName,
                totalBytes = source.size,
            )
            sendFrame(MacProtocol.fileOfferFrame(offerId, safeName, source.size, "download"))
        }
    }

    fun cancelActive() {
        io.execute {
            val cur = mutableState.value
            val offerToCancel = synchronized(lock) {
                val id = activeOfferId
                releaseLocked()
                id
            }
            if (offerToCancel.isNotEmpty()) {
                sendFrame(MacProtocol.fileCancelFrame(offerToCancel))
                if (cur.offerId == offerToCancel && (cur.phase == MacTransferPhase.PREPARING || cur.phase == MacTransferPhase.SENDING)) {
                    updateState(
                        offerId = offerToCancel,
                        isImage = cur.isImage,
                        phase = MacTransferPhase.CANCELLED,
                        fileName = cur.fileName,
                        doneBytes = cur.doneBytes,
                        totalBytes = cur.totalBytes,
                        reason = "cancelled",
                    )
                }
            }
        }
    }

    fun onFileRead(req: MacProtocol.FileReadRequest) {
        io.execute {
            val buf = ByteArray(req.count.coerceIn(0, MacProtocol.FILE_CHUNK))
            val readCount = synchronized(lock) {
                if (closed || activeOfferId != req.offer || req.index != 0) return@synchronized -1
                val src = activeSource ?: return@synchronized -1
                if (req.offset + req.count > src.size) return@synchronized -1
                runCatching { src.readAt(req.offset, req.count, buf) }.getOrDefault(-1)
            }
            if (readCount == req.count) {
                sendFrame(MacProtocol.fileDataFrame(req.seq, 0, buf, readCount))
            } else {
                sendFrame(MacProtocol.fileDataFrame(req.seq, 1))
            }
        }
    }

    fun onFileState(st: MacProtocol.FileStateInfo) {
        io.execute {
            val cur = mutableState.value
            val matches = synchronized(lock) { activeOfferId == st.offer } || cur.offerId == st.offer
            if (!matches) return@execute
            val phase = when (st.state) {
                "receiving" -> MacTransferPhase.SENDING
                "done" -> MacTransferPhase.DONE
                "cancelled" -> MacTransferPhase.CANCELLED
                else -> MacTransferPhase.FAILED
            }
            if (phase != MacTransferPhase.SENDING) {
                synchronized(lock) {
                    if (activeOfferId == st.offer) releaseLocked()
                }
            }
            updateState(
                offerId = st.offer,
                isImage = cur.isImage,
                phase = phase,
                fileName = cur.fileName,
                savedName = st.savedName.ifBlank { cur.fileName },
                doneBytes = st.done,
                totalBytes = if (st.total > 0L) st.total else cur.totalBytes,
                reason = st.reason,
            )
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            releaseLocked()
        }
        io.shutdownNow()
    }

    companion object {
        internal fun readImageAsPng(resolver: ContentResolver, uri: Uri): ByteArray? {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT)
            val original = resolver.openInputStream(uri)?.use { RdpClipboardImage.readBounded(it) }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (original != null) BitmapFactory.decodeByteArray(original, 0, original.size, bounds)
            else resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            // Enforce the same 8192px / 32 MiB decoded bounds as Windows RDP image paste.
            RdpClipboardImage.stride(bounds.outWidth, bounds.outHeight)
            if (original != null && RdpClipboardImage.isPng(original)) return original
            val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val bitmap = if (original != null) BitmapFactory.decodeByteArray(original, 0, original.size, options)
            else resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            if (bitmap == null) return null
            return try {
                val out = object : ByteArrayOutputStream() {
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (count.toLong() + len > RdpClipboardImage.MAX_PNG_BYTES) throw IOException("PNG limit")
                        super.write(b, off, len)
                    }

                    override fun write(b: Int) {
                        if (count >= RdpClipboardImage.MAX_PNG_BYTES) throw IOException("PNG limit")
                        super.write(b)
                    }
                }
                if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    out.toByteArray().takeIf { RdpClipboardImage.isPng(it) }
                } else null
            } catch (_: IOException) {
                null
            } finally {
                bitmap.recycle()
            }
        }

        private fun openDocumentSource(context: Context, uri: Uri): ChunkSource? {
            val resolver = context.contentResolver
            val pfd = resolver.openFileDescriptor(uri, "r")
            if (pfd != null) {
                val fis = FileInputStream(pfd.fileDescriptor)
                val channelSize = runCatching { fis.channel.size() }.getOrDefault(-1L)
                val canSeek = channelSize >= 0L && runCatching {
                    fis.channel.read(ByteBuffer.allocate(0), 0L)
                    true
                }.getOrDefault(false)
                if (canSeek) {
                    return FdSource(pfd, fis, channelSize)
                }
                runCatching { fis.close() }
                runCatching { pfd.close() }
            }
            // Fallback for virtual/non-seekable content URIs: copy bounded to app cache.
            val tmp = File.createTempFile("mac-send-", ".tmp", context.cacheDir)
            try {
                var total = 0L
                resolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(32768)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MacProtocol.FILE_MAX_BYTES) throw IOException("too large")
                            output.write(buf, 0, n)
                        }
                    }
                } ?: throw IOException("cannot open")
                return TempFileSource(tmp, RandomAccessFile(tmp, "r"), total)
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                throw e
            }
        }
    }
}

/**
 * Send-file dialog + top-left floating progress card for Mac remote control, matching
 * Windows RdpFileCopy's interaction and visual layout 1:1.
 */
@Composable
internal fun MacFileTransferUi(
    session: MacSession,
    visible: Boolean,
    launchPicker: Boolean,
    onPickerLaunched: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    val filesOk by session.filesOk.collectAsState()
    val transfer by session.transferState.collectAsState()
    val isFileTransfer = !transfer.isImage && transfer.offerId.isNotEmpty()
    val busy = isFileTransfer && (transfer.phase == MacTransferPhase.PREPARING || transfer.phase == MacTransferPhase.SENDING)

    var selectedFile by remember(session) { mutableStateOf<Uri?>(null) }
    var selectedName by remember(session) { mutableStateOf("") }
    var selectedSize by remember(session) { mutableLongStateOf(0L) }
    var progressVisible by remember(session) { mutableStateOf(false) }

    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        selectedName = ""
        selectedSize = 0L
        selectedFile = uri
    }

    LaunchedEffect(selectedFile) {
        val uri = selectedFile ?: return@LaunchedEffect
        val info = withContext(Dispatchers.IO) {
            runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) to (if (it.isNull(1)) 0L else it.getLong(1)) else null
                }
            }.getOrNull()
        }
        selectedName = info?.first.orEmpty()
        selectedSize = info?.second ?: 0L
    }

    LaunchedEffect(launchPicker, visible, filesOk, busy) {
        if (visible && launchPicker && filesOk && !busy) {
            onPickerLaunched()
            progressVisible = false
            choose.launch(arrayOf("*/*"))
        }
    }

    LaunchedEffect(transfer.seq, transfer.phase, transfer.isImage) {
        if (!transfer.isImage && transfer.offerId.isNotEmpty()) {
            if (transfer.phase == MacTransferPhase.DONE || transfer.phase == MacTransferPhase.FAILED || transfer.phase == MacTransferPhase.CANCELLED) {
                delay(5000)
                progressVisible = false
            }
        }
    }

    if (visible) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.rdp_send_files)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(if (!filesOk) R.string.rdp_file_copy_waiting else R.string.rdp_send_download_hint))
                    OutlinedButton(enabled = filesOk && !busy, onClick = { choose.launch(arrayOf("*/*")) }) {
                        Text(stringResource(R.string.rdp_file_copy_choose))
                    }
                    if (selectedName.isNotEmpty()) {
                        Text(selectedName, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (selectedSize > 0) Text(Formatter.formatFileSize(context, selectedSize))
                    }
                    if (busy) {
                        Text(stringResource(if (transfer.phase == MacTransferPhase.PREPARING) R.string.rdp_send_preparing else R.string.rdp_file_copy_busy))
                        if (transfer.totalBytes > 0) {
                            LinearProgressIndicator(
                                progress = { (transfer.doneBytes.toFloat() / transfer.totalBytes).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text("${Formatter.formatFileSize(context, transfer.doneBytes)} / ${Formatter.formatFileSize(context, transfer.totalBytes)}")
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        TextButton(onClick = { scope.launch { session.cancelFileTransfer() } }) {
                            Text(stringResource(R.string.settings_cancel))
                        }
                    } else if (isFileTransfer) {
                        when (transfer.phase) {
                            MacTransferPhase.DONE -> Text(stringResource(R.string.rdp_send_saved, transfer.savedName))
                            MacTransferPhase.CANCELLED -> Text(stringResource(R.string.files_cancelled))
                            MacTransferPhase.FAILED -> Text(stringResource(R.string.rdp_file_copy_failed))
                            else -> Unit
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = selectedFile != null && selectedName.isNotEmpty() && filesOk && !busy,
                    onClick = {
                        val uri = selectedFile
                        val name = selectedName
                        val size = selectedSize
                        selectedFile = null
                        if (uri != null) {
                            progressVisible = true
                            session.sendFile(context, uri, name, size)
                            onDismiss()
                        }
                    },
                ) { Text(stringResource(R.string.rdp_send)) }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_cancel)) }
            },
        )
    }

    if (progressVisible && isFileTransfer) {
        Popup(
            alignment = Alignment.TopStart,
            properties = PopupProperties(focusable = false, dismissOnBackPress = false, dismissOnClickOutside = false),
        ) {
            Surface(
                modifier = Modifier.padding(12.dp).widthIn(max = 300.dp),
                shape = RoundedCornerShape(12.dp),
                color = Palette.surface,
                shadowElevation = 8.dp,
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(transfer.fileName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (busy) {
                        val preparing = transfer.phase == MacTransferPhase.PREPARING
                        Text(stringResource(if (preparing) R.string.rdp_send_preparing else R.string.rdp_file_copy_busy))
                        if (transfer.totalBytes > 0) {
                            LinearProgressIndicator(
                                progress = { (transfer.doneBytes.toFloat() / transfer.totalBytes).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text("${Formatter.formatFileSize(context, transfer.doneBytes)} / ${Formatter.formatFileSize(context, transfer.totalBytes)}")
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        Row {
                            if (!preparing) {
                                TextButton(onClick = { session.cancelFileTransfer() }) {
                                    Text(stringResource(R.string.settings_cancel))
                                }
                            }
                            TextButton(onClick = { progressVisible = false }) {
                                Text(stringResource(R.string.rdp_send_hide_progress))
                            }
                        }
                    } else {
                        when (transfer.phase) {
                            MacTransferPhase.DONE -> Text(stringResource(R.string.rdp_send_saved, transfer.savedName))
                            MacTransferPhase.CANCELLED -> Text(stringResource(R.string.files_cancelled))
                            MacTransferPhase.FAILED -> Text(stringResource(R.string.rdp_file_copy_failed))
                            else -> Unit
                        }
                    }
                }
            }
        }
    }
}
