package pl.rycerz.wpisnik.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The row text rule of Home (D.2): a note shows its text, a titled post its title and one line of its text. */
class PostMetaRowTextTest {
    private fun meta(title: String?, text: String) = PostMeta("p.md", "0".repeat(40), title, text, null, null, emptyList(), 0, false)

    @Test fun aPostWithoutTitleIsANoteThatShowsItsText() {
        val m = meta(null, "Fog on the pass this morning.")
        assertTrue(m.isNote())
        assertEquals("Fog on the pass this morning.", m.rowText())
    }

    @Test fun aTitleEndingInThreeDotsIsANote() {
        val m = meta("The ferry was two hours late...", "The ferry was two hours late, so we ate cherries on the quay.")
        assertTrue(m.isNote())
        assertEquals("The ferry was two hours late, so we ate cherries on the quay.", m.rowText())
    }

    @Test fun aTitleThatIsTheFirstSentenceIsANote() {
        val text = "Fog on the pass this morning. We waited an hour with tea from the flask, then the road simply appeared."
        val m = meta("Fog on the pass this morning.", text)
        assertTrue(m.isNote())
        assertEquals(text, m.rowText())
    }

    @Test fun aTitleOfItsOwnIsATitledPost() {
        val m = meta("Three days on the coast road, one flat tyre", "The tyre gave up outside a village with one shop and no garage.")
        assertFalse(m.isNote())
        assertEquals("Three days on the coast road, one flat tyre", m.rowText())
        assertEquals("The tyre gave up outside a village with one shop and no garage.", m.excerpt())
    }

    @Test fun aTitledPostWithoutTextHasABlankExcerpt() {
        val m = meta("Notes from a slow week in the hills", "")
        assertFalse(m.isNote())
        assertEquals("Notes from a slow week in the hills", m.rowText())
        assertEquals("", m.excerpt())
    }

    @Test fun theNoteCutNeverSplitsASurrogatePair() {
        val m = meta(null, "a".repeat(199) + "\uD83D\uDE00" + " tail")
        assertEquals("a".repeat(199), m.rowText())
        assertEquals("a".repeat(198) + "\uD83D\uDE00", m.copy(text = "a".repeat(198) + "\uD83D\uDE00" + " tail").rowText())
        assertEquals("b".repeat(200), m.copy(text = "b".repeat(250)).rowText())
        // A note by its first sentence is cut the same way.
        val first = "c".repeat(20)
        assertEquals(first + "c".repeat(179), meta(first, first + "c".repeat(179) + "\uD83D\uDE00 tail").rowText())
    }

    /** The row's line says when the cut shortened the note: one ellipsis after trailing whitespace is trimmed. */
    @Test fun aShortenedNoteEndsInAnEllipsis() {
        val m = meta(null, "a".repeat(199) + "\uD83D\uDE00" + " tail")
        assertEquals("a".repeat(199) + "\u2026", m.rowLine())
        assertEquals("a".repeat(198) + "\uD83D\uDE00\u2026", m.copy(text = "a".repeat(198) + "\uD83D\uDE00" + " tail").rowLine())
        assertEquals("b".repeat(200) + "\u2026", m.copy(text = "b".repeat(250)).rowLine())
        assertEquals("word ".repeat(39) + "word\u2026", m.copy(text = "word ".repeat(50)).rowLine())
        assertEquals("b".repeat(200), m.copy(text = "b".repeat(200)).rowLine())
        val first = "Fog on the pass."
        assertEquals(first + " x".repeat(92) + "\u2026", meta(first, first + " x".repeat(150)).rowLine())
    }

    @Test fun aTitledPostsLineIsItsTitleWhole() {
        val title = "A title of its own that runs on " + "and on ".repeat(40)
        assertEquals(title, meta(title, "A body that starts elsewhere.").rowLine())
    }

    @Test fun theExcerptCutNeverSplitsASurrogatePairAndEndsInAnEllipsis() {
        val m = meta("Rails", "a".repeat(159) + "\uD83D\uDE00" + " tail")
        assertEquals("a".repeat(159) + "\u2026", m.excerpt())
        assertEquals("a".repeat(158) + "\uD83D\uDE00\u2026", m.copy(text = "a".repeat(158) + "\uD83D\uDE00" + " tail").excerpt())
        assertEquals("b".repeat(160) + "\u2026", m.copy(text = "b".repeat(250)).excerpt())
        assertEquals("ab ".repeat(53) + "a\u2026", m.copy(text = "ab ".repeat(60)).excerpt())
        assertEquals("b".repeat(160), m.copy(text = "b".repeat(160)).excerpt())
        assertEquals("short", m.copy(text = "short").excerpt())
    }

    /** isNote and rowText agree: a note's row text is its text, a titled post's is its title. */
    @Test fun isNoteAgreesWithTheRowText() {
        val cases = listOf(
            meta(null, "Only text."),
            meta("Ends in three dots...", "Ends in three dots, and goes on."),
            meta("First sentence.", "First sentence. Second sentence."),
            meta("A title of its own", "A body that starts elsewhere."),
            meta("A title of its own", ""),
            meta("", "An empty title is a prefix of every text."),
        )
        for (m in cases) {
            assertEquals(m.toString(), if (m.isNote()) m.text else m.title, m.rowText())
            assertEquals(m.toString(), m.rowText(), m.rowLine())
        }
    }
}
