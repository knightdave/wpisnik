package pl.rycerz.wpisnik.ui.composer

import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.rycerz.wpisnik.ui.composer.Format.*

class FormattingTest {
    private fun shown(source: String, cursor: TextRange, composing: TextRange? = null, mdx: Boolean = false): String {
        val marks = analysis(source).hiddenMarks(cursor, composing, mdx)
        val out = StringBuilder(source)
        var right = source.length
        for (mark in marks.asReversed()) {
            assertTrue(mark.start < mark.end && mark.end <= right)
            out.delete(mark.start, mark.end)
            right = mark.start
        }
        return out.toString()
    }

    private fun PostAnalysis.marked(kind: Format, selection: TextRange) = markState(kind, selection) == true

    @Test fun headingAndNestedEmphasisUseOneParseAndShowTheirSourceAtEitherEdge() {
        val source = "## A **blue *boat***\n\nRest"
        val start = source.indexOf("**")
        val end = source.indexOf('\n')
        val before = markdownParses.get()
        assertEquals("A blue boat\n\nRest", shown(source, TextRange(source.length)))
        for (i in start..end) {
            val result = shown(source, TextRange(i))
            assertTrue(result, result.startsWith("## A **") && result.contains("**\n"))
        }
        assertEquals(source, shown(source, TextRange(end, start)))
        assertEquals(source, shown(source, TextRange(source.length), TextRange(end, start)))
        assertEquals(before + 1, markdownParses.get())
    }

    @Test fun inlineLinkKeepsTheDestinationInSourceAndRevealsItEvenFromTheLabel() {
        val source = "x [Pier](https://example.org/a_(b)) and **sea**"
        val label = source.indexOf("Pier")
        assertEquals("x Pier and sea", shown(source, TextRange(0)))
        val visibleLink = source.replace("**", "")
        for (i in label - 1..source.indexOf(" and")) assertEquals(visibleLink, shown(source, TextRange(i)))
        assertEquals(source, shown(source, TextRange(0), mdx = true))
    }

    @Test fun codePicturesEscapesAmbiguousLinksAndTagsNeverLoseACharacter() {
        for (sample in listOf(
            "`**code**`", "```md\n**word**\n```", "    **code**", "\\*literal\\*",
            "![**pier**](./pier.webp)", "[a](url \"a title\")", "[](url)", "<https://example.org>",
            "[a][id]\n\n[id]: https://example.org", "<pre>\n**x**\n</pre>", "#port #water",
        )) {
            val source = sample + "\n\nAfter"
            assertEquals(source, shown(source, TextRange(source.length)))
        }
    }

    @Test fun adjacentStylesDoNotConsumeWhitespaceOrAnActiveDelimiter() {
        val source = "A ***boat*** *here*\n\nAfter"
        assertEquals("A boat here\n\nAfter", shown(source, TextRange(source.length)))
        assertEquals("A ***boat*** here\n\nAfter", shown(source, TextRange(6)))
        assertEquals("A boat *here*\n\nAfter", shown(source, TextRange(source.indexOf("*here"))))
    }

    private fun edit(source: String, a: Int, b: Int, format: Format, expected: String, start: Int, end: Int = start) {
        val edit = checkNotNull(analysis(source).format(format, TextRange(a, b)))
        assertEquals(expected, source.replaceRange(edit.from, edit.to, edit.replacement))
        assertEquals(TextRange(start, end), edit.selection)
    }

    @Test fun emphasisTogglesOnlyAnActualDelimiterAndKeepsSelectionDirection() {
        edit("By sea", 6, 3, Bold, "By **sea**", 8, 5)
        edit("By **sea**", 8, 5, Bold, "By sea", 6, 3)
        edit("By _sea_", 4, 4, Italic, "By sea", 3)
        edit("By **sea**", 3, 10, Bold, "By sea", 3, 6)
        edit("By ", 3, 3, Bold, "By ****", 5)
        edit("", 0, 0, Italic, "**", 1)
        edit("a b ", 1, 4, Italic, "a *b* ", 3, 4)
    }

