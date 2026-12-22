// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.davidldawes.pairline.net.Endpoint

/** Bare phase 1 screen: pair by QR code, connect by typed address, chat. */
@Composable
fun HomeScreen(
    state: UiState,
    model: PairlineViewModel,
    lanAllowed: Boolean,
    onAllowLan: () -> Unit,
    onScan: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Pairline", style = MaterialTheme.typography.headlineMedium)
        if (state.pairing is PairingState.Scanning || state.pairing is PairingState.Inviting) {
            // Only this, so the camera or code fits on a small screen.
            BackHandler(onBack = model::cancelPairing)
            PairingSection(state.pairing, model, onScan)
            return@Column
        }
        Text("Device ID\n" + (state.deviceId?.chunked(4)?.joinToString(" ") ?: "Loading…"))
        state.notice?.let { notice ->
            Section {
                Text(notice)
                TextButton(onClick = model::dismissNotice) { Text("Dismiss") }
            }
        }
        if (!lanAllowed) {
            Section("Local network access") {
                Text("Pairline connects straight to the other phone over your Wi-Fi, so it needs local network access.")
                Button(onClick = onAllowLan) { Text("Allow") }
            }
            return@Column
        }
        if (state.lanAddresses.isEmpty()) {
            Text("Not on Wi-Fi, so other phones can't connect.")
        } else if (state.port != null) {
            Text("Listening on\n" + state.lanAddresses.joinToString("\n") { Endpoint(it, state.port).toString() })
        }
        PairingSection(state.pairing, model, onScan)
        state.peers.forEach { peer -> PeerSection(peer, state, model) }
    }
}

@Composable
private fun PairingSection(
    pairing: PairingState,
    model: PairlineViewModel,
    onScan: () -> Unit,
) = Section("Pair a phone") {
    when (pairing) {
        PairingState.Idle -> {
            val packages = LocalContext.current.packageManager
            val hasCamera = remember { packages.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
            Text("Put the two phones side by side. Show the code on one and scan it with the other.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = model::host) { Text("Show code") }
                if (hasCamera) Button(onClick = onScan) { Text("Scan code") }
            }
            if (!hasCamera) Text("This phone has no camera, so it can only show a code.")
        }
        is PairingState.Scanning -> {
            Text(pairing.hint ?: "Point the camera at the code on the other phone.")
            QrScanner(
                onScanned = model::onScanned,
                onUnavailable = model::onCameraUnavailable,
                modifier = Modifier.fillMaxWidth().aspectRatio(1f),
            )
            CancelButton(model)
        }
        PairingState.Busy -> {
            Text("Connecting…")
            CancelButton(model)
        }
        is PairingState.Inviting -> {
            Text("Scan this with the other phone within 2 minutes. Don't let anyone else photograph it.")
            QrImage(pairing.uri, "Pairing code", Modifier.fillMaxWidth())
            CancelButton(model)
        }
        is PairingState.Deciding -> {
            Text("Pair with ${pairing.name}?")
            CheckCode(pairing.code)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { model.decide(true) }) { Text("Accept") }
                OutlinedButton(onClick = { model.decide(false) }) { Text("Decline") }
            }
        }
        is PairingState.Waiting -> {
            Text("Waiting for ${pairing.name} to accept")
            CheckCode(pairing.code)
            CancelButton(model)
        }
    }
}

@Composable
private fun CheckCode(code: String) {
    Text(code, style = MaterialTheme.typography.headlineMedium)
    Text("Check that both phones show this code.")
}

@Composable
private fun CancelButton(model: PairlineViewModel) =
    OutlinedButton(onClick = model::cancelPairing) { Text("Cancel") }

@Composable
private fun PeerSection(peer: PeerRow, state: UiState, model: PairlineViewModel) =
    Section("${peer.name} (${peer.deviceId})") {
        if (peer.key in state.connected) {
            Text("Connected")
        } else {
            val seen = peer.key in state.nearby
            Text(if (seen) "On this network" else "Not seen on this network")
            var address by rememberSaveable(peer.key) { mutableStateOf("") }
            val connecting = peer.key in state.connecting
            Field(address, { address = it }, "Address (ip:port)")
            Button(onClick = { model.connect(peer, address) }, enabled = !connecting && (seen || address.isNotBlank())) {
                Text(if (connecting) "Connecting…" else "Connect")
            }
        }
        state.chats[peer.key].orEmpty().forEach { line ->
            val status = when {
                !line.mine -> peer.name
                line.delivered -> "You (delivered)"
                else -> "You (waiting)"
            }
            Text("$status: ${line.body}")
        }
        var draft by rememberSaveable(peer.key) { mutableStateOf("") }
        Field(draft, { draft = it }, "Message")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { if (model.send(peer, draft)) draft = "" },
                enabled = draft.isNotBlank(),
            ) { Text("Send") }
            if (peer.key in state.connected) {
                OutlinedButton(onClick = { model.disconnect(peer) }) { Text("Disconnect") }
            }
        }
    }

@Composable
private fun Field(value: String, onChange: (String) -> Unit, label: String) =
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true)

@Composable
private fun Section(title: String? = null, content: @Composable ColumnScope.() -> Unit) =
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            title?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            content()
        }
    }
