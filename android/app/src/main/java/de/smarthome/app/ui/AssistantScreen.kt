@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package de.smarthome.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.smarthome.app.UiState
import de.smarthome.app.ai.AssistantUiState
import de.smarthome.app.ai.ChatItem
import de.smarthome.app.ai.EngineState
import de.smarthome.app.ble.ConnectionState
import java.util.Locale

private val SUGGESTIONS = listOf(
    "Mach das Licht blau",
    "Mach die Fenster auf",
    "Mir ist kalt, heiz bitte",
    "Wie warm ist es?",
    "Gute Nacht",
    "Lass uns feiern",
)

@Composable
fun AssistantScreen(
    state: AssistantUiState,
    home: UiState,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onNewChat: () -> Unit,
    onConnect: () -> Unit,
) {
    var input by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val busy = state.engineState == EngineState.BUSY
    val ready = state.engineState == EngineState.READY

    // neueste Nachricht sichtbar halten, auch waehrend sie noch geschrieben wird
    val last = state.items.lastOrNull()
    LaunchedEffect(state.items.size, (last as? ChatItem.Pending)?.partialText?.length) {
        if (state.items.isNotEmpty()) listState.animateScrollToItem(state.items.lastIndex)
    }

    fun submit(text: String) {
        if (text.isNotBlank() && ready) {
            onSend(text)
            input = ""
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Assistent", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Lokale KI · ${state.status}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                actions = {
                    TextButton(onClick = onNewChat, enabled = !busy && state.items.isNotEmpty()) { Text("Neu") }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding(),
        ) {
            HomeStatusBar(home, onConnect)

            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                when {
                    state.engineState == EngineState.LOADING && state.items.isEmpty() -> LoadingHint(state.status)
                    state.items.isEmpty() -> Suggestions(enabled = ready, onPick = { submit(it) })
                    else -> LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.items, key = { it.id }) { ChatRow(it) }
                    }
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            when {
                                ready || busy -> "Was soll das Haus tun?"
                                state.engineState == EngineState.FAILED -> "KI-Modell fehlt"
                                else -> "Warte auf KI-Modell …"
                            }
                        )
                    },
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submit(input) }),
                )
                Spacer(Modifier.width(8.dp))
                if (busy) {
                    OutlinedButton(onClick = onStop) { Text("Stopp") }
                } else {
                    Button(onClick = { submit(input) }, enabled = ready && input.isNotBlank()) { Text("Senden") }
                }
            }
        }
    }
}

/** Zeigt Verbindung und Temperatur, damit man sieht, ob die Befehle ankommen koennen. */
@Composable
private fun HomeStatusBar(home: UiState, onConnect: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val (text, color) = when (home.connection) {
                ConnectionState.CONNECTED -> "SmartHome verbunden" to Color(0xFF2E7D32)
                ConnectionState.SCANNING, ConnectionState.CONNECTING -> "Verbinde …" to Color(0xFFF9A825)
                ConnectionState.DISCONNECTED -> "Nicht verbunden" to Color(0xFFC62828)
            }
            Box(
                Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Spacer(Modifier.width(8.dp))
            val temp = home.temperature?.let { String.format(Locale.GERMANY, " · %.1f °C", it) } ?: ""
            Text(
                text + temp,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (home.connection == ConnectionState.DISCONNECTED) {
                TextButton(onClick = onConnect) { Text("Verbinden") }
            }
        }
    }
}

@Composable
private fun LoadingHint(status: String) {
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.size(12.dp))
        Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            "Das KI-Modell wird beim ersten Start geladen, das dauert ein paar Sekunden.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Suggestions(enabled: Boolean, onPick: (String) -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.Bottom,
    ) {
        Text("Sag dem Haus, was es tun soll, zum Beispiel:", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.size(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SUGGESTIONS.forEach { s ->
                SuggestionChip(onClick = { onPick(s) }, label = { Text(s) }, enabled = enabled)
            }
        }
    }
}

@Composable
private fun ChatRow(item: ChatItem) {
    when (item) {
        is ChatItem.User -> Bubble(item.text, fromUser = true)
        is ChatItem.Assistant -> Bubble(item.text, fromUser = false, footer = item.stats)
        is ChatItem.Pending -> Bubble(
            text = item.partialText?.takeIf { it.isNotEmpty() } ?: item.label,
            fromUser = false,
            footer = if (item.partialText != null) item.label else null,
            dim = item.partialText.isNullOrEmpty(),
        )
        is ChatItem.Tool -> ToolCard(item)
        is ChatItem.Error -> Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(item.text, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}

@Composable
private fun Bubble(text: String, fromUser: Boolean, footer: String? = null, dim: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (fromUser) Arrangement.End else Arrangement.Start) {
        Surface(
            color = if (fromUser) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
            contentColor = if (fromUser) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text(text, color = if (dim) MaterialTheme.colorScheme.outline else Color.Unspecified)
                if (footer != null) {
                    Text(footer, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                }
            }
        }
    }
}

@Composable
private fun ToolCard(item: ChatItem.Tool) {
    Surface(
        color = if (item.ok) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.errorContainer,
        contentColor = if (item.ok) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onErrorContainer,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text((if (item.ok) "✓ " else "✗ ") + item.result, fontWeight = FontWeight.Medium)
            Spacer(Modifier.size(2.dp))
            Text(item.call, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            if (item.stats != null) {
                Text(item.stats, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
            }
        }
    }
}
