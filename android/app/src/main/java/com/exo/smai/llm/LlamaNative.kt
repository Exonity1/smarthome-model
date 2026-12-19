package com.exo.smai.llm

/** Receives generated text in complete UTF-8 chunks. Return false to stop generation. */
fun interface PieceListener {
    fun onPiece(bytes: ByteArray): Boolean
}

/** Raw JNI bindings to app/src/main/cpp/smai_llm.cpp. Use [LlmEngine] instead of calling these directly. */
internal object LlamaNative {
    init {
        System.loadLibrary("smai")
        nativeInit()
    }

    external fun nativeInit()
    external fun nativeSystemInfo(): String
    external fun nativeLoadFromFd(fd: Int, offset: Long, nCtx: Int, nThreads: Int): Long
    external fun nativeLoadFromPath(path: String, nCtx: Int, nThreads: Int): Long
    external fun nativeFree(handle: Long)
    external fun nativeCancel(handle: Long)
    external fun nativeContextSize(handle: Long): Int
    external fun nativeCountTokens(handle: Long, text: ByteArray): Int
    external fun nativeFormatChat(
        handle: Long,
        roles: Array<String>,
        contents: Array<ByteArray>,
        addAssistant: Boolean,
    ): ByteArray

    external fun nativeGenerate(
        handle: Long,
        prompt: ByteArray,
        grammar: ByteArray?,
        maxTokens: Int,
        temperature: Float,
        seed: Int,
        listener: PieceListener?,
    ): ByteArray

    external fun nativeLastStats(handle: Long): String
}
