package pl.rycerz.wpisnik.ui.composer

import org.junit.Assert.assertEquals
import org.junit.Test
import pl.rycerz.wpisnik.core.post.PostRules

class TagsTest {
    private val rain = "Rain over the old bridge."

    /** Suggestions with the cursor at the end of [text]. */
    private fun atEnd(text: String, used: List<String>) = suggestTags(text, text.length, used)

    @Test fun prefix() {
        val used = listOf("rain", "river", "bridge", "Rainbow")
        assertEquals(listOf("rain", "rainbow", "river"), atEnd("$rain\n\n#r", used))
        assertEquals(listOf("rain", "rainbow"), atEnd("$rain\n\n#RA", used))
        assertEquals(listOf("bridge", "rain", "rainbow", "river"), atEnd("$rain\n\n#bridge2 #", used))
        assertEquals(emptyList<String>(), atEnd("$rain\n\n#x", used))
        // Compared in NFC lower case: a decomposed tag matches a composed prefix and the other way round.
        assertEquals(listOf("\u017c\u00f3\u0142w"), atEnd("$rain\n\n#\u017b\u00d3", listOf("z\u0307o\u0301\u0142w")))
        assertEquals(listOf("\u017c\u00f3\u0142w"), atEnd("$rain\n\n#z\u0307", listOf("\u017c\u00f3\u0142w")))
        assertEquals(emptyList<String>(), atEnd("$rain\n\n#z", listOf("\u017c\u00f3\u0142w")))
        assertEquals(listOf("\uD835\uDC1Abc"), atEnd("$rain\n\n#\uD835\uDC1A", listOf("\uD835\uDC1Abc", "abc")))
    }

    @Test fun order() {
        val used = listOf("rain", "river", "river", "rome", "rain", "river", "ruin", "Rome", "bridge", "bridge",
            "bridge")
        assertEquals(listOf("river", "rain", "rome", "ruin"), atEnd("$rain\n\n#r", used))
    }

    @Test fun limit() {
        val used = (1..12).map { "tag$it" } + List(3) { "tag12" } + List(2) { "tag7" }
        assertEquals(listOf("tag12", "tag7", "tag1", "tag10", "tag11", "tag2", "tag3", "tag4", "tag5", "tag6"),
            atEnd("$rain\n\n#t", used))
    }

    @Test fun blockTagsLeftOut() {
        val used = listOf("rain", "river", "bridge")
        assertEquals(listOf("river"), atEnd("$rain\n\n#rain #r", used))
        assertEquals(listOf("river"), atEnd("$rain\n\n#Rain\n#bridge #r", used))
        assertEquals(listOf("river"), atEnd("$rain\n\n#bridge #rain #", used))
        assertEquals(listOf("rain", "river"), atEnd("#rain\n\n#r", used))               // an earlier paragraph
        assertEquals(listOf("rain", "river"), atEnd("$rain\n\n#rain c++ #r", used))       // not a tag block
        // Judged on the paragraph as it is: removing "#r" would split it, and "rain" would come back.
        assertEquals(listOf("rome"), suggestTags("#rain\n#r\n#river", 8, used + "rome"))
        // A tag typed in full is left out only when the block has it as another token.
        assertEquals(listOf("rain"), atEnd("$rain\n\n#bridge #rain", used))
        assertEquals(emptyList<String>(), atEnd("$rain\n\n#rain #bridge #rain", used))
    }

    @Test fun proseOffersTheExactMatch() {
        val used = listOf("rain", "rainbow")
        assertEquals(listOf("rain", "rainbow"), atEnd("Today #rain", used))
        assertEquals(listOf("rain", "rainbow"), atEnd("Today #rain was #rain", used))      // no tag block
        assertEquals("Today #rain now" to 12, applyTag("Today #rain now", 11, "rain"))   // the cursor moves only
    }

    /**
     * Lower case can undo a composition: J with a combining caron lowercases to j and the caron, which NFC composes
     * to U+01F0. The typed part, the candidates and the block's tags share one key, lower case then NFC.
     */
    @Test fun tagsCompareThroughOneKey() {
        val used = listOf("j\u030C")
        assertEquals(listOf("\u01F0"), atEnd("Today #J\u030C", used))
        assertEquals(emptyList<String>(), atEnd("#J\u030C #", used))
        assertEquals(emptyList<String>(), atEnd("Rain.\n\n#\u01F0 #", used))
        assertEquals(listOf("\u01F0"), atEnd("Rain.\n\n#bridge #\u01F0", listOf("J\u030C")))
        // The chip taken for "#J" and the caron is published as the same string the chip showed.
        val typed = "Rain.\n\n#J\u030C"
        val chip = atEnd(typed, used).single()
        val (taken, _) = applyTag(typed, typed.length, chip)
        assertEquals(listOf(chip), PostRules.splitHashtags(taken).tags)
    }

