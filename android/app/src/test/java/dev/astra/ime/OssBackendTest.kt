package dev.astra.ime

import dev.astra.ime.core.Alignment
import dev.astra.ime.core.CandidateClass
import dev.astra.ime.core.CandidateGroups
import dev.astra.ime.core.Segment
import dev.astra.ime.core.SegmentKind
import dev.astra.ime.oss.AddedWord
import dev.astra.ime.oss.EditPenalties
import dev.astra.ime.oss.MappedDictionary
import dev.astra.ime.oss.MozcInputs
import dev.astra.ime.oss.OssConverter
import dev.astra.ime.oss.OssDictionaryBuilder
import dev.astra.ime.oss.OssResources
import dev.astra.ime.oss.UserWords
import dev.astra.ime.oss.Word
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** Plain JVM: builds a tiny Mozc-format dictionary with :oss-converter and loads it like the app does. */
class OssBackendTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var compiled: Path

    @Before
    fun buildTinyDictionary() {
        val src = temp.newFolder("mozc").toPath()
        fun write(name: String, lines: List<String>) =
            Files.write(src.resolve(name), lines.joinToString("") { "$it\n" }.toByteArray(Charsets.UTF_8))
        write("id.def", listOf("0 BOS/EOS", "1 名詞", "2 助詞"))
        write("connection_single_column.txt", listOf("3", "0", "100", "900", "0", "300", "-100", "0", "50", "900"))
        write("dictionary00.txt", listOf("きょう\t1\t1\t3000\t今日", "あめ\t1\t1\t3500\t雨", "は\t2\t2\t1000\tは"))
        for (i in 1..9) write("dictionary%02d.txt".format(i), emptyList())
        compiled = temp.root.toPath().resolve("compiled")
        OssDictionaryBuilder.build(MozcInputs.fromDirectory(src, includeSuffix = false), compiled)
        MappedDictionary.pack(compiled)
        // The files the APK ships (android/app/oss-assets.lock): the mapped lexicon, the matrix and the manifest.
        val lock = listOf(MappedDictionary.FILE, OssResources.CONNECTION, OssResources.MANIFEST)
            .joinToString("") { "${sha256(Files.readAllBytes(compiled.resolve(it)))}  $it\n" }
        Files.write(compiled.resolve(OssBackend.HASHES), lock.toByteArray(Charsets.UTF_8))
    }

    private fun load(dir: Path = compiled) = OssBackend.load(
        open = { name -> Files.newInputStream(dir.resolve(name)) },
        exists = { name -> Files.exists(dir.resolve(name)) },
        map = { name -> FileChannel.open(dir.resolve(name)).use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) } },
    )

    @Test
    fun loadsVerifiedAssetsAndConverts() {
        val loaded = load()
        assertEquals(OssBackend.LoadState.READY, loaded.state)
        val candidates = OssBackend.candidatesOrNull(loaded.converter!!, "きょうはあめ", 10)!!
        assertEquals(listOf("今日は雨", "きょうはあめ"), candidates.map { it.surface })
        assertTrue(candidates.all { it.reading == "きょうはあめ" })
    }

    @Test
    fun theExactPanelCarriesAlignedWordsThatClassifyAsExact() {
        val converter = load().converter!!
        val panel = OssBackend.exactOrNull(converter, "あめ", null, null)!!
        assertEquals(1, panel.wholeCount)
        val word = panel.exact.first { it.surface == "雨" }
        assertEquals(listOf(Segment(0, 2, "あめ", "雨", SegmentKind.WORD)), Alignment.checked("あめ", word.surface, word.segments))
        assertEquals(CandidateClass.EXACT, CandidateGroups.classify("あめ", word))
    }

    @Test
    fun aSentenceHasNoWholeEntryButKeepsItsBestPath() {
        val panel = OssBackend.exactOrNull(load().converter!!, "きょうはあめ", null, null)!!
        assertEquals(0, panel.wholeCount)
        assertEquals("今日は雨", panel.exact.first().surface)
        assertEquals(listOf("今日", "は", "雨"), Alignment.checked("きょうはあめ", "今日は雨", panel.exact.first().segments)!!.map { it.surface })
    }

    @Test
    fun anExactAnswerThatIsNotCleanFallsBackLikeConversion() {
        assertNull(OssBackend.exactOrNull(load().converter!!, "ぬぬ", null, null))
    }

    @Test
    fun aCancelledExactLookupGivesNothing() {
        assertNull(OssBackend.exactOrNull(load().converter!!, "きょうはあめ", null, null, cancelled = { true }))
    }

    @Test
    fun theLeadGuardStaysOnThePathToTheCandidateList() {
        val converted = OssBackend.convertOrNull(load().converter!!, "あめ", 10, EditPenalties())!!
        assertEquals("雨", converted.candidates.first().surface)
        assertEquals("あめ", converted.candidates.first().reading)
    }

    @Test
    fun candidatesCarryCheckedSegmentsForRepairUnits() {
        val converter = load().converter!!
        val converted = OssBackend.convertOrNull(converter, "きょうは😀あめ", 10)!!
        val best = converted.candidates.first()
        assertEquals("今日は😀雨", best.surface)
        val segments = Alignment.checked("きょうは😀あめ", best.surface, best.segments)!!
        assertEquals(listOf(SegmentKind.WORD, SegmentKind.WORD, SegmentKind.PASSTHROUGH, SegmentKind.WORD), segments.map { it.kind })
        assertEquals(listOf("今日は", "😀", "雨"), Alignment.units("きょうは😀あめ", best).map { it.surface })
        // The raw candidate claims no alignment: one unit.
        assertNull(converted.candidates.last().segments)
    }

    @Test
    fun finalListsAlwaysOfferRawAndKatakanaWithTheirWordsKeptInOrder() {
        val converter = load().converter!!
        // A judge that prefers the reverse dictionary order (stands in for zenz; no model needed).
        val reversed = dev.astra.ime.oss.zenz.ZenzRanking.Scorer { _, _, list -> FloatArray(list.size) { it * 10f } }
        val text = "きょうはあめ"
        val converted = OssBackend.convertOrNull(converter, text, 10)!!
        val (candidates, words) = ConversionWorker.withLiteralChoices(text, converted.candidates, converted.words)
        assertEquals(listOf("今日は雨", "きょうはあめ", "キョウハアメ"), candidates.map { it.surface })
        assertEquals(converted.words[0], words[0]) // words follow their candidate
        assertTrue(words[2].isEmpty()) // the inserted katakana carries no words (nothing word-level to learn)
        val kata = candidates[2]
        assertEquals(listOf("キョウハアメ"), Alignment.units(text, kata).map { it.surface })
        // Reordered by the judge, then capped: both literal choices are still there.
        val order = dev.astra.ime.oss.zenz.ZenzRanking.rerank(text, converted.candidates.map { it.surface },
            converted.candidates.map { it.reading }, 8, scorer = reversed)!!
        val judged = order.map { converted.candidates[it] }
        val final = ConversionWorker.withLiteralChoices(text, judged, order.map { converted.words[it] }).first.map { it.surface }
        assertTrue(text in final)
        assertTrue(final.indexOf("キョウハアメ") <= dev.astra.ime.core.LiteralChoices.KATAKANA_SLOT)
    }

    /** The zenz judge rewards learned words under the lattice's rule: a one-kana word counts alone, not inside a run. */
    @Test
    fun theJudgeCountsLearnedOneKanaWordsOnlyWhereTheLatticeDoes() {
        val src = temp.newFolder("kana").toPath()
        fun write(name: String, lines: List<String>) =
            Files.write(src.resolve(name), lines.joinToString("") { "$it\n" }.toByteArray(Charsets.UTF_8))
        write("id.def", listOf("0 BOS/EOS", "1 名詞", "2 助詞"))
        write("connection_single_column.txt", listOf("3", "0", "100", "900", "0", "300", "-100", "0", "50", "900"))
        write("dictionary00.txt", listOf("か\t1\t1\t2500\t蚊", "か\t1\t1\t3000\t化", "の\t2\t2\t1000\tの"))
        for (i in 1..9) write("dictionary%02d.txt".format(i), emptyList())
        val out = temp.root.toPath().resolve("kana-compiled")
        OssDictionaryBuilder.build(MozcInputs.fromDirectory(src, includeSuffix = false), out)
        val converter = OssConverter(OssResources.load(out))
        // Prefers 蚊 by 1.5 nats: a learned word (3) outweighs it even one rank (1) lower; the rank alone does not.
        val judge = dev.astra.ime.oss.zenz.ZenzRanking.Scorer { _, _, list -> FloatArray(list.size) { if (list[it].startsWith("蚊")) 1.5f else 0f } }
        val learned = UserWords(1, mapOf("か" to mapOf("化" to 1500)), emptyMap())
        val strong = { w: Word -> w == Word("か", "化") }
        // Alone: the lattice puts 化 first and the judge's learned weight keeps it there.
        assertEquals("化", OssBackend.convertOrNull(converter, "か", 10, zenz = judge, user = learned)!!.candidates.first().surface)
        assertEquals("蚊", OssBackend.convertOrNull(converter, "か", 10, zenz = judge)!!.candidates.first().surface)
        // Inside かの neither the lattice nor the judge rewards it, with or without context-first ordering.
        for ((context, external) in listOf("" to false, "夏の" to true)) {
            val inRun = OssBackend.convertOrNull(converter, "かの", 10, zenz = judge, user = learned, leftContext = context, external = external, strong = strong)!!
            assertEquals(context, "蚊の", inRun.candidates.first().surface)
            assertTrue(inRun.candidates.any { it.surface == "化の" })
        }
        // A registered one-kana word (an addition too, as LearningStore builds it) still counts inside the run.
        val registered = UserWords(2, mapOf("か" to mapOf("化" to 300)), mapOf("か" to listOf(AddedWord("化", 3000, 1))))
        assertEquals("化の", OssBackend.convertOrNull(converter, "かの", 10, zenz = judge, user = registered)!!.candidates.first().surface)
    }

    /** A converter over [rows] with this file's tiny matrix (0 BOS/EOS, 1 noun, 2 particle). */
    private fun converterOf(name: String, rows: List<String>): OssConverter {
        val src = temp.newFolder(name).toPath()
        fun write(file: String, lines: List<String>) =
            Files.write(src.resolve(file), lines.joinToString("") { "$it\n" }.toByteArray(Charsets.UTF_8))
        write("id.def", listOf("0 BOS/EOS", "1 名詞", "2 助詞"))
        write("connection_single_column.txt", listOf("3", "0", "100", "900", "0", "300", "-100", "0", "50", "900"))
        write("dictionary00.txt", rows)
        for (i in 1..9) write("dictionary%02d.txt".format(i), emptyList())
        val out = temp.root.toPath().resolve("$name-compiled")
        OssDictionaryBuilder.build(MozcInputs.fromDirectory(src, includeSuffix = false), out)
        return OssConverter(OssResources.load(out))
    }

    /**
     * 1.0.3: one kana typed after committed text. か alone: the particle 1900 (BOS→particle 900), 化 3100, 課 3300; a
     * learned 化 (1500) leads the lattice. The model's lead for 化 decides only when clear (OssBackend.RANKING heldMargin).
     */
    @Test
    fun oneKanaAfterCommittedTextStaysKanaUnlessTheModelClearlyPrefersKanji() {
        val converter = converterOf("ka", listOf("か\t2\t2\t1000\tか", "か\t1\t1\t3000\t化", "か\t1\t1\t3200\t課"))
        // Stands in for zenz: 化 leads か by 1 nat after 自然 (narrow) and by 3 after 自動 (clear). Not measured model values.
        val judge = dev.astra.ime.oss.zenz.ZenzRanking.Scorer { context, _, list ->
            FloatArray(list.size) { i -> when (list[i]) { "化" -> if (context.endsWith("自動")) 0f else -2f; "か" -> -3f; else -> -6f } }
        }
        val learned = UserWords(1, mapOf("か" to mapOf("化" to 1500)), emptyMap())
        val strong = { w: Word -> w == Word("か", "化") }
        fun first(context: String, user: UserWords? = null, external: Boolean = context.isNotEmpty()) =
            OssBackend.convertOrNull(converter, "か", 10, zenz = judge, user = user, leftContext = context, external = external, strong = strong)!!
        assertEquals("化", converter.convert("か", 10, user = learned).candidates.first()) // the lattice alone, learned
        for (user in listOf(null, learned)) {
            val natural = first("自然", user)
            assertEquals("learned=${user != null}", "か", natural.candidates.first().surface)
            assertEquals("自然 then か: committed text is context, never part of the result", "か", natural.candidates.first().reading)
            val automatic = first("自動", user)
            assertEquals("化", automatic.candidates.first().surface)
            // Every candidate is kept, only reordered.
            assertEquals(setOf("か", "化", "課"), natural.candidates.map { it.surface }.toSet())
        }
        // Without committed text (context off, or a repaired unit only), the kana is the whole input and learning stands.
        assertEquals("化", first("", learned).candidates.first().surface)
        assertEquals("化", first("自然", learned, external = false).candidates.first().surface)
        // A registered spelling is the user's explicit say: a narrow lead is enough for it.
        val registered = UserWords(2, mapOf("か" to mapOf("化" to 300)), mapOf("か" to listOf(AddedWord("化", 3000, 1))))
        assertEquals("化", first("自然", registered).candidates.first().surface)
        // Longer input is not one kana: 自然 + かい follows the model as before.
        val judgeOf = dev.astra.ime.oss.zenz.ZenzRanking.Scorer { _, _, list -> FloatArray(list.size) { i -> if (list[i] == "化の") 0f else -1f } }
        val run = converterOf("kano", listOf("か\t2\t2\t1000\tか", "か\t1\t1\t3000\t化", "の\t2\t2\t1000\tの"))
        val longer = OssBackend.convertOrNull(run, "かの", 10, zenz = judgeOf, leftContext = "自然", external = true)!!
        assertEquals("化の", longer.candidates.first().surface)
    }

    /**
     * 1.0.3: 和菓子 3100 against 我が+子 3400 (1900 with わが→我が learned); see OssConverterTest for the lattice side. This
     * dictionary has no other reading for 子, so the split stands for any split that reads its words the usual way, such
     * as 寝+た: the margin rule. The real case, 子 cheaper read こ (我が子 is わがこ), is
     * [aSplitThatMisreadsAnotherWordNeverLeadsOnTheModelAlone] (1.0.4).
     */
    @Test
    fun aWholeWordYieldsToASplitOnlyOnAClearModelLead() {
        val converter = converterOf("wagashi", listOf("わがし\t1\t1\t3000\t和菓子", "わが\t1\t1\t2000\t我が", "し\t1\t1\t1000\t子"))
        val learned = UserWords(1, mapOf("わが" to mapOf("我が" to 1500)), emptyMap())
        val strong = { w: Word -> w == Word("わが", "我が") }
        fun judge(lead: Float) = dev.astra.ime.oss.zenz.ZenzRanking.Scorer { _, _, list ->
            FloatArray(list.size) { i -> when (list[i]) { "我が子" -> -3f + lead; "和菓子" -> -3f; else -> -9f } }
        }
        fun firstTwo(lead: Float, user: UserWords?, context: String = "") = OssBackend.convertOrNull(
            converter, "わがし", 10, zenz = judge(lead), user = user, leftContext = context, external = context.isNotEmpty(), strong = strong,
        )!!.candidates.take(2).map { it.surface }
        // No AI: the dictionary, learned or not.
        for (user in listOf(null, learned)) {
            assertEquals(listOf("和菓子", "我が子"), OssBackend.convertOrNull(converter, "わがし", 10, user = user)!!.candidates.take(2).map { it.surface })
        }
        for (context in listOf("", "おやつに")) {
            for (user in listOf(null, learned)) {
                // A narrow lead (1 nat), even with the learned weight on top: the whole word stays first.
                assertEquals("context=$context learned=${user != null}", listOf("和菓子", "我が子"), firstTwo(1f, user, context))
                // A clear lead (3 nats) moves the split first.
                assertEquals("context=$context learned=${user != null}", listOf("我が子", "和菓子"), firstTwo(3f, user, context))
            }
        }
    }

    /** A mapped build over [rows], as the app opens one. */
    private fun mappedConverterOf(name: String, rows: List<String>): OssConverter {
        converterOf(name, rows)
        val dir = temp.root.toPath().resolve("$name-compiled")
        MappedDictionary.pack(dir)
        return OssConverter(MappedDictionary.open(dir))
    }

    /**
     * 1.0.4 device report: 子 costs less read こ than read し, so 我が+子 for わがし reads 我が子 (わがこ) the wrong way; as in the
     * real dictionary there is no word わがこ, only that split. With no committed text and a whole-word leader, no model
     * lead (here up to 10 nats, invented) or learned part puts the split first; it is listed as misread for the history
     * stage. After committed text the 1.0.3 margin still applies, and a registered word in the split is the user's say.
     */
    @Test
    fun aSplitThatMisreadsAnotherWordNeverLeadsOnTheModelAlone() {
        val converter = mappedConverterOf("wagako", listOf(
            "わがし\t1\t1\t3000\t和菓子", "わが\t1\t1\t2000\t我が", "し\t1\t1\t1000\t子", "こ\t1\t1\t900\t子",
        ))
        val learned = UserWords(1, mapOf("わが" to mapOf("我が" to 1500)), emptyMap())
        val strong = { w: Word -> w == Word("わが", "我が") }
        fun judge(lead: Float) = dev.astra.ime.oss.zenz.ZenzRanking.Scorer { _, _, list ->
            FloatArray(list.size) { i -> when (list[i]) { "我が子" -> -3f + lead; "和菓子" -> -3f; else -> -9f } }
        }
        fun convert(lead: Float?, user: UserWords?, context: String = "") = OssBackend.convertOrNull(
            converter, "わがし", 10, zenz = lead?.let(::judge), user = user, leftContext = context, external = context.isNotEmpty(), strong = strong,
        )!!
        for (user in listOf(null, learned)) {
            for (lead in listOf(null, 1f, 3f, 10f)) {
                val r = convert(lead, user)
                assertEquals("lead=$lead learned=${user != null}", listOf("和菓子", "我が子"), r.candidates.take(2).map { it.surface })
                assertEquals(setOf("我が子"), r.misread)
            }
            // Committed text: the margin rule of 1.0.3, and nothing is marked for the history stage.
            assertEquals(listOf("和菓子", "我が子"), convert(1f, user, "おやつに").candidates.take(2).map { it.surface })
            assertEquals(listOf("我が子", "和菓子"), convert(3f, user, "おやつに").candidates.take(2).map { it.surface })
            assertEquals(emptySet<String>(), convert(3f, user, "おやつに").misread)
        }
        // Without the dictionary signal (the 1.0.3 path), a clear lead put the split first.
        val before = OssBackend.convertOrNull(converter, "わがし", 10, zenz = judge(3f), otherReading = { _, _ -> null })!!
        assertEquals("我が子", before.candidates.first().surface)
        // A registered 子 for し is explicit: the split leads the lattice and is not held.
        val registered = UserWords(2, mapOf("し" to mapOf("子" to 2500)), mapOf("し" to listOf(AddedWord("子", 3000, 1))))
        assertEquals("我が子", convert(3f, registered).candidates.first().surface)
    }

    @Test
    fun heldAheadUsesOnlyLatticeSignals() {
        fun word(s: Int, e: Int, r: String, w: String) = dev.astra.ime.oss.Span(s, e, r, w, dev.astra.ime.oss.Span.Kind.WORD)
        val kana = listOf(word(0, 1, "か", "か"))
        val kanji = listOf(word(0, 1, "か", "化"))
        assertTrue(OssBackend.heldAhead("か", kana, kanji, heldFirst = false, context = true))
        assertTrue(!OssBackend.heldAhead("か", kana, kanji, heldFirst = true, context = false))
        assertTrue(!OssBackend.heldAhead("か", kanji, kana, heldFirst = true, context = true)) // only a kana spelling is held
        assertTrue(!OssBackend.heldAhead("か", null, kanji, heldFirst = true, context = true)) // the raw candidate has no word
        val whole = listOf(word(0, 3, "わがし", "和菓子"))
        val split = listOf(word(0, 2, "わが", "我が"), word(2, 3, "し", "子"))
        assertTrue(OssBackend.heldAhead("わがし", whole, split, heldFirst = true, context = false))
        assertTrue(!OssBackend.heldAhead("わがし", whole, split, heldFirst = false, context = true)) // the dictionary preferred the split
        assertTrue(!OssBackend.heldAhead("わがし", whole, listOf(word(0, 3, "わがし", "和賀氏")), heldFirst = true, context = true)) // homophones compete
    }

    @Test
    fun nonOkStatusFallsBackToCore() {
        val converter = OssConverter(OssResources.load(compiled))
        // "ぬ" has no dictionary path (PARTIAL): the caller must use :core instead.
        assertNull(OssBackend.candidatesOrNull(converter, "ぬ", 10))
        assertNull(OssBackend.candidatesOrNull(converter, "あ".repeat(257), 10))
    }

    @Test
    fun missingOrTamperedAssetsNeverLoad() {
        val empty = temp.newFolder("empty").toPath()
        assertEquals(OssBackend.LoadState.MISSING, load(empty).state)

        // One changed byte in any shipped file, or a file missing from the hash list, fails the load.
        for (name in listOf(MappedDictionary.FILE, OssResources.CONNECTION, OssResources.MANIFEST)) {
            val tampered = temp.newFolder("tampered-$name").toPath()
            Files.list(compiled).use { files -> files.forEach { Files.copy(it, tampered.resolve(it.fileName)) } }
            val bytes = Files.readAllBytes(tampered.resolve(name))
            bytes[bytes.size - 1] = (bytes[bytes.size - 1] + 1).toByte()
            Files.write(tampered.resolve(name), bytes)
            val loaded = load(tampered)
            assertEquals(name, OssBackend.LoadState.FAILED, loaded.state)
            assertNull(name, loaded.converter)
        }
        val unlisted = temp.newFolder("unlisted").toPath()
        Files.list(compiled).use { files -> files.forEach { Files.copy(it, unlisted.resolve(it.fileName)) } }
        val hashes = unlisted.resolve(OssBackend.HASHES)
        Files.write(hashes, Files.readAllLines(hashes).filter { !it.endsWith(MappedDictionary.FILE) })
        assertEquals(OssBackend.LoadState.FAILED, load(unlisted).state)
    }

    @Test
    fun theLexiconIsHashedOncePerInstall() {
        val stamp = temp.root.toPath().resolve("stamp/verified").toFile()
        fun copy(name: String) = temp.newFolder(name).toPath().also { dir ->
            Files.list(compiled).use { files -> files.forEach { Files.copy(it, dir.resolve(it.fileName)) } }
        }
        var dir = copy("intact")
        fun loadWith(install: String) = OssBackend.load(
            open = { name -> Files.newInputStream(dir.resolve(name)) },
            exists = { name -> Files.exists(dir.resolve(name)) },
            map = { name -> FileChannel.open(dir.resolve(name)).use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) } },
            verified = VerifiedStamp(stamp, install),
        )
        assertEquals(OssBackend.LoadState.READY, loadWith("12:1000").state)
        assertTrue(stamp.isFile)

        // Corrupt one word cost (structurally still valid). Under the same install the hash is not re-run, which is
        // the point of the stamp; a new install (update) hashes again and refuses it. (A separate copy: Windows cannot
        // rewrite a file while it is mapped.)
        dir = copy("corrupted")
        val file = dir.resolve(MappedDictionary.FILE)
        val bytes = Files.readAllBytes(file)
        // Header: magic (8), version, count, then (offset, length) per section; section 7 is the word costs.
        val costs = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(16 + 7 * 16).toInt()
        bytes[costs] = (bytes[costs] + 1).toByte()
        Files.write(file, bytes)
        assertEquals(OssBackend.LoadState.READY, loadWith("12:1000").state)
        assertEquals(OssBackend.LoadState.FAILED, loadWith("12:2000").state)
        // A failed check records nothing: the stamp still names the first install.
        assertTrue(stamp.readText().startsWith("12:1000 "))
        // A missing or unreadable stamp just means "hash again".
        stamp.delete()
        assertEquals(OssBackend.LoadState.FAILED, loadWith("12:1000").state)
        stamp.mkdirs()
        assertEquals(OssBackend.LoadState.FAILED, loadWith("12:1000").state)
    }

    @Test
    fun verifyingStreamHashesUnreadRemainderOnClose() {
        val data = ByteArray(100_000) { (it % 251).toByte() }
        VerifyingInputStream(ByteArrayInputStream(data), sha256(data)).use { it.read(ByteArray(10)) }
        VerifyingInputStream(ByteArrayInputStream(data), sha256(data)).use { it.skip(50_000); it.read() }
        try {
            VerifyingInputStream(ByteArrayInputStream(data), sha256(data.copyOf(99_999))).use { it.read() }
            fail("hash mismatch must throw on close")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("mismatch"))
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
