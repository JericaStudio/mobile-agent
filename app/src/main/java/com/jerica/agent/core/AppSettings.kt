package com.jerica.agent.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * User-tunable configuration. Model files always live inside the app's private
 * storage, so paths are validated again whenever they are loaded.
 */
data class AppSettings(
    val primaryModelPath: String? = null,
    val primaryModelName: String? = null,
    val secondaryModelPath: String? = null,
    val secondaryModelName: String? = null,
    val visionModelPath: String? = null,
    val visionModelName: String? = null,
    val visionMmprojPath: String? = null,
    val visionMmprojName: String? = null,
    val primaryContext: Int = 4096,
    val secondaryContext: Int = 4096,
    /** 0 = automatic. */
    val threads: Int = 0,
    val maxSteps: Int = 20,
    val stepDelayMs: Int = 900,
    val confirmSensitive: Boolean = true,
    val secondaryEnabled: Boolean = true,
    /** Try to offload model layers to a detected GPU backend; CPU remains the fallback. */
    val gpuAcceleration: Boolean = false,
    /** Use screenshot + vision model instead of accessibility-node observations. */
    val visualModeEnabled: Boolean = false,
) {
    val primaryContextOptions: List<Int> get() = listOf(2048, 4096, 6144, 8192)
    val secondaryContextOptions: List<Int> get() = listOf(2048, 4096, 8192)
    val threadOptions: List<Int> get() = listOf(0, 2, 4, 6, 8)
    val delayOptions: List<Int> get() = listOf(500, 900, 1300, 1800)
}

class SettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    fun update(transform: (AppSettings) -> AppSettings) {
        synchronized(this) {
            val next = transform(_settings.value)
            write(next)
            _settings.value = next
        }
    }

    private fun read(): AppSettings {
        val defaults = AppSettings()
        fun validPath(path: String?): String? =
            path?.takeIf { File(it).isFile && File(it).length() > 0L }

        return AppSettings(
            primaryModelPath = validPath(prefs.getString(KEY_PRIMARY_PATH, null)) ?: defaults.primaryModelPath,
            primaryModelName = prefs.getString(KEY_PRIMARY_NAME, null)?.takeIf { prefs.getString(KEY_PRIMARY_PATH, null) != null },
            secondaryModelPath = validPath(prefs.getString(KEY_SECONDARY_PATH, null)) ?: defaults.secondaryModelPath,
            secondaryModelName = prefs.getString(KEY_SECONDARY_NAME, null)?.takeIf { prefs.getString(KEY_SECONDARY_PATH, null) != null },
            visionModelPath = validPath(prefs.getString(KEY_VISION_PATH, null)),
            visionModelName = prefs.getString(KEY_VISION_NAME, null)?.takeIf { validPath(prefs.getString(KEY_VISION_PATH, null)) != null },
            visionMmprojPath = validPath(prefs.getString(KEY_VISION_MMPROJ_PATH, null)),
            visionMmprojName = prefs.getString(KEY_VISION_MMPROJ_NAME, null)?.takeIf { validPath(prefs.getString(KEY_VISION_MMPROJ_PATH, null)) != null },
            primaryContext = prefs.getInt(KEY_PRIMARY_CTX, defaults.primaryContext)
                .takeIf { it in defaults.primaryContextOptions } ?: defaults.primaryContext,
            secondaryContext = prefs.getInt(KEY_SECONDARY_CTX, defaults.secondaryContext)
                .takeIf { it in defaults.secondaryContextOptions } ?: defaults.secondaryContext,
            threads = prefs.getInt(KEY_THREADS, defaults.threads)
                .takeIf { it in defaults.threadOptions } ?: defaults.threads,
            maxSteps = prefs.getInt(KEY_MAX_STEPS, defaults.maxSteps).coerceIn(5, 50),
            stepDelayMs = prefs.getInt(KEY_DELAY, defaults.stepDelayMs).coerceIn(300, 3000),
            confirmSensitive = prefs.getBoolean(KEY_CONFIRM_SENSITIVE, defaults.confirmSensitive),
            secondaryEnabled = prefs.getBoolean(KEY_SECONDARY_ENABLED, defaults.secondaryEnabled),
            gpuAcceleration = prefs.getBoolean(KEY_GPU_ACCELERATION, defaults.gpuAcceleration),
            visualModeEnabled = prefs.getBoolean(KEY_VISUAL_MODE, defaults.visualModeEnabled) &&
                validPath(prefs.getString(KEY_VISION_PATH, null)) != null &&
                validPath(prefs.getString(KEY_VISION_MMPROJ_PATH, null)) != null,
        )
    }

    private fun write(s: AppSettings) {
        prefs.edit()
            .putString(KEY_PRIMARY_PATH, s.primaryModelPath)
            .putString(KEY_PRIMARY_NAME, s.primaryModelName)
            .putString(KEY_SECONDARY_PATH, s.secondaryModelPath)
            .putString(KEY_SECONDARY_NAME, s.secondaryModelName)
            .putString(KEY_VISION_PATH, s.visionModelPath)
            .putString(KEY_VISION_NAME, s.visionModelName)
            .putString(KEY_VISION_MMPROJ_PATH, s.visionMmprojPath)
            .putString(KEY_VISION_MMPROJ_NAME, s.visionMmprojName)
            .putInt(KEY_PRIMARY_CTX, s.primaryContext)
            .putInt(KEY_SECONDARY_CTX, s.secondaryContext)
            .putInt(KEY_THREADS, s.threads)
            .putInt(KEY_MAX_STEPS, s.maxSteps)
            .putInt(KEY_DELAY, s.stepDelayMs)
            .putBoolean(KEY_CONFIRM_SENSITIVE, s.confirmSensitive)
            .putBoolean(KEY_SECONDARY_ENABLED, s.secondaryEnabled)
            .putBoolean(KEY_GPU_ACCELERATION, s.gpuAcceleration)
            .putBoolean(KEY_VISUAL_MODE, s.visualModeEnabled)
            .apply()
    }

    private companion object {
        const val PREFS = "jerica_prefs"
        const val KEY_PRIMARY_PATH = "primary_path"
        const val KEY_PRIMARY_NAME = "primary_name"
        const val KEY_SECONDARY_PATH = "secondary_path"
        const val KEY_SECONDARY_NAME = "secondary_name"
        const val KEY_VISION_PATH = "vision_path"
        const val KEY_VISION_NAME = "vision_name"
        const val KEY_VISION_MMPROJ_PATH = "vision_mmproj_path"
        const val KEY_VISION_MMPROJ_NAME = "vision_mmproj_name"
        const val KEY_PRIMARY_CTX = "primary_ctx"
        const val KEY_SECONDARY_CTX = "secondary_ctx"
        const val KEY_THREADS = "threads"
        const val KEY_MAX_STEPS = "max_steps"
        const val KEY_DELAY = "step_delay"
        const val KEY_CONFIRM_SENSITIVE = "confirm_sensitive"
        const val KEY_SECONDARY_ENABLED = "secondary_enabled"
        const val KEY_GPU_ACCELERATION = "gpu_acceleration"
        const val KEY_VISUAL_MODE = "visual_mode"
    }
}
