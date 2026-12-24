// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.davidldawes.pairline.net.Endpoint

/** This phone's device ID and where it can be reached. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThisPhoneScreen(state: UiState, back: () -> Unit, useInternet: (Boolean) -> Unit) = Scaffold(
    topBar = { TopAppBar(navigationIcon = { BackButton(back) }, title = { Text("This phone") }) },
) { padding ->
    Column(
        Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Labelled("Device ID", state.deviceId?.chunked(4)?.joinToString(" ") ?: "Loading…")
        val where = when {
            state.lanAddresses.isEmpty() -> "Not on Wi-Fi"
            state.port == null -> "Not listening"
            else -> state.lanAddresses.joinToString("\n") { Endpoint(it, state.port).toString() }
        }
        Labelled("Listening on", where)
        Text(
            "Paired phones on the same Wi-Fi find each other by themselves. " +
                "An address is only needed if they don't.",
            style = MaterialTheme.typography.bodySmall,
        )
        Internet(state.internet, useInternet)
    }
}

/** PROTOTYPE: turn connections over the internet on, and copy this phone's address. */
@Composable
private fun Internet(internet: InternetState?, use: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(internet != null, role = Role.Switch, onValueChange = use),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Internet connections (prototype)", Modifier.weight(1f))
        Switch(checked = internet != null, onCheckedChange = null)
    }
    Text(
        "Uses public relay servers run by n0, which see this phone's IP address but not what you send. " +
            "It uses mobile data when not on Wi-Fi.",
        style = MaterialTheme.typography.bodySmall,
    )
    if (internet == null) return
    SelectionContainer { Labelled("Internet address", internet.address ?: "Starting…") }
    internet.address?.let { address ->
        val context = LocalContext.current
        OutlinedButton(onClick = {
            context.getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("Internet address", address))
        }) { Text("Copy address") }
    }
    Labelled("Relay server", internet.relay ?: "None yet")
    internet.routes.forEach { (name, route) -> Labelled(name, route) }
}

@Composable
private fun Labelled(label: String, value: String) = Column {
    Text(label, style = MaterialTheme.typography.labelLarge)
    Text(value)
}
