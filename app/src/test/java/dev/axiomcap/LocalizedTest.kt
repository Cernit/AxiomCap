package dev.axiomcap

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Before
import org.w3c.dom.Element

// Plain JVM tests do not start CapApp. Use the actual string tables for model labels
// and validation messages, without loading Android Resources or the native engine.
abstract class LocalizedTest {
    @Before
    fun useChineseStrings() {
        stringLookup = chinese::getValue
    }

    companion object {
        internal val chinese by lazy { load("values-zh") }
        internal val english by lazy { load("values") }

        private fun load(folder: String): Map<Int, String> {
            val xml = File("src/main/res/$folder/strings.xml")
            val strings = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml).getElementsByTagName("string")
            return (0 until strings.length).associate { index ->
                val item = strings.item(index) as Element
                val id = R.string::class.java.getField(item.getAttribute("name")).getInt(null)
                id to item.textContent.removeSurrounding("\"").replace("\\n", "\n")
            }
        }
    }
}
