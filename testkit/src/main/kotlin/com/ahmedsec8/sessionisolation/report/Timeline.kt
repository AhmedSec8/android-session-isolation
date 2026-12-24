package com.ahmedsec8.sessionisolation.report

import com.ahmedsec8.sessionisolation.TraceEvent
import java.util.Locale

/**
 * Draws a trace as three lanes: the active session, the session whose data the state holds, and the held response.
 * Positions follow event order, not time, so a value that existed for a single write is still visible.
 */
internal class Timeline(private val result: CheckResult) {
    private val entries = result.trace.entries.filter {
        it.event !is TraceEvent.Step && it.event !is TraceEvent.HandlerChecked && it.event !is TraceEvent.WorkChecked &&
            it.event !is TraceEvent.WindowOpened && it.event !is TraceEvent.WindowClosed && it.event !is TraceEvent.RecordingClosed
    }
    private val requests = entries.map { it.event }.filterIsInstance<TraceEvent.RequestReceived>()
    private val ownerOf = requests.associate { it.marker to it.generation }

    private data class Segment(val from: Int, val until: Int, val session: Int?)

    fun render(): String = buildString {
        append("<div class=\"timeline\">")
        lane("Signed in") {
            segments(empty = "nobody") { event, current ->
                when (event) {
                    is TraceEvent.SessionStarted -> event.generation
                    is TraceEvent.SessionEnded -> null
                    else -> current
                }
            }
        }
        lane("Data in state") {
            segments(empty = "empty") { event, current ->
                when (event) {
                    is TraceEvent.StateCommitted -> event.markers.firstNotNullOfOrNull(ownerOf::get)
                    is TraceEvent.Checkpoint -> event.markers.firstNotNullOfOrNull(ownerOf::get)
                    else -> current
                }
            }
            alarm()
        }
        lane("Held response") { heldResponse() }
        append("</div>")
    }

    private fun StringBuilder.lane(label: String, content: StringBuilder.() -> Unit) {
        append("<div class=\"label\">$label</div><div class=\"lane\">")
        content()
        append("</div>")
    }

    private fun StringBuilder.segments(empty: String, next: (TraceEvent, Int?) -> Int?) {
        val segments = mutableListOf<Segment>()
        var current: Int? = null
        var from = 0
        entries.forEachIndexed { index, entry ->
            val value = next(entry.event, current)
            if (value != current) {
                if (index > from) segments += Segment(from, index, current)
                current = value
                from = index
            }
        }
        segments += Segment(from, entries.size, current)

        val alarm = result.judgement.firstViolation?.seq
        for (segment in segments) {
            val style = when (segment.session) {
                null -> "none"
                1 -> "s1"
                2 -> "s2"
                else -> "s3"
            }
            val framed = if (alarm != null && entries.getOrNull(segment.from)?.seq == alarm) " framed" else ""
            val text = segment.session?.let { "session $it" } ?: empty
            append("<span class=\"$style$framed\" title=\"$text\" style=\"${place(segment.from, segment.until)}\">")
            if (segment.until - segment.from >= MIN_EVENTS_FOR_TEXT) append(text)
            append("</span>")
        }
    }

    /** The one the driver held back: the last request before sign-out. */
    private fun StringBuilder.heldResponse() {
        val held = entries.takeWhile { it.event !is TraceEvent.SignOutStarted }.map { it.event }
            .filterIsInstance<TraceEvent.RequestReceived>().lastOrNull() ?: return
        val start = entries.indexOfFirst { it.event == held }
        val delivered = entries.indexOfFirst { (it.event as? TraceEvent.ResponseDelivered)?.request == held.request }
        val abandoned = entries.indexOfFirst { (it.event as? TraceEvent.ResponseAbandoned)?.request == held.request }
        val (end, text) = when {
            delivered >= 0 -> delivered to "delivered to app"
            abandoned >= 0 -> abandoned to "app stopped waiting"
            else -> entries.lastIndex to "still held"
        }
        append("<i style=\"${place(start, end + 1)}\"></i>")
        val beforeMiddle = end < entries.size / 2
        val anchor = if (beforeMiddle) "left:${percent(end + 1)}" else "right:${percent(entries.size - end - 1)}"
        append("<small class=\"${if (beforeMiddle) "after" else "under"}\" style=\"$anchor\">$text</small>")
    }

    private fun StringBuilder.alarm() {
        val first = result.judgement.firstViolation ?: return
        val index = entries.indexOfFirst { it.seq == first.seq }
        append("<b title=\"first violation, event ${first.seq}\" style=\"${place(index, index + 1)}\"></b>")
    }

    private fun place(from: Int, until: Int) = "left:${percent(from)};width:${percent(until - from)}"

    private fun percent(events: Int) = String.format(Locale.ROOT, "%.2f%%", 100.0 * events / entries.size)

    private companion object {
        const val MIN_EVENTS_FOR_TEXT = 3
    }
}
