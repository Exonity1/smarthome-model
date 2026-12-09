@file:OptIn(ExperimentalMaterial3Api::class)

package de.smarthome.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.smarthome.app.ClimaMode
import de.smarthome.app.LedMode
import de.smarthome.app.LogEntry
import de.smarthome.app.ServoState
import de.smarthome.app.SmartHomeViewModel
import de.smarthome.app.UiState
import de.smarthome.app.ble.ConnectionState
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun SmartHomeScreen(vm: SmartHomeViewModel, onConnect: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("SmartHome") },
                actions = {
                    ConnectionBadge(ui.connection)
                    if (ui.connected) {
                        IconButton(onClick = vm::refresh) {
                            Icon(Icons.Filled.Refresh, contentDescription = "Aktualisieren")
                        }
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!ui.connected) {
                item { ConnectCard(ui.connection, onConnect) }
            }
            item { OverviewCard(ui, onDisconnect = vm::disconnect) }
            item { LightCard(ui, vm) }
            item { ServoCard(ui, vm) }
            item { ClimaCard(ui, vm) }
            item { LogCard(ui.log) }
        }
    }
}

// ----------------------------------------------------------------------
//  Bausteine
// ----------------------------------------------------------------------

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            content()
        }
    }
}

@Composable
private fun ConnectionBadge(state: ConnectionState) {
    val (text, color) = when (state) {
        ConnectionState.CONNECTED -> "Verbunden" to Color(0xFF2E7D32)
        ConnectionState.CONNECTING -> "Verbinde…" to Color(0xFFF9A825)
        ConnectionState.SCANNING -> "Suche…" to Color(0xFFF9A825)
        ConnectionState.DISCONNECTED -> "Getrennt" to Color(0xFFC62828)
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(end = 8.dp)) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun ConnectCard(state: ConnectionState, onConnect: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Nicht verbunden", style = MaterialTheme.typography.titleLarge)
            Text("ESP32 einschalten und Bluetooth am Handy aktivieren.")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onConnect, enabled = state == ConnectionState.DISCONNECTED) {
                    Text("Mit SmartHome verbinden")
                }
                if (state == ConnectionState.SCANNING || state == ConnectionState.CONNECTING) {
                    Spacer(Modifier.width(12.dp))
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                }
            }
        }
    }
}

@Composable
private fun StatusTile(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }
    }
}

private fun formatTemp(t: Float?): String =
    if (t == null) "–" else String.format(Locale.GERMANY, "%.1f °C", t)

// ----------------------------------------------------------------------
//  Uebersicht
// ----------------------------------------------------------------------

@Composable
private fun OverviewCard(ui: UiState, onDisconnect: () -> Unit) {
    SectionCard("Übersicht") {
        val climaText = when (ui.climaMode) {
            ClimaMode.OFF -> "Aus"
            ClimaMode.HEAT -> "Heizen ${ui.climaPower} %"
            ClimaMode.COOL -> "Kühlen ${ui.climaPower} %"
        }
        val lightText = when (ui.ledMode) {
            LedMode.OFF -> "Aus"
            LedMode.ON -> "An"
            LedMode.RAINBOW -> "Regenbogen"
        }
        val door = ui.servos.firstOrNull { it.nr == 1 }
        val doorText = when {
            door == null -> "–"
            door.isOpen -> "Offen"
            else -> "Zu"
        }
        val nfcText = when {
            ui.nfcReady == false -> "Leser fehlt"
            ui.lastNfc == null -> if (ui.nfcReady == true) "Bereit" else "–"
            ui.lastNfcOk -> "Karte OK"
            else -> "Karte abgelehnt"
        }
        val tempText = if (ui.temperatureError) "Sensorfehler" else formatTemp(ui.temperature)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusTile("Temperatur", tempText, Modifier.weight(1f))
            StatusTile("Klima", climaText, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusTile("Licht", lightText, Modifier.weight(1f))
            StatusTile("Haustür", doorText, Modifier.weight(1f))
            StatusTile("NFC", nfcText, Modifier.weight(1f))
        }
        if (ui.connected) {
            TextButton(onClick = onDisconnect) { Text("Verbindung trennen") }
        }
    }
}

