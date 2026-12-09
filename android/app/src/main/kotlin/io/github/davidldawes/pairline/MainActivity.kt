// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.davidldawes.pairline.core.deviceId
import io.github.davidldawes.pairline.data.IdentityStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Phase 1 skeleton: proves the Rust core loads and the identity is created
 * and stored through the Keystore. Pairing and chat screens come next.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val identities = IdentityStore(applicationContext)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Home(identities)
                }
            }
        }
    }
}

@Composable
private fun Home(identities: IdentityStore) {
    var status by remember { mutableStateOf("Loading identity…") }
    LaunchedEffect(Unit) {
        status = withContext(Dispatchers.IO) {
            runCatching {
                val identity = identities.loadOrCreate()
                identity.privateKey.fill(0)
                "Device ID\n" + deviceId(identity.publicKey).toHex()
            }.getOrElse { "Could not load identity: ${it.message}" }
        }
    }
    Column(
        modifier = Modifier.padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Pairline", style = MaterialTheme.typography.headlineMedium)
        Text(status, style = MaterialTheme.typography.bodyLarge)
    }
}

private fun ByteArray.toHex(): String =
    joinToString("") { "%02x".format(it) }.chunked(4).joinToString(" ")
