package dev.axiomcap

import org.junit.Assert.*
import org.junit.Test

class AnalysisIndexTest : LocalizedTest() {
    private val route = InterfaceKey("https://shop.test", "GET", "/items/{id}", "HTTP")

    private fun row(id: Int, query: String, path: String = "/items/1") =
        AnalysisEvent(id.toString(), id.toLong(), route, listOf(IndexedField("p", "Query", "string", query)), path)

    @Test fun traceUsesExactTextWithoutCoercingFlagsOrHiddenValues() {
        val id = IndexedField("itemId", "JSON", "number", "123", response = true)
        assertEquals(id.trace, IndexedField("id", "Path", "string", "123").trace)
        assertNotEquals(id.trace, id.copy(value = "0123").trace)
        assertNotEquals(id.trace, id.copy(value = "123.0").trace)
        assertNotEquals(id.copy(kind = "string", value = "true").trace, id.copy(kind = "boolean", value = "true").trace)
        assertNull(id.copy(hidden = true).trace)
        assertNull(id.copy(kind = "flag").trace)
        assertNull(id.copy(kind = "null").trace)
    }

    @Test fun operationsUseFrameTimeAndHalfOpenIntervals() {
        val markers = listOf(CaptureMoment("a", "A", 2), CaptureMoment("b", "B", 2), CaptureMoment("c", "C", 4))
        val socket = row(1, "a")
        val first = socket.copy(index = 11, at = 2)
        val last = socket.copy(index = 12, at = 4)
        val rows = listOf(socket, first, row(3, "a"), last)
        val windows = operationWindows(markers, rows)
        assertEquals(listOf(0, 2, 1), windows.map { it.events.size })
        assertEquals(first, windows[1].events.first())
        assertEquals(last, windows[2].events.single())
        assertTrue(operationWindows(emptyList(), rows).isEmpty())
    }

    @Test fun pairingReservesExactMatchesAndNeverReusesOrCrossesTargets() {
        val a = listOf(row(1, "missing"), row(2, "page"), row(3, "page"), row(4, "other", "/items/2"))
        val b = listOf(row(5, "page"), row(6, "other"), row(7, "page"), row(8, "other", "/items/3"))
        val diff = alignOperations(a, b)
        assertEquals(listOf("1" to "6", "2" to "5", "3" to "7"), diff.pairs.map { it.first.id to it.second.id })
        assertEquals(listOf(a.last()), diff.left)
        assertEquals(listOf(b.last()), diff.right)
        assertEquals("2" to "3", suggestedPair(a))
        val order = IndexedField("orderId", "JSON", "number", "1")
        val message = a.first().copy(index = 1, fields = listOf(order))
        assertTrue(alignOperations(listOf(message), listOf(message.copy(outgoing = true))).pairs.isEmpty())
        assertTrue(alignOperations(listOf(message), listOf(message.copy(fields = listOf(order.copy(value = "2"))))).pairs.isEmpty())
    }

    @Test fun sessionDiffSeparatesChangesFromAdditionsAndIgnoresReordering() {
        val x = row(1, "a")
        val y = row(2, "b")
        val other = y.copy(route = route.copy(origin = "https://shop.test:8443"))
        fun index(vararg rows: AnalysisEvent) = AnalysisIndex(rows.toList(), rows.size, 0, 0, false)
        assertTrue(sessionChanges(index(x, y), index(y, x)).isEmpty())
        val diff = sessionChanges(index(x, y), index(x, y.copy(fields = x.fields), other))
        assertEquals(2, diff.size)
        assertNull(diff.single { it.route == other.route }.a)
        val changed = diff.single { it.route == route }
        assertEquals("请求 · Query · p", changed.changes.single().label)
        assertEquals(1, sessionChanges(index(x), index(x, x.copy(id = "3"))).size)
        assertTrue(sampleChanges(listOf(x), listOf(x.copy(fields = x.fields + x.fields))).isNotEmpty())
    }
}
