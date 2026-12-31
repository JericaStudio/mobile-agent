package com.jerica.agent.model

import java.util.Locale

/**
 * One downloadable GGUF model offered by the in-app model picker. Files are
 * fetched straight from the hf-mirror.com mirror of Hugging Face, so the phone
 * only needs HTTPS access to that mirror (no account, no API key).
 */
data class ModelOption(
    val id: String,
    val displayName: String,
    val quant: String,
    val fileName: String,
    val repo: String,
    val sizeBytes: Long,
    val summary: String,
) {
    /** Direct download URL on the mirror, e.g. https://hf-mirror.com/<repo>/resolve/main/<file>. */
    val downloadUrl: String get() = "${ModelCatalog.MIRROR_BASE}/$repo/resolve/main/$fileName"

    val sizeLabel: String get() = formatSize(sizeBytes)

    val specLine: String get() = "$quant · $sizeLabel"
}

/** How a [ModelOption] is presented for a particular role (primary or secondary). */
data class ModelChoice(
    val option: ModelOption,
    val badge: String,
    val note: String,
    val warning: String? = null,
    val highlight: Boolean = false,
)

/**
 * Curated list of common GGUF models, ordered by recommendation for each role.
 * All sizes below were read from the mirror's Content-Length and are used both
 * for progress display and to verify a completed download.
 */
object ModelCatalog {
    const val MIRROR_HOST = "hf-mirror.com"
    const val MIRROR_BASE = "https://$MIRROR_HOST"

    val qwen05b = ModelOption(
        id = "qwen2.5-0.5b-instruct-q4_k_m",
        displayName = "Qwen2.5-0.5B-Instruct",
        quant = "Q4_K_M",
        fileName = "qwen2.5-0.5b-instruct-q4_k_m.gguf",
        repo = "Qwen/Qwen2.5-0.5B-Instruct-GGUF",
        sizeBytes = 491_400_032L,
        summary = "体积最小的 Qwen2.5 指令模型。",
    )

    val qwen15b = ModelOption(
        id = "qwen2.5-1.5b-instruct-q4_k_m",
        displayName = "Qwen2.5-1.5B-Instruct",
        quant = "Q4_K_M",
        fileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
        repo = "Qwen/Qwen2.5-1.5B-Instruct-GGUF",
        sizeBytes = 1_117_320_736L,
        summary = "6 GB 内存手机的平衡选择。",
    )

    val qwen3b = ModelOption(
        id = "qwen2.5-3b-instruct-q4_k_m",
        displayName = "Qwen2.5-3B-Instruct",
        quant = "Q4_K_M",
        fileName = "qwen2.5-3b-instruct-q4_k_m.gguf",
        repo = "Qwen/Qwen2.5-3B-Instruct-GGUF",
        sizeBytes = 2_104_932_768L,
        summary = "综合能力与速度最均衡的 3B 指令模型。",
    )

    val qwen7b = ModelOption(
        id = "qwen2.5-7b-instruct-q4_k_m",
        displayName = "Qwen2.5-7B-Instruct",
        quant = "Q4_K_M",
        fileName = "Qwen2.5-7B-Instruct-Q4_K_M.gguf",
        repo = "bartowski/Qwen2.5-7B-Instruct-GGUF",
        sizeBytes = 4_683_074_240L,
        summary = "7B 级别的 Qwen2.5 指令模型，适合大内存机型。",
    )

    val llama3b = ModelOption(
        id = "llama-3.2-3b-instruct-q4_k_m",
        displayName = "Llama-3.2-3B-Instruct",
        quant = "Q4_K_M",
        fileName = "Llama-3.2-3B-Instruct-Q4_K_M.gguf",
        repo = "bartowski/Llama-3.2-3B-Instruct-GGUF",
        sizeBytes = 2_019_377_696L,
        summary = "Meta 的 3B 指令模型。",
    )

    val llama1b = ModelOption(
        id = "llama-3.2-1b-instruct-q4_k_m",
        displayName = "Llama-3.2-1B-Instruct",
        quant = "Q4_K_M",
        fileName = "Llama-3.2-1B-Instruct-Q4_K_M.gguf",
        repo = "bartowski/Llama-3.2-1B-Instruct-GGUF",
        sizeBytes = 807_694_464L,
        summary = "Meta 的 1B 轻量指令模型。",
    )

    val visionModel = ModelOption(
        id = "qwen3-vl-2b-instruct-q4_k_m",
        displayName = "Qwen3-VL-2B-Instruct",
        quant = "Q4_K_M",
        fileName = "Qwen3VL-2B-Instruct-Q4_K_M.gguf",
        repo = "Qwen/Qwen3-VL-2B-Instruct-GGUF",
        sizeBytes = -1L,
        summary = "视觉语言模型本体；必须同时下载 mmproj 文件。",
    )

