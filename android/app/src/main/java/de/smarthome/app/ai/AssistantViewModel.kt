package de.smarthome.app.ai

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.exo.smai.agent.AgentProgress
import com.exo.smai.agent.ToolAgent
import com.exo.smai.llm.LlmEngine
import com.exo.smai.llm.ModelLoader
import de.smarthome.app.ClimaMode
import de.smarthome.app.LedMode
import de.smarthome.app.SmartHomeViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

sealed interface ChatItem {
    val id: Long

    data class User(override val id: Long, val text: String) : ChatItem
    data class Assistant(override val id: Long, val text: String, val stats: String?) : ChatItem
    data class Tool(override val id: Long, val call: String, val result: String, val ok: Boolean, val stats: String?) : ChatItem
    data class Pending(override val id: Long, val label: String, val partialText: String?) : ChatItem
    data class Error(override val id: Long, val text: String) : ChatItem
}

enum class EngineState { LOADING, READY, BUSY, FAILED }

data class AssistantUiState(
    val engineState: EngineState = EngineState.LOADING,
    val status: String = "Lade KI-Modell …",
    val items: List<ChatItem> = emptyList(),
)

/**
 * KI-Assistent: Ein kleines Sprachmodell (llama.cpp, offline auf dem Handy) wandelt
 * Saetze in Funktionsaufrufe um. Die Funktionen steuern das Haus ueber [home], also
 * ueber dieselbe Bluetooth-Verbindung und denselben Zustand wie die Steuerungsseite.
 */