    @Test fun linkSelectsItsAddressOnRepeatAndPreservesIt() {
        edit("See Pier", 4, 8, Link, "See [Pier]()", 11)
        edit("", 0, 0, Link, "[]()", 1)
        val url = "https://example.org"
        val source = "[Pier]($url)"
        val result = checkNotNull(analysis(source).format(Link, TextRange(3)))
        assertEquals(source, source.replaceRange(result.from, result.to, result.replacement))
        assertEquals(TextRange(7, 7 + url.length), result.selection)
    }

    @Test fun lineCommandsKeepEndingsWithoutTouchingTheNextLineAtItsFirstOffset() {
        edit("a\r\nb\nc", 5, 0, Quote, "> a\r\n> b\nc", 9, 2)
        edit("> a\r\n> b\nc", 9, 2, Quote, "a\r\nb\nc", 5, 0)
        edit("one\rtwo", 0, 7, ListItem, "- one\r- two", 2, 11)
        edit("a\n", 2, 2, Heading, "a\n## ", 5)
        edit("## Boat", 5, 5, Heading, "Boat", 2)
        edit("#harbour", 0, 8, Heading, "## #harbour", 3, 11)
        edit("boat", 4, 4, ListItem, "- boat", 6)
    }

    @Test fun neverSplitGraphemesOrBreakAnExistingPhotoUrl() {
        val source = "🚢e\u0301"
        edit(source, 0, source.length, Bold, "**$source**", 2, 6)
        for (offset in listOf(1, 3)) {
            assertNull(analysis(source).format(Bold, TextRange(offset)))
        }
        assertNull(analysis("![pier](./pier.webp)").format(Link, TextRange(4)))
        assertNull(analysis("[pier](./pier.webp)").format(Italic, TextRange(10)))
        assertNull(analysis("a\r\nb").format(Quote, TextRange(2)))
    }

    @Test fun longPostsDoNotNeedASecondParseOrAChangeToTheTextToRevealAllMarks() {
        val source = "**waves** ".repeat(5000) + "\n\n#pier"
        val before = markdownParses.get()
        assertEquals("waves ".repeat(5000) + "\n\n#pier", shown(source, TextRange(source.length)))
        assertEquals(source, shown(source, TextRange(0, source.length)))
        assertEquals(before + 1, markdownParses.get())
    }

    @Test fun headingsUseTheLevelAlreadyOnEachLineAndKeepLiteralHashes() {
        edit("# First\r\n### Next", 0, 17, Heading, "First\r\nNext", 0, 11)
        edit("### Page", 7, 7, Heading, "Page", 3)
        edit("# A\n## B", 8, 0, Heading, "A\nB", 3, 0)
        edit("first\n#real", 0, 11, Heading, "## first\n## #real", 3, 17)
    }

    @Test fun unsafeEdgesAndHiddenDestinationsAreNotEditingTargets() {
        for (text in listOf("💻\u200D🧑", "👋🏿")) {
            assertNull(analysis(text).format(Bold, TextRange(2)))
        }
        assertNull(analysis("one **two**").format(Bold, TextRange(0, 8)))
        assertNull(analysis("`five`").format(Bold, TextRange(3)))
        assertNull(analysis("    x\n    y").format(Quote, TextRange(5)))
        assertNull(analysis("abc").format(Italic, TextRange(4)))
        assertNull(analysis("abc").format(Bold, TextRange(1, 1 + 3)))
        assertNull(analysis("one\n\ntwo").format(Bold, TextRange(0, 8)))
        assertNull(analysis("[a](x)").format(Bold, TextRange(4)))
        assertNull(analysis("![pier](./pier.webp)").format(Heading, TextRange(6)))
    }

    @Test fun undoAndRedoTreatEachCommandAsOneSourceEditIncludingTheOriginalSelection() {
        val words = "A pier\r\nA boat"
        for (kind in Format.entries) {
            val end = if (kind == Link) 6 else words.length
            val field = androidx.compose.foundation.text.input.TextFieldState(words, TextRange(end, 0))
            val command = requireNotNull(analysis(words).format(kind, field.selection))
            field.applyFormatting(command)
            val edited = field.text.toString()
            assertTrue(words != edited)
            assertEquals(command.selection, field.selection)
            field.undoState.undo()
            assertEquals(words, field.text.toString())
            assertEquals(TextRange(end, 0), field.selection)
            assertTrue(!field.undoState.canUndo)
            field.undoState.redo()
            assertEquals(edited, field.text.toString())
            assertEquals(command.selection, field.selection)
        }
    }

