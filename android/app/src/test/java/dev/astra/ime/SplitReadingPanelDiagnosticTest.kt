package dev.astra.ime

import dev.astra.ime.core.Supplement
import dev.astra.ime.oss.MappedDictionary
import dev.astra.ime.oss.OssConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Opt-in, plain JVM (set ASTRA_KASA_DIAG_RESOURCES to a real built resource directory, as for the converter's
 * SplitReadingDiagnosticTest). The panel for ねた is the dictionary's whole-reading entries plus the bundled supplement's
 * single kanji (妬 and 嫉 come from assets/supplement/mozc-supplement.tsv, not the dictionary), all of them before
 * 寝た, which the converter adds as a split. This is where the whole-reading list is put together, so it is checked here.
 */
class SplitReadingPanelDiagnosticTest {
    @Test
    fun theWholeReadingEntriesAndTheSupplementComeBeforeTheSplit() {
        val dir = System.getenv("ASTRA_KASA_DIAG_RESOURCES")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        assumeTrue("ASTRA_KASA_DIAG_RESOURCES not set", dir != null && Files.isRegularFile(dir.resolve(MappedDictionary.FILE)))
        // Unit tests run from the module directory; the others cover a run from the repository or android/ root.
        val table = listOf("src/main/assets", "app/src/main/assets", "android/app/src/main/assets")
            .map { Paths.get(it, ConversionWorker.SUPPLEMENT) }.firstOrNull { Files.isRegularFile(it) }
        assertTrue("supplement table not found", table != null)
        val supplement = Files.newBufferedReader(table!!, Charsets.UTF_8).use(Supplement::parse)
        val converter = OssConverter(MappedDictionary.open(dir!!))

        val panel = OssBackend.exactOrNull(converter, "ねた", null, null)!!
        val dictionaryWhole = panel.exact.take(panel.wholeCount).map { it.surface }
        assertTrue(dictionaryWhole.toString(), "ネタ" in dictionaryWhole)
        val merged = ConversionWorker.withSupplement("ねた", panel, supplement.lookup("ねた"))
        val whole = merged.exact.take(merged.wholeCount).map { it.surface }
        assertTrue(whole.toString(), whole.containsAll(listOf("ネタ", "妬", "嫉")))
        // The dictionary's own entries keep their order at the front; the supplement only adds after them.
        assertEquals(dictionaryWhole, whole.take(dictionaryWhole.size))
        assertTrue("寝た" in merged.exact.drop(merged.wholeCount).map { it.surface })
    }
}
