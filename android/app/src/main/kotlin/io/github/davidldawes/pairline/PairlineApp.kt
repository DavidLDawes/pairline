// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.serialization.Serializable

@Serializable
data object ChatsKey : NavKey

@Serializable
data class ChatKey(val peer: String) : NavKey

@Serializable
data object PairKey : NavKey

@Serializable
data object ThisPhoneKey : NavKey

@Serializable
data object AboutKey : NavKey

@Serializable
data object LicencesKey : NavKey

/** The app's screens. Each shows the view model's notices as snackbars. */
@Composable
fun PairlineApp(
    model: Messenger,
    lanAllowed: Boolean,
    onAllowLan: () -> Unit,
    onScan: () -> Unit,
    onHotspot: () -> Unit,
    /** Whether the pairing screen is showing. */
    onPairing: (Boolean) -> Unit,
    /** A chat to open now, from a notification; [onOpened] once it is. */
    openPeer: String? = null,
    onOpened: () -> Unit = {},
) {
    val state by model.state.collectAsStateWithLifecycle()
    val backStack = rememberNavBackStack(ChatsKey)
    val snackbar = remember { SnackbarHostState() }
    val back: () -> Unit = { if (backStack.size > 1) backStack.removeAt(backStack.lastIndex) }

    state.notice?.let { notice ->
        LaunchedEffect(notice) {
            snackbar.showSnackbar(notice, actionLabel = "Dismiss", duration = SnackbarDuration.Long)
            model.dismissNotice()
        }
    }

    // However the user left it, a notification included: the code must not go on working unseen.
    val pairing = PairKey in backStack
    LaunchedEffect(pairing) { if (!pairing) model.cancelPairing() }
    SideEffect { onPairing(pairing) }

    openPeer?.let { peer ->
        LaunchedEffect(peer) {
            while (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
            backStack.add(ChatKey(peer))
            onOpened()
        }
    }

    NavDisplay(
        backStack = backStack,
        onBack = back,
        entryProvider = entryProvider {
            entry<ChatsKey> {
                ChatsScreen(
                    state, snackbar, lanAllowed, onAllowLan,
                    open = { backStack.add(ChatKey(it)) },
                    pair = { backStack.add(PairKey) },
                    thisPhone = { backStack.add(ThisPhoneKey) },
                    about = { backStack.add(AboutKey) },
                    endHotspot = model::endHotspot,
                )
            }
            entry<ChatKey> { key -> ChatScreen(key.peer, state, model, snackbar, back) }
            entry<PairKey> {
                PairScreen(
                    state, model, snackbar, onScan, onHotspot, back,
                    opened = { peer ->
                        back()
                        backStack.add(ChatKey(peer))
                    },
                )
            }
            entry<ThisPhoneKey> { ThisPhoneScreen(state, back, model::useInternet) }
            entry<AboutKey> { AboutScreen(back, licences = { backStack.add(LicencesKey) }) }
            entry<LicencesKey> { LicencesScreen(back) }
        },
    )
}

@Composable
fun BackButton(back: () -> Unit) = IconButton(onClick = back) {
    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
}

/** Where a peer stands, in words. */
fun peerStatus(key: String, state: UiState): String = when (key) {
    in state.connected -> "Connected"
    in state.peers.filter { it.unpaired }.map { it.key } -> "Unpaired"
    in state.refusedBy -> "Disconnected by the other phone"
    in state.connecting -> "Connecting…"
    in state.nearby -> "On this network"
    else -> "Not seen on this network"
}

/** A time of day for today's texts, otherwise a short date. */
fun shortTime(ms: Long, withDate: Boolean = false): String {
    val zone = ZoneId.systemDefault()
    val at = Instant.ofEpochMilli(ms).atZone(zone)
    val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(at)
    if (at.toLocalDate() == LocalDate.now(zone)) return time
    val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).format(at)
    return if (withDate) "$date $time" else date
}
