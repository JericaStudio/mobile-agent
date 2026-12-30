package com.jerica.agent.model

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.random.Random

/**
 * Separate multimodal session. It deliberately does not share the text model's
 * KV cache because image chunks carry M-RoPE positions and image embeddings.
 */
class VisionEngine {
    private val mutex = Mutex()
    @Volatile private var handle: Long = 0L
    private var loadedModelPath: String? = null
    private var loadedMmprojPath: String? = null
    private var loadedGpuRequested: Boolean = false

    suspend fun load(
        modelPath: String,
        mmprojPath: String,
        nCtx: Int = 4096,
        nThreads: Int = 4,
        nBatch: Int = 512,
        useGpu: Boolean = false,
    ) = mutex.withLock {
        val model = File(modelPath)
        val mmproj = File(mmprojPath)
        require(model.isFile && model.length() > 0L) { "视觉语言模型文件不存在或为空" }
        require(mmproj.isFile && mmproj.length() > 0L) { "mmproj 文件不存在或为空" }
        if (handle != 0L && loadedModelPath == model.absolutePath &&
            loadedMmprojPath == mmproj.absolutePath && loadedGpuRequested == useGpu
        ) return@withLock

        freeLocked()
        LlamaRuntime.ensureBackend()
        val gpuAvailable = if (useGpu) LlamaNative.nativeGpuAvailable() else false
        val gpuLayers = if (gpuAvailable) -1 else 0
        android.util.Log.i(
            "JericaLlama",
            "vision_gpu_config requested=$useGpu backendAvailable=$gpuAvailable gpuLayers=$gpuLayers",
        )
        if (useGpu && !gpuAvailable) {
            android.util.Log.w(
                "JericaLlama",
                "Vision GPU requested but no GPU backend device is registered; vision will use CPU",
            )
        }
        val loaded = withContext(Dispatchers.IO + NonCancellable) {
            val h = try {
                VisionNative.nativeLoad(
                    modelPath = model.absolutePath,
                    mmprojPath = mmproj.absolutePath,
                    nCtx = nCtx.coerceIn(1024, 8192),
                    nThreads = nThreads.coerceIn(1, 8),
                    nBatch = nBatch.coerceIn(32, 1024),
                    nGpuLayers = gpuLayers,
                )
            } catch (gpuError: Throwable) {
                if (gpuLayers == 0) throw gpuError
                android.util.Log.w(
                    "JericaLlama",
                    "GPU vision load failed; retrying vision model on CPU: ${gpuError.message}",
                )
                VisionNative.nativeLoad(
                    modelPath = model.absolutePath,
                    mmprojPath = mmproj.absolutePath,
                    nCtx = nCtx.coerceIn(1024, 8192),
                    nThreads = nThreads.coerceIn(1, 8),
                    nBatch = nBatch.coerceIn(32, 1024),
                    nGpuLayers = 0,
                )
            }
            if (h != 0L) {
                handle = h
                loadedModelPath = model.absolutePath
                loadedMmprojPath = mmproj.absolutePath
                loadedGpuRequested = useGpu
            }
            h
        }
        check(loaded != 0L) { "视觉模型初始化失败" }
    }

    suspend fun generate(
        messages: List<ChatMessage>,
        imageJpeg: ByteArray,
        config: GenerationConfig = GenerationConfig(maxTokens = 256, temperature = 0.1f),
        onToken: ((String) -> Unit)? = null,
    ): String = mutex.withLock {
        check(handle != 0L) { "视觉模型尚未加载" }
        require(messages.any { it.role == "user" }) { "视觉请求缺少 user 消息" }
        require(imageJpeg.isNotEmpty()) { "屏幕截图为空" }
        val seed = if (config.seed >= 0) config.seed else Random.nextInt(0, Int.MAX_VALUE)
        withContext(Dispatchers.IO) {
            VisionNative.nativeGenerate(
                handle = handle,
                roles = messages.map { it.role }.toTypedArray(),
                contents = messages.map { it.content }.toTypedArray(),
                imageJpeg = imageJpeg,
                maxTokens = config.maxTokens.coerceIn(1, 512),
                temperature = config.temperature,
                topP = config.topP,
                topK = config.topK,
                repeatPenalty = config.repeatPenalty,
                seed = seed,
                callback = onToken?.let { sink -> TokenCallback(sink) },
            )
        }
    }

    fun cancel() {
        val current = handle
        if (current != 0L) runCatching { VisionNative.nativeCancel(current) }
    }

    suspend fun unload() = mutex.withLock { freeLocked() }

    private suspend fun freeLocked() {
        val old = handle
        handle = 0L
        loadedModelPath = null
        loadedMmprojPath = null
        loadedGpuRequested = false
        if (old != 0L) withContext(Dispatchers.IO + NonCancellable) { runCatching { VisionNative.nativeFree(old) } }
    }
}
