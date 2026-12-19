package com.exo.smai.agent

import com.exo.smai.llm.ChatMessage
import com.exo.smai.llm.LlmEngine

/** What the UI should show while the model is still writing. */
sealed interface AgentProgress {
    /** The model has not yet decided which function to call. */
    data class Thinking(val tokens: Int) : AgentProgress

    /** The model decided on a function; [partialText] is the streaming answer text for "antworten". */
    data class Calling(val functionName: String, val partialText: String?) : AgentProgress
}

data class AgentResult(
    val call: FunctionCall?,
    val rawOutput: String,
    val stats: String,
    val error: String? = null,
)

/**
 * Turns a user sentence into exactly one function call:
 *   system prompt (function list) + few-shot examples + recent history + user text
 *   -> grammar-constrained generation -> parsed + validated [FunctionCall]
 *
 * Blocking; call from a background thread.
 */
class ToolAgent(
    private val engine: LlmEngine,
    private val registry: FunctionRegistry,
    private val maxTokens: Int = 192,
    private val maxHistoryTurns: Int = 6,
    /** First sentence of the system prompt: who the assistant is. */
    private val intro: String = "Du bist der Assistent einer Android-App und steuerst die App über Funktionen.",
) {
    private val history = ArrayDeque<Pair<String, String>>() // user text -> assistant JSON
    private val grammar = registry.grammar()

    val systemPrompt: String = buildString {
        appendLine(intro)
        appendLine("Antworte IMMER mit genau einem JSON-Objekt der Form {\"name\": \"<funktion>\", \"arguments\": {...}}.")
        appendLine("Wenn der Nutzer etwas tun lassen will, rufe die passende Funktion mit den genannten Werten auf.")
        appendLine("Wenn keine Funktion passt, benutze \"${registry.replyFunctionName}\" und antworte kurz auf Deutsch.")
        appendLine()
        appendLine("Verfügbare Funktionen:")
        registry.functions.forEach { fn ->
            appendLine("- ${fn.signature()}: ${fn.description}")
            fn.params.forEach { p -> appendLine("    ${p.name}: ${p.description}") }
        }
    }.trim()

    /** Few-shot turns: tiny models follow examples much better than instructions. */
    private val fewShot: List<ChatMessage> = registry.functions.flatMap { fn ->
        fn.examples.flatMap { ex ->
            listOf(ChatMessage.user(ex.userSays), ChatMessage.assistant(FunctionCall(fn.name, ex.arguments).toJson()))
        }
    }

    fun reset() = history.clear()

    /**
     * Evaluates system prompt + examples once right after loading, so they sit in the KV cache
     * and the first real message only has to process the user's own words.
     */
    fun warmup() {
        val prefix = engine.formatChat(listOf(ChatMessage.system(systemPrompt)) + fewShot, addAssistantPrefix = false)
        engine.generate(prefix, maxTokens = 1)
    }

    fun run(userText: String, onProgress: (AgentProgress) -> Unit = {}): AgentResult {
        val prompt = buildPrompt(userText)
        val out = StringBuilder()
        var tokens = 0
        val raw = try {
            engine.generate(prompt, grammar = grammar, maxTokens = maxTokens, temperature = 0f) { piece ->
                out.append(piece)
                tokens++
                onProgress(progressFor(out))
                true
            }
        } catch (e: Exception) {
            return AgentResult(null, out.toString(), "", "Fehler bei der Generierung: ${e.message}")
        }
        val stats = engine.lastStats()

        val call = try {
            registry.parse(raw)
        } catch (e: Exception) {
            val reason = if (raw.isBlank()) "Abgebrochen" else "Ausgabe nicht verwertbar (${e.message})"
            return AgentResult(null, raw, stats, reason)
        }
        history.addLast(userText to call.toJson())
        while (history.size > maxHistoryTurns) history.removeFirst()
        return AgentResult(call, raw, stats)
    }

    private fun buildPrompt(userText: String): String {
        // Drop the oldest turns until prompt + answer fit into the context window.
        while (true) {
            val messages = buildList {
                add(ChatMessage.system(systemPrompt))
                addAll(fewShot)
                history.forEach { (u, a) -> add(ChatMessage.user(u)); add(ChatMessage.assistant(a)) }
                add(ChatMessage.user(userText))
            }
            val prompt = engine.formatChat(messages)
            if (history.isEmpty() || engine.countTokens(prompt) + maxTokens <= engine.contextSize) return prompt
            history.removeFirst()
        }
    }

    private fun progressFor(out: CharSequence): AgentProgress {
        val m = NAME_RE.find(out) ?: return AgentProgress.Thinking(out.length)
        val name = m.groupValues[1]
        val partial = if (name == registry.replyFunctionName) {
            TEXT_RE.find(out, m.range.last + 1)?.let { unescapePartial(out.substring(it.range.last + 1)) }
        } else null
        return AgentProgress.Calling(name, partial)
    }

    companion object {
        private val NAME_RE = Regex("""^\{ ?"name" ?: ?"([a-z0-9_]+)"""")
        private val TEXT_RE = Regex(""""text" ?: ?"""")

        /** Decodes the inside of a JSON string that may still be incomplete. */
        internal fun unescapePartial(s: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '"') break // end of string reached
                if (c != '\\') { sb.append(c); i++; continue }
                if (i + 1 >= s.length) break // dangling backslash: wait for more
                when (val n = s[i + 1]) {
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    'r' -> {}
                    'b', 'f' -> {}
                    'u' -> {
                        if (i + 6 > s.length) break
                        s.substring(i + 2, i + 6).toIntOrNull(16)?.let { sb.append(it.toChar()) }
                        i += 4
                    }
                    else -> sb.append(n)
                }
                i += 2
            }
            return sb.toString()
        }
    }
}
