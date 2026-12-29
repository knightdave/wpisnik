package pl.rycerz.wpisnik.core.post

import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import org.junit.Assert.*
import org.junit.Test

/** The tables write `[a]` for the image line `![a](/m/a.webp)`. */
class PostPicturesTest {
    private val short = Regex("(?m)^\\[([a-z])]$")
    private val long = Regex("!\\[([a-z])]\\(/m/\\1\\.webp\\)")
    private fun full(text: String) = short.replace(text) { "![${it.groupValues[1]}](/m/${it.groupValues[1]}.webp)" }
    private fun brief(text: String) = long.replace(text) { "[${it.groupValues[1]}]" }
    private fun line(text: String, name: String) =
        PostPictures.groups(text).flatMap { it.lines }.first { it.description == name }
    private fun gaps(text: String) = PostPictures.gaps(text,
        Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build().parse(text))

    @Test fun onlyAParagraphOfPlainImageLinesIsAGroup() {
        val a = "![a](/m/a.webp)"
        val b = "![b](/m/b.webp)"
        for ((text, expected) in listOf(
            a to 1, "$a\n$b" to 2, "One\n\n$a\n$b\n\nTwo" to 2, "# Head\n$a\n## Next" to 1,
            "![](/m/a.webp)" to 1, "![a](https://other.invalid/a.webp)" to 1,
            "One\n$a" to 0, "$a\nOne" to 0, "$a $b" to 0, "$a  \n$b" to 0, "$a\\\n$b" to 0, " $a" to 0, "\t$a" to 0,
            "![a](/m/a.webp \"title\")" to 0, "![*a*](/m/a.webp)" to 0, "![a\nb](/m/a.webp)" to 0, "[$a](/m)" to 0,
            "![a][x]\n\n[x]: /m/a.webp" to 0, "`$a`" to 0, "~~~\n$a\n~~~" to 0, "> $a" to 0, "- $a" to 0, "<div>\n$a\n</div>" to 0,
        )) {
            val lines = PostPictures.groups(text).flatMap { it.lines }
            assertEquals(text, expected, lines.size)
            for (line in lines) assertEquals("![${line.description}](${line.url})", text.substring(line.start, line.end))
        }
    }

    @Test fun descriptionsAndAddressesAreReadAsWrittenAndSurviveAChange() {
        for (description in listOf("a ] [ b", "*x* _y_ \\ ` `` <i> &amp; !", "\uD83D\uDEF6 łódź", "](/m/z.webp)", "")) {
            for (url in listOf("/m/a_(1).webp", "./a.webp", "/%28a%29/b.webp")) {
                val old = "One\n\n![old]($url)\n\nTwo"
                val change = PostPictures.describe(old, PostPictures.groups(old).single().lines.single(), description)
                val line = PostPictures.groups(change.text).single().lines.single()
                assertEquals(description, line.description)
                assertEquals(url, line.url)
                assertTrue(change.text.substring(change.cursor).startsWith("Two"))
            }
        }
        val escaped = "![A \\[boat\\] &amp;](/m/a.webp)"
        val line = PostPictures.groups(escaped).single().lines.single()
        assertEquals("A [boat] &", line.description)
        assertEquals(escaped, PostPictures.describe(escaped, line, "A [boat] &").text)
    }

