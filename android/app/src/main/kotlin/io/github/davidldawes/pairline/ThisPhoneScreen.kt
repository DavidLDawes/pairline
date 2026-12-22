// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.davidldawes.pairline.net.Endpoint

/** This phone's device ID and where it can be reached. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThisPhoneScreen(state: UiState, back: () -> Unit) = Scaffold(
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
    }
}

@Composable
private fun Labelled(label: String, value: String) = Column {
    Text(label, style = MaterialTheme.typography.labelLarge)
    Text(value)
}
