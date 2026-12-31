package com.jerica.agent.model

/** JNI bridge for Qwen3-VL / libmtmd. Images are passed as encoded JPEG bytes. */
object VisionNative {
    init {
        System.loadLibrary("jerica_llama")
    }

    external fun nativeLoad(
        modelPath: String,
        mmprojPath: String,
        nCtx: Int,
        nThreads: Int,
        nBatch: Int,
        nGpuLayers: Int,
    ): Long

    external fun nativeFree(handle: Long)
    external fun nativeCancel(handle: Long)

    external fun nativeGenerate(
        handle: Long,
        roles: Array<String>,
        contents: Array<String>,
        imageJpeg: ByteArray,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
        seed: Int,
        callback: TokenCallback?,
    ): String
}
