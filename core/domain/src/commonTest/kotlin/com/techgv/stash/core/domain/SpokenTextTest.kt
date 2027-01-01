package com.techgv.stash.core.domain

import com.techgv.stash.core.model.ReaderArticle
import com.techgv.stash.core.model.ReaderBlock
import com.techgv.stash.core.model.RichText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpokenTextTest {
    private fun article(standfirst: String?, vararg blocks: ReaderBlock) = ReaderArticle("The headline", "example.com", standfirst, 5, blocks.toList())

    @Test
    fun theArticleIsReadFromTopToBottomWithoutCodeAndPictures() {
        val article = article(
            "The standfirst",
            ReaderBlock.Image("https://example.com/a.png", "A chart"),
            ReaderBlock.Heading(2, RichText("A heading")),
            ReaderBlock.Paragraph(RichText("A paragraph.")),
            ReaderBlock.Code("val x = 1"),
            ReaderBlock.Quote(RichText("A quote")),
            ReaderBlock.ListItem(RichText("A point"), ordered = true, index = 1),
        )
        assertEquals(
            listOf(
                SpokenParagraph(SpokenParagraph.TITLE, "The headline"),
                SpokenParagraph(SpokenParagraph.STANDFIRST, "The standfirst"),
                SpokenParagraph(SpokenParagraph.FIRST_BLOCK + 1, "A heading"),
                SpokenParagraph(SpokenParagraph.FIRST_BLOCK + 2, "A paragraph."),
                SpokenParagraph(SpokenParagraph.FIRST_BLOCK + 4, "A quote"),
                SpokenParagraph(SpokenParagraph.FIRST_BLOCK + 5, "A point"),
            ),
            SpokenText.paragraphs(article),
        )
    }

    @Test
    fun whatHasNothingToSayIsLeftOutAndTheOthersKeepTheirNumbers() {
        val article = article(null, *listOf("* * *", "", " \n", "हिन्दी", "—", "1984").map { ReaderBlock.Paragraph(RichText(it)) }.toTypedArray())
        assertEquals(
            listOf(SpokenParagraph(0, "The headline"), SpokenParagraph(5, "हिन्दी"), SpokenParagraph(7, "1984")),
            SpokenText.paragraphs(article),
        )
    }

    @Test
    fun textAnEngineTakesIsOnePiece() {
        for (text in listOf("One. Two. Three.", "a".repeat(SpokenText.LONGEST_PIECE))) assertEquals(listOf(text), SpokenText.pieces(text))
    }

    @Test
    fun aLongTextIsCutAfterSentencesAndLosesNothing() {
        val sentences = mapOf(
            "English" to "A slow reader keeps a shelf of links, e.g. this one, and returns to them “one evening at a time.” ",
            "Hindi" to "हिन्दी विश्व की एक प्रमुख भाषा है और भारत की एक राजभाषा है। ",
            "Tamil" to "தமிழ் மொழி தமிழர்களினதும் தமிழ் பேசும் பலரதும் தாய்மொழி ஆகும். ",
            "Chinese" to "汉语是世界上使用人数最多的语言之一。",
        )
        for ((language, sentence) in sentences) {
            val text = sentence.repeat(12_000 / sentence.length) + "The end"
            val pieces = SpokenText.pieces(text)
            assertEquals(text, pieces.joinToString(""), language)
            assertTrue(pieces.size > 3 && pieces.all { it.length <= SpokenText.LONGEST_PIECE }, "$language ${pieces.map { it.length }}")
            for (piece in pieces.dropLast(1)) {
                assertTrue(piece.startsWith(sentence) && piece.endsWith(sentence), "$language: a sentence is cut, …${piece.takeLast(30)}")
                assertTrue(piece.length > SpokenText.LONGEST_PIECE - sentence.length, "$language: a piece is shorter than it has to be")
            }
        }
    }

    @Test
    fun withoutSentencesItIsCutBetweenWordsAndNeverInsideACharacter() {
        val words = "ஒரு தமிழ் சொல் ".repeat(700)
        val pieces = SpokenText.pieces(words)
        assertEquals(words, pieces.joinToString(""))
        assertTrue(pieces.size > 1 && pieces.dropLast(1).all { it.endsWith(' ') }, "${pieces.map { it.takeLast(5) }}")

        val emoji = "a" + "😀".repeat(3_000)
        val cut = SpokenText.pieces(emoji)
        assertEquals(emoji, cut.joinToString(""))
        assertTrue(cut.size > 1 && cut.none { it.last().isHighSurrogate() }, "an emoji is cut in two")
    }
}
