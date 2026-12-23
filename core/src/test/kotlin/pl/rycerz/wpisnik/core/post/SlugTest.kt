package pl.rycerz.wpisnik.core.post

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SlugTest {
    @Test fun slugs() {
        assertEquals("rain-over-the-old-bridge", PostRules.slug("Rain over the old bridge"))
        assertEquals("most-nad-rzeka-zolc-i-lodz", PostRules.slug("Most nad rzeką, żółć i Łódź!"))
        assertEquals("van-life", PostRules.slug("🚐 Van life 🚐"))
        assertEquals("post", PostRules.slug("!!!")); assertEquals("post", PostRules.slug(""))
        val long = PostRules.slug("Działka po zimie: siedemnaście ślimaków, żaden z nich się nie spieszył i jeszcze trochę więcej")
        assertTrue(long, long.length <= 60 && !long.endsWith("-")); assertEquals("dzialka-po-zimie-siedemnascie-slimakow-zaden-z-nich-sie-nie", long)
    }

    @Test fun transliterationAndLengthBoundaries() {
        assertEquals("ll-ss-ae-oo-dd", PostRules.slug("łŁ ß æ Øø Đđ"))
        assertEquals("cafe-foo-bar", PostRules.slug("  Cafe\u0301__Foo/Bar!!!  "))
        val sixty = "a".repeat(60)
        for (cut in listOf("$sixty-def", "${sixty}def")) assertEquals(sixty, PostRules.slug(cut))
        assertEquals("a".repeat(59), PostRules.slug("a".repeat(59) + "-def"))
        assertEquals("a".repeat(57) + "-de", PostRules.slug("a".repeat(57) + "-de"))
    }
}
