package dev.astra.ime

import dev.astra.ime.oss.MappedDictionary
import dev.astra.ime.oss.OssConverter
import dev.astra.ime.oss.UserWords
import dev.astra.ime.oss.Word
import dev.astra.ime.oss.zenz.ZenzRanking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Opt-in, plain JVM: set ASTRA_KASA_DIAG_RESOURCES to a real built resource directory (as for SplitReadingPanelDiagnosticTest).
 * The app's ranking path (OssBackend.convertOrNull with the shipped weights) over the real dictionary, after each committed
 * context, for one typed か. The host's zenz library cannot load here, so a stand-in scorer gives invented leads: narrow
 * (1 nat) for 化 after 自然 and 本当, clear (4 nats) after 自動 and 効率. What it checks is the policy on real candidates,
 * not the model: a device run with zenz is still needed to see what the model actually prefers after each context.
 */
class ContextParticleDiagnosticTest {
    private fun converter(): OssConverter {
        val dir = System.getenv("ASTRA_KASA_DIAG_RESOURCES")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        assumeTrue("ASTRA_KASA_DIAG_RESOURCES not set", dir != null && Files.isRegularFile(dir.resolve(MappedDictionary.FILE)))
        return OssConverter(MappedDictionary.open(dir!!))
    }

    private val clear = setOf("自動", "効率")

    private val judge = ZenzRanking.Scorer { context, _, list ->
        val lead = if (clear.any { context.endsWith(it) }) 4f else 1f
        FloatArray(list.size) { i -> when (list[i]) { "化" -> -5f + lead; "か" -> -5f; else -> -12f } }
    }

    @Test
    fun oneKanaAfterEachCommittedContext() {
        val converter = converter()
        val learned = UserWords(1, mapOf("か" to mapOf("化" to 1500)), emptyMap())
        val strong = { w: Word -> w == Word("か", "化") }
        val expected = mapOf("自然" to "か", "本当" to "か", "自動" to "化", "効率" to "化")
        for (user in listOf(null, learned)) {
            for ((context, first) in expected) {
                val ranked = OssBackend.convertOrNull(converter, "か", ConversionWorker.LIMIT, zenz = judge, user = user,
                    leftContext = context, external = true, strong = strong)!!.candidates.map { it.surface }
                println("$context+か learned=${user != null}: ${ranked.take(6)}")
                assertEquals("$context learned=${user != null}", first, ranked.first())
                assertTrue(ranked.containsAll(listOf("か", "化")))
            }
        }
        // No committed text: the learned word decides, as before.
        val alone = OssBackend.convertOrNull(converter, "か", ConversionWorker.LIMIT, zenz = judge, user = learned, strong = strong)!!
        assertEquals("化", alone.candidates.first().surface)
    }

    @Test
    fun wagashiThroughTheRankingPath() {
        val converter = converter()
        val learned = UserWords(1, mapOf("わが" to mapOf("我が" to 1500)), emptyMap())
        // A narrow model lead for the split (1 nat): the whole word stays first, learned or not, with or without context.
        val narrow = ZenzRanking.Scorer { _, _, list -> FloatArray(list.size) { i -> when (list[i]) { "我が子" -> -4f; "和菓子" -> -5f; else -> -12f } } }
        for (user in listOf(null, learned)) {
            for (context in listOf("", "おやつに")) {
                val ranked = OssBackend.convertOrNull(converter, "わがし", ConversionWorker.LIMIT, zenz = narrow, user = user,
                    leftContext = context, external = context.isNotEmpty(), strong = { it == Word("わが", "我が") })!!.candidates.map { it.surface }
                println("わがし context=$context learned=${user != null}: ${ranked.take(6)}")
                assertEquals("和菓子", ranked.first())
                assertTrue("我が子" in ranked)
            }
        }
    }
}
