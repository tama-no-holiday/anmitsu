package dev.astra.ime

import dev.astra.ime.WagashiHarness.History
import dev.astra.ime.oss.MappedDictionary
import dev.astra.ime.oss.MozcInputs
import dev.astra.ime.oss.OssConverter
import dev.astra.ime.oss.OssDictionaryBuilder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

/**
 * 1.0.4, synthetic (runs in CI): わがし through ConversionWorker's whole pipeline (OSS + judge, LearningSnapshot.arrange,
 * supplement, literal choices) over a tiny mapped dictionary like the APK's: 和菓子 3100 against 我が+子 3400, with 子 cheaper
 * read こ than し. As in the real dictionary there is no word わがこ: its best path is 我が+子 too. The judge is a stand-in
 * with invented leads (WagashiHarness.judge); no model runs here. Each history gets its own converter, so no run cached
 * for another store's snapshot (stores restart their versions) can stand in for it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WagashiRankingTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var harness: WagashiHarness.Worker

    @Before fun start() { harness = WagashiHarness.Worker() }

    @After fun stop() = harness.close()

    private val otherReadingOfKo = "こ\t1\t1\t900\t子"

    private val rows = listOf(
        "わがし\t1\t1\t3000\t和菓子", "わが\t1\t1\t2000\t我が", "し\t1\t1\t1000\t子", otherReadingOfKo,
        "の\t2\t2\t1000\tの", "ねた\t1\t1\t3000\tネタ", "ね\t1\t1\t2200\t寝", "た\t2\t2\t1000\tた",
    )

    /**
     * A mapped build, as the app opens it. [signal] false drops 子 read こ: the same わがし lattice, but nothing tells that
     * 我が+子 reads 子 the wrong way, so the pre-fix order.
     */
    private fun converterOf(signal: Boolean = true): OssConverter {
        val src = temp.newFolder().toPath()
        fun write(file: String, lines: List<String>) =
            Files.write(src.resolve(file), lines.joinToString("") { "$it\n" }.toByteArray(Charsets.UTF_8))
        write("id.def", listOf("0 BOS/EOS", "1 名詞", "2 助詞"))
        write("connection_single_column.txt", listOf("3", "0", "100", "900", "0", "300", "-100", "0", "50", "900"))
        write("dictionary00.txt", if (signal) rows else rows - otherReadingOfKo)
        for (i in 1..9) write("dictionary%02d.txt".format(i), emptyList())
        val out = temp.newFolder().toPath()
        OssDictionaryBuilder.build(MozcInputs.fromDirectory(src, includeSuffix = false), out)
        MappedDictionary.pack(out)
        return OssConverter(MappedDictionary.open(out))
    }

    private val leads = listOf<Float?>(null, 1f, 3f, 10f) // null: no model

    @Test
    fun withoutContextOnlyTheUsersOwnSayPutsTheMisreadSplitFirst() {
        for (history in History.entries) {
            val learning = WagashiHarness.snapshot(history, temp.newFolder())
            val converter = converterOf()
            for (lead in leads) for (correction in listOf(false, true)) {
                val ranked = harness.ranked(converter, lead?.let(WagashiHarness::judge), "わがし", learning, correction = correction)
                val label = "$history lead=$lead correction=$correction $ranked"
                assertEquals(label, if (WagashiHarness.userSaysSplit(history)) "我が子" else "和菓子", ranked.first())
                assertTrue(label, ranked.containsAll(listOf("和菓子", "我が子", "わがし")))
                if (history == History.PREDICTION || history == History.DEVICE_LIKE) {
                    assertEquals(label, listOf("和菓子", "和菓子の", "我が子"), ranked.take(3))
                }
            }
        }
    }

    /** The same pipeline without the dictionary signal reproduces the device's order: the evidence for what was fixed. */
    @Test
    fun theDevicesOrderComesBackWithoutTheSignal() {
        val device = WagashiHarness.snapshot(History.DEVICE_LIKE, temp.newFolder())
        val prediction = WagashiHarness.snapshot(History.PREDICTION, temp.newFolder())
        // A clear model lead alone (the 1.0.3 margin of 2 nats lets 3 through), or a narrow one with a legacy phrase.
        for ((lead, learning) in listOf(3f to prediction, 10f to prediction, 1f to device, 3f to device)) {
            val old = harness.ranked(converterOf(signal = false), WagashiHarness.judge(lead), "わがし", learning)
            val new = harness.ranked(converterOf(), WagashiHarness.judge(lead), "わがし", learning)
            println("わがし lead=$lead: before=${old.take(4)} after=${new.take(4)}")
            assertEquals(listOf("我が子", "和菓子の", "和菓子"), old.take(3))
            assertEquals(listOf("和菓子", "和菓子の", "我が子"), new.take(3))
        }
        // No model, legacy phrase alone: also first before, kept where the dictionary puts it after.
        assertEquals("我が子", harness.ranked(converterOf(signal = false), null, "わがし", device).first())
        assertEquals("和菓子", harness.ranked(converterOf(), null, "わがし", device).first())
    }

    /**
     * Two stores give snapshots of the same version (each starts over): one converter must not answer the second with
     * runs cached for the first. わが→我が learned (held behind 和菓子) and then し→子 registered, at version 3 both.
     */
    @Test
    fun anotherStoresSnapshotOfTheSameVersionIsNotServedFromTheCache() {
        val converter = converterOf()
        val word = WagashiHarness.snapshot(History.WORD, temp.newFolder())!!
        val registered = WagashiHarness.snapshot(History.REGISTERED, temp.newFolder())!!
        assertEquals(word.user.version, registered.user.version)
        assertEquals("和菓子", harness.ranked(converter, null, "わがし", word).first())
        assertEquals("我が子", harness.ranked(converter, null, "わがし", registered).first())
        assertEquals("和菓子", harness.ranked(converter, null, "わがし", word).first())
    }

    @Test
    fun committedTextAndOtherSplitsKeepTheMarginRule() {
        for (history in listOf(History.NONE, History.WORD, History.DEVICE_LIKE)) {
            val learning = WagashiHarness.snapshot(history, temp.newFolder())
            val converter = converterOf()
            // After committed text the model may still move the split first on a clear lead, never on a narrow one.
            assertEquals("$history", "和菓子", harness.ranked(converter, WagashiHarness.judge(1f), "わがし", learning, context = "おやつに").first())
            assertEquals("$history", "我が子", harness.ranked(converter, WagashiHarness.judge(3f), "わがし", learning, context = "母は").first())
        }
        val converter = converterOf()
        // 寝+た ends in kana, read as typed: a clear lead still puts it first; a narrow one does not.
        assertEquals("寝た", harness.ranked(converter, WagashiHarness.judge(3f), "ねた", null).first())
        assertEquals("ネタ", harness.ranked(converter, WagashiHarness.judge(1f), "ねた", null).first())
        // わがこ: 我が+子 is its best path (no word of its own), and nothing holds it.
        assertEquals("我が子", harness.ranked(converter, WagashiHarness.judge(0f), "わがこ", null).first())
    }
}
