package com.exo.smai.llm

import android.content.Context
import java.io.File
import java.io.FileNotFoundException

class ModelMissingException(message: String) : Exception(message)

/**
 * Finds and loads the GGUF model.
 *
 * Order:
 *  1. `<external files dir>/model.gguf` – optional override for quick model swaps without
 *     rebuilding the APK: `adb push my.gguf /sdcard/Android/data/com.exo.smai/files/model.gguf`
 *  2. `assets/model.gguf` inside the APK – loaded directly from the APK (no copy), because the
 *     asset is stored uncompressed (see `androidResources.noCompress` in build.gradle.kts)
 *  3. if the asset is compressed after all, it is copied once to internal storage
 */
object ModelLoader {
    const val MODEL_FILE = "model.gguf"

    data class Loaded(val engine: LlmEngine, val source: String)

    fun load(context: Context, contextSize: Int, threads: Int): Loaded {
        context.getExternalFilesDir(null)?.let { dir ->
            val override = File(dir, MODEL_FILE)
            if (override.isFile && override.length() > 0) {
                return Loaded(LlmEngine.loadFromPath(override.absolutePath, contextSize, threads), "Datei: ${override.path}")
            }
        }

        val assetExists = context.assets.list("")?.contains(MODEL_FILE) == true
        if (!assetExists) {
            throw ModelMissingException(
                "Kein Modell gefunden. Lege eine GGUF-Datei als app/src/main/assets/$MODEL_FILE ab und baue die App neu.",
            )
        }

        try {
            context.assets.openFd(MODEL_FILE).use { afd ->
                val engine = LlmEngine.loadFromFd(afd.parcelFileDescriptor.fd, afd.startOffset, contextSize, threads)
                return Loaded(engine, "APK-Asset (${afd.length / (1024 * 1024)} MB)")
            }
        } catch (e: FileNotFoundException) {
            // openFd() fails for compressed assets -> copy once to internal storage
            val target = File(context.filesDir, MODEL_FILE)
            if (!target.isFile) {
                val tmp = File(context.filesDir, "$MODEL_FILE.tmp")
                context.assets.open(MODEL_FILE).use { input -> tmp.outputStream().use { input.copyTo(it, 1 shl 20) } }
                check(tmp.renameTo(target)) { "Konnte Modell nicht kopieren" }
            }
            return Loaded(LlmEngine.loadFromPath(target.absolutePath, contextSize, threads), "Kopie im App-Speicher")
        }
    }
}
