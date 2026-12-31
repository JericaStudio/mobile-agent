package com.jerica.agent.model

/**
 * Thin JNI surface for the bundled llama.cpp build. Every method here is
 * implemented in `app/src/main/cpp/llama_jni.cpp`.
 */
object LlamaNative {
    init {
        System.loadLibrary("jerica_llama")
    }

    external fun nativeBackendInit()
    external fun nativeGpuAvailable(): Boolean

    /** Runtime-only diagnostic; this does not enable GPU inference. */
    external fun nativeOpenClProbe(): String

    external fun nativeLoadModel(
        path: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        nGpuLayers: Int,
        useMmap: Boolean,
        useMlock: Boolean,
    ): Long

    external fun nativeFree(handle: Long)

    external fun nativeContextSize(handle: Long): Int

    external fun nativeLastPromptTokenCount(handle: Long): Int

    external fun nativeCancel(handle: Long)

    external fun nativeChatTemplate(
        handle: Long,
        roles: Array<String>,
        contents: Array<String>,
        addAssistant: Boolean,
    ): String?

    external fun nativeTokenCount(
        handle: Long,
        text: String,
        addSpecial: Boolean,
        parseSpecial: Boolean,
    ): Int

    external fun nativeGenerate(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        minP: Float,
        repeatPenalty: Float,
        seed: Int,
        callback: TokenCallback?,
    ): String
}

fun interface TokenCallback {
    fun onToken(token: String)
}
