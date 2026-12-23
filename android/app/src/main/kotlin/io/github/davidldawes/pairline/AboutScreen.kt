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
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** How Pairline works, what it protects and how, and what it is built from. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(back: () -> Unit, licences: () -> Unit) = Scaffold(
    topBar = { TopAppBar(navigationIcon = { BackButton(back) }, title = { Text("About Pairline") }) },
) { padding ->
    val context = LocalContext.current
    val version = remember {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    }
    Column(
        Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Version $version. Early development: not ready for real use, and not yet security-reviewed.")
        Topic(
            "How it works",
            "You pair two phones once, side by side, by scanning a code. After that they find each other " +
                "on the same Wi-Fi and talk directly, end to end encrypted. There are no accounts and no " +
                "servers: texts and files go only from one phone to the other, and only while both are on " +
                "the same network. Where the Wi-Fi keeps phones apart, one phone can start a hotspot for the two.",
        )
        Topic(
            "Encryption on the network",
            "Each connection uses the Noise Protocol Framework with a post-quantum key exchange " +
                "(ML-KEM-1024) mixed in. Only the two paired phones can read what passes between them.",
        )
        Topic(
            "What is stored on this phone",
            "Texts, the list of paired phones and their secrets are kept in a database encrypted with " +
                "SQLCipher. Its key is wrapped by the Android Keystore, in the phone's secure hardware where " +
                "it has some.\n\n" +
                "Files you send and receive are not in that database. They are kept in Pairline's private " +
                "storage, protected by Android's own device encryption, like other apps' files. Only their " +
                "names, sizes and fingerprints are in the encrypted database. A file you save or open " +
                "elsewhere is then up to that place or app.\n\n" +
                "Nothing is included in backups. On a new phone, pair again.",
        )
        Topic(
            "Files",
            "Each paired phone has an Auto-accept files setting, in its chat's menu. When it is off, " +
                "you choose whether to accept each file. Pairline keeps a copy of each file you send, so an " +
                "interrupted transfer can carry on later.",
        )
        Topic(
            "When the phone is locked",
            "While a phone is connected, Pairline keeps running in the background. Some phones stop apps soon " +
                "after the screen goes off, so Pairline also keeps this phone awake, which uses some battery. " +
                "To save it, turn off Stay connected when locked in a chat's menu: that chat may then disconnect " +
                "until you open Pairline again. A file that is moving always keeps the phone awake.",
        )
        Topic(
            "Open source",
            "Pairline is free software under the Mozilla Public License 2.0. It is built on open-source " +
                "libraries, among them the snow Noise library, RustCrypto's ML-KEM, BLAKE3, SQLCipher, " +
                "ZXing, JNA and Android Jetpack.",
        )
        TextButton(onClick = licences) { Text("Open-source licences") }
    }
}

@Composable
private fun Topic(title: String, body: String) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    Text(body)
}
