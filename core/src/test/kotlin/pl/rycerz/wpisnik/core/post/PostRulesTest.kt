package pl.rycerz.wpisnik.core.post

import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import pl.rycerz.wpisnik.core.post.PostRules.LastParagraph
import pl.rycerz.wpisnik.core.post.PostRules.TagBlock
import pl.rycerz.wpisnik.core.post.PostRules.Token

class PostRulesTest {
    private fun title(body: String, limit: Int = PostRules.DEFAULT_TITLE_LIMIT) = PostRules.autoTitle(body, limit)

    // The editor parses with inline spans too; the block answer must not depend on that.
    private val editorParser = Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES).build()

    private fun tagBlock(text: String) = PostRules.tagBlock(text, editorParser.parse(text))

    private fun assertUnchanged(text: String) {
        assertEquals(PostRules.Hashtags(text, emptyList()), PostRules.splitHashtags(text))
        assertAgrees(text)
    }

    private fun assertSplit(text: String, body: String, tags: List<String>) {
        assertEquals(PostRules.Hashtags(body, tags), PostRules.splitHashtags(text))
        assertAgrees(text)
    }

    /** splitHashtags and tagBlock over a document with inline spans give one answer. */
    private fun assertAgrees(text: String) {
        val block = tagBlock(text)
        val split = PostRules.splitHashtags(text)
        assertEquals(split.tags, block.tags)
        assertEquals(if (block.tags.isEmpty()) text.length else split.body.length, block.bodyEnd)
    }

    @Test fun titleIsTheFirstSentenceWithoutItsFullStop() {
        assertEquals("Ferry day at last", title("Ferry day at last. We waited two hours."))
    }

    @Test fun titleKeepsOtherEndMarks() {
        assertEquals("Is the ferry late?", title("Is the ferry late? Probably."))
        assertEquals("Wait...", title("Wait... then it came."))
    }

    @Test fun titleDropsMarkdownMarks() {
        assertEquals(
            "Rain again in Bergen, says the forecast",
            title("**Rain** again in _Bergen_, says [the forecast](https://example.org/f). More later."),
        )
    }

    @Test fun titleIgnoresDotsInsideWords() {
        assertEquals("Version 2.5 of the map is out", title("Version 2.5 of the map is out. Yes."))
    }

    @Test fun titleJoinsSoftLineBreaks() {
        assertEquals("First line continues here", title("First line\ncontinues here. Next."))
    }

    @Test fun titleEndsWithTheFirstBlock() {
        assertEquals("Morning swim", title("# Morning swim\n\nThe lake was cold."))
        assertEquals("Just a line without a stop", title("Just a line without a stop\n\nSecond paragraph."))
        assertEquals("Quoted first", title("> Quoted first. Then more."))
    }

    @Test fun titleSkipsImagesCodeAndHtml() {
        assertEquals("The pier was empty", title("![A pier](/media/p.webp)\n\nThe pier was empty. Cold."))
        assertEquals("After the code", title("```\nls\n```\n\nAfter the code. More."))
        assertEquals("Use git push today", title("Use `git push` today. Then rest."))
        assertEquals("Hello world", title("Hello <b>world</b>. Bye."))
        assertEquals("2 * 3 = 6", title("2 \\* 3 = 6. Done."))
    }

    @Test fun titleOfTextWithoutProseIsEmpty() {
        assertEquals("", title(""))
        assertEquals("", title("![x](/a.webp)\n"))
    }

    @Test fun titleAtTheLimitIsKept() {
        val text = "Wieczorem rozbiliśmy namiot nad samym morzem, patrząc w dal!"
        assertEquals(60, text.length)
        assertEquals(text, title(text, 60))
    }

    @Test fun titleOverTheLimitIsCut() {
        assertEquals(
            "Wieczorem rozbiliśmy namiot nad samym morzem, patrząc w f...",
            title("Wieczorem rozbiliśmy namiot nad samym morzem, patrząc w fale!"),
        )
        assertEquals(
            "Rano wyruszyliśmy z Gdańska w stronę Helu, ale korek na o...",
            title("Rano wyruszyliśmy z Gdańska w stronę Helu, ale korek na obwodnicy trwał prawie dwie godziny. Potem było lepiej."),
        )
    }

    @Test fun titleCutNeverSplitsASurrogatePair() {
        val text = "We packed the van and drove north along the coast roads \uD83D\uDE90 to the old pier."
        assertEquals(56, text.indexOf("\uD83D\uDE90"))
        assertEquals("We packed the van and drove north along the coast roads...", title(text))
    }

    @Test fun titleCutNeverSplitsACombiningSequence() {
        val text = "Kawiarnia przy plaży była zamknięta, więc piliśmy tu kawe\u0301 z termosu."
        assertEquals(57, text.indexOf('\u0301'))
        assertEquals("Kawiarnia przy plaży była zamknięta, więc piliśmy tu kaw...", title(text))
    }

    @Test fun titleHonoursOtherLimits() {
        assertEquals("Ferry day at the...", title("Ferry day at the old harbour. Rain.", 20))
        for (limit in listOf(3, 0, -1)) {
            assertThrows(IllegalArgumentException::class.java) { title("Ferry day at the old harbour. Rain.", limit) }
        }
    }

    @Test fun descriptionCollapsesWhitespaceAndJoinsBlocks() {
        assertEquals("Line one Line two. three four", PostRules.autoDescription("Line one\n\nLine   two.\n\n- three\n- four\n"))
    }

    @Test fun descriptionOverTheLimitIsCut() {
        assertEquals(
            "Rano wyruszyliśmy z Gdańska w stronę Helu. Korek na obwodnicy trwał prawie dwie godziny, więc zatrzymaliśmy się " +
                "na kawę w małej wsi. Potem droga była pusta aż d...",
            PostRules.autoDescription(
                "Rano wyruszyliśmy z Gdańska w stronę **Helu**.\nKorek na obwodnicy trwał prawie dwie godziny, więc zatrzymaliśmy " +
                    "się na kawę w [małej wsi](https://example.org/wies).\n\nPotem droga była pusta aż do samego końca półwyspu.",
            ),
        )
    }

    @Test fun descriptionCutNeverSplitsASurrogatePair() {
        val text = "Na promie było tłoczno, ale znaleźliśmy miejsce przy oknie i przez całą drogę patrzyliśmy na mewy, które " +
            "leciały tuż obok burty, czekając na okruchy od dzieci \uD83D\uDC26 i dorosłych."
        assertEquals(159, text.indexOf("\uD83D\uDC26"))
        val end = text.indexOf("od dzieci") + "od dzieci".length
        assertEquals(text.substring(0, end) + "...", PostRules.autoDescription(text))
    }

    @Test fun descriptionAtExactlyTheLimitIsKept() {
        assertEquals("a".repeat(160), PostRules.autoDescription("a".repeat(160)))
        assertEquals("a".repeat(160) + "...", PostRules.autoDescription("a".repeat(161)))
    }

    @Test fun hashtagsComeFromAnOnlyHashtagLastParagraph() {
        assertSplit("Ferry day.\n\n#Travel #van #travel\n", "Ferry day.\n", listOf("travel", "van"))
    }

    @Test fun hashtagsSpanTheLinesOfTheLastParagraph() {
        assertSplit("Text.\n\n#a #b\n#c\n", "Text.\n", listOf("a", "b", "c"))
    }

    @Test fun inlineHashtagStaysText() {
        assertUnchanged("Back in #Gdańsk today.\n")
    }

    @Test fun mixedLastParagraphStaysText() {
        assertUnchanged("Text.\n\n#van and more\n")
        assertUnchanged("Text.\n#van\n")
    }

    @Test fun tokensThatAreNotHashtags() {
        for (token in listOf("#2026", "#van,", "##van", "#", "#\uD83D\uDE90")) assertUnchanged("Text.\n\n$token\n")
    }

    @Test fun unicodeHashtagsAreComposedAndLowerCased() {
        assertSplit("Rano.\n\n#Zażółć #GĘŚLĄ #zaz\u0307o\u0301\u0142c\u0301\n", "Rano.\n", listOf("zażółć", "gęślą"))
    }

    @Test fun onlyHashtagsLeaveAnEmptyBody() {
        assertSplit("#van\n", "", listOf("van"))
        assertSplit("  #van  \n\n", "", listOf("van"))
    }

    @Test fun bodyIsKeptByteForByte() {
        assertSplit("Text.\r\n\r\n#van\r\n", "Text.\r\n", listOf("van"))
        assertSplit("Text.\n\n#van", "Text.\n", listOf("van"))
        assertSplit("Zdanie *pierwsze*  \n\n\n#van\n\n\n", "Zdanie *pierwsze*  \n", listOf("van"))
    }

    @Test fun indentedLinesAreCode() {
        assertUnchanged("Text.\n\n    #van\n")
        assertUnchanged("Text.\n\n\t#van\n")
    }

    @Test fun hashtagLineInsideAnUnclosedFenceStaysText() {
        assertUnchanged("Text.\n\n```\nls\n\n#van\n")
    }

    @Test fun hashtagLineInsideAClosedFenceStaysText() {
        assertUnchanged("Text.\n\n```\n#van\n```\n")
    }

    @Test fun hashtagLineInsideAnHtmlBlockStaysText() {
        // "<div>" and "</div>" are HTML blocks; the last block is "</div>", not the "#van" paragraph.
        assertUnchanged("Text.\n\n<div>\n\n#van\n\n</div>\n")
    }

    @Test fun hashtagLineInAQuoteOrListStaysText() {
        assertUnchanged("Text.\n\n> #van\n")
        assertUnchanged("Text.\n\n- #van\n")
    }

    @Test fun hashtagLineInsideAnHtmlCommentStaysText() {
        assertUnchanged("Text.\n\n<!--\n\n#van\n")
    }

    @Test fun paragraphOfOnlyANonBreakingSpaceBeforeTheTagsIsKept() {
        // A line holding only U+00A0 is not blank in Markdown: it is a paragraph of the body.
        assertSplit("Text.\n\n\u00A0\n\n#van", "Text.\n\n\u00A0\n", listOf("van"))
    }

    @Test fun tagParagraphMayHoldALineOfOnlyANonBreakingSpace() {
        assertSplit("#a\n\u00A0\n#b", "", listOf("a", "b"))
    }

    @Test fun indentedContinuationLinesBelongToTheTagParagraph() {
        assertSplit("Text.\n\n#a\n    #b\n", "Text.\n", listOf("a", "b"))
        assertSplit("Text.\n\n#a\n\t#b\n", "Text.\n", listOf("a", "b"))
    }

    @Test fun tagsDirectlyUnderAHeadingStayText() {
        assertUnchanged("# Morning\n#van\n")
    }

    @Test fun tagOverTheLengthBoundIsText() {
        assertSplit("Text.\n\n#${"a".repeat(64)}\n", "Text.\n", listOf("a".repeat(64)))
        assertUnchanged("Text.\n\n#${"a".repeat(65)}\n")
    }

    @Test fun titleKeepsANextLineCharacterAfterAnEndMark() {
        // U+0085 is neither whitespace for rule 3 nor the end of the text, so "!" does not end a sentence here.
        assertEquals("Hi!\u0085", title("Hi!\u0085"))
    }

    @Test fun cutNeverLeavesHalfAClusterWhenItDropsASpace() {
        // U+0600 joins the character after it into one cluster, here the space the cut would otherwise trim alone.
        assertEquals("A...", title("A\u0600 bcdef", 6))
    }

    @Test fun rulesNeverThrow() {
        for (text in listOf("a\uD800 b. #c", "\uDC00", "")) {
            PostRules.autoTitle(text, PostRules.DEFAULT_TITLE_LIMIT)
            PostRules.autoDescription(text)
            PostRules.splitHashtags(text)
        }
    }

    @Test fun tagBlockGivesTheLastParagraphAndItsTokens() {
        val text = "Rain.\n\n#Rain #r\r\n#river  "
        assertEquals(TagBlock(LastParagraph(7, 25, setApart = true,
            tokens = listOf(Token(7, 12, "rain"), Token(13, 15, "r"), Token(17, 23, "river"))), bodyEnd = 6,
            tags = listOf("rain", "r", "river")), tagBlock(text))
    }

    @Test fun tagBlockOfProseHasTokensButNoTags() {
        assertEquals(TagBlock(LastParagraph(0, 11, setApart = true,
            tokens = listOf(Token(0, 5, null), Token(6, 11, "rain"))), bodyEnd = 11, tags = emptyList()),
            tagBlock("Today #rain"))
        // A half-typed token makes no block; its paragraph is still described.
        assertEquals(listOf(Token(7, 14, "bridge"), Token(15, 16, null)),
            tagBlock("Rain.\n\n#bridge #").paragraph!!.tokens)
    }

    @Test fun tagBlockUnderAHeadingIsNotSetApart() {
        assertEquals(TagBlock(LastParagraph(10, 14, setApart = false, tokens = listOf(Token(10, 14, "van"))),
            bodyEnd = 14, tags = emptyList()), tagBlock("# Morning\n#van"))
    }

    @Test fun tagBlockWithoutALastParagraph() {
        for (text in listOf("", "Text.\n\n- #van", "# Morning", "Text.\n\n```\n#van\n```", "#")) {
            assertEquals(text, TagBlock(null, text.length, emptyList()), tagBlock(text))
        }
    }

    @Test fun tagBlockKeepsUnitsOfSupplementaryLetters() {
        val text = "\uD83C\uDF27\n\n#\uD835\uDC1Abc #z\u0307o\u0301\u0142w"
        assertEquals(listOf(Token(4, 9, "\uD835\uDC1Abc"), Token(10, 17, "\u017c\u00f3\u0142w")),
            tagBlock(text).paragraph!!.tokens)
    }

    @Test fun aTagWhoseLowerCaseComposesIsPublishedOnce() {
        // J and a combining caron lower-case to j and the caron, which compose to U+01F0: one tag, published composed.
        assertSplit("#J\u030C #\u01F0", "", listOf("\u01F0"))
    }

    @Test fun tagKeyIsIdempotent() {
        // J with a combining caron, capital I with dot above, a word ending in capital sigma, a decomposed Polish word.
        for (tag in listOf("J\u030C", "\u0130", "\u039F\u0394\u039F\u03A3", "Z\u0307o\u0301\u0142w")) {
            val key = PostRules.tagKey(tag)
            assertEquals(tag, key, PostRules.tagKey(key))
        }
        assertEquals("\u01F0", PostRules.tagKey("J\u030C"))
        assertEquals("\u017C\u00F3\u0142w", PostRules.tagKey("Z\u0307o\u0301\u0142w"))
        assertEquals("", PostRules.tagKey(""))
    }

    @Test fun tagOfAToken() {
        assertEquals("zażółć", PostRules.tagOf("#Zażółć"))
        assertEquals("zażółć", PostRules.tagOf("#Zaz\u0307o\u0301\u0142c\u0301"))
        assertEquals("a".repeat(64), PostRules.tagOf("#" + "a".repeat(64)))
        val notTags = listOf("#2026", "#van,", "##van", "#", "#\uD83D\uDE90", "van", "#a b", "#" + "a".repeat(65), "")
        for (token in notTags) {
            assertNull(token, PostRules.tagOf(token))
        }
    }
}
