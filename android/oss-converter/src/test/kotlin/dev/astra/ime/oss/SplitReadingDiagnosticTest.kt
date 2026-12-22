package dev.astra.ime.oss

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Opt-in check against a real built resource directory, like [KasaDiagnosticTest] (set ASTRA_KASA_DIAG_RESOURCES).
 * Device report (1.0.1): ねた listed ネタ and its homophones only; a verb and its auxiliary over the same reading (寝た)
 * must reach both the capped list and the exact panel, typed alone (as after a partial commit) or at the end of a run
 * next to a homophone (昨日寝た, where the best path is 機能ネタ), without changing the whole-reading entries.
 * Single kanji such as 妬 come from the app's supplement table, not this dictionary: the app layer checks those
 * (SplitReadingPanelDiagnosticTest).
 */
class SplitReadingDiagnosticTest {
    private fun converter(): OssConverter {
        val dir = System.getenv("ASTRA_KASA_DIAG_RESOURCES")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        assumeTrue("ASTRA_KASA_DIAG_RESOURCES not set", dir != null && Files.isRegularFile(dir.resolve(MappedDictionary.FILE)))
        return OssConverter(MappedDictionary.open(dir!!))
    }

    @Test
    fun aOneWordReadingAlsoListsItsVerbAndAuxiliary() {
        val converter = converter()
        for (correction in listOf(null, EditPenalties().scaled(2.0))) {
            val label = "correction=${correction != null}"
            val r = converter.convert("ねた", limit = 20, correction = correction)
            assertEquals(label, OssStatus.OK, r.status)
            assertTrue("$label ${r.candidates.size}", "寝た" in r.candidates)
            val i = r.candidates.indexOf("寝た")
            assertEquals(label, "ねた", r.readings[i])
            assertEquals(label, listOf("寝", "た"), r.spans[i]!!.map { it.surface })
        }
        val exact = converter.exactCandidates("ねた")!!
        assertEquals(OssStatus.OK, exact.status)
        val whole = exact.candidates.take(exact.wholeCount)
        // Whole-reading entries are the dictionary's own one-word spellings, first and untouched by the split.
        assertTrue(whole.map { it.surface }.toString(), "ネタ" in whole.map { it.surface })
        assertTrue(whole.all { it.whole && it.spans.size == 1 && it.spans[0].reading == "ねた" })
        assertTrue(exact.candidates.drop(exact.wholeCount).none { it.whole })
        assertFalse("寝た" in whole.map { it.surface })
        val split = exact.candidates.drop(exact.wholeCount).single { it.surface == "寝た" }
        assertEquals(listOf("ね", "た"), split.spans.map { it.reading })
    }

    /** The exact path itself: 昨日寝た, not merely something ending in 寝た (機能寝た would pass that). */
    @Test
    fun aSplitNextToAHomophoneReachesTheListAndThePanel() {
        val converter = converter()
        val text = "きのうねた"
        val run = converter.convert(text, limit = 20)
        assertEquals(OssStatus.OK, run.status)
        assertTrue(run.candidates.toString(), "昨日寝た" in run.candidates)
        val i = run.candidates.indexOf("昨日寝た")
        assertEquals(text, run.readings[i])
        assertEquals(listOf("昨日", "寝", "た"), run.spans[i]!!.map { it.surface })
        assertTrue("昨日寝た" in converter.exactCandidates(text)!!.candidates.map { it.surface })
    }

    /** Ordinary past forms the real dictionary already listed before the split work; the change must not push them out. */
    @Test
    fun ordinaryPastFormsStayListed() {
        val converter = converter()
        for ((reading, surfaces) in listOf(
            "みた" to listOf("見た"), "たべた" to listOf("食べた"), "わらった" to listOf("笑った"), "きた" to listOf("来た", "着た"),
            "ねた" to listOf("寝た"),
        )) {
            val r = converter.convert(reading, limit = 20)
            assertEquals(reading, OssStatus.OK, r.status)
            assertTrue("$reading ${r.candidates}", r.candidates.containsAll(surfaces))
        }
    }
}