    @Test fun oneCommandDoesNotAbsorbThePreviousOrNextEdit() {
        val field = androidx.compose.foundation.text.input.TextFieldState("boat", TextRange(0, 4))
        field.applyFormatting(requireNotNull(analysis("boat").format(Bold, field.selection)))
        field.applyFormatting(requireNotNull(analysis("**boat**").format(Italic, field.selection)))
        assertEquals("***boat***", field.text.toString())
        field.undoState.undo()
        assertEquals("**boat**", field.text.toString())
        field.undoState.undo()
        assertEquals("boat", field.text.toString())
    }

    @Test fun anInlineCommandStartsInsideTheBlockAndNeverWrapsTwoParagraphs() {
        edit("## Boat", 0, 7, Bold, "## **Boat**", 5, 9)
        edit("- Boat", 6, 0, Italic, "- *Boat*", 7, 3)
        edit("> Boat", 0, 6, Link, "> [Boat]()", 9)
        edit("> - Sea", 0, 7, Bold, "> - **Sea**", 6, 9)
        for (text in listOf("## Boat\nSea", "- Boat\n- Sea", "> A\n> B", "Boat\n\nSea")) {
            for (kind in listOf(Bold, Italic, Link)) {
                assertNull(analysis(text).format(kind, TextRange(0, text.length)))
            }
        }
    }

    @Test fun applyOnlyMissingPrefixesAndPreserveBlankLinesAndIndentation() {
        edit("one\n\ntwo", 0, 8, ListItem, "- one\n\n- two", 2, 12)
        edit("- one\n\n- two", 0, 12, ListItem, "one\n\ntwo", 0, 8)
        edit("one\n## two", 0, 10, Heading, "## one\n## two", 3, 13)
        edit("one\n\ntwo", 0, 8, Quote, "> one\n> \n> two", 2, 14)
        edit("* item", 2, 6, ListItem, "item", 0, 4)
        edit("1. item", 7, 7, ListItem, "item", 4)
        edit(">pier", 2, 2, Quote, "pier", 1)
        edit("  # Pier", 4, 8, Heading, "  Pier", 2, 6)
        assertNull(analysis("Pier\n====").format(Heading, TextRange(2)))
    }

    @Test fun protectedBlocksIncludeTheEdgesOfTheirSourceLines() {
        for (block in listOf("```\ncode\n```", "    code", "[x]: https://example.org", "<pre>\nx\n</pre>")) {
            val text = block + "\n\nAfter"
            for (cursor in listOf(0, block.length)) for (kind in Format.entries) {
                assertNull("$kind $cursor $block", analysis(text).format(kind, TextRange(cursor)))
            }
            assertNull(analysis(text).format(Heading, TextRange(0, text.length)))
        }
    }

    @Test fun completeOpaqueInlinesCanStayInsideAStyleWithoutChangingTheirBytes() {
        for (inline in listOf("`abc`", "<https://example.org>", "![pier](./sea.png)", "[pier](url \"a title\")")) {
            val text = "At $inline now"
            val bold = "**$text**"
            edit(text, 0, text.length, Bold, bold, 2, text.length + 2)
            edit(bold, 0, bold.length, Bold, text, 0, text.length)
            assertNull(analysis(text).format(Bold, TextRange(0, 5)))
        }
    }

    @Test fun refuseEmptyRepeatsAndNeverCreateAnUnrecognisedEmphasisRun() {
        assertNull(analysis("****").format(Bold, TextRange(2)))
        assertNull(analysis("**").format(Italic, TextRange(1)))
        val source = "**b**c"
        val command = analysis(source).format(Bold, TextRange(5, 6)) ?: return
        val updated = source.replaceRange(command.from, command.to, command.replacement)
        assertEquals(2, analysis(updated).formats.count { it.kind == Bold })
    }

