// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Pair by QR code. Leaving the screen cancels; success opens the new chat through [opened]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairScreen(
    state: UiState,
    model: Messenger,
    snackbar: SnackbarHostState,
    onScan: () -> Unit,
    onHotspot: () -> Unit,
    back: () -> Unit,
    opened: (String) -> Unit,
) {
    val leave = {
        model.cancelPairing()
        back()
    }
    BackHandler(onBack = leave)
    state.justPaired?.let { peer ->
        LaunchedEffect(peer) {
            model.openedPaired()
            opened(peer)
        }
    }
    Scaffold(
        topBar = { TopAppBar(navigationIcon = { BackButton(leave) }, title = { Text("Pair a phone") }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.hotspot?.let { HotspotRow(it, model::endHotspot) }
            PairingSteps(state.pairing, model, onScan, onHotspot)
        }
    }
}

@Composable
private fun PairingSteps(pairing: PairingState, model: Messenger, onScan: () -> Unit, onHotspot: () -> Unit) {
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
            Text(
                "No Wi-Fi here, or guest or office Wi-Fi that keeps phones apart? One phone can start a hotspot " +
                    "and show its code. Phones that are already paired do the same to connect again.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = onHotspot) { Text("Use my hotspot") }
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
        is PairingState.Busy -> {
            Text(pairing.doing)
            CancelButton(model)
        }
        is PairingState.JoinWifi -> {
            val context = LocalContext.current
            Text("Join this Wi-Fi network in Settings, stay on it even if Android says it has no internet, then come back. The code works for 2 minutes.")
            Text("Network: ${pairing.ssid}", style = MaterialTheme.typography.titleMedium)
            if (pairing.passphrase.isNotEmpty()) {
                Text("Password: ${pairing.passphrase}", style = MaterialTheme.typography.titleMedium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }) { Text("Wi-Fi settings") }
                Button(onClick = model::joinedByHand) { Text("I've joined") }
            }
            CancelButton(model)
        }
        is PairingState.Inviting -> {
            Text("Scan this with the other phone within 2 minutes. Don't let anyone else photograph it.")
            if (pairing.hotspot) Text("It also lets the other phone join this phone's hotspot, which has no internet.")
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
        is PairingState.Comparing -> {
            Text("Does ${pairing.name} show this code too?")
            CheckCode(pairing.code)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { model.decide(true) }) { Text("Yes, the same") }
                OutlinedButton(onClick = { model.decide(false) }) { Text("No") }
            }
        }
        is PairingState.Waiting -> {
            Text("Waiting for ${pairing.name} to accept")
            CheckCode(pairing.code)
            CancelButton(model)
        }
    }
}

/** Says that a hotspot is in use, and ends it. */
@Composable
fun HotspotRow(hotspot: HotspotState, stop: () -> Unit) = Row(
    Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    val text = when (hotspot) {
        HotspotState.Hosting -> "This phone's hotspot is on."
        is HotspotState.Joined -> "On the hotspot of ${hotspot.host}."
    }
    Text(text, Modifier.weight(1f))
    OutlinedButton(onClick = stop) { Text(if (hotspot is HotspotState.Joined) "Leave" else "Stop") }
}

@Composable
private fun CheckCode(code: String) {
    Text(code, style = MaterialTheme.typography.headlineMedium)
    Text("Look at both phones. If the codes differ, someone may be between them: don't pair.")
}

@Composable
private fun CancelButton(model: Messenger) =
    OutlinedButton(onClick = model::cancelPairing) { Text("Cancel") }
