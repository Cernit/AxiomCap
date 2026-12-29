package dev.axiomcap

import org.junit.Assert.*
import org.junit.Test

class CaptureAppsTest {
    @Test fun searchesConfiguredAndVisiblePackagesBeforeLabels() {
        val pkg = "tv.example.demo"
        val saved = setOf(pkg, "dev.missing")
        val launchers = (0..24).map { "net.demo.app$it" }.toSet()
        val visited = mutableListOf<String>()
        fun find(query: String, byLabel: Boolean = false) =
            searchCaptureApps(query, byLabel, saved, launchers) { id ->
                visited.add(id)
                when (id) {
                    pkg -> CaptureMatch(id, "测试应用", true, false)
                    "dev.missing" -> CaptureMatch(id, id, null, false)
                    "dev.hidden" -> CaptureMatch(id, "Service", true, false)
                    in launchers -> CaptureMatch(id, "Demo", true, true)
                    else -> null
                }
            }
        val (kind, matches) = find("DEMO")
        assertEquals("packageName", kind)
        assertEquals(pkg, matches.first().id)
        assertEquals(21, matches.size)
        assertEquals(21, visited.size)
        assertEquals("net.demo.app2", find("net.demo.app2").second.first().id)
        assertEquals(pkg, find("测试").second.single().id)
        assertEquals("label", find("demo", true).first)
        assertEquals("dev.hidden", find("dev.hidden").second.single().id)
        assertNull(find("missing").second.single().installed)
        assertTrue(find("dev.unknown").second.isEmpty())
        assertTrue(find("dev.axiomcap").second.isEmpty())
    }
}
