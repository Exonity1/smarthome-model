package de.smarthome.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.smarthome.app.ble.ConnectionState
import de.smarthome.app.ble.SmartHomeBle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs

enum class LedMode { OFF, ON, RAINBOW }
enum class ClimaMode { OFF, HEAT, COOL }

data class ServoState(
    val nr: Int,
    val name: String,
    val position: Int,
    val closedAngle: Int,
    val openAngle: Int,
) {
    val isOpen: Boolean get() = abs(position - openAngle) < abs(position - closedAngle)
}

data class LogEntry(val time: String, val text: String, val important: Boolean = false)

data class UiState(
    val connection: ConnectionState = ConnectionState.DISCONNECTED,
    // Licht
    val ledMode: LedMode = LedMode.OFF,
    val ledR: Int = 255,
    val ledG: Int = 180,
    val ledB: Int = 100,
    val ledBrightness: Int = 120,
    // Tueren / Fenster
    val servos: List<ServoState> = emptyList(),
    // Klima
    val climaMode: ClimaMode = ClimaMode.OFF,
    val climaPower: Int = 0,
    val climaMaxPower: Int = 60,
    val temperature: Float? = null,
    val temperatureError: Boolean = false,
    val temperatureHistory: List<Float> = emptyList(),
    // NFC / Haustuer
    val nfcReady: Boolean? = null,
    val lastNfc: String? = null,
    val lastNfcOk: Boolean = false,
    val doorOpen: Boolean = false,
    // Ereignisse
    val log: List<LogEntry> = emptyList(),
) {
    val connected: Boolean get() = connection == ConnectionState.CONNECTED
}

class SmartHomeViewModel(app: Application) : AndroidViewModel(app) {

    val ble = SmartHomeBle(app)

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")

    init {
        viewModelScope.launch {
            ble.state.collect { s -> _ui.update { it.copy(connection = s) } }
        }
        viewModelScope.launch {
            ble.lines.collect { handleLine(it) }
        }
        viewModelScope.launch {
            ble.events.collect { addLog(it) }
        }
    }

    // ------------------------------------------------------------------
    //  Befehle an den ESP32 (Format siehe PROTOKOLL.md)
    // ------------------------------------------------------------------

    fun connect() = ble.connect()
    fun disconnect() = ble.disconnect()
    fun refresh() = ble.send("STATUS")

    fun ledOn() = ble.send("LED:ON")
    fun ledOff() = ble.send("LED:OFF")
    fun ledRainbow() = ble.send("LED:RAINBOW")
    fun ledColor(r: Int, g: Int, b: Int) = ble.send("LED:$r,$g,$b")
    fun ledBrightness(value: Int) = ble.send("LED:BRIGHT:${value.coerceIn(0, 255)}")

    fun servoOpen(nr: Int) = ble.send("SERVO:$nr:AUF")
    fun servoClose(nr: Int) = ble.send("SERVO:$nr:ZU")
    fun servoAngle(nr: Int, angle: Int) = ble.send("SERVO:$nr:${angle.coerceIn(0, 180)}")

    fun clima(mode: ClimaMode, power: Int) {
        when (mode) {
            ClimaMode.OFF -> ble.send("CLIMA:OFF")
            ClimaMode.HEAT -> ble.send("CLIMA:HEAT:$power")
            ClimaMode.COOL -> ble.send("CLIMA:COOL:$power")
        }
    }

    override fun onCleared() {
        ble.disconnect()
        super.onCleared()
    }

    // ------------------------------------------------------------------
    //  Meldungen vom ESP32 auswerten
    // ------------------------------------------------------------------

