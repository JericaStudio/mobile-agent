package com.jerica.agent.access

import android.view.accessibility.AccessibilityNodeInfo
import com.jerica.agent.agent.PromptElement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One captured active-window state. Node references stay valid until the UI changes. */
data class ScreenSnapshot(
    val packageName: String,
    val appLabel: String,
    val width: Int,
    val height: Int,
    val elements: List<PromptElement>,
    val nodesById: Map<Int, AccessibilityNodeInfo>,
    val isSelf: Boolean,
    val imeVisible: Boolean,
    val hasScrollable: Boolean,
    val visibleTexts: List<String>,
    val truncated: Boolean,
    /** True when the observation was built from a screenshot, not accessibility nodes. */
    val visualMode: Boolean = false,
    val visualSummary: String = "",
    /** Hash of the last JPEG frame; used for visual-mode stability polling. */
    val visualFrameHash: Int = 0,
) {
    fun signature(): String = buildString {
        append(packageName).append("|scroll=").append(hasScrollable).append('|')
        if (visualMode) append("visualFrame=").append(visualFrameHash).append('|')
        for (e in elements.take(60)) {
            append(e.id).append(':').append(e.role).append(':').append(e.text.take(24))
                .append(':').append(e.states.joinToString(","))
                .append(':').append(if (e.scrollable) "s" else "")
                .append(':').append(if (e.checked) "c" else "")
                .append(':').append(if (e.selected) "x" else "")
                .append(';')
        }
        for (t in visibleTexts.take(40)) {
            append('~').append(t.take(28))
        }
    }
}

/**
 * True while the accessibility service has successfully attached its floating
 * overlay. The Compose UI uses this as a fallback signal for confirmations.
 */
object OverlayHost {
    private val _available = MutableStateFlow(false)
    val available = _available.asStateFlow()

    internal fun setAvailable(value: Boolean) {
        _available.value = value
    }
}
