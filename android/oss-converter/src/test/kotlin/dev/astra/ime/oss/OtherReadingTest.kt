package dev.astra.ime.oss

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

/**
 * 1.0.4: [OssConverter.otherReading], the dictionary signal that a split reads its last kanji the wrong way (我が+子 for
 * わがし is わがこ). As in the real dictionary, わがこ has no word of its own here: its best path is 我が+子 too.
 */
class OtherReadingTest {
    @get:Rule
    val temp = TemporaryFolder()

    /** A build over [rows] (0 BOS/EOS, 1 noun, 2 particle); [mapped] as the app opens one, else the upstream reference. */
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

    // 子 costs less read こ (900) than read し (1000).
    private val rows = listOf(
        "わがし\t1\t1\t3000\t和菓子", "わが\t1\t1\t2000\t我が", "し\t1\t1\t1000\t子", "こ\t1\t1\t900\t子",
        "ねた\t1\t1\t3000\tネタ", "ね\t1\t1\t2200\t寝", "た\t2\t2\t1000\tた",
    )

    private fun word(s: Int, e: Int, r: String, w: String) = Span(s, e, r, w, Span.Kind.WORD)

    @Test
    fun aSplitWhoseLastKanjiIsCheaperReadOtherwiseIsFound() {
        for (mapped in listOf(true, false)) {
            val c = converterOf(rows, mapped)
            val split = c.convert("わがし", limit = 10)
            assertEquals(listOf("和菓子", "我が子"), split.candidates.take(2))
            assertEquals("mapped=$mapped", "わがこ", c.otherReading("わがし", split.spans[1]!!))
            // わがこ: no whole word, the split is the best path and reads 子 the cheap way already.
            val wagako = c.convert("わがこ", limit = 10)
            assertEquals("我が子", wagako.candidates.first())
            assertNull(c.otherReading("わがこ", wagako.spans[0]!!))
            // One word is not a split.
            assertNull(c.otherReading("わがし", listOf(word(0, 3, "わがし", "和菓子"))))
        }
    }

    @Test
    fun splitsThatReadTheirLastWordTheUsualWayAreNotFlagged() {
        val c = converterOf(rows)
        // 寝+た ends in kana: nothing to read otherwise.
        val neta = c.convert("ねた", limit = 10)
        assertEquals("寝た", neta.candidates[1])
        assertNull(c.otherReading("ねた", neta.spans[1]!!))
        // 子 read し is its cheapest reading here: nothing to find.
        val cheapShi = converterOf(rows.map { if (it == "こ\t1\t1\t900\t子") "こ\t1\t1\t1500\t子" else it })
        assertNull(cheapShi.otherReading("わがし", cheapShi.convert("わがし", limit = 10).spans[1]!!))
        // No other reading of 子 at all.
        val bare = converterOf(rows.filter { !it.endsWith("\t子") || it.startsWith("し\t") })
        assertNull(bare.otherReading("わがし", bare.convert("わがし", limit = 10).spans[1]!!))
        // A literal or passthrough piece is not a word split.
        assertNull(c.otherReading("わがし", listOf(word(0, 2, "わが", "我が"), Span(2, 3, "し", "し", Span.Kind.LITERAL))))
    }
}