    @Test fun lineCommandsRespectExistingContainersAndReportOnlyFullyMarkedSelections() {
        edit("- item", 2, 6, Heading, "- ## item", 5, 9)
        edit("> ## a", 6, 6, Heading, "> a", 3)
        edit("> a", 3, 3, Heading, "> ## a", 6)
        edit("> a", 3, 3, ListItem, "> - a", 5)
        edit("> - a", 5, 5, Heading, "> - ## a", 8)
        edit("> - ## a", 8, 8, ListItem, "> ## a", 6)
        assertTrue(!analysis("- one\n\ntwo").marked(ListItem, TextRange(0, 10)))
        assertTrue(analysis("- one\n\n- two").marked(ListItem, TextRange(0, 12)))
    }

    @Test fun aLinkCannotEncloseAnotherLinkEvenWhenItsOnlySyntaxIsAnAngleBracket() {
        val words = "See <https://example.org> today"
        assertNull(analysis(words).format(Link, TextRange(0, words.length)))
    }

    @Test fun inlineStylesCannotConsumeIndentationOrClosingMarks() {
        val nested = "- one\n  - two"
        for (i in 6..9) assertNull(analysis(nested).format(Bold, TextRange(i)))
        edit("## Boat ##", 0, 10, Bold, "## **Boat** ##", 5, 9)
        assertNull(analysis("## Boat ##").format(Italic, TextRange(9)))
        edit("## Boat ##", 0, 10, Heading, "Boat", 0, 4)
    }

    @Test fun togglingAnInnerStyleKeepsItsEnclosingDelimiters() {
        edit("**_sea_**", 0, 9, Italic, "**sea**", 0, 7)
        edit("_**sea**_", 9, 0, Bold, "_sea_", 5, 0)
    }

    @Test fun boldWillNotInsertARuleOnAnEmptyLine() {
        for (line in listOf("", "  ", "Earlier\n\n", "> ", "- ")) {
            assertNull(line, analysis(line).format(Bold, TextRange(line.length)))
        }
    }

    @Test fun quotePreservesTheRelativeIndentationOfBulletsAndParagraphs() {
        for (next in listOf("  - b", "    - b", "\n  more", "\n    more")) {
            val raw = "- a\n$next"
            val quoted = raw.lines().joinToString("\n") { "> $it" }
            edit(raw, 0, raw.length, Quote, quoted, 2, quoted.length)
            edit(quoted, 0, quoted.length, Quote, raw, 0, raw.length)
        }
        edit("  a\n   b", 3, 8, Quote, "  > a\n  >  b", 5, 12)
        val raw = "a\n    b"
        val change = requireNotNull(analysis(raw).format(Heading, TextRange(raw.length)))
        val after = raw.replaceRange(change.from, change.to, change.replacement)
        assertTrue(after, analysis(after).marked(Heading, change.selection))
    }

    @Test fun aQuotedSeparatorStaysEmptyWhenAddingHeadingsOrBullets() {
        val raw = "> a\n> \n> b"
        for ((kind, prefix) in listOf(ListItem to "- ", Heading to "## ")) {
            val applied = "> " + prefix + "a\n> \n> " + prefix + "b"
            edit(raw, 0, raw.length, kind, applied, 0, applied.length)
            edit(applied, 0, applied.length, kind, raw, 0, raw.length)
        }
    }

    @Test fun aTypingPositionDoesNotMakeAHeadingOrRule() {
        val raw = "Sea\n"
        val change = requireNotNull(analysis(raw).format(ListItem, TextRange(raw.length)))
        val after = raw.replaceRange(change.from, change.to, change.replacement)
        // An empty bullet cannot interrupt a paragraph. It becomes a list when the first word arrives.
        assertEquals("Sea\n* ", after)
        assertTrue(analysis(after).spans.none { it.role == MarkdownRole.Heading })
        assertTrue(analysis(after + "pier").marked(ListItem, change.selection))
        assertNull(analysis("* ").format(Italic, TextRange(2)))
    }

