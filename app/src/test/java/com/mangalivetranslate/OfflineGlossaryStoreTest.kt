package com.mangalivetranslate

import com.mangalivetranslate.core.OfflineGlossaryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineGlossaryStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun importsLooksUpAndPersistsAcrossInstances() {
        val file = tempFolder.newFile("glossary.json")
        file.delete()

        val store = OfflineGlossaryStore(file)
        val imported = store.importJson("""{ "行くぞ": "Let's go!", "  こんにちは ": " Hello " }""")
        assertTrue(imported.isSuccess)
        assertEquals(2, imported.getOrNull())
        assertEquals("Let's go!", store.lookup("行くぞ"))
        assertEquals("Hello", store.lookup("こんにちは"))
        assertNull(store.lookup("unknown"))

        // Reload from disk to verify persistence
        val reloaded = OfflineGlossaryStore(file)
        assertEquals(2, reloaded.size())
        assertEquals("Let's go!", reloaded.lookup("行くぞ"))
    }

    @Test
    fun exportsMergedExtraEntriesAndClearsCleanly() {
        val file = tempFolder.newFile("glossary.json")
        file.delete()

        val store = OfflineGlossaryStore(file)
        store.putAll(mapOf("待って" to "Wait!"))

        val exported = store.exportJson(mapOf("待って" to "Hold on", "ありがとう" to "Thanks"))
        val parsed = OfflineGlossaryStore.parseGlossaryJson(exported)
        // Stored glossary override takes priority over extra cache entries
        assertEquals("Wait!", parsed["待って"])
        assertEquals("Thanks", parsed["ありがとう"])

        store.clear()
        assertEquals(0, store.size())
    }
}
