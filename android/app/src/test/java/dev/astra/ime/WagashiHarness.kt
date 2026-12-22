package dev.astra.ime

import android.os.Handler
import android.os.Looper
import dev.astra.ime.oss.OssConverter
import dev.astra.ime.oss.Word
import dev.astra.ime.oss.zenz.ZenzRanking
import org.junit.Assert.assertTrue
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.util.concurrent.Executor

/**
 * 1.0.3 device report (わがし in the setup screen's try-out field: 我が子 | 和菓子の | 和菓子, while 和菓子 was meant) and its
 * fix: shared by [WagashiRankingTest] (synthetic, CI) and [WagashiRankingDiagnosticTest] (real dictionary, opt-in). Nothing
 * from the device (screenshot, history) is used: every history below is built here with [LearningStore], as the app builds it.
 */
internal object WagashiHarness {
    val split = listOf(Word("わが", "我が"), Word("し", "子"))

    /** The history kinds the report could involve; which one the device had is not known. */
    enum class History {
        NONE,
        /** わが→我が chosen explicitly once (a part of the split). */
        WORD,
        /** わがしの→和菓子の accepted: a prediction for わがし (the 和菓子の the device showed second). */
        PREDICTION,
        /** わがし→我が子 accepted as ranked first (as 1.0.3 could rank it). */
        IMPLICIT,
        /** わがし→我が子 from before provenance was kept. */
        LEGACY,
        /** わがし→我が子 chosen over what was ranked first: the user's say. */
        EXPLICIT,
        /** し→子 registered by hand: the user's say. */
        REGISTERED,
        /** WORD + PREDICTION + LEGACY together. */
        DEVICE_LIKE,
    }

    /** Whether the user's own say (explicit phrase, registered word) puts 我が子 first for this history. */
    fun userSaysSplit(h: History) = h == History.EXPLICIT || h == History.REGISTERED

    fun snapshot(h: History, dir: File): LearningSnapshot? {
        if (h == History.NONE) return null
        dir.mkdirs()
        if (h == History.LEGACY || h == History.DEVICE_LIKE) {
            // phrases.tsv as an older version wrote it, without provenance.tsv: legacy strength.
            File(dir, "phrases.tsv").writeText("わがし\t我が子\t1\t1\n", Charsets.UTF_8)
        }
        val store = LearningStore(dir, Executor { it.run() })
        store.load()
        when (h) {
            History.WORD -> store.learn("わが", "我が", listOf(split[0]), explicit = true)
            History.PREDICTION -> store.learn("わがしの", "和菓子の", listOf(Word("わがし", "和菓子"), Word("の", "の")), explicit = false)
            History.IMPLICIT -> store.learn("わがし", "我が子", split, explicit = false)
            History.EXPLICIT -> store.learn("わがし", "我が子", split, explicit = true)
            History.REGISTERED -> store.register("し", "子")
            History.DEVICE_LIKE -> {
                store.learn("わが", "我が", listOf(split[0]), explicit = true)
                store.learn("わがしの", "和菓子の", listOf(Word("わがし", "和菓子"), Word("の", "の")), explicit = false)
            }
            else -> Unit
        }
        return store.snapshot()
    }

    /** Stand-in for zenz: 我が子 (and 寝た) lead 和菓子 (ネタ) by [lead] nats. Invented values, not the model's. */
    fun judge(lead: Float) = ZenzRanking.Scorer { _, _, list ->
        FloatArray(list.size) { i ->
            when (list[i]) {
                "我が子", "寝た" -> -3f + lead
                "和菓子", "ネタ" -> -3f
                else -> -9f
            }
        }
    }

    fun idleUntil(condition: () -> Boolean) {
        repeat(1000) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(5)
        }
    }

    /** A worker as the app has one (`:core` loaded from the test assets), driven through [ConversionWorker.submitText]. */
    class Worker {
        val worker = ConversionWorker(RuntimeEnvironment.getApplication().assets, Handler(Looper.getMainLooper()))

        init {
            worker.load {}
            idleUntil { worker.isReady }
            assertTrue("the :core lexicon did not load", worker.isReady)
        }

        /** The final list the candidate bar gets for [text]: OSS + judge, learning, supplement, literal choices. */
        fun ranked(
            converter: OssConverter,
            scorer: ZenzRanking.Scorer?,
            text: String,
            learning: LearningSnapshot?,
            context: String = "",
            correction: Boolean = false,
        ): List<String> {
            worker.useForTests(converter, scorer)
            worker.correctionEnabled = correction
            var out: List<String>? = null
            worker.submitText(text, learning, context, arrange = true, external = context.isNotEmpty()) { c, _ -> out = c.map { it.surface } }
            idleUntil { out != null }
            return checkNotNull(out) { "no result" }
        }

        fun close() = worker.shutdown()
    }
}
