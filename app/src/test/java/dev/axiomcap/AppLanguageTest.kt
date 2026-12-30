package dev.axiomcap

import org.junit.Assert.*
import org.junit.Test

class AppLanguageTest : LocalizedTest() {
    @Test fun missingOrUnknownPreferenceFollowsSystem() {
        for (tag in listOf(null, "", "invalid")) assertEquals(AppLanguage.SYSTEM, AppLanguage.from(tag))
        assertEquals(AppLanguage.CHINESE, AppLanguage.from("zh"))
        assertEquals(AppLanguage.ENGLISH, AppLanguage.from("en"))
    }

    @Test fun existingLabelsAndFeatureSearchFollowChanges() {
        val tab = WorkspaceTab.CAPTURE
        assertEquals("抓包", tab.title)
        stringLookup = english::getValue
        assertEquals("Capture", tab.title)
        assertEquals("Start capture", uiText(R.string.start_capture))
        assertEquals(Feature.METHOD, findFeatures("capture method").first())
        assertEquals("History", Feature.HISTORY.title)
        assertEquals("Remote access / AI", Feature.REMOTE.title)
        assertEquals(Feature.REWRITES, findFeatures("block").first())
        useChineseStrings()
        assertEquals("历史会话", Feature.HISTORY.title)
        assertEquals("远程连接/AI", Feature.REMOTE.title)
        assertEquals(Feature.REWRITES, findFeatures("阻断").first())
        assertEquals("抓包", tab.title)
    }

    @Test fun translationsHaveMatchingFormatArguments() {
        assertEquals(chinese.keys, english.keys)
        val argument = Regex("""%[0-9]+[$][0-9]*[sd]""")
        fun arguments(text: String) = argument.findAll(text).map { it.value }.sorted().toList()
        for ((id, text) in english) assertEquals(text, arguments(text), arguments(chinese.getValue(id)))
    }
}