// ----------------------------------------------------------------------
//  Licht
// ----------------------------------------------------------------------

private data class Preset(val name: String, val r: Int, val g: Int, val b: Int)

private val PRESETS = listOf(
    Preset("Warmweiß", 255, 180, 100),
    Preset("Weiß", 255, 255, 255),
    Preset("Rot", 255, 0, 0),
    Preset("Grün", 0, 255, 0),
    Preset("Blau", 0, 0, 255),
    Preset("Lila", 180, 0, 255),
)

@Composable
private fun LightCard(ui: UiState, vm: SmartHomeViewModel) {
    val enabled = ui.connected
    SectionCard("Licht") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Licht an", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Switch(
                checked = ui.ledMode != LedMode.OFF,
                onCheckedChange = { if (it) vm.ledOn() else vm.ledOff() },
                enabled = enabled,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = ui.ledMode == LedMode.ON,
                onClick = vm::ledOn,
                label = { Text("Feste Farbe") },
                enabled = enabled,
            )
            FilterChip(
                selected = ui.ledMode == LedMode.RAINBOW,
                onClick = vm::ledRainbow,
                label = { Text("Regenbogen") },
                enabled = enabled,
            )
        }

        Text("Farbe", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PRESETS.forEach { p ->
                val selected = ui.ledMode == LedMode.ON &&
                    ui.ledR == p.r && ui.ledG == p.g && ui.ledB == p.b
                Box(
                    Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(Color(p.r, p.g, p.b))
                        .border(
                            width = if (selected) 3.dp else 1.dp,
                            color = if (selected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline,
                            shape = CircleShape,
                        )
                        .clickable(enabled = enabled) { vm.ledColor(p.r, p.g, p.b) }
                )
            }
        }

        var brightness by remember(ui.ledBrightness) { mutableFloatStateOf(ui.ledBrightness.toFloat()) }
        Text(
            "Helligkeit: ${(brightness * 100 / 255).roundToInt()} %",
            style = MaterialTheme.typography.labelLarge,
        )
        Slider(
            value = brightness,
            onValueChange = { brightness = it },
            onValueChangeFinished = { vm.ledBrightness(brightness.roundToInt()) },
            valueRange = 5f..255f,
            enabled = enabled,
        )
    }
}

// ----------------------------------------------------------------------
//  Tueren / Fenster
// ----------------------------------------------------------------------

@Composable
private fun ServoCard(ui: UiState, vm: SmartHomeViewModel) {
    SectionCard("Türen & Fenster") {
        if (ui.servos.isEmpty()) {
            Text("Noch keine Daten – bitte verbinden.")
        }
        ui.servos.forEachIndexed { index, servo ->
            if (index > 0) HorizontalDivider()
            ServoRow(servo, ui.connected, vm)
        }
    }
}

@Composable
private fun ServoRow(servo: ServoState, enabled: Boolean, vm: SmartHomeViewModel) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(servo.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Text(
                when {
                    servo.position == servo.openAngle -> "Offen"
                    servo.position == servo.closedAngle -> "Geschlossen"
                    else -> "${servo.position}°"
                },
                style = MaterialTheme.typography.labelLarge,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.servoOpen(servo.nr) }, enabled = enabled) { Text("Öffnen") }
            OutlinedButton(onClick = { vm.servoClose(servo.nr) }, enabled = enabled) { Text("Schließen") }
        }
        var angle by remember(servo.position) { mutableFloatStateOf(servo.position.toFloat()) }
        Slider(
            value = angle,
            onValueChange = { angle = it },
            onValueChangeFinished = { vm.servoAngle(servo.nr, angle.roundToInt()) },
            valueRange = 0f..180f,
            enabled = enabled,
        )
    }
}