    @Test fun activeStylesIgnoreTheSameBlockMarksAndWhitespaceAsTheCommand() {
        for ((kind, raw) in listOf(Bold to "## **boat**", Italic to " _boat_ ", Link to "> [pier](./pier)")) {
            val selection = TextRange(raw.length, 0)
            assertTrue(raw, analysis(raw).marked(kind, selection))
            assertTrue(analysis(raw).format(kind, selection) != null)
        }
    }

    @Test fun anEmptyBulletContinuesTheExistingListAndCanBeToggledBeforeTyping() {
        for (marker in listOf("- ", "* ", "+ ")) {
            val raw = marker + "a\n" + marker + "b\n"
            val after = raw + marker
            edit(raw, raw.length, raw.length, ListItem, after, after.length)
            assertTrue(after, analysis(after).marked(ListItem, TextRange(after.length)))
            edit(after, after.length, after.length, ListItem, raw, raw.length)
        }
    }

    @Test fun pendingBulletAfterAParagraphCanBeRemovedBeforeTyping() {
        for (raw in listOf("Sea\n", "Sky\r\n", "> Sky\n> ")) {
            val after = raw + "* "
            edit(raw, raw.length, raw.length, ListItem, after, after.length)
            assertTrue(after, analysis(after).marked(ListItem, TextRange(after.length)))
            edit(after, after.length, after.length, ListItem, raw, raw.length)
        }
    }

    @Test fun deepListsKeepTheWholeIndentationAndTheSameParents() {
        for (start in listOf("- a\n  - b\n    ", "10. Sea\n\n    ", "10. Sea\n\n\t")) {
            val last = if (start.startsWith("-")) "- c" else "shore"
            val raw = start + last
            val quoted = start + "> " + last
            edit(raw, raw.length, raw.length, Quote, quoted, quoted.length)
            edit(quoted, quoted.length, quoted.length, Quote, raw, raw.length)
            val heading = start + (if (last == "- c") "- ## c" else "## shore")
            edit(raw, raw.length, raw.length, Heading, heading, heading.length)
            edit(heading, heading.length, heading.length, Heading, raw, raw.length)
        }
    }

    @Test fun staleSelectionHasNoActiveButtons() {
        for (kind in Format.entries) assertTrue(!analysis("old").marked(kind, TextRange(6)))
    }

    @Test fun alignWithTheParagraphInsideAListEvenWithOptionalIndentOrTabs() {
        for ((head, indent) in listOf(
            "- a\n    - b\n\n" to "        ",
            "10. First\n\n    second\n" to "    ",
            "10. First\n\n" to "\t  ",
            "- a\n  - b\n" to "\t",
        )) {
            val prefix = head + indent
            val raw = prefix + "Sea"
            for ((kind, mark) in listOf(Quote to "> ", Heading to "## ")) {
                val expected = prefix + mark + "Sea"
                edit(raw, raw.length, raw.length, kind, expected, expected.length)
                edit(expected, expected.length, expected.length, kind, raw, raw.length)
                assertTrue(analysis(expected).protectedBlocks.isEmpty())
            }
        }
        val nested = "- one\n  - two\n\t- three"
        edit(nested, nested.length, nested.length, Quote, "- one\n  - two\n\t> - three", nested.length + 2)
    }

    @Test fun neverPullAParagraphOutOfABulletWhenItsIndentEndsInsideATab() {
        for (prefix in listOf("- a\n\n\t", "- a\n\n \t")) {
            val raw = prefix + "Sea\n\n\tPier"
            val at = TextRange(raw.indexOf("Sea"))
            for (kind in listOf(Quote, Heading, ListItem)) {
                assertNull("$kind $prefix", analysis(raw).format(kind, at))
            }
        }
    }

    @Test fun removeQuoteFromATabIndentedNestedBullet() {
        val raw = "- one\n  - two\n\t- three"
        val quoted = "- one\n  - two\n\t> - three"
        edit(quoted, quoted.length, quoted.length, Quote, raw, raw.length)
    }

