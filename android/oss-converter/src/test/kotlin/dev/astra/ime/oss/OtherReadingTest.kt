package dev.astra.ime.oss

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/** 1.0.4: [OssConverter.otherReading], the dictionary signal that a split reads another word the wrong way (我が子 = わがこ). */
class OtherReadingTest {
    @get:Rule
    val temp = TemporaryFolder()

    /** A mapped build over [rows] (0 BOS/EOS, 1 noun, 2 particle), as the app opens one; [mapped] false gives the upstream reference. */
    private fun converterOf(rows: List<String>, mapped: Boolean = true): OssConverter {
        val src = temp.newFolder().toPath()
        fun write(file: String, lines: List<String>) =
            Files.write(src.resolve(file), lines.joinToString("") { "$it\n" }.toByteArray(Charsets.UTF_8))
        write("id.def", listOf("0 BOS/EOS", "1 名詞", "2 助詞"))
        write("connection_single_column.txt", listOf("3", "0", "100", "900", "0", "300", "-100", "0", "50", "900"))
        write("dictionary00.txt", rows)
        for (i in 1..9) write("dictionary%02d.txt".format(i), emptyList())
        val out = temp.newFolder().toPath()
        OssDictionaryBuilder.build(MozcInputs.fromDirectory(src, includeSuffix = false), out)
        if (!mapped) return OssConverter(OssResources.load(out))
        MappedDictionary.pack(out)
        return OssConverter(MappedDictionary.open(out))
    }

    private val rows = listOf(
        "わがし\t1\t1\t3000\t和菓子", "わが\t1\t1\t2000\t我が", "し\t1\t1\t1000\t子", "わがこ\t1\t1\t2500\t我が子", "こ\t1\t1\t1500\t子",
        "ねた\t1\t1\t3000\tネタ", "ね\t1\t1\t2200\t寝", "た\t2\t2\t1000\tた",
    )

    private fun word(s: Int, e: Int, r: String, w: String) = Span(s, e, r, w, Span.Kind.WORD)

    @Test
    fun aSplitSpelledAsAnotherReadingsWordIsFound() {
        val c = converterOf(rows)
        val split = c.convert("わがし", limit = 10)
        assertEquals(listOf("和菓子", "我が子"), split.candidates.take(2))
        assertEquals("わがこ", c.otherReading("わがし", split.spans[1]!!))
        // The typed reading itself is never "another" reading, and one word is not a split.
        assertNull(c.otherReading("わがこ", listOf(word(0, 2, "わが", "我が"), word(2, 3, "こ", "子"))))
        assertNull(c.otherReading("わがし", listOf(word(0, 3, "わがし", "和菓子"))))
    }

    @Test
    fun splitsNoOtherReadingSpellsAreNotFlagged() {
        val c = converterOf(rows)
        // 寝+た: the shared prefix is one kana (not searched), and no reading stores 寝た anyway.
        val neta = c.convert("ねた", limit = 10)
        assertEquals("寝た", neta.candidates[1])
        assertNull(c.otherReading("ねた", neta.spans[1]!!))
        // Without わがこ in the dictionary there is nothing to find.
        val bare = converterOf(rows.filter { !it.startsWith("わがこ") })
        assertNull(bare.otherReading("わがし", bare.convert("わがし", limit = 10).spans[1]!!))
        // A literal or passthrough piece is not a word split.
        assertNull(c.otherReading("わがし", listOf(word(0, 2, "わが", "我が"), Span(2, 3, "し", "し", Span.Kind.LITERAL))))
    }

    @Test
    fun theUpstreamReferenceHasNoWalkAndFindsNone() {
        val c = converterOf(rows, mapped = false)
        assertNull(c.otherReading("わがし", c.convert("わがし", limit = 10).spans[1]!!))
    }
}