    private fun handleLine(line: String) {
        val p = line.split(":")
        try {
            when (p[0]) {
                "LED" -> if (p.size >= 4) {
                    val rgb = p[2].split(",").map { it.toIntOrNull() }
                    _ui.update {
                        it.copy(
                            ledMode = when (p[1]) {
                                "ON" -> LedMode.ON
                                "RAINBOW" -> LedMode.RAINBOW
                                else -> LedMode.OFF
                            },
                            ledR = rgb.getOrNull(0) ?: it.ledR,
                            ledG = rgb.getOrNull(1) ?: it.ledG,
                            ledB = rgb.getOrNull(2) ?: it.ledB,
                            ledBrightness = p[3].toIntOrNull() ?: it.ledBrightness,
                        )
                    }
                }

                "SERVO" -> if (p.size >= 6) {
                    val nr = p[1].toIntOrNull() ?: return
                    val servo = ServoState(
                        nr = nr,
                        name = p.subList(5, p.size).joinToString(":"),
                        position = p[2].toIntOrNull() ?: 0,
                        closedAngle = p[3].toIntOrNull() ?: 0,
                        openAngle = p[4].toIntOrNull() ?: 90,
                    )
                    _ui.update { st ->
                        st.copy(servos = (st.servos.filter { it.nr != nr } + servo).sortedBy { it.nr })
                    }
                }

                "CLIMA" -> _ui.update {
                    it.copy(
                        climaMode = when (p.getOrNull(1)) {
                            "HEAT" -> ClimaMode.HEAT
                            "COOL" -> ClimaMode.COOL
                            else -> ClimaMode.OFF
                        },
                        climaPower = p.getOrNull(2)?.toIntOrNull() ?: 0,
                        climaMaxPower = p.getOrNull(3)?.toIntOrNull() ?: it.climaMaxPower,
                    )
                }

                "TEMP" -> {
                    val t = p.getOrNull(1)?.toFloatOrNull()
                    _ui.update {
                        if (t == null) it.copy(temperature = null, temperatureError = true)
                        else it.copy(
                            temperature = t,
                            temperatureError = false,
                            temperatureHistory = (it.temperatureHistory + t).takeLast(90),
                        )
                    }
                }

                "NFC" -> when (p.getOrNull(1)) {
                    "READY" -> _ui.update { it.copy(nfcReady = true) }
                    "MISSING" -> {
                        _ui.update { it.copy(nfcReady = false) }
                        addLog("NFC-Leser nicht gefunden", important = true)
                    }
                    "OK" -> {
                        _ui.update { it.copy(lastNfc = p.getOrNull(2), lastNfcOk = true) }
                        addLog("Erlaubte Karte ${p.getOrNull(2) ?: ""} erkannt", important = true)
                    }
                    "DENIED" -> {
                        _ui.update { it.copy(lastNfc = p.getOrNull(2), lastNfcOk = false) }
                        addLog("Unbekannte Karte ${p.getOrNull(2) ?: ""} abgelehnt", important = true)
                    }
                }

                "DOOR" -> {
                    val open = p.getOrNull(1) == "OPEN"
                    _ui.update { it.copy(doorOpen = open) }
                    addLog(if (open) "Haustür geöffnet" else "Haustür geschlossen")
                }

                "ERR" -> addLog(
                    when (p.getOrNull(1)) {
                        "OVERHEAT" -> "Notabschaltung: Kühlkörper zu heiß"
                        "SENSOR" -> "Temperatursensor liefert keine gültigen Werte"
                        "UNKNOWN" -> "ESP32 kennt den Befehl nicht: ${p.drop(2).joinToString(":")}"
                        "FORMAT" -> "Befehl falsch formatiert: ${p.drop(2).joinToString(":")}"
                        else -> "Fehler: $line"
                    },
                    important = true,
                )
            }
        } catch (_: Exception) {
            addLog("Unbekannte Meldung: $line")
        }
    }

    private fun addLog(text: String, important: Boolean = false) {
        val entry = LogEntry(LocalTime.now().format(timeFormat), text, important)
        _ui.update { it.copy(log = (listOf(entry) + it.log).take(40)) }
    }
}
