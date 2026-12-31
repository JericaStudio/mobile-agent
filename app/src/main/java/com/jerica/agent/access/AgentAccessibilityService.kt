package com.jerica.agent.access

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.view.Display
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.jerica.agent.JericaApp
import com.jerica.agent.agent.PromptElement
import com.jerica.agent.device.ActionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import androidx.core.content.ContextCompat
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The "hands and eyes" of Jerica. It reads the active window's accessibility
 * tree into a compact numbered element list, and performs taps, long-presses,
 * swipes, text entry and global navigation as real system gestures.
 */
class AgentAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AgentAccessibilityService? = null
            private set

        val connected = MutableStateFlow(false)

        private const val MAX_VISITED_NODES = 4000
        private const val MAX_ELEMENTS = 100

        private val SCROLL_ACTION_IDS = setOf(
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id,
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id,
        )

        /**
         * Some list containers report isScrollable=false but expose scroll
         * actions on the accessibility node, so check both.
         */
        private fun isScrollableNode(node: AccessibilityNodeInfo): Boolean {
            if (node.isScrollable) return true
            val actions = runCatching { node.actionList }.getOrNull() ?: return false
            return actions.any { it.id in SCROLL_ACTION_IDS }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var overlay: OverlayController? = null
    private val labelCache = HashMap<String, String>()

    @Volatile
    private var lastPackage: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        connected.value = true
        serviceInfo = (serviceInfo ?: AccessibilityServiceInfo()).apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        val app = application as JericaApp
        val controller = app.controller
        val overlayController = OverlayController(this, controller).also { overlay = it }
        OverlayHost.setAvailable(true)
        serviceScope.launch {
            controller.overlay.collect { state -> overlayController.render(state) }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) lastPackage = pkg
    }

    override fun onInterrupt() {
        // Nothing to interrupt: gestures are short and each action reports its own result.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detach()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        detach()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun detach() {
        if (instance === this) {
            instance = null
            connected.value = false
        }
        overlay?.removeAll()
        overlay = null
        OverlayHost.setAvailable(false)
        // Losing the "hands and eyes" mid-task makes any further step meaningless.
        runCatching {
            val controller = (application as? JericaApp)?.controller
            if (controller?.live?.value?.running == true) controller.stop()
        }
    }

    // ---------------------------------------------------------------------
    // Screen capture
    // ---------------------------------------------------------------------

    /**
     * Captures the active display through the AccessibilityService screenshot
     * capability and returns a bounded JPEG suitable for the local vision model.
     * This API is available from Android 11 (API 30).
     */
    suspend fun captureScreenshotJpeg(
        maxDimension: Int = 0,
        quality: Int = 88,
    ): ByteArray {
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            "系统版本低于 Android 11，当前不支持无障碍服务截图"
        }
        val captured = withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<Bitmap> { continuation ->
                try {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        ContextCompat.getMainExecutor(this@AgentAccessibilityService),
                        object : TakeScreenshotCallback {
                            override fun onSuccess(result: ScreenshotResult) {
                                val buffer = result.hardwareBuffer
                                val software = try {
                                    val hardware = Bitmap.wrapHardwareBuffer(
                                        buffer,
                                        result.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB),
                                    )
                                    try {
                                        hardware?.copy(Bitmap.Config.ARGB_8888, false)
                                    } finally {
                                        hardware?.recycle()
                                    }
                                } catch (t: Throwable) {
                                    null
                                } finally {
                                    buffer.close()
                                }
                                if (continuation.isActive) {
                                    if (software != null) continuation.resume(software)
                                    else continuation.resumeWithException(
                                        IllegalStateException("无法将系统截图转换为 Bitmap")
                                    )
                                } else {
                                    software?.recycle()
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                if (continuation.isActive) {
                                    continuation.resumeWithException(
                                        IllegalStateException("系统截图失败，错误码=$errorCode（可能是安全窗口或系统限制）")
                                    )
                                }
                            }
                        },
                    )
                } catch (t: Throwable) {
                    if (continuation.isActive) continuation.resumeWithException(t)
                }
            }
        }

        return withContext(Dispatchers.IO) {
            try {
                val scale = if (maxDimension > 0) {
                    minOf(1f, maxDimension.toFloat() / maxOf(captured.width, captured.height).toFloat())
                } else 1f
                val output = if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        captured,
                        (captured.width * scale).toInt().coerceAtLeast(1),
                        (captured.height * scale).toInt().coerceAtLeast(1),
                        true,
                    )
                } else captured
                try {
                    ByteArrayOutputStream().use { stream ->
                        check(output.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(60, 95), stream)) {
                            "截图 JPEG 编码失败"
                        }
                        stream.toByteArray()
                    }
                } finally {
                    if (output !== captured) output.recycle()
                }
            } finally {
                captured.recycle()
            }
        }
    }

    /**
     * Returns only display/app metadata for screenshot mode. It does not traverse
     * the accessibility node tree; all screen content comes from the vision model.
     */
    fun currentScreenMetadata(): ScreenSnapshot {
        val dm = resources.displayMetrics
        val pkg = lastPackage.takeIf { it.isNotBlank() } ?: packageName
        return ScreenSnapshot(
            packageName = pkg,
            appLabel = labelFor(pkg),
            width = dm.widthPixels.coerceAtLeast(1),
            height = dm.heightPixels.coerceAtLeast(1),
            elements = emptyList(),
            nodesById = emptyMap(),
            isSelf = pkg == packageName,
            imeVisible = false,
            hasScrollable = false,
            visibleTexts = emptyList(),
            truncated = false,
            visualMode = true,
        )
    }

    private class Builder(
        val node: AccessibilityNodeInfo,
        val bounds: Rect,
        var editable: Boolean,
        val password: Boolean,
        var clickable: Boolean,
        var longClickable: Boolean,
        var checkable: Boolean,
        var enabled: Boolean,
        var checked: Boolean,
        var selected: Boolean,
        var focused: Boolean,
        val isPasswordField: Boolean,
        var scrollable: Boolean = false,
    ) {
        val textParts = LinkedHashSet<String>()
        val descParts = LinkedHashSet<String>()

        fun addText(text: String, desc: String) {
            if (text.isNotEmpty() && textParts.size < 6) textParts.add(text)
            if (desc.isNotEmpty() && descParts.size < 4) descParts.add(desc)
        }

        /** Merges attributes from another node that shares the exact same bounds. */
        fun mergeFrom(other: Builder) {
            editable = editable || other.editable
            clickable = clickable || other.clickable
            longClickable = longClickable || other.longClickable
            checkable = checkable || other.checkable
            scrollable = scrollable || other.scrollable
            enabled = enabled && other.enabled
            selected = selected || other.selected
            focused = focused || other.focused
            if (other.checkable) checked = checked || other.checked
            other.textParts.forEach { if (textParts.size < 6) textParts.add(it) }
            other.descParts.forEach { if (descParts.size < 4) descParts.add(it) }
        }

        val cx: Int get() = bounds.centerX()
        val cy: Int get() = bounds.centerY()

        fun role(): String = when {
            editable -> if (isPasswordField) "密码输入框" else "输入框"
            checkable -> "复选框"
            clickable -> "可点击"
            longClickable -> "可长按"
            scrollable -> "滚动区域"
            else -> "文本"
        }

        fun toPromptElement(id: Int, screenW: Int, screenH: Int): PromptElement {
            val role = role()
            val states = ArrayList<String>(4)
            if (!enabled) states.add("不可用")
            if (checkable) states.add(if (checked) "已勾选" else "未勾选")
            if (selected) states.add("已选中")
            if (focused) states.add(if (editable) "输入中" else "聚焦")
            val text = if (isPasswordField) "" else textParts.joinToString(" ").take(100)
            val desc = descParts.joinToString(" ").take(80)
            return PromptElement(
                id = id,
                role = role,
                text = text,
                desc = desc,
                states = states,
                cx = cx.coerceIn(0, (screenW - 1).coerceAtLeast(0)),
                cy = cy.coerceIn(0, (screenH - 1).coerceAtLeast(0)),
                clickable = clickable,
                editable = editable,
                scrollable = scrollable,
                checkable = checkable,
                longClickable = longClickable,
                enabled = enabled,
                focused = focused,
                selected = selected,
                checked = checked,
            )
        }
    }

    suspend fun captureScreen(): ScreenSnapshot = withContext(Dispatchers.Main.immediate) {
        val dm = resources.displayMetrics
        val width = dm.widthPixels.coerceAtLeast(1)
        val height = dm.heightPixels.coerceAtLeast(1)
        val imeVisible = runCatching {
            windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.isActive }
        }.getOrDefault(false)

        val root = pickRoot() ?: return@withContext ScreenSnapshot(
            packageName = lastPackage,
            appLabel = labelFor(lastPackage),
            width = width,
            height = height,
            elements = emptyList(),
            nodesById = emptyMap(),
            isSelf = lastPackage == packageName,
            imeVisible = imeVisible,
            hasScrollable = false,
            visibleTexts = emptyList(),
            truncated = false,
        )

        val pkg = root.packageName?.toString().orEmpty()
        if (pkg == packageName) {
            // Never let the agent operate its own UI; report it as an opaque screen.
            return@withContext ScreenSnapshot(
                packageName = pkg,
                appLabel = "Jerica",
                width = width,
                height = height,
                elements = emptyList(),
                nodesById = emptyMap(),
                isSelf = true,
                imeVisible = imeVisible,
                hasScrollable = false,
                visibleTexts = emptyList(),
                truncated = false,
            )
        }

        val screenRect = Rect(0, 0, width, height)
        val builders = ArrayList<Builder>()
        val visibleTexts = LinkedHashSet<String>()
        var hasScrollable = false
        var visited = 0

        fun clean(s: CharSequence?): String {
            if (s == null) return ""
            return s.toString()
                .replace(Regex("[\\r\\n\\t]+"), " ")
                .replace(Regex(" {2,}"), " ")
                .trim()
                .take(90)
        }

        fun walk(node: AccessibilityNodeInfo, activeTarget: Builder?, depth: Int) {
            if (depth > 60 || visited >= MAX_VISITED_NODES) return
            visited++
            if (!node.isVisibleToUser) return
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            if (bounds.width() <= 1 || bounds.height() <= 1) return
            if (!Rect.intersects(screenRect, bounds)) return

            val scrollable = isScrollableNode(node)
            if (scrollable) hasScrollable = true
            val editable = node.isEditable
            val clickable = node.isClickable
            val longClickable = node.isLongClickable
            val checkable = node.isCheckable
            val actionable = clickable || editable || longClickable || checkable

            val rawText = if (node.isPassword) "" else clean(node.text)
            val rawDesc = clean(node.contentDescription)
            if (rawText.isNotEmpty() && visibleTexts.size < 140) visibleTexts.add(rawText)
            if (rawDesc.isNotEmpty() && visibleTexts.size < 140) visibleTexts.add(rawDesc)
            val hasOwnText = rawText.isNotEmpty() || rawDesc.isNotEmpty()

            if (actionable) {
                val builder = Builder(
                    node = node,
                    bounds = Rect(bounds),
                    editable = editable,
                    password = node.isPassword,
                    clickable = clickable,
                    longClickable = longClickable,
                    checkable = checkable,
                    enabled = node.isEnabled,
                    checked = node.isChecked,
                    selected = node.isSelected,
                    focused = node.isFocused,
                    isPasswordField = editable && node.isPassword,
                    scrollable = scrollable,
                )
                builder.addText(rawText, rawDesc)
                builders.add(builder)
                val count = node.childCount
                for (i in 0 until count) {
                    val child = node.getChild(i) ?: continue
                    walk(child, builder, depth + 1)
                }
                return
            }

            if (hasOwnText) {
                val target = activeTarget ?: Builder(
                    node = node,
                    bounds = Rect(bounds),
                    editable = false,
                    password = false,
                    clickable = false,
                    longClickable = false,
                    checkable = false,
                    enabled = node.isEnabled,
                    checked = false,
                    selected = node.isSelected,
                    focused = node.isFocused,
                    isPasswordField = false,
                    scrollable = scrollable,
                ).also { builders.add(it) }
                if (scrollable) target.scrollable = true
                target.addText(rawText, rawDesc)
                val count = node.childCount
                for (i in 0 until count) {
                    val child = node.getChild(i) ?: continue
                    walk(child, target, depth + 1)
                }
                return
            }

            // Unlabeled scroll container (RecyclerView / ScrollView / WebView): keep it as
            // its own element so the model can see that the region scrolls and where it is.
            if (scrollable) {
                if (activeTarget == null) {
                    val container = Builder(
                        node = node,
                        bounds = Rect(bounds),
                        editable = false,
                        password = node.isPassword,
                        clickable = false,
                        longClickable = false,
                        checkable = false,
                        enabled = node.isEnabled,
                        checked = false,
                        selected = node.isSelected,
                        focused = node.isFocused,
                        isPasswordField = false,
                        scrollable = true,
                    )
                    builders.add(container)
                } else {
                    activeTarget.scrollable = true
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                val child = node.getChild(i) ?: continue
                walk(child, activeTarget, depth + 1)
            }
        }

        walk(root, null, 0)

        // Merge nodes that share the exact same bounds instead of dropping their
        // attributes: a scrollable parent and its clickable child often overlap.
        fun richness(b: Builder): Int =
            (if (b.editable) 1000 else 0) + (if (b.checkable) 400 else 0) +
                (if (b.scrollable) 80 else 0) +
                (b.textParts.joinToString(" ").length + b.descParts.joinToString(" ").length).coerceAtMost(300) +
                (if (b.clickable) 20 else 0)

        val grouped = LinkedHashMap<String, Builder>()
        for (b in builders) {
            val key = "${b.bounds.left},${b.bounds.top},${b.bounds.right},${b.bounds.bottom}"
            val existing = grouped[key]
            when {
                existing == null -> grouped[key] = b
                richness(b) > richness(existing) -> {
                    b.mergeFrom(existing)
                    grouped[key] = b
                }
                else -> existing.mergeFrom(b)
            }
        }
        // An unlabeled clickable container wrapping a labeled child at the same center adds no information,
        // unless it carries scroll/long-press capabilities the child does not expose.
        val withoutRedundantParents = grouped.values.filter { b ->
            val noLabel = b.textParts.isEmpty() && b.descParts.isEmpty() && !b.editable && !b.checkable
            if (!noLabel || b.scrollable || b.longClickable) return@filter true
            grouped.values.none { other ->
                other !== b && (other.textParts.isNotEmpty() || other.descParts.isNotEmpty()) &&
                    kotlin.math.abs(other.cx - b.cx) <= 8 && kotlin.math.abs(other.cy - b.cy) <= 8 &&
                    other.bounds.intersect(b.bounds)
            }
        }

        val limited = withoutRedundantParents.take(MAX_ELEMENTS)
        val elements = ArrayList<PromptElement>(limited.size)
        val nodes = HashMap<Int, AccessibilityNodeInfo>(limited.size)
        limited.forEachIndexed { index, b ->
            elements.add(b.toPromptElement(index, width, height))
            nodes[index] = b.node
        }

        ScreenSnapshot(
            packageName = pkg,
            appLabel = labelFor(pkg),
            width = width,
            height = height,
            elements = elements,
            nodesById = nodes,
            isSelf = false,
            imeVisible = imeVisible,
            hasScrollable = hasScrollable,
            visibleTexts = visibleTexts.toList().take(140),
            truncated = withoutRedundantParents.size > MAX_ELEMENTS,
        )
    }

    /**
     * Picks the root of the app window the user is actually looking at. Our own
     * overlay windows must never shadow the app underneath, while Jerica's own
     * activity is deliberately reported as an opaque "self" screen.
     */
    private fun pickRoot(): AccessibilityNodeInfo? {
        val all = runCatching { windows }.getOrDefault(emptyList())
        val appWindows = all.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val activeApp = appWindows.firstOrNull { it.isActive }
        if (activeApp != null) {
            val root = runCatching { activeApp.root }.getOrNull()
            if (root != null) return root
        }
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        if (activeRoot != null) {
            val pkg = activeRoot.packageName?.toString()
            if (pkg != packageName) return activeRoot
            // An overlay or transient popup stole the "active" flag; fall back
            // to the topmost real application window that is not ours.
            val other = appWindows.firstOrNull { w ->
                val p = runCatching { w.root?.packageName?.toString() }.getOrNull()
                !p.isNullOrEmpty() && p != packageName
            }
            return runCatching { other?.root }.getOrNull() ?: activeRoot
        }
        return appWindows.firstNotNullOfOrNull { w -> runCatching { w.root }.getOrNull() }
    }

    fun labelFor(pkg: String): String {
        if (pkg.isBlank()) return "未知应用"
        labelCache[pkg]?.let { return it }
        val label = runCatching {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString().trim()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg
        labelCache[pkg] = label
        return label
    }

    // ---------------------------------------------------------------------
    // Gestures and text entry
    // ---------------------------------------------------------------------

    private suspend fun dispatchStroke(path: Path, durationMs: Long): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val safeDuration = durationMs.coerceIn(20L, 5000L)
            val gesture = runCatching {
                GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, safeDuration))
                    .build()
            }.getOrNull() ?: return@withContext false

            withTimeoutOrNull(safeDuration + 2500L) {
                suspendCancellableCoroutine { cont ->
                    val callback = object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                    val accepted = runCatching { dispatchGesture(gesture, callback, null) }.getOrDefault(false)
                    if (!accepted && cont.isActive) cont.resume(false)
                }
            } ?: false
        }

    suspend fun tapAt(x: Float, y: Float, pressMs: Long = 55L): Boolean {
        val path = Path().apply {
            moveTo(x.coerceAtLeast(1f), y.coerceAtLeast(1f))
            lineTo(x.coerceAtLeast(1f) + 1f, y.coerceAtLeast(1f))
        }
        return dispatchStroke(path, pressMs)
    }

    suspend fun tapElement(element: PromptElement, node: AccessibilityNodeInfo?, longPress: Boolean = false): Boolean {
        val gestureOk = tapAt(element.cx.toFloat(), element.cy.toFloat(), if (longPress) 750L else 55L)
        if (gestureOk) return true
        if (node != null && !longPress) {
            val fallback = withContext(Dispatchers.Main.immediate) {
                runCatching { node.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
            }
            if (fallback) return true
        }
        return false
    }

    suspend fun longPressElement(element: PromptElement, node: AccessibilityNodeInfo?, durationMs: Long): Boolean {
        if (tapAt(element.cx.toFloat(), element.cy.toFloat(), durationMs.coerceIn(400L, 2500L))) return true
        if (node != null) {
            val fallback = withContext(Dispatchers.Main.immediate) {
                runCatching { node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) }.getOrDefault(false)
            }
            if (fallback) return true
        }
        return false
    }

    suspend fun tapCoordinates(x: Int, y: Int): Boolean = withContext(Dispatchers.Main.immediate) {
        val dm = resources.displayMetrics
        if (x < 0 || y < 0 || x >= dm.widthPixels || y >= dm.heightPixels) return@withContext false
        tapAt(x.toFloat(), y.toFloat(), 55L)
    }

    suspend fun swipe(direction: String, distance: Float): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val travel = distance.coerceIn(0.15f, 0.85f)
        val startX: Float
        val startY: Float
        val endX: Float
        val endY: Float
        when (direction) {
            "down" -> {
                startX = w * 0.5f
                startY = h * 0.26f
                endX = w * 0.5f
                endY = (startY + h * 0.9f * travel).coerceAtMost(h * 0.88f)
            }

            "left" -> {
                startX = w * 0.86f
                startY = h * 0.5f
                endX = (startX - w * 0.82f * travel).coerceAtLeast(w * 0.1f)
                endY = h * 0.5f
            }

            "right" -> {
                startX = w * 0.14f
                startY = h * 0.5f
                endX = (startX + w * 0.82f * travel).coerceAtMost(w * 0.9f)
                endY = h * 0.5f
            }

            else -> { // up: finger moves up, content scrolls down
                startX = w * 0.5f
                startY = h * 0.8f
                endX = w * 0.5f
                endY = (startY - h * 0.9f * travel).coerceAtLeast(h * 0.12f)
            }
        }
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        return dispatchStroke(path, 300L)
    }

    suspend fun globalAction(action: Int): Boolean = withContext(Dispatchers.Main.immediate) {
        runCatching { performGlobalAction(action) }.getOrDefault(false)
    }

    suspend fun typeAtCoordinates(
        x: Int,
        y: Int,
        text: String,
        submit: Boolean,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        val dm = resources.displayMetrics
        if (x !in 0 until dm.widthPixels || y !in 0 until dm.heightPixels) {
            return@withContext ActionResult(false, "视觉输入坐标超出屏幕范围")
        }
        if (!tapAt(x.toFloat(), y.toFloat(), 55L)) {
            return@withContext ActionResult(false, "无法点击视觉识别到的输入框")
        }
        delay(250L)
        val focused = runCatching {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull()
        if (focused == null || !focused.isEditable) {
            return@withContext ActionResult(false, "输入框没有暴露可访问的输入焦点；视觉模式暂时无法向该自定义输入框输入")
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = runCatching {
            focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
        if (!ok) return@withContext ActionResult(false, "系统拒绝向视觉识别到的输入框设置文本")
        if (submit) {
            val entered = if (Build.VERSION.SDK_INT >= 30) runCatching {
                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }.getOrDefault(false) else false
            if (!entered) return@withContext ActionResult(true, "已输入文字，但无法触发键盘提交")
        }
        ActionResult(true, if (submit) "已输入文字并提交" else "已输入文字")
    }

    suspend fun typeInto(
        element: PromptElement,
        node: AccessibilityNodeInfo?,
        text: String,
        submit: Boolean,
    ): ActionResult = withContext(Dispatchers.Main.immediate) {
        var target = node
        if (target == null) {
            return@withContext ActionResult(false, "找不到输入框 [${element.id}]，界面可能已经变化")
        }
        if (!target.isEditable) {
            // Tapping first lets custom text fields (WebView, Flutter, some OEM keyboards) take focus.
            tapAt(element.cx.toFloat(), element.cy.toFloat(), 55L)
            delay(280L)
            val focused = runCatching {
                rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            }.getOrNull()
            if (focused != null) target = focused
        }
        runCatching { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = runCatching { target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
        if (!ok) {
            val original = node
            if (original != null && original !== target) {
                runCatching { original.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                ok = runCatching { original.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
            }
        }
        if (!ok) {
            return@withContext ActionResult(false, "无法向 [${element.id}] 输入文字（该控件不支持直接设置文本）")
        }
        var submitFailed = false
        if (submit) {
            val entered = if (Build.VERSION.SDK_INT >= 30) {
                runCatching {
                    target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                }.getOrDefault(false)
            } else false
            if (!entered) submitFailed = true
        }
        val message = when {
            submit && submitFailed -> "已输入文字，但未能触发键盘提交，请点击搜索/发送按钮"
            submit -> "已输入文字并触发键盘提交"
            else -> "已在 [${element.id}] 输入文字"
        }
        ActionResult(true, message)
    }
}
