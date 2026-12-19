package com.exo.smai.llm

import java.io.Closeable

data class ChatMessage(val role: String, val content: String) {
    companion object {
        fun system(text: String) = ChatMessage("system", text)
        fun user(text: String) = ChatMessage("user", text)
        fun assistant(text: String) = ChatMessage("assistant", text)
    }
}

/**
 * Thin, blocking wrapper around one loaded llama.cpp model + context.
 * Not thread-safe for concurrent generate() calls: run everything on one background thread.
 * [cancel] may be called from any thread.
 */
class LlmEngine private constructor(private var handle: Long) : Closeable {

    companion object {
        /** Load a GGUF that sits uncompressed inside another file (e.g. an APK asset) at [offset]. */
        fun loadFromFd(fd: Int, offset: Long, contextSize: Int, threads: Int): LlmEngine =
            LlmEngine(LlamaNative.nativeLoadFromFd(fd, offset, contextSize, threads))

        fun loadFromPath(path: String, contextSize: Int, threads: Int): LlmEngine =
            LlmEngine(LlamaNative.nativeLoadFromPath(path, contextSize, threads))

        fun systemInfo(): String = LlamaNative.nativeSystemInfo()
    }

    val contextSize: Int get() = LlamaNative.nativeContextSize(checkHandle())

    /** Applies the chat template stored in the model file. */
    fun formatChat(messages: List<ChatMessage>, addAssistantPrefix: Boolean = true): String {
        val bytes = LlamaNative.nativeFormatChat(
            checkHandle(),
            messages.map { it.role }.toTypedArray(),
            messages.map { it.content.toByteArray(Charsets.UTF_8) }.toTypedArray(),
            addAssistantPrefix,
        )
        return String(bytes, Charsets.UTF_8)
    }

    fun countTokens(text: String): Int =
        LlamaNative.nativeCountTokens(checkHandle(), text.toByteArray(Charsets.UTF_8))

    /**
     * Generates a completion for an already formatted [prompt].
     * @param grammar optional GBNF grammar that the output must follow
     * @param onText called with every new piece of text; return false to stop early
     */
    fun generate(
        prompt: String,
        grammar: String? = null,
        maxTokens: Int = 256,
        temperature: Float = 0f,
        seed: Int = 42,
        onText: ((String) -> Boolean)? = null,
    ): String {
        val listener = onText?.let { cb -> PieceListener { bytes -> cb(String(bytes, Charsets.UTF_8)) } }
        val out = LlamaNative.nativeGenerate(
            checkHandle(),
            prompt.toByteArray(Charsets.UTF_8),
            grammar?.toByteArray(Charsets.UTF_8),
            maxTokens,
            temperature,
            seed,
            listener,
        )
        return String(out, Charsets.UTF_8)
    }

    fun cancel() {
        if (handle != 0L) LlamaNative.nativeCancel(handle)
    }

    /** Human readable timing of the last generate() call. */
    fun lastStats(): String = LlamaNative.nativeLastStats(checkHandle())

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) LlamaNative.nativeFree(h)
    }

    private fun checkHandle(): Long {
        check(handle != 0L) { "LlmEngine wurde bereits geschlossen" }
        return handle
    }
}
