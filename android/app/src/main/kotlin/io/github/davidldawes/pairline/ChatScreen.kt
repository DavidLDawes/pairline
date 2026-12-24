// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import io.github.davidldawes.pairline.data.FileState
import io.github.davidldawes.pairline.net.FileExchange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One conversation. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(key: String, state: UiState, model: Messenger, snackbar: SnackbarHostState, back: () -> Unit) {
    val peer = state.peers.find { it.key == key }
    if (peer == null) {
        // Unpaired, or the list hasn't loaded yet after a restart.
        if (state.peersLoaded) LaunchedEffect(Unit) { back() }
        return
    }
    val lines by remember(key) { model.messages(key) }.collectAsStateWithLifecycle(emptyList())
    val list = rememberLazyListState()
    val context = LocalContext.current
    // Kept by ID: the screen can be recreated while the user picks where to save.
    var saving by rememberSaveable { mutableStateOf<Long?>(null) }
    val saveAs = rememberLauncherForActivityResult(SaveAs()) { target ->
        val line = lines.find { it.id == saving }
        saving = null
        if (line != null && target != null) model.saveFile(line, target)
    }
    var deleting by rememberSaveable { mutableStateOf<Long?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.sendFile(peer, uri)
    }

    // Seen means on screen with the app in front.
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    DisposableEffect(key, resumed) {
        if (resumed) model.chatOpened(key)
        onDispose { model.chatClosed(key) }
    }
    val newestIncoming = lines.lastOrNull { !it.mine }?.id
    LaunchedEffect(newestIncoming, resumed) {
        if (resumed && newestIncoming != null) model.markRead(key, newestIncoming)
    }
    // Follow new texts, unless the user has scrolled back to read. Judged when
    // a scroll ends, not when texts arrive: several may come at once, say with
    // the app in the background, and leave the list that many items behind.
    var following by remember(key) { mutableStateOf(true) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress }.collect { if (!it) following = list.firstVisibleItemIndex <= 1 }
    }
    var newest by remember(key) { mutableStateOf<Long?>(null) }
    LaunchedEffect(lines.lastOrNull()?.id) {
        val last = lines.lastOrNull() ?: return@LaunchedEffect
        val justSent = last.mine && newest != null
        newest = last.id
        if (following || justSent) list.animateScrollToItem(0)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { BackButton(back) },
                title = {
                    Column {
                        Text(peer.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(peerStatus(key, state), style = MaterialTheme.typography.labelMedium)
                    }
                },
                actions = { ChatMenu(peer, state, model) },
            )
        },
        bottomBar = {
            if (peer.unpaired) {
                UnpairedNote(peer)
            } else {
                Composer(peer, model, attach = {
                    if (peer.refusesFiles) model.filesRefusedBy(peer) else pick.launch(arrayOf("*/*"))
                })
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            state = list,
            reverseLayout = true,
            contentPadding = PaddingValues(12.dp),
            // Bottom: a short chat sits just above the message box.
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.Bottom),
        ) {
            items(lines.asReversed(), key = { it.id }) { line ->
                Bubble(
                    line,
                    filesRefused = peer.refusesFiles,
                    decide = { it, accept -> model.decideFile(peer, it, accept) },
                    open = { if (!open(context, it)) model.noAppToOpen() },
                    save = {
                        saving = it.id
                        saveAs.launch(it.body to it.file!!.mimeType)
                    },
                    retry = { model.retryFile(peer, it) },
                    delete = { deleting = it.id },
                )
            }
        }
    }
    lines.find { it.id == deleting }?.let { line ->
        DeleteFileDialog(line, peer, onDismiss = { deleting = null }) {
            deleting = null
            model.deleteFile(peer, line)
        }
    }
}

