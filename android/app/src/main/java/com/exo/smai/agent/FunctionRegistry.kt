package com.exo.smai.agent

import org.json.JSONObject

enum class ParamType(val label: String) {
    INTEGER("Ganzzahl"),
    NUMBER("Zahl"),
    STRING("Text"),
    BOOLEAN("true/false"),
}

data class Param(
    val name: String,
    val type: ParamType,
    val description: String,
    /** Optional fixed set of allowed values (only for STRING). */
    val allowed: List<String>? = null,
)

/** An example used for few-shot prompting: what the user says and the arguments the model should produce. */
data class Example(val userSays: String, val arguments: Map<String, Any>)

/**
 * A function the model may call. [handler] receives the already type-checked arguments
 * and returns a short result text that is shown in the chat.
 */
class AppFunction(
    val name: String,
    val description: String,
    val params: List<Param> = emptyList(),
    val examples: List<Example> = emptyList(),
    val handler: (Map<String, Any>) -> String,
) {
    init {
        require(NAME_RE.matches(name)) { "Funktionsname '$name' muss [a-z][a-z0-9_]* sein" }
        params.forEach { require(NAME_RE.matches(it.name)) { "Parametername '${it.name}' muss [a-z][a-z0-9_]* sein" } }
    }

    fun signature(): String = params.joinToString(", ", "$name(", ")") { p ->
        val type = p.allowed?.joinToString(" | ") { "\"$it\"" } ?: p.type.label
        "${p.name}: $type"
    }

    companion object {
        private val NAME_RE = Regex("[a-z][a-z0-9_]*")
    }
}

data class FunctionCall(val name: String, val arguments: Map<String, Any>) {
    fun display(): String = arguments.entries.joinToString(", ", "$name(", ")") { (k, v) ->
        if (v is String) "$k = \"$v\"" else "$k = $v"
    }

    /**
     * Same JSON shape (and spacing) the model is taught to produce; used for few-shot examples and
     * to put the call back into the chat history. Built by hand to keep the key order stable.
     */
    fun toJson(): String {
        val args = arguments.entries.joinToString(", ", "{", "}") { (k, v) ->
            JSONObject.quote(k) + ": " + if (v is String) JSONObject.quote(v) else v.toString()
        }
        return "{\"name\": ${JSONObject.quote(name)}, \"arguments\": $args}"
    }
}

class FunctionRegistry(functions: List<AppFunction>) {

    /** Name of the built-in pseudo function used for normal chat answers. */
    val replyFunctionName = "antworten"

    val functions: List<AppFunction> = functions + AppFunction(
        name = replyFunctionName,
        description = "Normale Antwort an den Nutzer, wenn keine andere Funktion passt (Fragen, Smalltalk, Rückfragen).",
        params = listOf(Param("text", ParamType.STRING, "Die Antwort")),
        examples = listOf(
            Example("Hallo, was kannst du?", mapOf("text" to "Hallo! Ich kann Funktionen der App für dich ausführen. Sag mir einfach, was ich tun soll.")),
        ),
        handler = { it["text"] as String },
    )

    init {
        require(this.functions.map { it.name }.toSet().size == this.functions.size) { "Doppelte Funktionsnamen" }
    }

    operator fun get(name: String): AppFunction? = functions.firstOrNull { it.name == name }

    /**
     * Parses the model output. Thanks to the grammar it is always well-formed JSON, but the
     * arguments are still validated so a handler never sees wrong types.
     */
    fun parse(output: String): FunctionCall {
        val obj = JSONObject(output.trim())
        val name = obj.getString("name")
        val fn = this[name] ?: throw IllegalArgumentException("Unbekannte Funktion '$name'")
        val argsObj = obj.optJSONObject("arguments") ?: JSONObject()
        val args = LinkedHashMap<String, Any>()
        for (p in fn.params) {
            if (!argsObj.has(p.name)) throw IllegalArgumentException("Parameter '${p.name}' fehlt")
            val raw = argsObj.get(p.name)
            args[p.name] = when (p.type) {
                ParamType.INTEGER -> (raw as? Number)?.toLong()?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else it }
                    ?: throw IllegalArgumentException("'${p.name}' ist keine Ganzzahl")
                ParamType.NUMBER -> (raw as? Number)?.toDouble()
                    ?: throw IllegalArgumentException("'${p.name}' ist keine Zahl")
                ParamType.BOOLEAN -> raw as? Boolean
                    ?: throw IllegalArgumentException("'${p.name}' ist kein Boolean")
                ParamType.STRING -> (raw as? String)?.also { s ->
                    if (p.allowed != null && s !in p.allowed) throw IllegalArgumentException("'$s' ist für '${p.name}' nicht erlaubt")
                } ?: throw IllegalArgumentException("'${p.name}' ist kein Text")
            }
        }
        return FunctionCall(name, args)
    }

    /** Runs the handler; exceptions become an error text instead of crashing the app. */
    fun execute(call: FunctionCall): Result<String> {
        val fn = this[call.name] ?: return Result.failure(IllegalArgumentException("Unbekannte Funktion '${call.name}'"))
        return runCatching { fn.handler(call.arguments) }
    }

    // ---------------------------------------------------------------------------------------------
    // GBNF grammar: the model can ONLY produce {"name": "<one of the functions>", "arguments": {...}}
    // with exactly the declared parameters and correctly typed values.
    // ---------------------------------------------------------------------------------------------
    fun grammar(): String = buildString {
        appendLine("root ::= " + functions.indices.joinToString(" | ") { "call$it" })
        functions.forEachIndexed { i, fn ->
            val args = if (fn.params.isEmpty()) {
                "\"{\" ws \"}\""
            } else {
                fn.params.joinToString(" ws \",\" ws ", prefix = "\"{\" ws ", postfix = " ws \"}\"") { p ->
                    "${lit("\"${p.name}\"")} ws \":\" ws ${valueRule(p)}"
                }
            }
            appendLine(
                "call$i ::= \"{\" ws ${lit("\"name\"")} ws \":\" ws ${lit("\"${fn.name}\"")} ws \",\" ws " +
                    "${lit("\"arguments\"")} ws \":\" ws $args ws \"}\"",
            )
        }
        appendLine("""integer ::= "-"? ([0-9] | [1-9] [0-9]{0,9})""")
        appendLine("""number ::= "-"? ([0-9] | [1-9] [0-9]{0,9}) ("." [0-9]{1,6})?""")
        appendLine("""boolean ::= "true" | "false"""")
        appendLine("""string ::= "\"" char* "\""""")
        appendLine("""char ::= [^"\\\x7F\x00-\x1F] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F]{4})""")
        appendLine("""ws ::= " "?""")
    }

    private fun valueRule(p: Param): String = when {
        p.allowed != null -> "(" + p.allowed.joinToString(" | ") { lit(JSONObject.quote(it)) } + ")"
        p.type == ParamType.INTEGER -> "integer"
        p.type == ParamType.NUMBER -> "number"
        p.type == ParamType.BOOLEAN -> "boolean"
        else -> "string"
    }

    /** GBNF string literal for arbitrary text. */
    private fun lit(text: String): String = buildString {
        append('"')
        for (c in text) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
        append('"')
    }
}
