package dev.astra.ime.oss

/** One dictionary word of a conversion: the reading it covers and its surface. */
data class Word(val reading: String, val surface: String) {
    /** Redacted: words carry user text. */
    override fun toString(): String = "Word(length=${surface.length})"
}

/** A word to add to the lattice that the dictionary lacks (e.g. a registered English name). */
class AddedWord(val surface: String, val cost: Int, val posId: Int)

/**
 * Immutable per-user adjustments for [OssConverter]: a cost [bonus] for learned dictionary words and extra
 * words the dictionary does not have. Built on the caller's side from on-device data; [version] must change
 * whenever the content changes because converted runs are cached by it.
 */
class UserWords(
    val version: Long,
    /** reading -> surface -> bonus (Mozc cost units, > 0 makes the word cheaper). */
    private val bonuses: Map<String, Map<String, Int>>,
    /** reading -> words missing from the dictionary. */
    private val additions: Map<String, List<AddedWord>>,
) {
    val isEmpty: Boolean = bonuses.isEmpty() && additions.isEmpty()

    /** Longest reading among [additions]; bounds the lattice scan. */
    val maxReadingLength: Int = additions.keys.maxOfOrNull { it.length } ?: 0

    fun bonus(reading: String, surface: String): Int = bonuses[reading]?.get(surface) ?: 0

    fun added(reading: String): List<AddedWord> = additions[reading].orEmpty()

    fun hasBonus(word: Word): Boolean = bonus(word.reading, word.surface) > 0

    /** Whether the user registered [surface] for [reading] by hand (an addition), as opposed to having chosen it once. */
    fun isRegistered(reading: String, surface: String): Boolean = additions[reading]?.any { it.surface == surface } == true

    /**
     * Whether a learned word may count where it was placed. A one-kana reading counts only [standalone] (its typed span
     * is the whole kana run: typed alone, or a 区切り part of one kana) or when the user registered it: two learned
     * one-kana words (か→化, さ→差) together would otherwise outbid a longer dictionary word (かさ→傘) in a longer run.
     */
    fun counts(reading: String, surface: String, standalone: Boolean): Boolean =
        standalone || reading.length > 1 || isRegistered(reading, surface)

    /** [bonus] where [counts] allows it, else 0. */
    fun bonus(reading: String, surface: String, standalone: Boolean): Int =
        if (counts(reading, surface, standalone)) bonus(reading, surface) else 0

    /**
     * The [words] of one converted candidate of [text] that may count as learned, by [counts]; [spans] are its spans
     * (WORD spans in the same order as [words]). Without matching spans a one-kana word is treated as part of a run.
     */
    fun countedWords(text: String, words: List<Word>, spans: List<Span>?): List<Word> {
        val wordSpans = spans?.filter { it.kind == Span.Kind.WORD }?.takeIf { it.size == words.size }
        return words.filterIndexed { i, w -> counts(w.reading, w.surface, wordSpans?.get(i)?.let { isWholeRun(text, it) } == true) }
    }

    override fun toString(): String = "UserWords(version=$version, readings=${bonuses.size}, added=${additions.size})"

    companion object {
        /**
         * Mozc dictionary_oss POS id of 名詞,固有名詞,一般 (id.def at the pinned revision d766d25); the POS given to
         * registered words. The compiled dictionary is pinned, so this cannot drift silently.
         */
        const val PROPER_NOUN_ID = 1920

        val EMPTY = UserWords(0, emptyMap(), emptyMap())

        /** Whether [span] covers a whole run of convertible kana of [text] (what [OssConverter] converts as one lattice). */
        fun isWholeRun(text: String, span: Span): Boolean =
            span.typedStart < span.typedEnd && span.typedEnd <= text.length &&
                (span.typedStart == 0 || !isConvertible(text[span.typedStart - 1])) &&
                (span.typedEnd == text.length || !isConvertible(text[span.typedEnd]))
    }
}
