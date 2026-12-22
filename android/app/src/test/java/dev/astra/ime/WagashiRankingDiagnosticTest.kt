package dev.astra.ime

import dev.astra.ime.WagashiHarness.History
import dev.astra.ime.oss.EditPenalties
import dev.astra.ime.oss.MappedDictionary
import dev.astra.ime.oss.OssConverter
import dev.astra.ime.oss.Word
import dev.astra.ime.oss.zenz.ZenzRanking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Opt-in, like ContextParticleDiagnosticTest: set ASTRA_KASA_DIAG_RESOURCES to a real built resource directory. わがし and
 * the cases the fix must keep, through ConversionWorker's whole pipeline over the real dictionary (the app's path up to the
 * candidate bar's final order). The host cannot load the zenz library, so WagashiHarness.judge stands in with invented leads
 * (none, 1, 3, 10 nats); what is checked is the policy on real candidates, not the model. "before" is the same pipeline
 * without the dictionary signal (OssBackend.convertOrNull's otherReading off, nothing marked for history), assembled here
 * as ConversionWorker does it minus the supplement table: an emulation of 1.0.3, printed next to the worker's real result.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WagashiRankingDiagnosticTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var harness: WagashiHarness.Worker
    private lateinit var converter: OssConverter

    @Before fun start() {
        val dir = System.getenv("ASTRA_KASA_DIAG_RESOURCES")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        assumeTrue("ASTRA_KASA_DIAG_RESOURCES not set", dir != null && Files.isRegularFile(dir.resolve(MappedDictionary.FILE)))
        converter = OssConverter(MappedDictionary.open(dir!!))
        harness = WagashiHarness.Worker()
    }

    @After fun stop() { if (::harness.isInitialized) harness.close() }

    /** ConversionWorker's pipeline by hand without the signal (1.0.3); correction as the worker sets it without the native model. */
    private fun before(scorer: ZenzRanking.Scorer?, text: String, learning: LearningSnapshot?, correction: Boolean): List<String> {
        val penalties = if (correction) EditPenalties().scaled(ConversionWorker.CONSERVATIVE_CORRECTION) else null
        val c = OssBackend.convertOrNull(converter, text, ConversionWorker.LIMIT, penalties, scorer, learning?.user, "", false,
            { w: Word -> learning?.isStrong(w) == true }, otherReading = { _, _ -> null })!!
        val (arranged, words) = learning?.arrange(text, c.candidates, c.words, c.contextRanked) ?: (c.candidates to c.words)
        return ConversionWorker.withLiteralChoices(text, arranged, words).first.map { it.surface }
    }

    @Test
    fun wagashiAcrossModelLeadsHistoriesAndCorrection() {
        val split = converter.convert("わがし", limit = 20)
        val i = split.candidates.indexOf("我が子")
        println("dictionary わがし: ${split.candidates.take(6)}; 我が子 at $i, other reading: ${split.spans.getOrNull(i)?.let { converter.otherReading("わがし", it) }}")
        assertEquals("わがこ", converter.otherReading("わがし", split.spans[i]!!))
        for (history in History.entries) {
            val learning = WagashiHarness.snapshot(history, temp.newFolder())
            for (lead in listOf<Float?>(null, 1f, 3f, 10f)) for (correction in listOf(false, true)) {
                val scorer = lead?.let(WagashiHarness::judge)
                val old = before(scorer, "わがし", learning, correction)
                val new = harness.ranked(converter, scorer, "わがし", learning, correction = correction)
                val label = "$history lead=$lead correction=$correction"
                println("わがし $label: before=${old.take(4)} after=${new.take(4)}")
                assertEquals(label, if (WagashiHarness.userSaysSplit(history)) "我が子" else "和菓子", new.first())
                assertTrue(label, new.containsAll(listOf("和菓子", "我が子")))
                if (history == History.PREDICTION || history == History.DEVICE_LIKE) assertEquals(label, "和菓子の", new[1])
            }
        }
    }

    @Test
    fun theCasesTheFixMustKeep() {
        val none = WagashiHarness.snapshot(History.NONE, temp.newFolder())
        val learned = WagashiHarness.snapshot(History.WORD, temp.newFolder())
        for ((label, learning) in listOf("unlearned" to none, "わが→我が" to learned)) {
            val wagako = harness.ranked(converter, WagashiHarness.judge(0f), "わがこ", learning)
            println("わがこ $label: ${wagako.take(4)}")
            assertEquals("我が子", wagako.first())
            for (lead in listOf(1f, 3f)) {
                val neta = harness.ranked(converter, WagashiHarness.judge(lead), "ねた", learning)
                println("ねた lead=$lead $label: ${neta.take(4)}")
                assertTrue(neta.toString(), "寝た" in neta)
            }
            val kinou = harness.ranked(converter, WagashiHarness.judge(1f), "きのうねた", learning)
            println("きのうねた $label: ${kinou.take(4)}")
            assertTrue(kinou.toString(), "昨日寝た" in kinou)
            val kasa = harness.ranked(converter, null, "かさのわすれもの", learning)
            println("かさのわすれもの $label: ${kasa.take(3)}")
            assertEquals("傘の忘れ物", kasa.first())
            // 自然 + か: committed text, a narrow (invented) lead for 化.
            val ka = ZenzRanking.Scorer { _, _, list -> FloatArray(list.size) { j -> when (list[j]) { "化" -> -4f; "か" -> -5f; else -> -12f } } }
            val particle = harness.ranked(converter, ka, "か", learning, context = "自然")
            println("自然+か $label: ${particle.take(4)}")
            assertEquals("か", particle.first())
        }
    }
}
