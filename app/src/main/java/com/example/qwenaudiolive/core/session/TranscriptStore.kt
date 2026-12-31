// Live captions have no segment id: the server sends start_ms / end_ms and may
// deliver late deltas, and user/model captions can overlap during barge-in.
// This store groups defensively (Alma's qwen-audio-agent uses the same 1.2 s
// idle gap) and keeps every segment ordered by start_ms.
package com.example.qwenaudiolive.core.session

enum class Speaker(val key: String, val label: String) {
    USER("user", "你"),
    ASSISTANT("assistant", "助手"),
}

data class TranscriptSegment(
    val id: String,
    val speaker: Speaker,
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val order: Int,
    val revision: Int = 0,
)

class TranscriptStore(private val segmentGapMs: Long = 1200L) {
    private val list = ArrayList<TranscriptSegment>()
    private var nextOrder = 0

    fun clear() {
        list.clear()
        nextOrder = 0
    }

    /**
     * Append [delta]. Deltas whose [startMs] falls inside an existing segment
     * (late arrivals / revisions) attach to that segment even if later
     * segments already exist; otherwise the last same-speaker segment is
     * reused when the gap is within [segmentGapMs], else a new segment starts.
     */
    fun addDelta(speaker: Speaker, delta: String, startMs: Long, endMs: Long): TranscriptSegment {
        if (delta.isEmpty()) {
            return list.lastOrNull { it.speaker == speaker } ?: TranscriptSegment(
                id = "empty_${speaker.key}_$startMs", speaker = speaker, text = "", startMs = startMs,
                endMs = maxOf(startMs, endMs), order = nextOrder++,
            )
        }
        val s = startMs.coerceAtLeast(0)
        val e = maxOf(s, endMs)
        // Prefer a segment whose observed range already covers this arrival.
        val covering = list.lastOrNull { it.speaker == speaker && s >= it.startMs && s <= it.endMs }
        if (covering != null) {
            return replace(covering.copy(
                text = covering.text + delta,
                startMs = minOf(covering.startMs, s),
                endMs = maxOf(covering.endMs, e),
                revision = covering.revision + 1,
            ))
        }
        // A late delta whose end overlaps an earlier segment (start slightly before it).
        val late = list.lastOrNull { it.speaker == speaker && s < it.startMs && e >= it.startMs && s >= it.startMs - segmentGapMs }
        if (late != null) {
            return replace(late.copy(
                text = late.text + delta,
                startMs = minOf(late.startMs, s),
                endMs = maxOf(late.endMs, e),
                revision = late.revision + 1,
            ))
        }
        val last = list.lastOrNull { it.speaker == speaker }
        if (last != null && s >= last.startMs && s - last.endMs <= segmentGapMs) {
            return replace(last.copy(
                text = last.text + delta,
                endMs = maxOf(last.endMs, e),
                revision = last.revision + 1,
            ))
        }
        val seg = TranscriptSegment(
            id = "seg_${speaker.key}_${s}_${nextOrder}",
            speaker = speaker,
            text = delta,
            startMs = s,
            endMs = e,
            order = nextOrder++,
        )
        list.add(seg)
        sort()
        return seg
    }

    private fun replace(updated: TranscriptSegment): TranscriptSegment {
        val i = list.indexOfFirst { it.id == updated.id }
        if (i >= 0) list[i] = updated else list.add(updated)
        sort()
        return updated
    }

    private fun sort() {
        list.sortWith(compareBy<TranscriptSegment> { it.startMs }.thenBy { it.order })
    }

    fun segments(): List<TranscriptSegment> = list.toList()

    /** Optimistic local bubble for text sent through session.item.create / commentary. */
    fun addLocalText(speaker: Speaker, text: String): TranscriptSegment {
        val start = (list.maxOfOrNull { it.endMs } ?: 0L) + 1L
        val seg = TranscriptSegment(
            id = "local_${speaker.key}_${System.nanoTime()}", speaker = speaker, text = text,
            startMs = start, endMs = start, order = nextOrder++,
        )
        list.add(seg)
        sort()
        return seg
    }

    fun textOf(speaker: Speaker): String =
        list.filter { it.speaker == speaker }.joinToString("\n") { it.text }.trim()

    /** Pairs suitable for seeding the next session's initial history. */
    fun history(max: Int = 120): List<Pair<String, String>> {
        val out = list.mapNotNull { s ->
            val t = s.text.trim()
            if (t.isEmpty()) null else (if (s.speaker == Speaker.USER) "user" else "assistant") to t
        }
        return out.takeLast(max)
    }
}