@Composable
private fun Bubble(
    line: ChatLine,
    filesRefused: Boolean,
    decide: (ChatLine, Boolean) -> Unit,
    open: (ChatLine) -> Unit,
    save: (ChatLine) -> Unit,
    retry: (ChatLine) -> Unit,
    delete: (ChatLine) -> Unit,
) = Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = if (line.mine) Arrangement.End else Arrangement.Start,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (line.mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.widthIn(max = 300.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            val file = line.file
            if (file == null) Text(line.body) else FileDetails(line, file, filesRefused, decide, open, save, retry, delete)
            Text(shortTime(line.sentAtMs, withDate = true) + status(line), style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun FileDetails(
    line: ChatLine,
    file: FileLine,
    filesRefused: Boolean,
    decide: (ChatLine, Boolean) -> Unit,
    open: (ChatLine) -> Unit,
    save: (ChatLine) -> Unit,
    retry: (ChatLine) -> Unit,
    delete: (ChatLine) -> Unit,
) {
    ImagePreview(line, file, open)
    Text(line.body, fontWeight = FontWeight.Medium)
    Text(Formatter.formatShortFileSize(LocalContext.current, file.size), style = MaterialTheme.typography.bodySmall)
    file.progress?.let { done ->
        LinearProgressIndicator(
            progress = { if (file.size == 0L) 1f else (done.toFloat() / file.size).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
    }
    if (file.state == FileState.AWAITING) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { decide(line, true) }) { Text("Accept") }
            TextButton(onClick = { decide(line, false) }) { Text("Decline") }
        }
    } else if (file.state != FileState.DELETED) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (file.path != null) {
                TextButton(onClick = { open(line) }) { Text("Open") }
                TextButton(onClick = { save(line) }) { Text("Save") }
            }
            if (canRetry(line, file)) TextButton(onClick = { retry(line) }, enabled = !filesRefused) { Text("Retry") }
            TextButton(onClick = { delete(line) }) { Text("Delete") }
        }
    }
}

/** A failed send can be tried again, unless the other phone's user turned it down. */
private fun canRetry(line: ChatLine, file: FileLine) =
    line.mine && file.state == FileState.FAILED && file.error != FileExchange.DECLINED && file.error != FileExchange.DELETED

/** A small picture of a whole image file; tapping it opens the file. Nothing if it can't be shown. */
@Composable
private fun ImagePreview(line: ChatLine, file: FileLine, open: (ChatLine) -> Unit) {
    val path = file.path ?: return
    if (!file.mimeType.startsWith("image/") || file.size > Thumbnails.MAX_BYTES) return
    val maxPx = with(LocalDensity.current) { PREVIEW_SIZE.roundToPx() }
    val picture by produceState(Thumbnails.cached(path, maxPx), path, maxPx) {
        if (value == null) value = withContext(Dispatchers.IO) {
            // A malformed file from the other phone must not take the app down.
            runCatching { Thumbnails.load(path, maxPx) }.getOrNull()
        }
    }
    picture?.let {
        Image(
            it,
            contentDescription = "Picture: ${line.body}",
            modifier = Modifier.padding(bottom = 4.dp).clip(RoundedCornerShape(8.dp)).clickable { open(line) },
        )
    }
}

private val PREVIEW_SIZE = 240.dp

@Composable
private fun DeleteFileDialog(line: ChatLine, peer: PeerRow, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val file = line.file ?: return
    val moving = if (line.mine) !line.delivered && file.state != FileState.FAILED else file.state == FileState.PENDING
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete ${line.body}?") },
        text = {
            Text(
                when {
                    !moving -> "This deletes the file on this phone. ${peer.name} keeps its copy, if it has one."
                    line.mine -> "This deletes the file on this phone, and ${peer.name} won't get it."
                    else -> "This deletes what arrived of it, and the rest won't be sent."
                },
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Delete") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun status(line: ChatLine): String {
    val file = line.file
    return when {
        file?.state == FileState.DELETED -> " · ${file.error ?: "Deleted"}"
        file?.state == FileState.FAILED -> if (line.mine) " · Not sent: ${file.error}" else " · Failed: ${file.error}"
        file?.state == FileState.AWAITING -> " · Accept this file?"
        file?.state == FileState.DECLINED -> " · Declined"
        file?.state == FileState.REFUSED -> " · Not received: ${file.error}"
        line.mine && line.delivered -> " · Delivered"
        file?.progress != null -> if (line.mine) " · Sending" else " · Receiving"
        line.mine -> " · Waiting"
        file != null && file.state != FileState.DONE -> " · Waiting for the rest"
        else -> ""
    }
}

/** Show a whole file in another app, which may read only that file. False if no app can. */
private fun open(context: Context, line: ChatLine): Boolean {
    val file = line.file ?: return true
    val path = file.path ?: return true
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", path)
    val intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, file.mimeType)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    }
}

/** Ask where to save a copy, suggesting a file name and type. */
private class SaveAs : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>) =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.second)
            .putExtra(Intent.EXTRA_TITLE, input.first)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data
}

@Composable
private fun Composer(peer: PeerRow, model: Messenger, attach: () -> Unit) = Surface(tonalElevation = 2.dp) {
    var draft by rememberSaveable(peer.key) { mutableStateOf("") }
    Row(
        Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = attach) {
            // Still takes taps when files are off, to say why.
            Icon(
                Icons.Default.Add,
                contentDescription = if (peer.refusesFiles) "Send a file: turned off by ${peer.name}" else "Send a file",
                modifier = if (peer.refusesFiles) Modifier.alpha(DISABLED_ALPHA) else Modifier,
            )
        }
        OutlinedTextField(
            draft, { draft = it },
            modifier = Modifier.weight(1f),
            placeholder = { Text("Message") },
            maxLines = 5,
        )
        IconButton(onClick = { if (model.send(peer, draft.trim())) draft = "" }, enabled = draft.isNotBlank()) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
        }
    }
}