    @Test fun refuseAQuoteIfItsSeparatorCannotFitInsideTheSelectedItem() {
        val raw = "- one\n\n  first\n\n  last"
        val selection = TextRange(raw.indexOf("first"), raw.length)
        assertNull(analysis(raw).format(Quote, selection))
        val spaced = raw.replace("first\n\n", "first\n  \n")
        val expected = "- one\n\n  > first\n  > \n  > last"
        edit(spaced, selection.start, spaced.length, Quote, expected, selection.start + 2, expected.length)
        edit(expected, selection.start + 2, expected.length, Quote, spaced, selection.start, spaced.length)
    }

    @Test fun aNewOuterItemUsesItsOwnListMarkerInsteadOfANestedOne() {
        val before = "- one\n  * two\n"
        edit(before, before.length, before.length, ListItem, before + "- ", before.length + 2)
        val spaced = "* one\n\n"
        edit(spaced, spaced.length, spaced.length, ListItem, spaced + "* ", spaced.length + 2)
    }

    @Test fun headingStaysInsideATabIndentedBullet() {
        val raw = "- a\n\t- b"
        val after = "- a\n\t- ## b"
        edit(raw, raw.length, raw.length, Heading, after, after.length)
        edit(after, after.length, after.length, Heading, raw, raw.length)
    }

    @Test fun removeTheBulletAfterATab() {
        val raw = "- a\n\t- b"
        val after = "- a\n\tb"
        edit(raw, raw.length, raw.length, ListItem, after, after.length)
    }

    @Test fun removeTheQuoteAfterATab() {
        val raw = "- a\n\t- b"
        val after = "- a\n\t> - b"
        edit(raw, raw.length, raw.length, Quote, after, after.length)
        edit(after, after.length, after.length, Quote, raw, raw.length)
    }

    @Test fun neverShiftATabToADifferentColumnWhenQuotingAList() {
        val raw = "1. a\n\t- b"
        assertNull(analysis(raw).format(Quote, TextRange(0, raw.length)))
    }

    @Test fun anOuterQuoteMustKeepAnItemsOwnQuote() {
        for (raw in listOf("- a\n  > b", "- a\n  > b\n  > c", "> a\n- b", "- a\n\n\t> b")) {
            val wrapped = raw.lines().joinToString("\n") { "> $it" }
            edit(raw, 0, raw.length, Quote, wrapped, 2, wrapped.length)
            edit(wrapped, 0, wrapped.length, Quote, raw, 0, raw.length)
        }
    }

    @Test fun literalAngleOnALazyContinuationIsNotAQuoteMarker() {
        val raw = "> a\n\t> b"
        val at = TextRange(raw.length)
        val post = analysis(raw)
        assertTrue(post.spans.none { it.role == MarkdownRole.Mark && it.start == raw.lastIndexOf('>') })
        assertTrue(!post.marked(Quote, at))
        assertNull(post.format(Quote, at))
        assertNull(post.format(Heading, at))
    }

    @Test fun quotingMustNotChangeTheListMarginAfterATab() {
        val raw = "1.\ta\n\n    b"
        assertNull(analysis(raw).format(Quote, TextRange(0, raw.length)))
    }

    @Test fun aQuotedTabbedListCanStillWrapWhenTheParsedStructureSurvives() {
        val raw = "- one\n\t- two"
        val wrapped = "> - one\n> \t- two"
        edit(raw, 0, raw.length, Quote, wrapped, 2, wrapped.length)
        edit(wrapped, 0, wrapped.length, Quote, raw, 0, raw.length)
    }

    @Test fun continueAnImplicitQuoteOnTheNextLineAndRemoveTheExplicitMarkAgain() {
        for (prefix in listOf("> a\n", "> a\r\n", "- > a\n  ", "> > a\n")) {
            val raw = prefix + "b"
            val explicit = prefix + "> b"
            edit(raw, raw.length, raw.length, Quote, explicit, explicit.length)
            edit(explicit, explicit.length, explicit.length, Quote, raw, raw.length)
        }
    }

    @Test fun aFlushLeftQuoteAfterABulletStartsItsOwnBlock() {
        for (item in listOf("- a", "1. a")) {
            val raw = item + "\nb"
            val separated = item + "\n> b"
            edit(raw, raw.length, raw.length, Quote, separated, separated.length)
            edit(separated, separated.length, separated.length, Quote, raw, raw.length)
        }
    }

