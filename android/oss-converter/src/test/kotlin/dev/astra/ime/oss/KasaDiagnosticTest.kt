package dev.astra.ime.oss

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths

/**
 * Opt-in check against a real built resource directory (lexicon.bin, the matrix and the manifest, e.g. the shipped
 * Mozc-UT one): set ASTRA_KASA_DIAG_RESOURCES to it. Skipped otherwise. Learned か→化 and さ→差 must not take
 * 傘 out of かさのわすれもの, without correction or with the app's conservative one (EditPenalties scaled by 2.0).
 */
class KasaDiagnosticTest {
    @Test
    fun learnedOneKanaWordsKeepTheShippedDictionaryAnswer() {
        val dir = System.getenv("ASTRA_KASA_DIAG_RESOURCES")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) }
        assumeTrue("ASTRA_KASA_DIAG_RESOURCES not set", dir != null && Files.isRegularFile(dir.resolve(MappedDictionary.FILE)))
        val converter = OssConverter(MappedDictionary.open(dir!!))
        val text = "かさのわすれもの"
        fun learned(bonus: Int, version: Long) =
            UserWords(version, mapOf("か" to mapOf("化" to bonus), "さ" to mapOf("差" to bonus)), emptyMap())
        for (user in listOf(null, learned(1500, 1), learned(2400, 2))) {
            for (correction in listOf(null, EditPenalties().scaled(2.0))) {
                val r = converter.convert(text, limit = 20, correction = correction, user = user)
                val label = "bonus=${user?.bonus("か", "化") ?: 0} correction=${correction != null}"
                assertEquals(label, OssStatus.OK, r.status)
                assertEquals(label, "傘の忘れ物", r.candidates.first())
                assertEquals(label, text, r.readings.first())
                assertEquals(label, listOf("傘", "の", "忘れ物"), r.spans.first()!!.map { it.surface })
            }
        }
    }
}
