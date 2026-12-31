package com.jerica.agent.model

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import com.jerica.agent.core.AppSettings
import com.jerica.agent.core.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException
import kotlin.random.Random

enum class ModelRole(
    val key: String,
    val displayName: String,
    val purpose: String,
) {
    PRIMARY("primary", "主模型", "负责任务规划与每一步操作决策"),
    SECONDARY("secondary", "副模型", "负责屏幕元素筛选、结果验收与卡点分析"),
    VISION("vision", "视觉模型", "通过截图识别手机屏幕"),
    VISION_PROJECTOR("vision_mmproj", "视觉投影模型", "Qwen3-VL 的 mmproj 图像编码文件"),
}

fun AppSettings.pathFor(role: ModelRole): String? = when (role) {
    ModelRole.PRIMARY -> primaryModelPath
    ModelRole.SECONDARY -> secondaryModelPath
    ModelRole.VISION -> visionModelPath
    ModelRole.VISION_PROJECTOR -> visionMmprojPath
}

fun AppSettings.nameFor(role: ModelRole): String? = when (role) {
    ModelRole.PRIMARY -> primaryModelName
    ModelRole.SECONDARY -> secondaryModelName
    ModelRole.VISION -> visionModelName
    ModelRole.VISION_PROJECTOR -> visionMmprojName
}

fun AppSettings.contextFor(role: ModelRole): Int = when (role) {
    ModelRole.PRIMARY -> primaryContext
    ModelRole.SECONDARY -> secondaryContext
    ModelRole.VISION, ModelRole.VISION_PROJECTOR -> 4096
}

sealed interface ModelStatus {
    data object NotConfigured : ModelStatus
    data class Unloaded(val file: File) : ModelStatus
    data class Loading(val file: File) : ModelStatus
    data class Ready(
        val file: File,
        val nCtx: Int,
        val threads: Int,
        val loadedAt: Long,
        val gpuEnabled: Boolean = false,
    ) : ModelStatus

    data class Failed(val file: File?, val message: String) : ModelStatus
}

data class ChatMessage(val role: String, val content: String)

data class GenerationConfig(
    val maxTokens: Int = 512,
    val temperature: Float = 0.3f,
    val topP: Float = 0.9f,
    val topK: Int = 40,
    val minP: Float = 0.05f,
    val repeatPenalty: Float = 1.1f,
    val seed: Int = -1,
)

data class GenerationResult(
    val text: String,
    val promptTokens: Int,
    val generatedTokens: Int,
    val durationMs: Long,
    val cancelled: Boolean = false,
    /** Time spent on prompt prefill before the first generated token. */
    val firstTokenMs: Long = 0L,
) {
    /** Decode throughput (tok/s), excluding prompt prefill time. */
    val tokensPerSecond: Double
        get() {
            if (generatedTokens <= 0) return 0.0
            val decodeMs = (durationMs - firstTokenMs).coerceAtLeast(1L)
            return generatedTokens * 1000.0 / decodeMs
        }
}

class ModelException(message: String) : Exception(message)

/** Where a model file comes from. */
enum class TransferSource { LOCAL, MIRROR }

sealed interface ModelImportState {
    data object Idle : ModelImportState

