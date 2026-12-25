package com.jerica.agent.core

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

object TimelineKind {
    const val USER = "user"
    const val STEP = "step"
    const val ANSWER = "answer"
    const val QUESTION = "question"
    const val NOTICE = "notice"
}

@Serializable
data class TimelineItem(
    val id: String = UUID.randomUUID().toString(),
    val kind: String,
    val title: String = "",
    val body: String = "",
    val meta: String? = null,
    val note: String? = null,
    val ok: Boolean = true,
    val step: Int = 0,
    /** Wire action name for step cards (e.g. "tap", "open_app"), used for icons. */
    val action: String = "",
    val timestamp: Long = System.currentTimeMillis(),
)

class TimelineStore(context: Context, private val scope: CoroutineScope) {
    private val file = File(context.applicationContext.filesDir, "timeline.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val writeMutex = Mutex()
    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<TimelineItem>> = _items.asStateFlow()

    fun add(item: TimelineItem): TimelineItem {
        _items.update { (it + item).takeLast(MAX_ITEMS) }
        persist()
        return item
    }

    fun update(id: String, transform: (TimelineItem) -> TimelineItem) {
        _items.update { list -> list.map { if (it.id == id) transform(it) else it } }
        persist()
    }

    fun clear() {
        _items.value = emptyList()
        persist()
    }

    private fun persist() {
        val snapshot = _items.value
        scope.launch(Dispatchers.IO) {
            writeMutex.withLock {
                runCatching { file.writeText(json.encodeToString(snapshot)) }
            }
        }
    }

    private fun load(): List<TimelineItem> = runCatching {
        if (!file.isFile) return emptyList()
        json.decodeFromString<List<TimelineItem>>(file.readText()).takeLast(MAX_ITEMS)
    }.getOrDefault(emptyList())

    private companion object {
        const val MAX_ITEMS = 240
    }
}