    val visionMmproj = ModelOption(
        id = "qwen3-vl-2b-mmproj-q8_0",
        displayName = "Qwen3-VL-2B mmproj",
        quant = "Q8_0",
        fileName = "mmproj-Qwen3VL-2B-Instruct-Q8_0.gguf",
        repo = "Qwen/Qwen3-VL-2B-Instruct-GGUF",
        sizeBytes = -1L,
        summary = "视觉投影文件；与 Qwen3-VL-2B 语言模型配套使用。",
    )

    val visionChoices: List<ModelChoice> = listOf(
        ModelChoice(visionModel, "推荐", "Qwen3-VL-2B Q4_K_M，约 1.11 GB；截图识别需要额外 mmproj 文件。", highlight = true),
    )

    val visionProjectorChoices: List<ModelChoice> = listOf(
        ModelChoice(visionMmproj, "必需", "Q8_0 mmproj，约 445 MB；必须与上面的 Qwen3-VL-2B 配套。", highlight = true),
    )

    val primaryChoices: List<ModelChoice> = listOf(
        ModelChoice(
            option = qwen3b,
            badge = "首选",
            note = "中文指令跟随与 JSON 输出较稳，是主模型的推荐选择；建议 8 GB 内存手机使用。",
            highlight = true,
        ),
        ModelChoice(
            option = qwen15b,
            badge = "低内存",
            note = "6 GB 内存手机可选；能完成简单任务，复杂任务成功率低于 3B。",
        ),
        ModelChoice(
            option = qwen7b,
            badge = "大内存",
            note = "12 GB 以上内存可尝试，效果更好但下载更大、推理明显更慢。",
        ),
        ModelChoice(
            option = llama3b,
            badge = "备选",
            note = "可作备用主模型；提示词主要按 Qwen2.5 调优，其他模型表现可能不同。",
        ),
        ModelChoice(
            option = llama1b,
            badge = "备选 · 轻量",
            note = "更轻的备用主模型，适合低内存手机；复杂任务能力有限。",
        ),
        ModelChoice(
            option = qwen05b,
            badge = "仅测试",
            note = "0.5B 基本无法规划真实任务，只适合验证流程。",
            warning = "不建议用它做主模型：请把它用作副模型，或改选 1.5B / 3B。",
        ),
    )

    val secondaryChoices: List<ModelChoice> = listOf(
        ModelChoice(
            option = qwen05b,
            badge = "首选",
            note = "体积小、加载快，界面元素筛选、结果核验与卡点排障够用；低内存设备也推荐。",
            highlight = true,
        ),
        ModelChoice(
            option = qwen15b,
            badge = "更强",
            note = "内存充裕时可选，核验与排障更稳，但会多占约 1 GB 内存。",
        ),
        ModelChoice(
            option = llama1b,
            badge = "备选",
            note = "备用轻量副模型；提示词按 Qwen2.5 调优，其他模型效果可能不同。",
        ),
    )

    fun choices(role: ModelRole): List<ModelChoice> = when (role) {
        ModelRole.PRIMARY -> primaryChoices
        ModelRole.SECONDARY -> secondaryChoices
        ModelRole.VISION -> visionChoices
        ModelRole.VISION_PROJECTOR -> visionProjectorChoices
    }

    /** Every distinct option offered for any role. */
    val allOptions: List<ModelOption> by lazy {
        (primaryChoices + secondaryChoices + visionChoices + visionProjectorChoices).map { it.option }.distinctBy { it.id }
    }

    /** Finds the catalog entry (if any) installed under [fileName] for [role]. */
    fun find(role: ModelRole, fileName: String?): ModelOption? =
        fileName?.let { name -> choices(role).firstOrNull { it.option.fileName == name }?.option }
}

/**
 * Parses the first byte position of `Content-Range: bytes <start>-<end>/<total>`.
 * Returns -1 when the header is absent or malformed.
 */
fun parseContentRangeStart(header: String?): Long {
    val value = header?.trim().orEmpty()
    if (!value.startsWith("bytes", ignoreCase = true)) return -1L
    val rest = value.substring(5).trim()
    val dash = rest.indexOf('-')
    if (dash <= 0) return -1L
    return rest.substring(0, dash).trim().toLongOrNull() ?: -1L
}

/**
 * Parses the complete length from `Content-Range: bytes <start>-<end>/<total>` or
 * `bytes * /<total>`. Returns -1 when the total is unknown (`*`).
 */
fun parseContentRangeTotal(header: String?): Long {
    val value = header?.trim().orEmpty()
    val slash = value.lastIndexOf('/')
    if (slash < 0 || slash == value.length - 1) return -1L
    return value.substring(slash + 1).trim().toLongOrNull() ?: -1L
}

/** Formats a transfer speed for display, e.g. "3.7 MB/s" or "820 KB/s". */
fun formatSpeed(bytesPerSecond: Long): String {
    if (bytesPerSecond <= 0L) return ""
    return if (bytesPerSecond >= 1024L * 1024L) {
        String.format(Locale.US, "%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0))
    } else {
        String.format(Locale.US, "%.0f KB/s", bytesPerSecond / 1024.0)
    }
}