    @Test fun doNotPullUnselectedLinesOutOfAListOrTurnThemIntoCode() {
        for (tail in listOf("\n    - b", "\n\n    b")) {
            val raw = "- a" + tail
            assertNull(raw, analysis(raw).format(Quote, TextRange(2)))
        }
    }
    @Test fun formattingTheParentCannotReinterpretUnselectedCodeOrRules() {
        for (next in listOf("~~~\n    ferry\n    ~~~", "```\n    pier\n    ```",
            "    literal", "---", "<pre>pier</pre>", "[boat]: /pier")) {
            val raw = "10. sea\n\n    $next"
            assertNull(next, analysis(raw).format(Quote, TextRange(4)))
            assertNull(next, analysis(raw).format(ListItem, TextRange(4)))
        }
    }

    @Test fun removingAListCannotTurnAnUnselectedParagraphIntoCode() {
        assertNull(analysis("1. sea\n\n    pier").format(ListItem, TextRange(4)))
    }

    @Test fun headingCannotTurnAnUnselectedParagraphIntoCode() {
        assertNull(analysis("sea\n    pier").format(Heading, TextRange(1)))
    }

    @Test fun removingAListMarkerCannotTurnAnotherBulletIntoPlainText() {
        assertNull(analysis("- sea\n    - pier").format(ListItem, TextRange(3)))
    }

    @Test fun anEmptyBulletCanWrapTheFollowingIndentedItemAndBeRemoved() {
        for (end in listOf("\n", "\r\n", "\r")) {
            val prefix = "Dock$end$end"
            val child = "$end  - pier"
            val at = prefix.length
            edit(prefix + child, at, at, ListItem, "$prefix- $child", at + 2)
            edit("$prefix- $child", at + 2, at + 2, ListItem, prefix + child, at)
        }
    }

    @Test fun removingABulletCannotMoveItsChildUnderAnotherBullet() {
        assertNull(analysis("- a\n- b\n  - c").format(ListItem, TextRange(6)))
    }

    @Test fun removingABulletCannotAbsorbAnEmptyItemBelowIt() {
        for (marker in listOf("- ", "-", "* ", "2. ")) {
            assertNull(marker, analysis("- milk\n$marker").format(ListItem, TextRange(4)))
        }
    }

    @Test fun removingAHeadingCannotAbsorbAnEmptyItemBelowIt() {
        for (marker in listOf("- ", "-", "* ", "2. ")) {
            assertNull(marker, analysis("## milk\n$marker").format(Heading, TextRange(4)))
        }
    }

    @Test fun anIndependentCodeBlockDoesNotPreventEditingThePrecedingText() {
        val raw = "sea\n\n~~~\nwords\n~~~"
        edit(raw, 0, 3, Quote, "> $raw", 2, 5)
        edit(raw, 0, 3, Heading, "## $raw", 3, 6)
        edit(raw, 0, 3, ListItem, "- $raw", 2, 5)
    }
}

// The experiment stays test-only. The editor keeps the source visible while typing.
private fun TextRange.touches(other: TextRange) = min <= other.max && other.min <= max
private fun TextRange.covers(other: TextRange) = min <= other.min && other.max <= max

/** Source ranges to omit for display, always in order. Never hide an active delimiter. */
private fun PostAnalysis.hiddenMarks(
    selection: TextRange,
    composing: TextRange? = null,
    mdx: Boolean = false,
): List<TextRange> {
    if (mdx || selection.max > text.length || (composing?.max ?: 0) > text.length) return emptyList()
    val marks = ArrayList<TextRange>()
    for ((_, outer, content) in formats) {
        if (outer.touches(selection) || composing != null && outer.touches(composing)) continue
        if (content.collapsed || !outer.covers(content) || outer.end > text.length) continue
        if (outer.start < content.start) marks.add(TextRange(outer.start, content.start))
        if (content.end < outer.end) marks.add(TextRange(content.end, outer.end))
    }
    marks.sortBy { it.start }
    // If two delimiters overlap we cannot map a tap back to one source position.
    for (i in 1 until marks.size) if (marks[i].start < marks[i - 1].end) return emptyList()
    return marks
}
