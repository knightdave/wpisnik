package pl.rycerz.wpisnik.devicetest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class KeyboardFrameTest {
    private val current = "InsetsSource id=3 type=ime frame=[0,496][2400,1080] visible=true"
    private val legacy = "InsetsSource: {mType=ITYPE_IME, mFrame=[0,510][2400,1080], mVisible=true}"

    @Test fun keyboardStartsAboveTheLetterKeysAndIncludesSuggestions() {
        val window = "type=statusBars frame=[0,0][2400,74] visible=true\n$current\n$current"
        assertEquals(496, keyboardTop(window, 1080, 598))
        assertEquals(510, keyboardTop(legacy, 1080, 601))
    }

    @Test fun failClosedOnInvisibleAmbiguousOrStaleFrames() {
        assertNull(keyboardTop("", 1080, 598))
        assertNull(keyboardTop(current.replace("true", "false"), 1080, 598))
        assertNull(keyboardTop(current.replace("type=ime", "type=imeCaptionBar"), 1080, 598))
        assertNull(keyboardTop(current, 2400, 1650))
        assertNull(keyboardTop(current, 1080, 490))
        assertNull(keyboardTop("$legacy\n$current", 1080, 598))
    }

    @Test fun acceptsTheOlderTypeLabelWithoutTreatingOtherSourcesAsTheKeyboard() {
        val ime = "InsetsSource type=ITYPE_IME frame=[0,524][2400,1080] visible=true"
        val other = ime.replace("ITYPE_IME", "ITYPE_IME_CAPTION_BAR")
        assertEquals(524, keyboardTop(ime, 1080, 598))
        assertNull(keyboardTop(other, 1080, 598))
        assertNull(keyboardTop(ime.replace("true", "false"), 1080, 598))
        assertNull(keyboardTop("$ime\n$current", 1080, 598))
    }
}