    @Test fun insertTakesEveryPlaceAndLeavesTheCursorBelow() {
        val new = listOf(full("[x]"), full("[y]"))
        for ((text, expected) in listOf(
            "|" to "[x]\n[y]\n\n^", "|One" to "[x]\n[y]\n\n^One", "One|" to "One\n\n[x]\n[y]\n\n^",
            "One\n\n|" to "One\n\n[x]\n[y]\n\n^", "One\n\n|Two" to "One\n\n[x]\n[y]\n\n^Two",
            "O|ne" to "O\n\n[x]\n[y]\n\n^ne", "One\n\n#sea|" to "One\n\n[x]\n[y]\n\n^#sea",
            "One\n\n|#sea #sky" to "One\n\n[x]\n[y]\n\n^#sea #sky", "|#sea" to "[x]\n[y]\n\n^#sea",
            "\n|One" to "\n[x]\n[y]\n\n^One", "|\nOne" to "\n[x]\n[y]\n\n^One",
            "# Head\n|One" to "# Head\n\n[x]\n[y]\n\n^One", "- a\n- b\n|# Head" to "- a\n- b\n\n[x]\n[y]\n\n^# Head",
            "[a]\n\n|One" to "[a]\n\n[x]\n[y]\n\n^One", "~~~\ncode\n~~~\n|" to "~~~\ncode\n~~~\n\n[x]\n[y]\n\n^",
        )) {
            val source = full(text.replace("|", ""))
            val at = full(text.substringBefore('|')).length
            for (spot in listOf(PictureSpot.Cursor(at), PictureSpot.Gap(at))) {
                if (spot is PictureSpot.Gap && at !in gaps(source)) continue
                val change = PostPictures.insert(source, spot, new)!!
                assertEquals(expected, brief(change.text).let { it.take(brief(change.text.take(change.cursor)).length) } + "^" +
                    brief(change.text.drop(change.cursor)))
            }
        }
        val grid = full("One\n\n[a]\n[b]\n\nTwo")
        for ((name, after, expected) in listOf(
            Triple("a", false, "[x]\n[y]\n[a]\n[b]"), Triple("a", true, "[a]\n[x]\n[y]\n[b]"),
            Triple("b", true, "[a]\n[b]\n[x]\n[y]"),
        )) {
            val change = PostPictures.insert(grid, PictureSpot.Beside(line(grid, name).start, after), new)!!
            assertEquals("One\n\n$expected\n\nTwo", brief(change.text))
            assertEquals("Two", change.text.drop(change.cursor))
        }
    }

    @Test fun whatWouldNotRenderAsPicturesIsRefused() {
        val new = listOf(full("[x]"))
        for (text in listOf("One\n\n~~~\ncode", "<!--\ncode", "~~~\n|\n~~~", "![a](/m/a|.webp)", "\uD83D|\uDEF6")) {
            val at = if ('|' in text) text.indexOf('|') else text.length
            assertNull(text, PostPictures.insert(text.replace("|", ""), PictureSpot.Cursor(at), new))
        }
        for (bad in listOf(emptyList(), listOf("text"), listOf("[x](/m/x.webp)"), listOf("$new\n$new"))) {
            assertNull(PostPictures.insert("One", PictureSpot.Gap(3), bad))
        }
        assertNull(PostPictures.insert("One", PictureSpot.Beside(0, true), new))
    }

    @Test fun removingLeavesTheNeighboursApart() {
        for ((text, expected) in listOf(
            "One\n\n[x]\n\nTwo" to "One\n\n^Two", "One\n\n\n[x]\n\n\n\nTwo" to "One\n\n^Two", "# Head\n[x]\n# Next" to "# Head\n\n^# Next",
            "[x]\n\nTwo" to "^Two", "\n[x]\n\nTwo" to "\n^Two", "One\n\n[x]\n\n" to "One^", "[x]" to "^",
            "One\n\n[x]\n[a]\n\nTwo" to "One\n\n[a]\n\n^Two", "One\n\n[a]\n[x]\n[b]\n\nTwo" to "One\n\n[a]\n[b]\n\n^Two",
            "One\n\n[a]\n[x]" to "One\n\n[a]^", "One\n\n[x]\n\n#sea" to "One\n\n^#sea",
        )) {
            val source = full(text)
            val change = PostPictures.remove(source, line(source, "x"))
            assertEquals(expected, brief(change.text.take(change.cursor)) + "^" + brief(change.text.drop(change.cursor)))
        }
    }

    @Test fun gapsAreTheBlockStartsAndTheEndOnlyWithoutHashtags() {
        val source = full("# Head\nOne\ntwo\n\n- a\n\n  b\n- c\n\n[a]\n[b]\n\n> q\n\n~~~\n\nx\n~~~")
        val starts = listOf("# Head", "One", "- a", "![a]", "> q", "~~~")
        assertEquals(starts.map { source.indexOf(it) } + source.length, gaps(source))
        assertEquals(listOf(0, 5), gaps("One\n\n#sea #sky\n"))
        assertEquals(listOf(0), gaps("#sea"))
        assertEquals(listOf(0), gaps(""))
    }

