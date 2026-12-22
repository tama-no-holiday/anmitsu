package dev.astra.ime

import dev.astra.ime.WagashiHarness.History
import dev.astra.ime.oss.EditPenalties
import dev.astra.ime.oss.MappedDictionary
import dev.astra.ime.oss.OssConverter
import dev.astra.ime.oss.Word
import dev.astra.ime.oss.zenz.ZenzRanking
import org.junit.After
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
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Opt-in, like ContextParticleDiagnosticTest: set ASTRA_KASA_DIAG_RESOURCES to a real built resource directory. わがし and
 * the cases the fix must keep, through ConversionWorker's whole pipeline over the real dictionary (the app's path up to the
 * candidate bar's final order). The host cannot load the zenz library, so WagashiHarness.judge stands in with invented leads
 * (none, 1, 3, 10 nats); what is checked is the policy on real candidates, not the model. "before" is the same pipeline
 * without the dictionary signal (OssBackend.convertOrNull's otherReading off, nothing marked for history), assembled here
 * as ConversionWorker does it minus the supplement table: an emulation of 1.0.3, printed next to the worker's real result.
 * Every history gets its own converter (no cached run of another store), and every check is printed and collected, so one
 * failed expectation does not hide the others; the test fails at the end with all of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WagashiRankingDiagnosticTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var harness: WagashiHarness.Worker
    private lateinit var dir: Path
    private val failures = ArrayList<String>()

    @Before fun start() {
        val d = System.getenv("ASTRA_KASA_DIAG_RESOURCES")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        assumeTrue("ASTRA_KASA_DIAG_RESOURCES not set", d != null && Files.isRegularFile(d.resolve(MappedDictionary.FILE)))
        dir = d!!
        harness = WagashiHarness.Worker()
    }

    @After fun stop() { if (::harness.isInitialized) harness.close() }

    private fun converter() = OssConverter(MappedDictionary.open(dir))

    private fun check(label: String, ok: Boolean, detail: String) {
        println("${if (ok) "ok  " else "FAIL"} $label: $detail")
        if (!ok) failures += "$label: $detail"
    }

    private fun assertNoFailures() = assertTrue(failures.joinToString("\n", "${failures.size} failed:\n"), failures.isEmpty())

    /** ConversionWorker's pipeline by hand without the signal (1.0.3); correction as the worker sets it without the native model. */
    private fun before(converter: OssConverter, scorer: ZenzRanking.Scorer?, text: String, learning: LearningSnapshot?, correction: Boolean): List<String> {
        val penalties = if (correction) EditPenalties().scaled(ConversionWorker.CONSERVATIVE_CORRECTION) else null
        val c = OssBackend.convertOrNull(converter, text, ConversionWorker.LIMIT, penalties, scorer, learning?.user, "", false,
            { w: Word -> learning?.isStrong(w) == true }, otherReading = { _, _ -> null })!!
        val (arranged, words) = learning?.arrange(text, c.candidates, c.words, c.contextRanked) ?: (c.candidates to c.words)
        return ConversionWorker.withLiteralChoices(text, arranged, words).first.map { it.surface }
    }

    @Test
    fun wagashiAcrossModelLeadsHistoriesAndCorrection() {
        val plain = converter()
        val split = plain.convert("わがし", limit = 20)
        val i = split.candidates.indexOf("我が子")
        val spans = split.spans.getOrNull(i)
        val other = spans?.let { plain.otherReading("わがし", it) }
        println("dictionary わがし: ${split.candidates.take(6)}; 我が子 at $i, words ${split.words.getOrNull(i)?.map { "${it.reading}:${it.surface}" }}, other reading: $other")
        val wagako = plain.convert("わがこ", limit = 20)
        println("dictionary わがこ: ${wagako.candidates.take(6)}; first words ${wagako.words.firstOrNull()?.map { "${it.reading}:${it.surface}" }}")
        check("other reading of 我が子 for わがし", other == "わがこ", "$other")
        for (history in History.entries) {
            val learning = WagashiHarness.snapshot(history, temp.newFolder())
            val converter = converter()
            for (lead in listOf<Float?>(null, 1f, 3f, 10f)) for (correction in listOf(false, true)) {
                val scorer = lead?.let(WagashiHarness::judge)
                val old = before(converter, scorer, "わがし", learning, correction)
                val new = harness.ranked(converter, scorer, "わがし", learning, correction = correction)
                val label = "わがし $history lead=$lead correction=$correction"
                println("$label: before=${old.take(4)} after=${new.take(4)}")
                when (history) {
                    // An explicit phrase is the user's say.
                    History.EXPLICIT -> check(label, new.first() == "我が子", "first ${new.first()}, expected 我が子")
                    // A registered し→子 is not held by the fix: whatever it gave before, it gives now.
                    History.REGISTERED -> check(label, new.first() == old.first(), "first ${new.first()}, before ${old.first()}")
                    else -> check(label, new.first() == "和菓子", "first ${new.first()}, expected 和菓子")
                }
                check(label, new.containsAll(listOf("和菓子", "我が子")), "both listed: ${new.take(8)}")
                if (history == History.PREDICTION || history == History.DEVICE_LIKE) {
                    check(label, new.getOrNull(1) == "和菓子の", "second ${new.getOrNull(1)}, expected 和菓子の")
                }
            }
        }
        assertNoFailures()
    }

    @Test
    fun theCasesTheFixMustKeep() {
        val none = WagashiHarness.snapshot(History.NONE, temp.newFolder())
        val learned = WagashiHarness.snapshot(History.WORD, temp.newFolder())
        for ((label, learning) in listOf("unlearned" to none, "わが→我が" to learned)) {
            val converter = converter()
            val wagako = harness.ranked(converter, WagashiHarness.judge(0f), "わがこ", learning)
            check("わがこ $label", wagako.first() == "我が子", "${wagako.take(4)}")
            for (lead in listOf(1f, 3f)) {
                val neta = harness.ranked(converter, WagashiHarness.judge(lead), "ねた", learning)
                check("ねた lead=$lead $label", "寝た" in neta, "${neta.take(4)}")
            }
            val kinou = harness.ranked(converter, WagashiHarness.judge(1f), "きのうねた", learning)
            check("きのうねた $label", "昨日寝た" in kinou, "${kinou.take(4)}")
            val kasa = harness.ranked(converter, null, "かさのわすれもの", learning)
            check("かさのわすれもの $label", kasa.first() == "傘の忘れ物", "${kasa.take(3)}")
            // 自然 + か: committed text, a narrow (invented) lead for 化.
            val ka = ZenzRanking.Scorer { _, _, list -> FloatArray(list.size) { j -> when (list[j]) { "化" -> -4f; "か" -> -5f; else -> -12f } } }
            val particle = harness.ranked(converter, ka, "か", learning, context = "自然")
            check("自然+か $label", particle.first() == "か", "${particle.take(4)}")
        }
        assertNoFailures()
    }
}