/** How Material draws what is disabled. */
private const val DISABLED_ALPHA = 0.38f

/** In place of the message box once the other phone has unpaired. */
@Composable
private fun UnpairedNote(peer: PeerRow) = Surface(tonalElevation = 2.dp) {
    Text(
        "${peer.name} unpaired from this phone. Pair again to keep talking.",
        Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),
    )
}

@Composable
private fun ChatMenu(peer: PeerRow, state: UiState, model: Messenger) {
    var open by remember { mutableStateOf(false) }
    var askAddress by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var unpairing by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        DropdownMenuItem(text = { Text("Rename…") }, onClick = { open = false; renaming = true })
        if (peer.unpaired) {
            DropdownMenuItem(text = { Text("Delete chat…") }, onClick = { open = false; unpairing = true })
        } else {
            ConnectionItems(peer, state, model, close = { open = false }, askAddress = { askAddress = true })
            DropdownMenuItem(text = { Text("Unpair…") }, onClick = { open = false; unpairing = true })
        }
    }
    if (askAddress) AddressDialog(onDismiss = { askAddress = false }) { address ->
        askAddress = false
        model.connect(peer, address)
    }
    if (renaming) RenameDialog(peer, onDismiss = { renaming = false }) { name ->
        renaming = false
        model.rename(peer, name)
    }
    if (unpairing) UnpairDialog(peer, onDismiss = { unpairing = false }) {
        unpairing = false
        model.unpair(peer)
    }
}

/** The settings and the connection items, for a phone still paired. */
@Composable
private fun ConnectionItems(peer: PeerRow, state: UiState, model: Messenger, close: () -> Unit, askAddress: () -> Unit) {
    CheckItem("Allow file transfers in", peer.allowFilesIn) { close(); model.setAllowFilesIn(peer, it) }
    CheckItem("Auto-accept files", peer.autoAcceptFiles, enabled = peer.allowFilesIn) { close(); model.setAutoAcceptFiles(peer, it) }
    CheckItem("Stay connected when locked", peer.stayConnected) { close(); model.setStayConnected(peer, it) }
    if (peer.key in state.connected) {
        DropdownMenuItem(text = { Text("Disconnect") }, onClick = { close(); model.disconnect(peer) })
    } else {
        DropdownMenuItem(
            text = { Text("Connect") },
            enabled = peer.key in state.nearby && peer.key !in state.connecting,
            onClick = { close(); model.connect(peer, "") },
        )
        DropdownMenuItem(text = { Text("Connect by address…") }, onClick = { close(); askAddress() })
    }
}

/** A menu item with a checkbox. The item itself says whether it's checked: screen readers don't get that from a checkbox that takes no taps. */
@Composable
private fun CheckItem(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) = DropdownMenuItem(
    text = { Text(label) },
    trailingIcon = { Checkbox(checked = checked, onCheckedChange = null, enabled = enabled) },
    enabled = enabled,
    onClick = { onChange(!checked) },
    modifier = Modifier.semantics {
        role = Role.Checkbox
        toggleableState = ToggleableState(checked)
    },
)

@Composable
private fun RenameDialog(peer: PeerRow, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf(peer.plainName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Only on this phone. Leave it empty to use the name the phone gave when you paired.")
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(onClick = { onRename(name) }) { Text("Rename") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun UnpairDialog(peer: PeerRow, onDismiss: () -> Unit, onConfirm: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(if (peer.unpaired) "Delete this chat?" else "Unpair ${peer.name}?") },
    text = {
        Text(
            if (peer.unpaired) {
                "This deletes the texts and files from ${peer.name} on this phone."
            } else {
                "This deletes the pairing, texts and files on this phone. If ${peer.name} is connected, it is told " +
                    "and keeps its copy of the chat; otherwise it just can't connect any more. To talk again, pair again."
            },
        )
    },
    confirmButton = { TextButton(onClick = onConfirm) { Text(if (peer.unpaired) "Delete" else "Unpair") } },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
)

@Composable
private fun AddressDialog(onDismiss: () -> Unit, onConnect: (String) -> Unit) {
    var address by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Connect by address") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Only needed if the phones don't find each other. The other phone shows its address under This phone.")
                OutlinedTextField(address, { address = it }, label = { Text("Address (ip:port, or internet)") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(onClick = { onConnect(address) }, enabled = address.isNotBlank()) { Text("Connect") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