    data class Importing(
        val role: ModelRole,
        val fileName: String,
        val bytesCopied: Long,
        val totalBytes: Long,
        val source: TransferSource = TransferSource.LOCAL,
        val bytesPerSecond: Long = 0L,
    ) : ModelImportState {
        val progress: Float?
            get() = if (totalBytes > 0L) (bytesCopied.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
    }

    /** A mirror download the user paused; the partial file is kept for resuming. */
    data class Paused(
        val role: ModelRole,
        val fileName: String,
        val bytesCopied: Long,
        val totalBytes: Long,
    ) : ModelImportState {
        val progress: Float?
            get() = if (totalBytes > 0L) (bytesCopied.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
    }

    data class Failed(
        val role: ModelRole,
        val message: String,
        val source: TransferSource = TransferSource.LOCAL,
    ) : ModelImportState
}

/** Makes sure llama.cpp's global backend is initialised exactly once. */
object LlamaRuntime {
    private var initialised = false

    @Synchronized
    fun ensureBackend() {
        if (!initialised) {
            LlamaNative.nativeBackendInit()
            // Temporary diagnostic: test whether the app process can load and enumerate
            // the system_ext OpenCL runtime. This does not enable OpenCL inference.
            runCatching { LlamaNative.nativeOpenClProbe() }
                .onSuccess { android.util.Log.i("JericaLlama", "OPENCL_RUNTIME_PROBE\\n$it") }
                .onFailure { android.util.Log.e("JericaLlama", "OPENCL_RUNTIME_PROBE failed", it) }
            initialised = true
        }
    }
}

/**
 * Owns one local GGUF model and its llama.cpp context. Inference is serialised
 * by a mutex; loading happens lazily on first use. Prefix KV caching inside the
 * native layer makes repeated agent turns with a growing prompt much faster.
 */
class LlamaEngine(
    val role: ModelRole,
    private val settingsStore: SettingsStore,
    scope: CoroutineScope,
) {
    private val mutex = Mutex()

    @Volatile
    private var handle: Long = 0L
    private var loadedPath: String? = null
    private var loadedContext: Int = 0
    private var loadedThreads: Int = 0
    private var loadedGpuRequested: Boolean = false

    private val _status = MutableStateFlow<ModelStatus>(ModelStatus.NotConfigured)
    val status: StateFlow<ModelStatus> = _status.asStateFlow()

    private val _lastStats = MutableStateFlow<GenerationResult?>(null)
    val lastStats: StateFlow<GenerationResult?> = _lastStats.asStateFlow()

    init {
        scope.launch {
            settingsStore.settings
                .map { it.pathFor(role) to Triple(it.contextFor(role), it.threads, it.gpuAcceleration) }
                .distinctUntilChanged()
                .collect { (path, _) -> refreshConfiguration(path) }
        }
    }

    private fun autoThreads(preferred: Int): Int =
        if (preferred > 0) preferred.coerceIn(1, 8)
        else Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

    private suspend fun refreshConfiguration(path: String?) {
        mutex.withLock {
            val file = path?.let { File(it) }?.takeIf { it.isFile && it.length() > 0L }
            if (handle != 0L) {
                val s = settingsStore.settings.value
                val configChanged = file == null ||
                    loadedPath != file.absolutePath ||
                    loadedContext != s.contextFor(role) ||
                    loadedThreads != autoThreads(s.threads) ||
                    loadedGpuRequested != s.gpuAcceleration
                if (configChanged) {
                    freeHandleLocked()
                }
            }
            if (handle == 0L) {
                _status.value = if (file != null) ModelStatus.Unloaded(file) else ModelStatus.NotConfigured
            }
        }
    }

    private suspend fun freeHandleLocked() {
        val old = handle
        handle = 0L
        loadedPath = null
        loadedContext = 0
        loadedThreads = 0
        loadedGpuRequested = false
        if (old != 0L) {
            withContext(Dispatchers.IO) {
                runCatching { LlamaNative.nativeFree(old) }
            }
        }
    }

    private suspend fun ensureLoadedLocked(): Long {
        val settings = settingsStore.settings.value
        val path = settings.pathFor(role)
        val file = path?.let { File(it) }?.takeIf { it.isFile && it.length() > 0L }
        if (file == null) {
            if (handle != 0L) freeHandleLocked()
            _status.value = ModelStatus.NotConfigured
            throw ModelException("尚未导入${role.displayName}模型，请先在设置中导入 GGUF 模型文件")
        }

        val nCtx = settings.contextFor(role).coerceIn(1024, 16384)
        val threads = autoThreads(settings.threads)
        val gpuRequested = settings.gpuAcceleration
        if (handle != 0L && loadedPath == file.absolutePath && loadedContext == nCtx &&
            loadedThreads == threads && loadedGpuRequested == gpuRequested
        ) {
            return handle
        }
        if (handle != 0L) freeHandleLocked()

        _status.value = ModelStatus.Loading(file)
        try {
            LlamaRuntime.ensureBackend()
            val batch = if (nCtx >= 2048) 512 else 256
            val gpuLayers = if (gpuRequested && LlamaNative.nativeGpuAvailable()) -1 else 0
            if (gpuRequested && gpuLayers == 0) {
                android.util.Log.w("JericaLlama", "GPU acceleration requested, but no GPU backend device is available; loading on CPU")
            }
            // The native load cannot be interrupted, and returning from
            // withContext re-checks the caller's cancellation. Register the
            // loaded handle inside the non-cancellable block: if the user
            // pressed stop mid-load, the cancellation is re-thrown on return,
            // yet the model stays loaded and Ready for the next task instead of
            // leaking a native session that nobody can free.
            val loaded = withContext(Dispatchers.IO + NonCancellable) {
                var effectiveGpuLayers = gpuLayers
                val h = try {
                    LlamaNative.nativeLoadModel(
                        path = file.absolutePath,
                        nCtx = nCtx,
                        nThreads = threads,
                        nBatch = batch,
                        nGpuLayers = effectiveGpuLayers,
                        useMmap = true,
                        useMlock = false,
                    )
                } catch (gpuError: Throwable) {
                    if (effectiveGpuLayers == 0) throw gpuError
                    android.util.Log.w(
                        "JericaLlama",
                        "GPU model load failed; retrying on CPU: ${gpuError.message}",
                    )
                    effectiveGpuLayers = 0
                    LlamaNative.nativeLoadModel(
                        path = file.absolutePath,
                        nCtx = nCtx,
                        nThreads = threads,
                        nBatch = batch,
                        nGpuLayers = 0,
                        useMmap = true,
                        useMlock = false,
                    )
                }
                if (h != 0L) {
                    handle = h
                    loadedPath = file.absolutePath
                    loadedContext = nCtx
                    loadedThreads = threads
                    loadedGpuRequested = gpuRequested
                    _status.value = ModelStatus.Ready(
                        file = file,
                        nCtx = nCtx,
                        threads = threads,
                        loadedAt = System.currentTimeMillis(),
                        gpuEnabled = effectiveGpuLayers != 0,
                    )
                }
                h
            }
            if (loaded == 0L) throw ModelException("无法创建模型会话")
            return loaded
        } catch (e: CancellationException) {
            // Cancelled before the handle was registered (or registered for a
            // different file): nothing usable is loaded.
            if (handle == 0L || loadedPath != file.absolutePath) {
                _status.value = ModelStatus.Unloaded(file)
            }
            throw e
        } catch (t: Throwable) {
            if (handle != 0L) freeHandleLocked()
            val message = when (t) {
                is OutOfMemoryError -> "内存不足，请降低上下文长度或换用更小的模型"
                else -> t.message?.takeIf { it.isNotBlank() } ?: "模型加载失败"
            }
            _status.value = ModelStatus.Failed(file, message)
            throw ModelException("${role.displayName}加载失败：$message")
        }
    }

    suspend fun ensureLoaded() {
        mutex.withLock { ensureLoadedLocked() }
    }

    suspend fun contextSize(): Int = mutex.withLock {
        val h = ensureLoadedLocked()
        LlamaNative.nativeContextSize(h)
    }

    suspend fun unload() {
        mutex.withLock {
            freeHandleLocked()
            val file = settingsStore.settings.value.pathFor(role)?.let { File(it) }?.takeIf { it.isFile }
            _status.value = if (file != null) ModelStatus.Unloaded(file) else ModelStatus.NotConfigured
        }
    }

    fun cancel() {
        val h = handle
        if (h != 0L) runCatching { LlamaNative.nativeCancel(h) }
    }

    suspend fun promptTokenCount(messages: List<ChatMessage>): Int = mutex.withLock {
        val h = ensureLoadedLocked()
        val prompt = buildPromptLocked(h, messages)
        LlamaNative.nativeTokenCount(h, prompt, false, true)
    }

    suspend fun generate(
        messages: List<ChatMessage>,
        config: GenerationConfig = GenerationConfig(),
        onToken: ((String) -> Unit)? = null,
    ): GenerationResult = mutex.withLock {
        val h = ensureLoadedLocked()
        val nCtx = LlamaNative.nativeContextSize(h)
        val prompt = buildPromptLocked(h, messages)
        // nativeGenerate tokenizes the prompt itself; avoid tokenizing it a second
        // time here. The native layer enforces the context limit and exposes the
        // actual token count after generation for stats.
        val effectiveMax = config.maxTokens.coerceAtLeast(1).coerceAtMost(nCtx - 1)
        val seed = if (config.seed >= 0) config.seed else Random.nextInt(0, Int.MAX_VALUE)
        var emittedTokens = 0
        var firstTokenAt = -1L
        val start = SystemClock.elapsedRealtime()
        val text = withContext(Dispatchers.IO) {
            LlamaNative.nativeGenerate(
                handle = h,
                prompt = prompt,
                maxTokens = effectiveMax,
                temperature = config.temperature,
                topP = config.topP,
                topK = config.topK,
                minP = config.minP,
                repeatPenalty = config.repeatPenalty,
                seed = seed,
                callback = TokenCallback { piece ->
                    if (firstTokenAt < 0L) firstTokenAt = SystemClock.elapsedRealtime()
                    emittedTokens++
                    onToken?.invoke(piece)
                },
            )
        }
        val duration = (SystemClock.elapsedRealtime() - start).coerceAtLeast(1L)
        val promptTokens = LlamaNative.nativeLastPromptTokenCount(h)
        val prefillMs = if (firstTokenAt >= 0L) (firstTokenAt - start).coerceIn(0L, duration) else duration
        val result = GenerationResult(
            text = text,
            promptTokens = promptTokens,
            generatedTokens = emittedTokens,
            durationMs = duration,
            firstTokenMs = prefillMs,
        )
        _lastStats.value = result
        result
    }

    private fun buildPromptLocked(h: Long, messages: List<ChatMessage>): String {
        if (messages.isEmpty()) return ""
        val roles = Array(messages.size) { messages[it].role }
        val contents = Array(messages.size) { messages[it].content }
        val formatted = runCatching {
            LlamaNative.nativeChatTemplate(h, roles, contents, true)
        }.getOrNull()
        if (!formatted.isNullOrEmpty()) return formatted
        return buildString {
            for (m in messages) {
                append("<|im_start|>").append(m.role).append('\n')
                append(m.content).append("<|im_end|>\n")
            }
            append("<|im_start|>assistant\n")
        }
    }
}

class ModelManager(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    val primary = LlamaEngine(ModelRole.PRIMARY, settingsStore, scope)
    val secondary = LlamaEngine(ModelRole.SECONDARY, settingsStore, scope)
    val vision = VisionEngine()

    private val _importState = MutableStateFlow<ModelImportState>(ModelImportState.Idle)
    val importState: StateFlow<ModelImportState> = _importState.asStateFlow()

    private var transferJob: Job? = null

    /** Connection currently used by a mirror download, so cancel can unblock it. */
    @Volatile
    private var activeConnection: HttpURLConnection? = null

    fun engine(role: ModelRole): LlamaEngine = when (role) {
        ModelRole.PRIMARY -> primary
        ModelRole.SECONDARY -> secondary
        ModelRole.VISION, ModelRole.VISION_PROJECTOR ->
            throw IllegalArgumentException("${role.displayName} 不使用文本模型引擎")
    }

    fun cancelAll() {
        primary.cancel()
        secondary.cancel()
        vision.cancel()
    }

    fun clearImportError() {
        if (_importState.value is ModelImportState.Failed) _importState.value = ModelImportState.Idle
    }

    /** True while a local copy or a mirror download is running. */
    val busy: Boolean get() = _importState.value is ModelImportState.Importing

    private fun modelsDir(): File = File(appContext.filesDir, "models").apply { mkdirs() }

    /**
     * Copies a user-picked GGUF file into app-private storage, validates its
     * header, and atomically swaps it into the requested model slot. Runs in the
     * application scope so it survives activity recreation; progress is exposed
     * through [importState] and can be stopped with [cancelTransfer].
     */
    fun startImport(role: ModelRole, uri: Uri) {
        if (busy) return
        transferJob?.cancel()
        transferJob = scope.launch(Dispatchers.IO) { importFromUri(role, uri) }
    }

    /**
     * Downloads [option] from the hf-mirror.com mirror into app-private storage
     * and installs it into [role]. An interrupted download of the same file is
     * resumed with an HTTP Range request.
     */
    fun startDownload(role: ModelRole, option: ModelOption) {
        if (busy) return
        transferJob?.cancel()
        transferJob = scope.launch(Dispatchers.IO) { downloadFromMirror(role, option) }
    }

    /**
     * Stops the running transfer. A mirror download keeps its partial file and
     * moves to [ModelImportState.Paused]; a local copy is discarded.
     */
    fun cancelTransfer() {
        // Cancel first so the worker sees the cancellation when disconnect()
        // unblocks the socket read below.
        transferJob?.cancel()
        activeConnection?.let { runCatching { it.disconnect() } }
    }

    /** Deletes a paused or leftover partial download of [role]. */
    fun discardPartial(role: ModelRole) {
        if (busy && (_importState.value as ModelImportState.Importing).role == role) return
        val dir = modelsDir()
        File(dir, "${role.key}.gguf.part").delete()
        File(dir, "${role.key}.gguf.part.url").delete()
        val state = _importState.value
        if (state is ModelImportState.Paused && state.role == role) _importState.value = ModelImportState.Idle
    }

    /** Bytes already downloaded for [option] in [role]'s slot that can be resumed. */
    fun partialBytes(role: ModelRole, option: ModelOption): Long {
        val dir = modelsDir()
        val part = File(dir, "${role.key}.gguf.part")
        if (!part.isFile) return 0L
        val owner = runCatching { File(dir, "${role.key}.gguf.part.url").readText() }.getOrNull()
        return if (owner == option.downloadUrl) part.length() else 0L
    }

    private suspend fun importFromUri(role: ModelRole, uri: Uri): Result<Unit> {
        if (_importState.value is ModelImportState.Importing) {
            return Result.failure(IllegalStateException("已有模型正在下载或导入，请稍候"))
        }
        val dir = modelsDir()
        val target = File(dir, "${role.key}.gguf")
        val tmp = File(dir, "${role.key}.gguf.tmp")
        val displayName = queryDisplayName(uri)?.takeIf { it.isNotBlank() } ?: "${role.key}.gguf"
        val totalBytes = querySize(uri)
        _importState.value = ModelImportState.Importing(role, displayName, 0L, totalBytes, TransferSource.LOCAL)
        try {
            if (totalBytes > 0L && dir.usableSpace < totalBytes + RESERVE_BYTES) {
                throw IOException("存储空间不足，需要约 ${formatSize(totalBytes + RESERVE_BYTES)} 可用空间")
            }
            tmp.delete()
            var copied = 0L
            var lastReported = 0L
            BufferedInputStream(appContext.contentResolver.openInputStream(uri) ?: throw IOException("无法读取所选文件"))
                .use { input ->
                    FileOutputStream(tmp).use { output ->
                        val header = ByteArray(4)
                        var headerRead = 0
                        while (headerRead < 4) {
                            val n = input.read(header, headerRead, 4 - headerRead)
                            if (n < 0) break
                            headerRead += n
                        }
                        if (headerRead < 4 || header[0] != 'G'.code.toByte() || header[1] != 'G'.code.toByte() ||
                            header[2] != 'U'.code.toByte() || header[3] != 'F'.code.toByte()
                        ) {
                            throw IllegalArgumentException("所选文件不是有效的 GGUF 模型（缺少 GGUF 文件头）")
                        }
                        output.write(header)
                        copied += 4
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            copied += n
                            if (copied - lastReported >= 16L * 1024L * 1024L || totalBytes > 0L && copied >= totalBytes) {
                                lastReported = copied
                                _importState.value = ModelImportState.Importing(
                                    role, displayName, copied, totalBytes, TransferSource.LOCAL,
                                )
                            }
                        }
                        output.flush()
                    }
                }
            if (copied <= 1024L) throw IOException("模型文件为空或已损坏")
            _importState.value = ModelImportState.Importing(
                role, displayName, copied, totalBytes.coerceAtLeast(copied), TransferSource.LOCAL,
            )

            installModel(role, tmp, target, displayName)
            _importState.value = ModelImportState.Idle
            return Result.success(Unit)
        } catch (e: CancellationException) {
            tmp.delete()
            _importState.value = ModelImportState.Idle
            throw e
        } catch (t: Throwable) {
            tmp.delete()
            val message = when (t) {
                is OutOfMemoryError -> "内存不足，无法导入模型"
                else -> t.message?.takeIf { it.isNotBlank() } ?: "导入失败"
            }
            _importState.value = ModelImportState.Failed(role, message, TransferSource.LOCAL)
            return Result.failure(IOException(message, t))
        }
    }

    private suspend fun downloadFromMirror(role: ModelRole, option: ModelOption): Result<Unit> {
        if (_importState.value is ModelImportState.Importing) {
            return Result.failure(IllegalStateException("已有模型正在下载或导入，请稍候"))
        }
        val dir = modelsDir()
        val target = File(dir, "${role.key}.gguf")
        val part = File(dir, "${role.key}.gguf.part")
        val meta = File(dir, "${role.key}.gguf.part.url")
        val url = option.downloadUrl
        try {
            // A partial file can only be resumed for the exact same remote file.
            if (part.isFile) {
                val owner = runCatching { meta.readText() }.getOrNull()
                if (owner != url || option.sizeBytes > 0L && part.length() > option.sizeBytes) {
                    part.delete()
                    meta.delete()
                }
            }
            val have = if (part.isFile) part.length() else 0L
            val remaining = if (option.sizeBytes > 0L) (option.sizeBytes - have).coerceAtLeast(0L) else (1_500_000_000L - have).coerceAtLeast(0L)
            if (dir.usableSpace < remaining + RESERVE_BYTES) {
                throw IOException("存储空间不足，还需要约 ${formatSize(remaining + RESERVE_BYTES)} 可用空间")
            }
            meta.writeText(url)
            _importState.value = ModelImportState.Importing(
                role, option.fileName, have, option.sizeBytes, TransferSource.MIRROR, 0L,
            )

            val copied = if (option.sizeBytes > 0L && have >= option.sizeBytes) {
                // The full file was already fetched by an earlier run that was
                // interrupted while installing it: no network needed.
                have
            } else {
                downloadToPart(url, part, option) { done, total, speed ->
                    _importState.value = ModelImportState.Importing(
                        role, option.fileName, done, total, TransferSource.MIRROR, speed,
                    )
                }
            }
            if (option.sizeBytes > 0L && copied != option.sizeBytes) {
                throw IOException(
                    "下载不完整（${formatSize(copied)} / ${formatSize(option.sizeBytes)}），已下载部分已保留，可继续下载",
                )
            }
            if (copied <= 1024L) throw IOException("下载文件为空或不完整")
            if (!hasGgufHeader(part)) {
                part.delete()
                meta.delete()
                throw IOException("下载的文件不是有效的 GGUF 模型（文件头不正确），已删除，请重试或换一个模型")
            }
            installModel(role, part, target, option.fileName)
            meta.delete()
            _importState.value = ModelImportState.Idle
            return Result.success(Unit)
        } catch (t: Throwable) {
            val cancelled = t is CancellationException || !currentCoroutineContext().isActive
            val copied = if (part.isFile) part.length() else 0L
            if (cancelled) {
                _importState.value = if (copied > 0L) {
                    ModelImportState.Paused(role, option.fileName, copied, option.sizeBytes)
                } else {
                    ModelImportState.Idle
                }
                if (t is CancellationException) throw t
                return Result.failure(IOException("下载已暂停", t))
            }
            val message = describeTransferError(t)
            _importState.value = ModelImportState.Failed(role, message, TransferSource.MIRROR)
            return Result.failure(IOException(message, t))
        }
    }

    /**
     * Streams [url] into [part] (following redirects by hand and resuming from
     * the current length of [part] with `Range`), reporting progress as it goes.
     * Returns the number of bytes in [part] once the response body is consumed.
     */
    private suspend fun downloadToPart(
        url: String,
        part: File,
        option: ModelOption,
        onProgress: (copied: Long, total: Long, speedBytesPerSec: Long) -> Unit,
    ): Long {
        var offset = if (part.isFile) part.length() else 0L
        var currentUrl = url
        var redirects = 0
        var restarts = 0
        var lastConnection: HttpURLConnection? = null
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val conn = URL(currentUrl).openConnection() as? HttpURLConnection
                    ?: throw IOException("下载地址不是有效的 HTTP 链接")
                lastConnection = conn
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.instanceFollowRedirects = false
                conn.useCaches = false
                conn.setRequestProperty("User-Agent", "Jerica/1.0 (Android)")
                conn.setRequestProperty("Accept", "*/*")
                // Bytes must be counted as stored, so no transparent compression.
                conn.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0L) conn.setRequestProperty("Range", "bytes=$offset-")
                activeConnection = conn
                val code = conn.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (location.isNullOrBlank() || ++redirects > MAX_REDIRECTS) {
                        throw IOException("下载地址重定向异常（HTTP $code）")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }
                if (code == 416 && offset > 0L) {
                    val remoteTotal = parseContentRangeTotal(conn.getHeaderField("Content-Range"))
                    conn.disconnect()
                    if (remoteTotal > 0L && remoteTotal == offset) return offset
                    part.delete()
                    offset = 0L
                    if (++restarts > MAX_RESTARTS) {
                        throw IOException("断点续传失败（HTTP 416），请放弃已下载部分后重试")
                    }
                    continue
                }
                if (code == 206 && offset > 0L) {
                    val start = parseContentRangeStart(conn.getHeaderField("Content-Range"))
                    if (start >= 0L && start != offset) {
                        conn.disconnect()
                        part.delete()
                        offset = 0L
                        if (++restarts > MAX_RESTARTS) {
                            throw IOException("断点续传失败（服务器返回的范围不一致），请放弃已下载部分后重试")
                        }
                        continue
                    }
                } else if (code == 200) {
                    // A fresh download (or the server ignored our Range): start over.
                    offset = 0L
                } else if (code != 206) {
                    conn.disconnect()
                    throw IOException(httpErrorMessage(code))
                }

                val contentLength = conn.contentLengthLong.takeIf { it > 0L } ?: -1L
                val total = when {
                    code == 206 && contentLength > 0L -> offset + contentLength
                    option.sizeBytes > 0L -> option.sizeBytes
                    contentLength > 0L -> contentLength
                    else -> -1L
                }
                try {
                    conn.inputStream.use { input ->
                        FileOutputStream(part, offset > 0L).use { output ->
                            val buffer = ByteArray(256 * 1024)
                            var copied = offset
                            var lastReportBytes = offset
                            var reportAt = SystemClock.elapsedRealtime()
                            var windowStart = reportAt
                            var windowBytes = offset
                            var speed = 0L
                            onProgress(copied, total, 0L)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                output.write(buffer, 0, n)
                                copied += n
                                val now = SystemClock.elapsedRealtime()
                                val windowMs = now - windowStart
                                if (windowMs >= 500L) {
                                    speed = ((copied - windowBytes) * 1000L / windowMs.coerceAtLeast(1L)).coerceAtLeast(0L)
                                    windowStart = now
                                    windowBytes = copied
                                }
                                if (copied - lastReportBytes >= 1024L * 1024L || now - reportAt >= 500L) {
                                    lastReportBytes = copied
                                    reportAt = now
                                    onProgress(copied, total, speed)
                                }
                            }
                            output.flush()
                            onProgress(copied, total, speed)
                            return copied
                        }
                    }
                } finally {
                    conn.disconnect()
                    if (activeConnection === conn) activeConnection = null
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        } finally {
            // Never disconnect a newer transfer's connection that replaced ours.
            val mine = lastConnection
            if (activeConnection === mine) {
                runCatching { mine?.disconnect() }
                activeConnection = null
            }
        }
    }

    /** Releases any loaded copy of the role, swaps [source] into [target] and persists the setting. */
    private suspend fun installModel(role: ModelRole, source: File, target: File, displayName: String) {
        // Release the memory-mapped file before replacing it.
        if (role == ModelRole.PRIMARY || role == ModelRole.SECONDARY) engine(role).unload()
        else vision.unload()
        if (target.exists() && !target.delete()) {
            // On Linux an mmap-backed file can still be replaced atomically, so try a move anyway.
        }
        if (!source.renameTo(target)) {
            source.copyTo(target, overwrite = true)
            source.delete()
        }
        target.parentFile?.let { dir ->
            File(dir, "${role.key}.gguf.part").takeIf { it != source }?.delete()
            File(dir, "${role.key}.gguf.part.url").delete()
            File(dir, "${role.key}.gguf.tmp").takeIf { it != source }?.delete()
        }
        settingsStore.update { s ->
            when (role) {
                ModelRole.PRIMARY -> s.copy(primaryModelPath = target.absolutePath, primaryModelName = displayName)
                ModelRole.SECONDARY -> s.copy(secondaryModelPath = target.absolutePath, secondaryModelName = displayName)
                ModelRole.VISION -> s.copy(visionModelPath = target.absolutePath, visionModelName = displayName)
                ModelRole.VISION_PROJECTOR -> s.copy(visionMmprojPath = target.absolutePath, visionMmprojName = displayName)
            }
        }
    }

    private fun hasGgufHeader(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        return runCatching {
            val header = ByteArray(4)
            file.inputStream().use { input ->
                if (input.read(header) < 4) return@use false
                header[0] == 'G'.code.toByte() && header[1] == 'G'.code.toByte() &&
                    header[2] == 'U'.code.toByte() && header[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)
    }

    private fun httpErrorMessage(code: Int): String = when (code) {
        404 -> "镜像上找不到该模型文件（HTTP 404），可能尚未同步，请换一个模型或稍后再试"
        401, 403 -> "镜像拒绝访问（HTTP $code）"
        429 -> "镜像限流（HTTP 429），请稍后再试"
        in 500..599 -> "镜像服务器错误（HTTP $code），请稍后再试"
        else -> "下载失败（HTTP $code）"
    }

    private fun describeTransferError(t: Throwable): String {
        val raw = t.message?.trim()?.takeIf { it.isNotEmpty() }
        return when (t) {
            is UnknownHostException -> "无法连接 ${ModelCatalog.MIRROR_HOST}，请检查网络后重试，或改用“从本地文件导入”"
            is SocketTimeoutException -> "连接 ${ModelCatalog.MIRROR_HOST} 超时，请检查网络后重试（已下载部分会保留，可继续下载）"
            is SSLException -> "与 ${ModelCatalog.MIRROR_HOST} 建立安全连接失败，请检查网络或系统时间"
            is ConnectException -> "无法连接 ${ModelCatalog.MIRROR_HOST}，请检查网络后重试"
            is OutOfMemoryError -> "内存不足，无法下载模型"
            is IOException -> when {
                raw == null -> "下载中断，已下载部分会保留，可继续下载"
                raw.any { it.code in 0x4E00..0x9FFF } -> raw
                else -> "下载中断：$raw（已下载部分会保留，可继续下载）"
            }
            else -> raw ?: "下载失败"
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun querySize(uri: Uri): Long = runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    private companion object {
        const val RESERVE_BYTES = 96L * 1024L * 1024L
        const val CONNECT_TIMEOUT_MS = 20_000
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_REDIRECTS = 6
        const val MAX_RESTARTS = 2
    }
}

fun formatSize(bytes: Long): String {
    if (bytes <= 0L) return "未知大小"
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) String.format(Locale.US, "%.2f GB", gb) else String.format(Locale.US, "%.0f MB", bytes / (1024.0 * 1024.0))
}
