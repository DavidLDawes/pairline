// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState

/** One conversation. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(key: String, state: UiState, model: PairlineViewModel, snackbar: SnackbarHostState, back: () -> Unit) {
    val peer = state.peers.find { it.key == key }
    if (peer == null) {
        // Unpaired, or the list hasn't loaded yet after a restart.
        if (state.peers.isNotEmpty()) LaunchedEffect(Unit) { back() }
        return
    }
    val lines by remember(key) { model.messages(key) }.collectAsStateWithLifecycle(emptyList())
    val list = rememberLazyListState()

    // Seen means on screen with the app in front.
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.RESUMED)
    val newestIncoming = lines.lastOrNull { !it.mine }?.id
    LaunchedEffect(newestIncoming, resumed) {
        if (resumed && newestIncoming != null) model.markRead(key, newestIncoming)
    }
    // Follow new texts, unless the user has scrolled back to read.
    LaunchedEffect(lines.lastOrNull()?.id) {
        if (list.firstVisibleItemIndex <= 1) list.animateScrollToItem(0)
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
                actions = { ConnectionMenu(peer, state, model) },
            )
        },
        bottomBar = { Composer(peer, model) },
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
            items(lines.asReversed(), key = { it.id }) { Bubble(it) }
        }
    }
}

@Composable
private fun Bubble(line: ChatLine) = Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = if (line.mine) Arrangement.End else Arrangement.Start,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (line.mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.widthIn(max = 300.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(line.body)
            val status = when {
                !line.mine -> ""
                line.delivered -> " · Delivered"
                else -> " · Waiting"
            }
            Text(shortTime(line.sentAtMs, withDate = true) + status, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun Composer(peer: PeerRow, model: PairlineViewModel) = Surface(tonalElevation = 2.dp) {
    var draft by rememberSaveable(peer.key) { mutableStateOf("") }
    Row(
        Modifier.fillMaxWidth().navigationBarsPadding().imePadding().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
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

@Composable
private fun ConnectionMenu(peer: PeerRow, state: UiState, model: PairlineViewModel) {
    var open by remember { mutableStateOf(false) }
    var askAddress by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        if (peer.key in state.connected) {
            DropdownMenuItem(text = { Text("Disconnect") }, onClick = { open = false; model.disconnect(peer) })
        } else {
            DropdownMenuItem(
                text = { Text("Connect") },
                enabled = peer.key in state.nearby && peer.key !in state.connecting,
                onClick = { open = false; model.connect(peer, "") },
            )
            DropdownMenuItem(text = { Text("Connect by address…") }, onClick = { open = false; askAddress = true })
        }
    }
    if (askAddress) AddressDialog(onDismiss = { askAddress = false }) { address ->
        askAddress = false
        model.connect(peer, address)
    }
}

@Composable
private fun AddressDialog(onDismiss: () -> Unit, onConnect: (String) -> Unit) {
    var address by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Connect by address") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Only needed if the phones don't find each other. The other phone shows its address under This phone.")
                OutlinedTextField(address, { address = it }, label = { Text("Address (ip:port)") }, singleLine = true)
            }
        },
        confirmButton = { TextButton(onClick = { onConnect(address) }, enabled = address.isNotBlank()) { Text("Connect") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
