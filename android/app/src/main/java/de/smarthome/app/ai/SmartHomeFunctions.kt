package de.smarthome.app.ai

import com.exo.smai.agent.AppFunction
import com.exo.smai.agent.Example
import com.exo.smai.agent.FunctionRegistry
import com.exo.smai.agent.Param
import com.exo.smai.agent.ParamType

/**
 * Was der KI-Assistent im Haus tun kann. Umgesetzt in [AssistantViewModel],
 * das die Befehle ueber dieselbe Bluetooth-Verbindung schickt wie die Steuerungsseite.
 */
interface SmartHomeActions {
    fun lichtSchalten(an: Boolean): String
    fun lichtFarbe(farbe: String): String
    fun helligkeit(prozent: Int): String
    fun oeffnenSchliessen(objekt: String, aktion: String): String
    fun klima(modus: String, leistung: Int): String
    fun szene(name: String): String
    fun status(): String
}

// Feste Auswahllisten: die Grammatik erlaubt dem Modell nur diese Werte
val FARBEN = listOf(
    "warmweiss", "weiss", "rot", "gruen", "blau", "gelb", "orange", "lila", "pink", "tuerkis", "regenbogen",
)
val OBJEKTE = listOf("haustuer", "fenster_1", "fenster_2", "alle_fenster")
val AKTIONEN = listOf("oeffnen", "schliessen")
val KLIMA_MODI = listOf("heizen", "kuehlen", "aus")
val SZENEN = listOf("gute_nacht", "willkommen", "party")

const val ASSISTENT_INTRO =
    "Du bist der Sprachassistent eines Smart-Home-Modellhauses. Du steuerst Licht, Haustür, " +
        "zwei Fenster und Heizung/Kühlung über Funktionen."

/**
 * Die Funktionen fuer das Modell. Gute Beispiele sind fuer kleine Modelle wichtiger als
 * lange Beschreibungen. Prompt und Grammatik werden automatisch daraus erzeugt.
 */
fun smartHomeRegistry(a: SmartHomeActions) = FunctionRegistry(
    listOf(
        AppFunction(
            name = "licht_schalten",
            description = "Schaltet das Licht im Haus ein oder aus.",
            params = listOf(Param("an", ParamType.BOOLEAN, "true = an, false = aus")),
            examples = listOf(
                Example("Mach das Licht an", mapOf("an" to true)),
                Example("Licht aus bitte", mapOf("an" to false)),
            ),
        ) { args -> a.lichtSchalten(args["an"] as Boolean) },

        AppFunction(
            name = "licht_farbe",
            description = "Setzt die Farbe des Lichts. regenbogen = bunter Farbwechsel.",
            params = listOf(Param("farbe", ParamType.STRING, "Die Lichtfarbe", allowed = FARBEN)),
            examples = listOf(
                Example("Mach das Licht blau", mapOf("farbe" to "blau")),
                Example("Lass es in allen Farben leuchten", mapOf("farbe" to "regenbogen")),
            ),
        ) { args -> a.lichtFarbe(args["farbe"] as String) },

        AppFunction(
            name = "helligkeit",
            description = "Stellt die Helligkeit des Lichts in Prozent ein (0 bis 100).",
            params = listOf(Param("prozent", ParamType.INTEGER, "Helligkeit in Prozent")),
            examples = listOf(Example("Dimme das Licht auf 30 Prozent", mapOf("prozent" to 30))),
        ) { args -> a.helligkeit((args["prozent"] as Number).toInt()) },

        AppFunction(
            name = "oeffnen_schliessen",
            description = "Öffnet oder schließt die Haustür, Fenster 1, Fenster 2 oder alle Fenster. Ohne Nummer sind alle Fenster gemeint.",
            params = listOf(
                Param("objekt", ParamType.STRING, "Was bewegt wird", allowed = OBJEKTE),
                Param("aktion", ParamType.STRING, "oeffnen oder schliessen", allowed = AKTIONEN),
            ),
            examples = listOf(
                Example("Öffne die Haustür", mapOf("objekt" to "haustuer", "aktion" to "oeffnen")),
                Example("Mach die Fenster zu", mapOf("objekt" to "alle_fenster", "aktion" to "schliessen")),
                Example("Öffne das erste Fenster", mapOf("objekt" to "fenster_1", "aktion" to "oeffnen")),
                Example("Fenster zwei zu", mapOf("objekt" to "fenster_2", "aktion" to "schliessen")),
                Example("Lüften bitte", mapOf("objekt" to "alle_fenster", "aktion" to "oeffnen")),
            ),
        ) { args -> a.oeffnenSchliessen(args["objekt"] as String, args["aktion"] as String) },

        AppFunction(
            name = "klima",
            description = "Heizt oder kühlt das Haus oder schaltet Heizung/Kühlung aus.",
            params = listOf(
                Param("modus", ParamType.STRING, "heizen, kuehlen oder aus", allowed = KLIMA_MODI),
                Param("leistung", ParamType.INTEGER, "Leistung in Prozent von 10 bis 60, bei aus 0"),
            ),
            examples = listOf(
                Example("Mir ist kalt, heiz bitte", mapOf("modus" to "heizen", "leistung" to 40)),
                Example("Kühl das Haus auf höchster Stufe", mapOf("modus" to "kuehlen", "leistung" to 60)),
                Example("Schalte die Heizung aus", mapOf("modus" to "aus", "leistung" to 0)),
            ),
        ) { args -> a.klima(args["modus"] as String, (args["leistung"] as Number).toInt()) },

        AppFunction(
            name = "szene",
            description = "Startet eine Szene: gute_nacht (alles aus und zu), " +
                "willkommen (warmes Licht, Haustür auf), party (bunte Lichter).",
            params = listOf(Param("name", ParamType.STRING, "Die Szene", allowed = SZENEN)),
            examples = listOf(
                Example("Gute Nacht", mapOf("name" to "gute_nacht")),
                Example("Lass uns feiern", mapOf("name" to "party")),
            ),
        ) { args -> a.szene(args["name"] as String) },

        AppFunction(
            name = "status_abfragen",
            description = "Sagt, wie warm es im Haus ist und was gerade an oder offen ist.",
            examples = listOf(Example("Wie warm ist es gerade?", emptyMap())),
        ) { a.status() },
    ),
)
