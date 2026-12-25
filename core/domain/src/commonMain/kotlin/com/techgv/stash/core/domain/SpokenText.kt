package com.techgv.stash.core.domain

import com.techgv.stash.core.model.ReaderArticle
import com.techgv.stash.core.model.ReaderBlock

/**
 * A paragraph of an article that is read aloud. [part] is its number among everything reader mode draws, from top to
 * bottom: [TITLE], [STANDFIRST], then the blocks from [FIRST_BLOCK] on.
 */
data class SpokenParagraph(val part: Int, val text: String) {
    companion object {
        const val TITLE = 0
        const val STANDFIRST = 1
        const val FIRST_BLOCK = 2
    }
}

/** What "Listen" reads of an article, and in which pieces. */
object SpokenText {
    /** Android's speech engines refuse a text of 4,000 characters (`TextToSpeech.getMaxSpeechInputLength`). */
    const val LONGEST_PIECE = 3_900

    /** The end of a sentence and the space after it (not of "e.g. this"); Chinese and Japanese put none there. */
    private val sentenceEnd = Regex("""[.!?…।॥؟۔]+["'”’»)\]]*\s+(?![\s\p{Ll}])|[。！？]+["'”’」』）]*""")

    /** Everything but code, pictures and ornaments without a letter or digit. */
    fun paragraphs(article: ReaderArticle): List<SpokenParagraph> =
        (listOf(article.title, article.standfirst) + article.blocks.map { it.spoken }).mapIndexedNotNull { part, text ->
            text?.takeIf { it.any(Char::isLetterOrDigit) }?.let { SpokenParagraph(part, it) }
        }

    /** [text] cut after sentences into pieces an engine takes. Put together they are [text] again. */
    fun pieces(text: String): List<String> = buildList {
        var rest = text
        while (rest.length > LONGEST_PIECE) {
            val end = endOfPiece(rest)
            add(rest.take(end))
            rest = rest.drop(end)
        }
        add(rest)
    }

    private fun endOfPiece(text: String): Int {
        val piece = text.take(LONGEST_PIECE)
        val sentence = sentenceEnd.findAll(piece).lastOrNull()?.range?.last ?: piece.indexOfLast(Char::isWhitespace)
        return when {
            sentence >= 0 -> sentence + 1
            text[LONGEST_PIECE].isLowSurrogate() -> LONGEST_PIECE - 1
            else -> LONGEST_PIECE
        }
    }

    private val ReaderBlock.spoken: String?
        get() = when (this) {
            is ReaderBlock.Heading -> text.text
            is ReaderBlock.Paragraph -> text.text
            is ReaderBlock.Quote -> text.text
            is ReaderBlock.ListItem -> text.text
            is ReaderBlock.Code, is ReaderBlock.Image -> null
        }
}
