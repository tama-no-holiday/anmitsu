package dev.astra.ime.oss

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Opt-in check against a real built resource directory, like [KasaDiagnosticTest]: set ASTRA_KASA_DIAG_RESOURCES.
 * Skipped otherwise. Dictionary only, empty context, no AI. 1.0.2 on the shipped dictionary: わがし gave 和菓子 then 我が子
 * (わが:我が|し:子) unlearned, but 我が子 then 和菓子 once わが→我が had LearningStore.LATEST_BONUS (1500) alone.
 * Prints the leading candidates so a run shows the dictionary's actual order (nothing user-typed is involved).
 */
class LearnedSplitDiagnosticTest {
    private fun converter(): OssConverter {
        val dir = System.getenv("ASTRA_KASA_DIAG_RESOURCES")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        assumeTrue("ASTRA_KASA_DIAG_RESOURCES not set", dir != null && Files.isRegularFile(dir.resolve(MappedDictionary.FILE)))
        return OssConverter(MappedDictionary.open(dir!!))
    }

    private fun show(label: String, r: OssConversion) = println("$label: ${r.candidates.take(6)}")

    @Test
    fun aLearnedPartDoesNotSplitWagashi() {
        val c = converter()
        val plain = c.convert("わがし", limit = 20)
        show("わがし unlearned", plain)
        assertEquals(listOf("和菓子", "我が子"), plain.candidates.take(2))
        assertEquals(listOf(Word("わが", "我が"), Word("し", "子")), plain.words[1])
        // Exactly the bonus LearningStore gives the latest choice (count 1), and the stronger repeat-count bonus.
        for ((version, bonus) in listOf(1L to 1500, 2L to 2400)) {
            val learned = UserWords(version, mapOf("わが" to mapOf("我が" to bonus)), emptyMap())
            for (correction in listOf(null, EditPenalties().scaled(2.0))) {
                val r = c.convert("わがし", limit = 20, correction = correction, user = learned)
                show("わがし bonus=$bonus correction=${correction != null}", r)
                assertEquals("bonus=$bonus", "和菓子", r.candidates.first())
                assertTrue("bonus=$bonus ${r.candidates}", "我が子" in r.candidates.take(3))
            }
            assertEquals("和菓子", c.exactCandidates("わがし", learned)!!.candidates.first().surface)
            // Learning still works where it cuts no word.
            val wagako = c.convert("わがこ", limit = 20, user = learned)
            show("わがこ bonus=$bonus", wagako)
            assertEquals("我が子", wagako.candidates.first())
        }
    }

    @Test
    fun splitsStayListedAndTheKasaFixHolds() {
        val c = converter()
        val learned = UserWords(1, mapOf("わが" to mapOf("我が" to 1500), "か" to mapOf("化" to 1500), "さ" to mapOf("差" to 1500)), emptyMap())
        for (user in listOf(null, learned)) {
            val neta = c.convert("ねた", limit = 20, user = user)
            show("ねた learned=${user != null}", neta)
            assertTrue(neta.candidates.toString(), "寝た" in neta.candidates)
            val kinou = c.convert("きのうねた", limit = 20, user = user)
            show("きのうねた learned=${user != null}", kinou)
            assertTrue(kinou.candidates.toString(), "昨日寝た" in kinou.candidates)
            assertEquals("傘の忘れ物", c.convert("かさのわすれもの", limit = 20, user = user).candidates.first())
        }
    }

    /** The lattice side of 自然 + か: one kana alone, and しぜんか typed in one go, which must stay a separate case. */
    @Test
    fun oneKanaAndTheWholeReadingKeepTheirDictionaryCandidates() {
        val c = converter()
        val ka = c.convert("か", limit = 20)
        show("か", ka)
        assertTrue(ka.candidates.toString(), ka.candidates.take(2).containsAll(listOf("か", "化")))
        // The particle is a dictionary word spelled in kana (one WORD span), what the app's hold relies on. It is also the raw
        // candidate, whose spans and words stay empty (it is not learned or aligned): the lattice spans come in rawSpans.
        val kana = ka.candidates.indexOf("か")
        assertEquals(null, ka.spans[kana])
        assertEquals(emptyList<Word>(), ka.words[kana])
        assertEquals(listOf(Span(0, 1, "か", "か", Span.Kind.WORD)), ka.rawSpans)
        val learned = UserWords(1, mapOf("か" to mapOf("化" to 1500)), emptyMap())
        val kaLearned = c.convert("か", limit = 20, user = learned)
        show("か learned", kaLearned)
        // Whether 化 leads the dictionary alone once learned was never measured; what matters is that both stay within
        // the judge's reach and the particle is still the dictionary word the hold needs.
        assertTrue(kaLearned.candidates.toString(), kaLearned.candidates.take(ZENZ_SCORED).containsAll(listOf("か", "化")))
        assertEquals(listOf(Span(0, 1, "か", "か", Span.Kind.WORD)), kaLearned.rawSpans)
        val whole = c.convert("しぜんか", limit = 20)
        show("しぜんか", whole)
        assertTrue(whole.candidates.toString(), whole.candidates.containsAll(listOf("自然化", "自然下", "自然か")))
    }

    private companion object {
        /** OssBackend.ZENZ_SCORED: the particle must be among the candidates the app's judge scores. */
        const val ZENZ_SCORED = 8
    }
}
