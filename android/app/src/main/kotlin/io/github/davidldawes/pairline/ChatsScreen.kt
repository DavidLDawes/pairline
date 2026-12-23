// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** The paired phones, newest conversation first. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatsScreen(
    state: UiState,
    snackbar: SnackbarHostState,
    lanAllowed: Boolean,
    onAllowLan: () -> Unit,
    open: (String) -> Unit,
    pair: () -> Unit,
    thisPhone: () -> Unit,
    about: () -> Unit,
    endHotspot: () -> Unit,
) = Scaffold(
    topBar = {
        TopAppBar(
            title = { Text("Pairline") },
            actions = {
                var open by remember { mutableStateOf(false) }
                IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    DropdownMenuItem(text = { Text("This phone") }, onClick = { open = false; thisPhone() })
                    DropdownMenuItem(text = { Text("About Pairline") }, onClick = { open = false; about() })
                }
            },
        )
    },
    floatingActionButton = {
        ExtendedFloatingActionButton(
            onClick = pair,
            // Labelled here because the button hides its text from screen readers.
            icon = { Icon(Icons.Default.Add, contentDescription = "Pair a phone") },
            text = { Text("Pair a phone") },
        )
    },
    snackbarHost = { SnackbarHost(snackbar) },
) { padding ->
    LazyColumn(
        Modifier.fillMaxSize().padding(padding),
        // Room for the button over the last row.
        contentPadding = PaddingValues(bottom = 88.dp),
    ) {
        if (!lanAllowed) {
            item {
                Hint("Pairline connects straight to the other phone over your Wi-Fi, so it needs local network access.") {
                    Button(onClick = onAllowLan) { Text("Allow") }
                }
            }
        } else if (state.lanAddresses.isEmpty() && state.hotspot == null) {
            item { Hint("Not on Wi-Fi, so paired phones can't find this one.") }
        }
        state.hotspot?.let {
            item { Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { HotspotRow(it, endHotspot) } }
        }
        if (state.peers.isEmpty()) {
            item { Hint("No paired phones yet. Put two phones side by side and tap Pair a phone.") }
        }
        items(state.peers, key = { it.key }) { peer ->
            PeerItem(peer, peerStatus(peer.key, state), onClick = { open(peer.key) })
            HorizontalDivider()
        }
    }
}

@Composable
private fun PeerItem(peer: PeerRow, status: String, onClick: () -> Unit) = ListItem(
    modifier = Modifier.clickable(onClick = onClick),
    leadingContent = { StatusDot(status) },
    supportingContent = {
        Column {
            val preview = peer.lastBody
                ?.let { if (peer.lastFile) "File: $it" else it }
                ?.let { if (peer.lastMine) "You: $it" else it }
                ?: "No messages yet"
            Text(preview, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(status, style = MaterialTheme.typography.labelSmall)
        }
    },
    trailingContent = {
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            peer.lastAtMs?.let { Text(shortTime(it), style = MaterialTheme.typography.labelSmall) }
            if (peer.unread > 0) {
                Badge(Modifier.semantics { contentDescription = "${peer.unread} unread" }) { Text("${peer.unread}") }
            }
        }
    },
) {
    Text(peer.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = if (peer.unread > 0) FontWeight.Bold else null)
}

@Composable
private fun StatusDot(status: String) {
    val color = when (status) {
        "Connected" -> Color(0xFF2E7D32)
        "On this network", "Connecting…" -> Color(0xFFF9A825)
        else -> MaterialTheme.colorScheme.outlineVariant
    }
    Box(Modifier.size(12.dp).background(color, CircleShape))
}

@Composable
private fun Hint(text: String, action: (@Composable () -> Unit)? = null) =
    Card(Modifier.padding(16.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text)
            action?.invoke()
        }
    }