// ----------------------------------------------------------------------
//  Klima
// ----------------------------------------------------------------------

@Composable
private fun ClimaCard(ui: UiState, vm: SmartHomeViewModel) {
    val enabled = ui.connected
    var power by remember { mutableFloatStateOf(30f) }
    LaunchedEffect(ui.climaPower) {
        if (ui.climaPower > 0) power = ui.climaPower.toFloat()
    }
    val maxPower = ui.climaMaxPower.coerceAtLeast(10).toFloat()

    SectionCard("Klima (Peltier)") {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                if (ui.temperatureError) "Sensorfehler" else formatTemp(ui.temperature),
                fontSize = 40.sp,
                fontWeight = FontWeight.Light,
                modifier = Modifier.weight(1f),
            )
        }
        TemperatureChart(ui.temperatureHistory)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = ui.climaMode == ClimaMode.OFF,
                onClick = { vm.clima(ClimaMode.OFF, 0) },
                label = { Text("Aus") },
                enabled = enabled,
            )
            FilterChip(
                selected = ui.climaMode == ClimaMode.HEAT,
                onClick = { vm.clima(ClimaMode.HEAT, power.roundToInt()) },
                label = { Text("Heizen") },
                enabled = enabled,
            )
            FilterChip(
                selected = ui.climaMode == ClimaMode.COOL,
                onClick = { vm.clima(ClimaMode.COOL, power.roundToInt()) },
                label = { Text("Kühlen") },
                enabled = enabled,
            )
        }

        Text("Leistung: ${power.roundToInt()} %", style = MaterialTheme.typography.labelLarge)
        Slider(
            value = power.coerceIn(10f, maxPower),
            onValueChange = { power = it },
            onValueChangeFinished = {
                if (ui.climaMode != ClimaMode.OFF) vm.clima(ui.climaMode, power.roundToInt())
            },
            valueRange = 10f..maxPower,
            enabled = enabled,
        )
        Text(
            "Schaltet bei über 45 °C am Kühlkörper automatisch ab.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun TemperatureChart(history: List<Float>) {
    val lineColor = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    if (history.size < 2) {
        Text("Temperaturverlauf erscheint nach dem Verbinden.", style = MaterialTheme.typography.bodySmall)
        return
    }
    val min = history.min()
    val max = history.max()
    Column {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(90.dp)
        ) {
            val lo = min - 1f
            val hi = max + 1f
            val stepX = size.width / (history.size - 1)
            drawLine(gridColor, start = androidx.compose.ui.geometry.Offset(0f, size.height),
                end = androidx.compose.ui.geometry.Offset(size.width, size.height), strokeWidth = 2f)
            val path = Path()
            history.forEachIndexed { i, t ->
                val x = i * stepX
                val y = size.height - (t - lo) / (hi - lo) * size.height
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, lineColor, style = Stroke(width = 5f))
        }
        Text(
            "Letzte ${history.size * 2} s · min ${formatTemp(min)} · max ${formatTemp(max)}",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

// ----------------------------------------------------------------------
//  Ereignisse
// ----------------------------------------------------------------------

@Composable
private fun LogCard(log: List<LogEntry>) {
    var showAll by remember { mutableStateOf(false) }
    SectionCard("Ereignisse") {
        if (log.isEmpty()) Text("Noch keine Ereignisse.")
        val shown = if (showAll) log else log.take(6)
        shown.forEach { e ->
            Row {
                Text(e.time, style = MaterialTheme.typography.bodySmall, modifier = Modifier.width(64.dp))
                Text(
                    e.text,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (e.important) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (e.important) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        if (log.size > 6) {
            TextButton(onClick = { showAll = !showAll }) {
                Text(if (showAll) "Weniger anzeigen" else "Alle anzeigen (${log.size})")
            }
        }
    }
}
