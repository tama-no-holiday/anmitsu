package dev.astra.ime.oss

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Opt-in check against a real built resource directory, like [KasaDiagnosticTest] (set ASTRA_KASA_DIAG_RESOURCES).
 * Device report (1.0.1): ねた listed ネタ and its homophones only; a verb and its auxiliary over the same reading (寝た)
 * must reach both the capped list and the exact panel, typed alone (as after a partial commit) or at the end of a run,
 * without changing the whole-reading entries.
 */
class SplitReadingDiagnosticTest {
    @Test
    fun aOneWordReadingAlsoListsItsVerbAndAuxiliary() {
        val dir = System.getenv("ASTRA_KASA_DIAG_RESOURCES")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        assumeTrue("ASTRA_KASA_DIAG_RESOURCES not set", dir != null && Files.isRegularFile(dir.resolve(MappedDictionary.FILE)))
        val converter = OssConverter(MappedDictionary.open(dir!!))
        for (correction in listOf(null, EditPenalties().scaled(2.0))) {
            val label = "correction=${correction != null}"
            val r = converter.convert("ねた", limit = 20, correction = correction)
            assertEquals(label, OssStatus.OK, r.status)
            assertTrue("$label ${r.candidates.size}", "寝た" in r.candidates)
            val i = r.candidates.indexOf("寝た")
            assertEquals(label, "ねた", r.readings[i])
            assertEquals(label, listOf("寝", "た"), r.spans[i]!!.map { it.surface })
            val run = converter.convert("きのうねた", limit = 20, correction = correction)
            assertTrue("$label run", run.candidates.any { it.endsWith("寝た") })
        }
        val exact = converter.exactCandidates("ねた")!!
        assertEquals(OssStatus.OK, exact.status)
        val whole = exact.candidates.take(exact.wholeCount).map { it.surface }
        assertTrue("whole-reading entries are unchanged", whole.containsAll(listOf("ネタ", "妬")))
        assertTrue("寝た" in exact.candidates.drop(exact.wholeCount).map { it.surface })
    }
}
