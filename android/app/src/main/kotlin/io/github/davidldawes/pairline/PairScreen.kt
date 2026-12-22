// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.content.pm.PackageManager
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Pair by QR code. Leaving the screen cancels; success opens the new chat through [opened]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairScreen(
    state: UiState,
    model: PairlineViewModel,
    snackbar: SnackbarHostState,
    onScan: () -> Unit,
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
            PairingSteps(state.pairing, model, onScan)
        }
    }
}

@Composable
private fun PairingSteps(pairing: PairingState, model: PairlineViewModel, onScan: () -> Unit) {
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
