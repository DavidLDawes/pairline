// SPDX-License-Identifier: MPL-2.0
package io.github.davidldawes.pairline

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** One licence text, and what Pairline uses under it. */
data class Notice(val title: String, val usedBy: List<String>, val text: String)

/**
 * The licence notices, in two sections: the Rust core's (from cargo-about,
 * `assets/rust-licenses.json`, see `core/about.toml`) and the Android
 * libraries' (generated at build time by the AboutLibraries plugin, with texts
 * from `app/aboutlibraries/licenses`).
 */
fun loadNotices(context: Context): List<Pair<String, List<Notice>>> {
    val rust = JSONObject(context.assets.open("rust-licenses.json").bufferedReader().use { it.readText() })
        .getJSONArray("licenses").objects()
        .map { Notice(it.getString("name"), it.getJSONArray("usedBy").strings().distinct().sorted(), it.getString("text")) }

    val android = JSONObject(context.resources.openRawResource(R.raw.aboutlibraries).bufferedReader().use { it.readText() })
    val licences = android.getJSONObject("licenses")
    val users = linkedMapOf<String, MutableList<String>>()
    for (library in android.getJSONArray("libraries").objects()) {
        val name = "${library.getString("uniqueId")} ${library.optString("artifactVersion")}".trim()
        for (id in library.getJSONArray("licenses").strings()) users.getOrPut(id) { mutableListOf() } += name
    }
    val androidNotices = users.map { (id, libraries) ->
        val licence = licences.getJSONObject(id)
        Notice(licence.getString("name"), libraries.sorted(), licence.optString("content"))
    }.sortedByDescending { it.usedBy.size }

    return listOf("Rust core" to rust, "Android libraries" to androidNotices)
}

private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
private fun JSONArray.strings() = (0 until length()).map { getString(it) }

/** The open-source licences of everything Pairline is built from. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicencesScreen(back: () -> Unit) = Scaffold(
    topBar = { TopAppBar(navigationIcon = { BackButton(back) }, title = { Text("Open-source licences") }) },
) { padding ->
    val context = LocalContext.current
    val sections by produceState<List<Pair<String, List<Notice>>>?>(null) {
        value = withContext(Dispatchers.IO) { loadNotices(context.applicationContext) }
    }
    LazyColumn(
        Modifier.fillMaxSize().padding(padding),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Text(
                "Pairline is free software under the Mozilla Public License 2.0. It is built from these " +
                    "open-source libraries, used under the licences below.",
            )
        }
        sections?.forEach { (section, notices) ->
            item(key = section) { Text(section, style = MaterialTheme.typography.headlineSmall) }
            items(notices.size, key = { "$section/$it" }) { NoticeItem(notices[it]) }
        }
    }
}

@Composable
private fun NoticeItem(notice: Notice) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    var open by rememberSaveable { mutableStateOf(false) }
    Text(notice.title, style = MaterialTheme.typography.titleMedium)
    Text("Used by: " + notice.usedBy.joinToString(", "), style = MaterialTheme.typography.bodySmall)
    if (notice.text.isNotBlank()) {
        TextButton(onClick = { open = !open }) { Text(if (open) "Hide licence" else "Show licence") }
        if (open) Text(notice.text.trim('\n'), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
    }
}