class AssistantViewModel(
    app: Application,
    private val home: SmartHomeViewModel,
) : AndroidViewModel(app), SmartHomeActions {

    private val _state = MutableStateFlow(AssistantUiState())
    val state: StateFlow<AssistantUiState> = _state.asStateFlow()

    /** Alle llama.cpp-Aufrufe laufen auf diesem einen Thread. */
    private val llmExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "llm").apply { priority = Thread.MAX_PRIORITY }
    }
    private val llmDispatcher = llmExecutor.asCoroutineDispatcher()

    private val registry = smartHomeRegistry(this)
    private var engine: LlmEngine? = null
    private var agent: ToolAgent? = null
    private val ids = AtomicLong()

    init {
        viewModelScope.launch(llmDispatcher) { loadModel() }
    }

    private fun loadModel() {
        val t0 = System.currentTimeMillis()
        try {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            val loaded = ModelLoader.load(getApplication(), CONTEXT_SIZE, threads)
            engine = loaded.engine
            Log.i(TAG, "system info: ${LlmEngine.systemInfo()}")
            setStatus(EngineState.LOADING, "Bereite Funktionen vor …")
            agent = ToolAgent(loaded.engine, registry, intro = ASSISTENT_INTRO).also { it.warmup() }
            val secs = (System.currentTimeMillis() - t0) / 1000.0
            setStatus(EngineState.READY, String.format(Locale.GERMANY, "Bereit · %.1f s · %d Threads", secs, threads))
        } catch (t: Throwable) {
            Log.e(TAG, "model load failed", t)
            setStatus(EngineState.FAILED, "KI-Modell nicht geladen")
            addItem(ChatItem.Error(ids.incrementAndGet(), t.message ?: t.toString()))
        }
    }

    fun send(text: String) {
        val msg = text.trim()
        val agent = agent ?: return
        if (msg.isEmpty() || _state.value.engineState != EngineState.READY) return

        addItem(ChatItem.User(ids.incrementAndGet(), msg))
        val pendingId = ids.incrementAndGet()
        addItem(ChatItem.Pending(pendingId, "denkt nach …", null))
        setStatus(EngineState.BUSY, "Generiere …")

        viewModelScope.launch(llmDispatcher) {
            val result = agent.run(msg) { progress ->
                val pending = when (progress) {
                    is AgentProgress.Thinking -> ChatItem.Pending(pendingId, "denkt nach …", null)
                    is AgentProgress.Calling ->
                        if (progress.functionName == registry.replyFunctionName) {
                            ChatItem.Pending(pendingId, "schreibt …", progress.partialText)
                        } else {
                            ChatItem.Pending(pendingId, "ruft ${progress.functionName} auf …", null)
                        }
                }
                replaceItem(pendingId, pending)
            }
            withContext(Dispatchers.Main) {
                val call = result.call
                val item: ChatItem = when {
                    call == null -> ChatItem.Error(pendingId, result.error ?: "Unbekannter Fehler")
                    call.name == registry.replyFunctionName ->
                        ChatItem.Assistant(pendingId, call.arguments["text"] as String, result.stats)
                    else -> {
                        val exec = registry.execute(call)
                        ChatItem.Tool(
                            id = pendingId,
                            call = call.display(),
                            result = exec.getOrElse { it.message ?: "Fehler" },
                            ok = exec.isSuccess,
                            stats = result.stats,
                        )
                    }
                }
                replaceItem(pendingId, item)
                setStatus(EngineState.READY, "Bereit")
            }
        }
    }

    fun stop() {
        engine?.cancel()
    }

    fun newChat() {
        if (_state.value.engineState == EngineState.BUSY) return
        viewModelScope.launch(llmDispatcher) {
            agent?.reset()
            _state.update { it.copy(items = emptyList()) }
        }
    }

    // ---------------------------------------------------------------------------------------------
    //  Smart-Home-Funktionen (werden auf dem Main-Thread aufgerufen)
    // ---------------------------------------------------------------------------------------------

    private fun requireConnected() {
        check(home.ui.value.connected) {
            "Nicht mit dem SmartHome verbunden – bitte auf der Seite „Steuerung“ verbinden."
        }
    }

    override fun lichtSchalten(an: Boolean): String {
        requireConnected()
        if (an) home.ledOn() else home.ledOff()
        return if (an) "Licht ist an." else "Licht ist aus."
    }

    override fun lichtFarbe(farbe: String): String {
        requireConnected()
        if (farbe == "regenbogen") {
            home.ledRainbow()
            return "Licht läuft im Regenbogen."
        }
        val (r, g, b) = FARB_RGB[farbe] ?: error("Unbekannte Farbe $farbe")
        home.ledColor(r, g, b)
        return "Licht ist jetzt ${anzeige(farbe)}."
    }

    override fun helligkeit(prozent: Int): String {
        requireConnected()
        val p = prozent.coerceIn(0, 100)
        if (p == 0) {
            home.ledOff()
            return "Licht ist aus."
        }
        home.ledBrightness((p * 255 / 100).coerceAtLeast(5))
        if (home.ui.value.ledMode == LedMode.OFF) home.ledOn()
        return "Helligkeit $p %."
    }

    override fun oeffnenSchliessen(objekt: String, aktion: String): String {
        requireConnected()
        val nummern = if (objekt == "alle_fenster") listOf(servoNummer("fenster_1"), servoNummer("fenster_2"))
                      else listOf(servoNummer(objekt))
        nummern.forEach { nr -> if (aktion == "oeffnen") home.servoOpen(nr) else home.servoClose(nr) }
        val verb = if (aktion == "oeffnen") "geöffnet" else "geschlossen"
        return "${anzeige(objekt)} ${if (objekt == "alle_fenster") "werden" else "wird"} $verb."
    }

    override fun klima(modus: String, leistung: Int): String {
        requireConnected()
        val max = home.ui.value.climaMaxPower
        val p = leistung.coerceIn(10, max)
        return when (modus) {
            "heizen" -> { home.clima(ClimaMode.HEAT, p); "Heizt mit $p %." }
            "kuehlen" -> { home.clima(ClimaMode.COOL, p); "Kühlt mit $p %." }
            else -> { home.clima(ClimaMode.OFF, 0); "Heizung/Kühlung ist aus." }
        }
    }

    override fun szene(name: String): String {
        requireConnected()
        return when (name) {
            "gute_nacht" -> {
                home.ledOff()
                home.clima(ClimaMode.OFF, 0)
                home.ui.value.servos.forEach { home.servoClose(it.nr) }
                "Gute Nacht: Licht aus, alles geschlossen, Klima aus."
            }
            "willkommen" -> {
                home.ledColor(255, 180, 100)
                home.ledBrightness(200)
                home.servoOpen(servoNummer("haustuer"))
                "Willkommen: warmes Licht an, Haustür offen."
            }
            "party" -> {
                home.ledRainbow()
                home.ledBrightness(255)
                "Party-Modus: Regenbogen auf voller Helligkeit."
            }
            else -> error("Unbekannte Szene $name")
        }
    }

    override fun status(): String {
        requireConnected()
        val s = home.ui.value
        val temp = when {
            s.temperatureError -> "Sensorfehler"
            s.temperature == null -> "unbekannt"
            else -> String.format(Locale.GERMANY, "%.1f °C", s.temperature)
        }
        val klima = when (s.climaMode) {
            ClimaMode.OFF -> "aus"
            ClimaMode.HEAT -> "heizt mit ${s.climaPower} %"
            ClimaMode.COOL -> "kühlt mit ${s.climaPower} %"
        }
        val licht = when (s.ledMode) {
            LedMode.OFF -> "aus"
            LedMode.ON -> "an"
            LedMode.RAINBOW -> "Regenbogen"
        }
        val offen = s.servos.filter { it.isOpen }.map { anzeige(schluessel(it.name)) }
        val tueren = if (offen.isEmpty()) "alles geschlossen" else "offen: ${offen.joinToString()}"
        return "Temperatur $temp · Klima $klima · Licht $licht · $tueren"
    }

    /** Servo-Nummer per Name aus dem ESP32-Zustand, sonst feste Reihenfolge. */
    private fun servoNummer(objekt: String): Int =
        home.ui.value.servos.firstOrNull { schluessel(it.name) == objekt }?.nr
            ?: (OBJEKTE.indexOf(objekt) + 1).takeIf { it > 0 }
            ?: error("Unbekanntes Objekt $objekt")

    // ---------------------------------------------------------------------------------------------

    private fun setStatus(s: EngineState, text: String) =
        _state.update { it.copy(engineState = s, status = text) }

    private fun addItem(item: ChatItem) = _state.update { it.copy(items = it.items + item) }

    private fun replaceItem(id: Long, item: ChatItem) =
        _state.update { st -> st.copy(items = st.items.map { if (it.id == id) item else it }) }

    override fun onCleared() {
        engine?.cancel()
        val e = engine
        engine = null
        agent = null
        // Speicher erst freigeben, wenn eine laufende Generierung beendet ist
        llmExecutor.execute { e?.close() }
        llmExecutor.shutdown()
        super.onCleared()
    }

    companion object {
        private const val TAG = "smarthome-ai"
        private const val CONTEXT_SIZE = 2048

        private val FARB_RGB = mapOf(
            "warmweiss" to Triple(255, 180, 100),
            "weiss" to Triple(255, 255, 255),
            "rot" to Triple(255, 0, 0),
            "gruen" to Triple(0, 255, 0),
            "blau" to Triple(0, 0, 255),
            "gelb" to Triple(255, 200, 0),
            "orange" to Triple(255, 100, 0),
            "lila" to Triple(180, 0, 255),
            "pink" to Triple(255, 40, 150),
            "tuerkis" to Triple(0, 200, 180),
        )

        private val ANZEIGE = mapOf(
            "warmweiss" to "warmweiß", "weiss" to "weiß", "gruen" to "grün", "tuerkis" to "türkis",
            "haustuer" to "Haustür", "fenster_1" to "Fenster 1", "fenster_2" to "Fenster 2", "alle_fenster" to "Alle Fenster",
        )

        fun anzeige(wert: String): String = ANZEIGE[wert] ?: wert

        /** "Fenster 1" -> "fenster_1", passend zu den Werten in OBJEKTE. */
        fun schluessel(name: String): String = name.trim().lowercase().replace(' ', '_')
    }
}