    @Test fun moveToEveryPlaceKeepsTheOtherPictures() {
        val text = full("One\n\n[a]\n[b]\n[c]\n\nTwo\n\n[d]\n\n#sea")
        fun gap(before: String) = PictureSpot.Gap(text.indexOf(before))
        fun beside(name: String, after: Boolean) = PictureSpot.Beside(line(text, name).start, after)
        for ((name, spot, expected) in listOf(
            Triple("b", gap("One"), "[b]\n\nOne\n\n[a]\n[c]\n\nTwo\n\n[d]\n\n#sea"),
            Triple("a", gap("![a]"), "One\n\n[a]\n\n[b]\n[c]\n\nTwo\n\n[d]\n\n#sea"),
            Triple("a", gap("Two"), "One\n\n[b]\n[c]\n\n[a]\n\nTwo\n\n[d]\n\n#sea"),
            Triple("a", gap("#sea"), "One\n\n[b]\n[c]\n\nTwo\n\n[d]\n\n[a]\n\n#sea"),
            Triple("a", beside("c", true), "One\n\n[b]\n[c]\n[a]\n\nTwo\n\n[d]\n\n#sea"),
            Triple("c", beside("a", false), "One\n\n[c]\n[a]\n[b]\n\nTwo\n\n[d]\n\n#sea"),
            Triple("a", beside("d", false), "One\n\n[b]\n[c]\n\nTwo\n\n[a]\n[d]\n\n#sea"),
            Triple("d", beside("a", true), "One\n\n[a]\n[d]\n[b]\n[c]\n\nTwo\n\n#sea"),
            Triple("d", gap("Two"), "One\n\n[a]\n[b]\n[c]\n\n[d]\n\nTwo\n\n#sea"),
        )) assertEquals("$name to $spot", expected, brief(PostPictures.move(text, line(text, name), spot)!!.text))
        for ((name, spot) in listOf("b" to beside("b", true), "b" to beside("a", true), "b" to beside("c", false),
            "d" to gap("![d]"), "d" to gap("#sea"))) {
            assertEquals("$name to $spot", text, PostPictures.move(text, line(text, name), spot)!!.text)
        }
        val open = full("[a]\n\n~~~\ncode")
        assertNull(PostPictures.move(open, line(open, "a"), PictureSpot.Gap(open.length)))
    }

    @Test fun stepsDownAndUpPassTheSamePlaces() {
        for (tail in listOf("", "\n\n#sea")) {
            var text = full("[x]\n\n# Head\nOne\n\n[a]\n[b]\n\n- two\n\n[c]\n\nThree$tail")
            val expected = listOf(
                "[x]\n\n# Head\nOne\n\n[a]\n[b]\n\n- two\n\n[c]\n\nThree",
                "# Head\n\n[x]\n\nOne\n\n[a]\n[b]\n\n- two\n\n[c]\n\nThree",
                "# Head\n\nOne\n\n[x]\n\n[a]\n[b]\n\n- two\n\n[c]\n\nThree",
                "# Head\n\nOne\n\n[x]\n[a]\n[b]\n\n- two\n\n[c]\n\nThree",
                "# Head\n\nOne\n\n[a]\n[x]\n[b]\n\n- two\n\n[c]\n\nThree",
                "# Head\n\nOne\n\n[a]\n[b]\n[x]\n\n- two\n\n[c]\n\nThree",
                "# Head\n\nOne\n\n[a]\n[b]\n\n[x]\n\n- two\n\n[c]\n\nThree",
                "# Head\n\nOne\n\n[a]\n[b]\n\n- two\n\n[x]\n\n[c]\n\nThree",
                "# Head\n\nOne\n\n[a]\n[b]\n\n- two\n\n[x]\n[c]\n\nThree",
                "# Head\n\nOne\n\n[a]\n[b]\n\n- two\n\n[c]\n[x]\n\nThree",
                "# Head\n\nOne\n\n[a]\n[b]\n\n- two\n\n[c]\n\n[x]\n\nThree",
                "# Head\n\nOne\n\n[a]\n[b]\n\n- two\n\n[c]\n\nThree\n\n[x]",
            )
            fun walk(down: Boolean) = buildList {
                add(brief(text).removeSuffix(tail).trimEnd())
                while (true) {
                    val x = line(text, "x")
                    text = PostPictures.move(text, x, PostPictures.step(text, x, down) ?: break)!!.text
                    add(brief(text).removeSuffix(tail).trimEnd())
                }
            }
            assertEquals(expected, walk(down = true))
            // Only the line break missing below the heading is not taken away again.
            assertEquals(expected.reversed().dropLast(1) + expected.first().replace("Head\nOne", "Head\n\nOne"), walk(down = false))
        }
    }
}