    @Test fun usedTagsThatAreNoHashtagAreLeftOut() {
        assertEquals(listOf("rome"), atEnd("$rain\n\n#r", listOf("r&b", "rock music", "#rain", "", "rome")))
    }

    @Test fun nothingOutsideTheLastParagraph() {
        val used = listOf("rain", "river")
        val earlier = "Rain #r\n\nMore text."
        assertEquals(emptyList<String>(), suggestTags(earlier, 7, used))
        assertEquals(listOf("rain", "river"), suggestTags("Rain #r", 7, used))
        val heading = "$rain\n\n# Notes #r"
        assertEquals(emptyList<String>(), atEnd(heading, used))
        assertEquals(emptyList<String>(), atEnd("$rain\n\n- #r", used))
        assertEquals(emptyList<String>(), atEnd("$rain\n\n```\n#r", used))
        assertEquals(emptyList<String>(), atEnd("$rain\n\n#", used))                     // a lone # is a heading
    }

    @Test fun onlyWhileTheCursorEndsAHashtag() {
        val used = listOf("rain", "river")
        val text = "$rain\n\n#rain #ri"
        assertEquals(listOf("river"), suggestTags(text, text.length, used))
        assertEquals(emptyList<String>(), suggestTags(text, text.length - 1, used))      // inside the token
        assertEquals(listOf("river"), suggestTags("$text more", text.length, used))
        assertEquals(emptyList<String>(), atEnd("$rain\n\nwet#r", used))
        assertEquals(emptyList<String>(), atEnd("$rain\n\n#r ", used))
        assertEquals(emptyList<String>(), atEnd("$rain\n\n#r-", used))
        assertEquals(emptyList<String>(), suggestTags(text, -1, used))
        assertEquals(emptyList<String>(), suggestTags(text, text.length + 1, used))
        assertEquals(emptyList<String>(), suggestTags("", 0, used))
        val pair = "$rain\n\n#\uD835\uDC1A"
        assertEquals(emptyList<String>(), suggestTags(pair, pair.length - 1, listOf("\uD835\uDC1Abc")))
    }

    @Test fun applyTagReplacesTheToken() {
        val text = "$rain\n\n#bridge #ra"
        val done = "$rain\n\n#bridge #rain "
        assertEquals(done to done.length, applyTag(text, text.length, "rain"))
        // A space already after the token is kept, not doubled; the cursor goes after it.
        val inside = "$rain\n\n#ra #bridge"
        assertEquals("$rain\n\n#rain #bridge" to rain.length + 8, applyTag(inside, rain.length + 5, "rain"))
        assertEquals("$rain\n\n#rain \n#bridge" to rain.length + 8,
            applyTag("$rain\n\n#r\n#bridge", rain.length + 4, "rain"))
        assertEquals("$rain\n\n#\u017c\u00f3\u0142w " to rain.length + 8,
            applyTag("$rain\n\n#z\u0307", rain.length + 5, "\u017c\u00f3\u0142w"))
        assertEquals("Rain #rain " to 11, applyTag("Rain #", 6, "rain"))
        // A supplementary letter inside the replaced token.
        assertEquals("$rain\n\n#\uD835\uDC1Abc " to rain.length + 8,
            applyTag("$rain\n\n#\uD835\uDC1A", rain.length + 5, "\uD835\uDC1Abc"))
        assertEquals("$rain\n\n#bridge #\uD835\uDC1Abc " to rain.length + 16,
            applyTag("$rain\n\n#bridge #\uD835\uDC1Ab", rain.length + 14, "\uD835\uDC1Abc"))
    }

    @Test fun applyTagLeavesOtherTextAlone() {
        val earlier = "Rain #r\n\nMore text."
        assertEquals(earlier to 7, applyTag(earlier, 7, "rain"))
        val text = "$rain\n\n#bridge #ra"
        assertEquals(text to text.length - 1, applyTag(text, text.length - 1, "rain"))
        assertEquals(text to text.length, applyTag(text, text.length, ""))
        assertEquals(text to text.length, applyTag(text, text.length, "two words"))
        assertEquals(text to text.length, applyTag(text, text.length, "#rain"))
        assertEquals(text to 99, applyTag(text, 99, "rain"))
    }
}
