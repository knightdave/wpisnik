package pl.rycerz.wpisnik.core.post

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FrontMatterPatchTest {
    private fun fixture(name: String) = javaClass.getResource("/fixtures/frontmatter/$name")!!.readText()
    private val lf = listOf("imported-note.md", "handwritten-post.md", "date-plain.md", "date-iso.md", "date-long.md",
        "date-short.md", "zola-taxonomies.md", "comment-and-map.md", "hugo-yaml.md", "hugo-toml.md", "hugo-bundle-index.md",
        "jekyll-post.md").associateWith { fixture(it) }
    private val all = lf + ("handwritten-crlf" to lf.getValue("handwritten-post.md").replace("\n", "\r\n")) +
        ("handwritten-bom" to "\uFEFF" + lf.getValue("handwritten-post.md")) +
        ("imported-crlf" to lf.getValue("imported-note.md").replace("\n", "\r\n"))
    private fun edit(name: String, op: (FrontMatter) -> FrontMatter): String =
        FrontMatter.parse(all.getValue(name))!!.let { op(it.frontMatter).text + it.body }

    @Test fun editsCannotRebindASurvivingAliasToAnOlderDeclaration() {
        val yaml = "---\nfallback: &id OLD\ntitle: &id NEW\nrefs: {editor: *id}\n---\n"
        val header = FrontMatter.parse(yaml)!!.frontMatter
        fun target(f: FrontMatter) = (independentYaml(f.text)["refs"] as Map<*, *>)["editor"]
        assertEquals("NEW", target(header))
        assertThrows(IllegalArgumentException::class.java) { header.with("title", "updated") }
        assertThrows(IllegalArgumentException::class.java) { header.withList("title", listOf("updated")) }
        assertThrows(IllegalArgumentException::class.java) { header.without("title") }
        assertEquals("NEW", target(header.without("fallback")))
        assertEquals("updated", header.without("refs").with("title", "updated").scalar("title"))
        val local = FrontMatter.parse("---\nmeta: {source: &id x, copy: *id}\n---")!!.frontMatter
        assertEquals("---\n---", local.without("meta").text)
    }

    @Test fun tomlNumericEditsQuoteValuesOutsidePortableRanges() {
        val header = FrontMatter.parse("+++\ni = 1\nf = 1.0\nints = [1]\nfloats = [1.0]\n+++")!!.frontMatter
        for (v in listOf("9223372036854775808", "-9_223_372_036_854_775_809")) {
            assertEquals("i = \"$v\"\n", header.with("i", v).spanText("i"))
            assertEquals("ints = [\"$v\"]\n", header.withList("ints", listOf(v)).spanText("ints"))
            assertEquals("[\"$v\"]", renderTomlArray(listOf(v), null))
        }
        for (v in listOf("1e999", "-1e999", "1.0e-999")) {
            assertEquals("f = \"$v\"\n", header.with("f", v).spanText("f"))
            assertEquals("floats = [\"$v\"]\n", header.withList("floats", listOf(v)).spanText("floats"))
        }
        for (v in listOf("-9223372036854775808", "+9_223_372_036_854_775_807")) {
            assertEquals("i = $v\n", header.with("i", v).spanText("i"))
        }
        for (v in listOf("1.7976931348623157e308", "5e-324", "-0.0e-999")) {
            assertEquals("f = $v\n", header.with("f", v).spanText("f"))
        }
    }

    @Test fun standaloneTomlCommentsSurviveValueAndTableEdits() {
        val arrayComment = "# keep the maintainer's tag note"
        val tableComment = "# keep the deployment note"
        val header = listOf(
            "+++", "[meta]", "tags = [", "\"#old-entry\",", arrayComment, "]",
            tableComment, "[site]", "name = 'Wpisnik'", "+++",
        ).joinToString("\r\n", postfix = "\r\n")
        val original = FrontMatter.parse(header + "body")!!.frontMatter
        val changed = original.withList("meta.tags", listOf("travel"))
        assertEquals(listOf("travel"), changed.list("meta.tags"))
        val withoutKey = original.without("meta.tags")
        val withoutTable = original.without("meta")
        assertTrue("meta.tags" !in withoutKey.keys)
        assertTrue("meta" !in withoutTable.keys)
        for (result in listOf(changed, withoutKey, withoutTable)) {
            val comments = result.text.split("\r\n").filter { it.startsWith('#') }
            assertEquals(listOf(arrayComment, tableComment), comments)
            assertEquals("Wpisnik", result.scalar("site.name"))
            assertTrue("#old-entry" !in result.text)
        }
    }

    @Test fun tomlCommentTriviaKeepsItsBytesWhenAContainerDisappears() {
        val input = "+++\r\nroot = 'x'\r\n\r\n[meta]  # table\r\n" +
            "tags = [\t # key\r\n\t# standalone  \r\n  '# not a comment',  # item \r\n\t\r\n]# closing\r\n" +
            "# table footer\r\n\r\n[site]\r\nname = 'Wpisnik'\r\n+++\r\n  body\r\n"
        val tail = "\t# standalone  \r\n  # item \r\n\t\r\n# closing\r\n# table footer\r\n\r\n[site]\r\n" +
            "name = 'Wpisnik'\r\n+++\r\n  body\r\n"
        val head = "+++\r\nroot = 'x'\r\n\r\n"
        val table = "[meta]  # table\r\n"
        assertEquals(head + table + "tags = ['updated']\t # key\r\n" + tail,
            patch(input) { it.withList("meta.tags", listOf("updated")) })
        assertEquals(head + table + "tags = \"new value\"\t # key\r\n" + tail,
            patch(input) { it.with("meta.tags", "new value") })
        assertEquals(head + table + "\t # key\r\n" + tail, patch(input) { it.without("meta.tags") })
        assertEquals(head + "  # table\r\n\t # key\r\n" + tail, patch(input) { it.without("meta") })
    }

    @Test fun missingKeysAreInsertedInTheRightScope() {
        val input = "\uFEFF+++\r\n# lead\r\n[site]\r\n# keep\r\n[extra]\r\nname='label'\r\n+++"
        assertEquals("\uFEFF+++\r\nroot = \"new\"\r\n# lead\r\n[site]\r\n# keep\r\n[extra]\r\nname='label'\r\n+++",
            patch(input) { it.with("root", "new") })
        assertEquals("\uFEFF+++\r\n# lead\r\n[site]\r\n# keep\r\nname = \"new\"\r\n[extra]\r\nname='label'\r\n+++",
            patch(input) { it.with("site.name", "new") })
        assertEquals("\uFEFF+++\r\n# lead\r\n[site]\r\n# keep\r\n[extra]\r\nname='label'\r\n[meta]\r\ntags = []\r\n+++",
            patch(input) { it.withList("meta.tags", emptyList()) })
        assertEquals("---\n# end\nslug: \"true\"\n---", patch("---\n# end\n---") { it.with("slug", "true") })
        val fm = FrontMatter.parse(input)!!.frontMatter
        assertTrue(fm === fm.without("missing"))
        assertThrows(IllegalArgumentException::class.java) { fm.withList("site", listOf("x")) }
        assertThrows(IllegalArgumentException::class.java) { fm.with("extra.name.child", "x") }
    }

    @Test fun listsKeepTheFirstItemStyleAndHeaderComment() {
        val block = "---\ntags:\t # why\n   -  'a'\n   -  'b'\n---\nBody"
        assertEquals("---\ntags:\t # why\n   -  'it''s'\n   -  \"Hi\\nthere\"\n---\nBody",
            patch(block) { it.withList("tags", listOf("it's", "Hi\nthere")) })
        assertEquals("---\ntags: []\t # why\n---\nBody", patch(block) { it.withList("tags", emptyList()) })
        assertEquals("---\ntags: [new] # why\n---\nBody",
            patch("---\ntags: [old,# why\n  next]\n---\nBody") { it.withList("tags", listOf("new")) })
        assertEquals("+++\nitems = [5, \"false\", \"1.5\", 7_000]\n+++\n",
            patch("+++\nitems = [1, 2]\n+++\n") { it.withList("items", listOf("5", "false", "1.5", "7_000")) })
    }

    @Test fun bareValuesKeepOnlyTheirSupportedTypeClass() {
        val input = "+++\na = 42\nb = 1.0\nc = 2026-03-01\nd = true\n+++"
        assertEquals("+++\na = -2_000\nb = 1e-2\nc = \"2026-02-31\"\nd = false\n+++",
            patch(input) { it.with("a", "-2_000").with("b", "1e-2").with("c", "2026-02-31").with("d", "false") })
        assertEquals("+++\na = \"+4.0\"\nb = \"2\"\nc = 2026-02-28 07:00:00\nd = \"TRUE\"\n+++",
            patch(input) { it.with("a", "+4.0").with("b", "2").with("c", "2026-02-28 07:00:00").with("d", "TRUE") })
        val yaml = "---\na: 42\nb: false\nc: null\nd: 2026-03-01\n---"
        assertEquals("---\na: '+1.5e2'\nb: true\nc: 'NULL'\nd: 2026-04-02\n---",
            patch(yaml) { it.with("a", "+1.5e2").with("b", "true").with("c", "NULL").with("d", "2026-04-02") })
    }

    @Test fun sharedRenderersHandleStringTypesAndUnicode() {
        val values = listOf("", "-a", "x: y", "x #y", "No", "nUlL", "Null", ".inf", ".1_2", "0o77", "1:20", "2026-6-2", "<<", "=", "😀")
        val rendered = renderYamlList("items", values, null, inline = true, prefix = "", eol = "\n")
        assertEquals(values, independentYaml("---\n$rendered---\n")["items"])
        assertTrue(yamlPlainSafe("😀"))
        assertTrue(yamlPlainSafe("nUlL"))
        assertTrue(!yamlPlainSafe(".1_2"))
        assertEquals("2026-01-30", renderYamlScalar("2026-01-30", null))
        assertEquals("'it''s'", renderYamlScalar("it's", '\''))
        assertEquals("\"\\uFFFF😀\\t\\r\\n\"", renderTomlScalar("\uffff😀\t\r\n", '\''))
        assertEquals("[true, \"word\", 2026-12-01]", renderTomlArray(listOf("true", "word", "2026-12-01"), null))
        for (input in listOf("---\ntags: []\n---", "+++\ntags = []\n+++")) {
            val fm = FrontMatter.parse(input)!!.frontMatter
            assertThrows(IllegalArgumentException::class.java) { fm.withList("tags", listOf("fine", "\uDC00")) }
            assertEquals(listOf("😀"), fm.withList("tags", listOf("😀")).list("tags"))
        }
    }

    // Review Focus 1
    @Test fun withOnOneKeyChangesOnlyThatKeysSpan() {
        for ((name, file) in all) {
            val p = FrontMatter.parse(file)!!; val before = p.frontMatter
            for (k in before.keys.filterNot { k -> before.keys.any { it.startsWith("$k.") } }) {
                val after = before.with(k, "Nowa wartość: ąę \"x\"")
                assertEquals("$name/$k", "Nowa wartość: ąę \"x\"", after.scalar(k))
                assertEquals("$name/$k", before.keys, after.keys)
                for (o in before.keys - k) if (!k.startsWith("$o.")) assertEquals("$name/$k/$o", before.spanText(o), after.spanText(o))
                val eol = if ("\r\n" in file) "\r\n" else "\n"
                assertTrue("$name/$k", after.spanText(k)!!.endsWith(eol) && after.spanText(k)!!.count { it == '\n' } == 1)
            }
        }
    }

    @Test fun importedNoteEditsKeepGrayMatterStyle() {
        val f = all.getValue("imported-note.md")
        assertEquals(f.replace("title: Rano mgła nad zatoką, po południu słońce i wiatr od morza...\n", "title: Nowy tytuł\n"),
            edit("imported-note.md") { it.with("title", "Nowy tytuł") })
        val folded = "description: >-\n  Rano mgła nad zatoką, po południu słońce i wiatr od morza. Rozbiliśmy się\n  na małym parkingu przy plaży i zostaliśmy do wieczora, bo nikt nas nie\n  ...\n"
        assertEquals(f.replace(folded, "description: \"Krótki opis: pierwszy dzień.\"\n"),
            edit("imported-note.md") { it.with("description", "Krótki opis: pierwszy dzień.") })
        assertEquals(f.replace("tags:\n  - vanlife\n  - microblog\n  - pl\n", "tags:\n  - vanlife\n  - pl\n  - morze\n"),
            edit("imported-note.md") { it.withList("tags", listOf("vanlife", "pl", "morze")) })
        assertEquals(f.replace("publishDate: '2025-09-14T08:12:45.000Z'\n", "publishDate: '2026-12-02T13:05:12.000Z'\n"),
            edit("imported-note.md") { it.with("publishDate", "2026-12-02T13:05:12.000Z") })
        assertEquals(f.replace("draft: false\n", "draft: true\n"), edit("imported-note.md") { it.with("draft", "true") })
        assertEquals(f.replace("draft: false\n", ""), edit("imported-note.md") { it.without("draft") })
        assertEquals(f.replace("language: pl\n", "language: '2024'\n"), edit("imported-note.md") { it.with("language", "2024") })
    }

    @Test fun handwrittenPostEditsKeepDoubleQuotesAndInlineList() {
        val f = all.getValue("handwritten-post.md")
        assertEquals(f.replace("title: \"Notes from a slow week in the hills\"\n", "title: \"Quiet \\\"slow\\\" days\"\n"),
            edit("handwritten-post.md") { it.with("title", "Quiet \"slow\" days") })
        assertEquals(f.replace("tags: [\"travel\", \"van\", \"en\"]\n", "tags: [\"travel\", \"en\"]\n"),
            edit("handwritten-post.md") { it.withList("tags", listOf("travel", "en")) })
        assertEquals(f.replace("language: \"en\"\n---", "language: \"en\"\nslug: quiet-days\n---"),
            edit("handwritten-post.md") { it.with("slug", "quiet-days") })
    }

    @Test fun plainDateStaysPlainAndCrlfAndBomSurvive() {
        assertEquals(all.getValue("date-short.md").replace("publishDate: 2 Apr 2026\n", "publishDate: 3 Apr 2026\n"),
            edit("date-short.md") { it.with("publishDate", "3 Apr 2026") })
        assertEquals(all.getValue("handwritten-crlf").replace("title: \"Notes from a slow week in the hills\"\r\n", "title: \"Quiet days\"\r\n"),
            edit("handwritten-crlf") { it.with("title", "Quiet days") })
        assertEquals(all.getValue("handwritten-bom").replace("title: \"Notes from a slow week in the hills\"\n", "title: \"Quiet days\"\n"),
            edit("handwritten-bom") { it.with("title", "Quiet days") })
    }

    @Test fun tomlEditsKeepTomlStyleAndTheTable() {
        val f = all.getValue("zola-taxonomies.md")
        assertEquals(f.replace("tags = [\"walks\", \"railway\"]\n", "tags = [\"walks\", \"autumn\"]\n"),
            edit("zola-taxonomies.md") { it.withList("taxonomies.tags", listOf("walks", "autumn")) })
        assertEquals(f.replace("date = 2026-01-30\n", "date = 2026-02-01\n"), edit("zola-taxonomies.md") { it.with("date", "2026-02-01") })
        assertEquals(f.replace("title = \"A walk along the old railway\"\n", "title = \"Rails\"\n"), edit("zola-taxonomies.md") { it.with("title", "Rails") })
        assertEquals(f.replace("\n[taxonomies]\ntags = [\"walks\", \"railway\"]\n", "\n"), edit("zola-taxonomies.md") { it.without("taxonomies") })
        assertThrows(IllegalArgumentException::class.java) { FrontMatter.parse(f)!!.frontMatter.with("taxonomies", "x") }
    }

    @Test fun commentAndMapAreNeverTouched() {
        val f = all.getValue("comment-and-map.md")
        assertEquals(f.replace("title: \"Packing list\"\n", "title: \"Gear\"\n"), edit("comment-and-map.md") { it.with("title", "Gear") })
        assertEquals(f.replace("tags:\n- gear\n- lists\n", "tags:\n- gear\n"), edit("comment-and-map.md") { it.withList("tags", listOf("gear")) })
        assertEquals(f.replace("author:\n  name: Ola\n  email: ola@example.invalid\n", "author: Ola\n"), edit("comment-and-map.md") { it.with("author", "Ola") })
    }

    // Complete expected files written out by hand: none of these expectations is computed from the parser's spans.
    private fun patch(file: String, op: (FrontMatter) -> FrontMatter) = FrontMatter.parse(file)!!.let { op(it.frontMatter).text + it.body }

    @Test fun independentGoldens() {
        assertEquals("---\ntitle: x\nnote: three\nlayout: post\n---\n\nnote: |\n  one\n",
            patch("---\ntitle: x\nnote: |\n  one\n  two\nlayout: post\n---\n\nnote: |\n  one\n") { it.with("note", "three") })
        assertEquals("---\nnote: two\n\n# kept\nlayout: post\n---\nBody\n",
            patch("---\nnote: |-\n  one\n\n# kept\nlayout: post\n---\nBody\n") { it.with("note", "two") })
        assertEquals("---\ntags: [c]\nx: 1\n---\n", patch("---\ntags: [a,\n  b]\nx: 1\n---\n") { it.withList("tags", listOf("c")) })
        assertEquals("+++\ntags = [\"c\"]\ndraft = false\n+++\nB\n",
            patch("+++\ntags = [\n  \"a\",\n  \"b\",\n]\ndraft = false\n+++\nB\n") { it.withList("tags", listOf("c")) })
        assertEquals("+++\ntitle = 'New'\n+++\n", patch("+++\ntitle = 'Old'\n+++\n") { it.with("title", "New") })
        assertEquals("+++\ntitle = \"It's\"\n+++\n", patch("+++\ntitle = 'Old'\n+++\n") { it.with("title", "It's") })
        assertEquals("---\ntitle: new  # why\nx: 1\n---\n", patch("---\ntitle: old  # why\nx: 1\n---\n") { it.with("title", "new") })
        assertEquals("\uFEFF---\r\ntitle: \"b\"\r\n---\r\n\r\ntitle: \"a\"\r\n",
            patch("\uFEFF---\r\ntitle: \"a\"\r\n---\r\n\r\ntitle: \"a\"\r\n") { it.with("title", "b") })
        assertEquals("+++\ntitle = \"A walk along the old railway\"\ndate = 2026-01-30\ndraft = false\nslug = \"rails\"\n\n[taxonomies]\ntags = [\"walks\", \"railway\"]\n+++\n\nThe line closed in 1971 and the sleepers are still there.\n",
            edit("zola-taxonomies.md") { it.with("slug", "rails") })
    }

    @Test fun valuesKeepTheirTypeOrAreQuoted() {
        val j = all.getValue("jekyll-post.md")
        assertEquals(j.replace("tags: [sea, lighthouse]\n", "tags: ['a, b', 'true', '2024', '1e3', '0x1F', '#x', 'it''s', 'say \"hi\"', plain]\n"),
            edit("jekyll-post.md") { it.withList("tags", listOf("a, b", "true", "2024", "1e3", "0x1F", "#x", "it's", "say \"hi\"", "plain")) })
        assertEquals(j.replace("tags: [sea, lighthouse]\n", "tags: []\n"), edit("jekyll-post.md") { it.withList("tags", emptyList()) })
        val h = all.getValue("hugo-yaml.md")
        assertEquals(h.replace("tags:\n  - ferry\n  - travel\n", "tags: []\n"), edit("hugo-yaml.md") { it.withList("tags", emptyList()) })
        assertEquals(h.replace("tags:\n  - ferry\n  - travel\n", "tags:\n  - 'true'\n  - x\n"), edit("hugo-yaml.md") { it.withList("tags", listOf("true", "x")) })
        val n = all.getValue("imported-note.md")
        assertEquals(n.replace("language: pl\n", "language: 'yes'\n"), edit("imported-note.md") { it.with("language", "yes") })
        assertEquals(n.replace("language: pl\n", "language: 'a #b'\n"), edit("imported-note.md") { it.with("language", "a #b") })
        assertEquals(n.replace("language: pl\n", "language: \"a\\u0007b\"\n"), edit("imported-note.md") { it.with("language", "a\u0007b") })
        assertEquals(n.replace("language: pl\n", "language: \"a\\u007Fb\"\n"), edit("imported-note.md") { it.with("language", "a\u007Fb") })
        assertEquals(n.replace("language: pl\n", "language: '-0x1F'\n"), edit("imported-note.md") { it.with("language", "-0x1F") })
        assertEquals(n.replace("language: pl\n", "language: 'it''s'\n"), edit("imported-note.md") { it.with("language", "it's") })
        assertEquals(n.replace("language: pl\n", "language: '<<'\n"), edit("imported-note.md") { it.with("language", "<<") })      // R4-15: YAML 1.1 merge key
        assertEquals(n.replace("language: pl\n", "language: '='\n"), edit("imported-note.md") { it.with("language", "=") })        // and value key
        assertEquals(h.replace("tags:\n  - ferry\n  - travel\n", "tags:\n  - '<<'\n  - '='\n  - <<a\n"), edit("hugo-yaml.md") { it.withList("tags", listOf("<<", "=", "<<a")) })
        val folded = "description: >-\n  Rano mgła nad zatoką, po południu słońce i wiatr od morza. Rozbiliśmy się\n  na małym parkingu przy plaży i zostaliśmy do wieczora, bo nikt nas nie\n  ...\n"
        assertEquals(n.replace(folded, "description: \"Line one\\nLine two\"\n"), edit("imported-note.md") { it.with("description", "Line one\nLine two") })
        assertEquals(all.getValue("date-short.md").replace("publishDate: 2 Apr 2026\n", "publishDate: '2026-04-03'\n"),
            edit("date-short.md") { it.with("publishDate", "2026-04-03") })
        val z = all.getValue("zola-taxonomies.md")
        assertEquals(z.replace("draft = false\n", "draft = \"maybe\"\n"), edit("zola-taxonomies.md") { it.with("draft", "maybe") })
        assertEquals(z.replace("date = 2026-01-30\n", "date = 1979-05-27T07:32:00Z\n"), edit("zola-taxonomies.md") { it.with("date", "1979-05-27T07:32:00Z") })
        assertEquals(z.replace("title = \"A walk along the old railway\"\n", "title = \"Line\\nTwo\"\n"), edit("zola-taxonomies.md") { it.with("title", "Line\nTwo") })
        for (v in listOf("a, b", "true", "1e3", "-0x1F", "it's", "say \"hi\"", "Line one\nLine two", "a\u0007b", "a\u007Fb"))
            assertEquals(v, FrontMatter.parse(edit("imported-note.md") { it.with("title", v) })!!.frontMatter.scalar("title"))
    }

    // Contract addition 20: exact bytes, then a real YAML reader (not this file's parser) must decode the same strings
    private val breaks = listOf("a\u2028b", "a\u2029b", "a\u0085b", "a\u0080b", "a\u009Fb")
    @Test fun lineBreaksAndNonPrintablesAreEscapedAndAnIndependentReaderAgrees() {
        val n = all.getValue("imported-note.md")
        assertEquals(n.replace("title: Rano mgła nad zatoką, po południu słońce i wiatr od morza...\n", "title: \"a\\u2028b\"\n"), edit("imported-note.md") { it.with("title", "a\u2028b") })
        assertEquals(n.replace("language: pl\n", "language: \"a\\u0085b\"\n"), edit("imported-note.md") { it.with("language", "a\u0085b") })
        assertEquals(all.getValue("hugo-yaml.md").replace("tags:\n  - ferry\n  - travel\n", "tags:\n  - \"a\\u2029b\"\n  - x\n"),
            edit("hugo-yaml.md") { it.withList("tags", listOf("a\u2029b", "x")) })
        assertEquals(all.getValue("jekyll-post.md").replace("tags: [sea, lighthouse]\n", "tags: [\"a\\u2028b\"]\n"), edit("jekyll-post.md") { it.withList("tags", listOf("a\u2028b")) })
        val z = all.getValue("zola-taxonomies.md")
        assertEquals(z.replace("title = \"A walk along the old railway\"\n", "title = \"a\\u2028b\"\n"), edit("zola-taxonomies.md") { it.with("title", "a\u2028b") })
        for (v in breaks + listOf("true", "2024", "a, b", "it's", "Line one\nLine two", "<<", "=")) {
            val y = FrontMatter.parse(edit("imported-note.md") { it.with("title", v).withList("tags", listOf(v)) })!!.frontMatter
            assertEquals(v, y.scalar("title")); assertEquals(listOf(v), y.list("tags"))
            val doc = independentYaml(y.text)
            assertEquals(v, doc["title"]); assertEquals(listOf(v), doc["tags"])                        // a String, never a boolean, number or two lines
        }
        assertThrows(IllegalArgumentException::class.java) { FrontMatter.parse(n)!!.frontMatter.with("title", "a\uD800b") }   // no UTF-8 form
    }

    @Test fun yamlTypeHazardsDoNotProveTheOldValueWasTyped() {
        val cases = listOf(
            "tRuE" to "false",
            "2026-01-30 travel notes" to "2026-02-01",
            "2026-02-31" to "2026-03-01",
            "0x_" to "42",
            "1e3" to "1000",
            "y" to "false",
        )
        for ((old, value) in cases) {
            val input = "---\ntitle: $old  # keep\n---\n"
            val result = patch(input) { it.with("title", value) }
            assertEquals(old, "---\ntitle: '$value'  # keep\n---\n", result)
            assertEquals(old, value, independentYaml(result)["title"])
        }
        assertEquals("tRuE", independentYaml("---\ntitle: tRuE\n---\n")["title"])
        assertEquals("2026-01-30 travel notes", independentYaml("---\ntitle: 2026-01-30 travel notes\n---\n")["title"])
    }

    @Test fun yamlAmbiguousInvalidOrIncompatibleReplacementsAreQuoted() {
        val cases = listOf(
            "2026-01-30" to "2026-02-31",
            "2026-01-30" to "0000-01-01",
            "2026-01-30" to "2026-02-01Tstory",
            "2026-01-30" to "2026-02-01T12:00:00Z",
            "2026-01-30T12:00:00Z" to "2026-02-01T25:00:00Z",
            "2026-01-30T12:00:00Z" to "2026-02-01T12:00:00+02:99",
            "1" to "0x_",
            "1" to "012",
            "1" to "0o77",
            "1" to "9007199254740993",
            "1" to "1.5",
            "1.5" to "1.5e2",
            "1.5" to "1.5e+999",
            "false" to "tRuE",
            "false" to "True",
            "false" to "on",
            "off" to "true",
            "null" to "NULL",
        )
        for ((old, value) in cases) {
            val result = patch("---\nvalue: $old\n---\n") { it.with("value", value) }
            assertEquals("$old -> $value", "---\nvalue: '$value'\n---\n", result)
            assertEquals("$old -> $value", value, independentYaml(result)["value"])
        }
    }

    @Test fun likeForLikeYamlEditsKeepTheOriginalLiteralForm() {
        val pairs = listOf(
            "1e3" to "2e3", "1.5e2" to "2.5e3", "1_000" to "2_000",
            "+.5e3" to "+.6e3", "+.5e+3" to "+.6e+3",
            "2026-02-01 10:00:00 Z" to "2026-03-01 10:00:00 Z",
            "2026-01-30 10:00:00 +01:00" to "2026-02-01 10:00:00 +02:00",
            "2026-01-30 10:00:00 +0100" to "2026-02-01 10:00:00 +0200",
        )
        for ((old, changed) in pairs) {
            val input = "---\nv: $old # keep\n---\n"
            for (value in listOf(old, changed)) {
                val expected = "---\nv: $value # keep\n---\n"
                val actual = patch(input) { it.with("v", value) }
                assertEquals(expected, actual)
                val jsonSchemaValue: Any = if (old == "1e3" || old == "1.5e2") value.toDouble() else value
                assertEquals(jsonSchemaValue, independentYaml(actual)["v"])
            }
        }
    }

    @Test fun signedExponentEditsRespectTheJsonMantissa() {
        fun check(old: String, replacement: String, rendered: String, before: Any, after: Any) {
            val input = "---\nv: $old # keep\n---\n"
            assertEquals(old, before, independentYaml(input)["v"])
            val result = patch(input) { it.with("v", replacement) }
            assertEquals("$old -> $replacement", "---\nv: $rendered # keep\n---\n", result)
            assertEquals("$old -> $replacement", after, independentYaml(result)["v"])
        }
        for (old in listOf("-.5e3", "-.5e-2", "-.5e+3")) {
            check(old, "1e3", "'1e3'", old, "1e3")
            check(old, "+.6e3", "+.6e3", old, "+.6e3")
        }
        check("-1e3", "1e3", "1e3", -1000.0, 1000.0)
        check("-1e3", "+.6e3", "'+.6e3'", -1000.0, "+.6e3")
    }

    @Test fun yamlTimestampWritesKeepOffsetsThatResolveToTheRequestedInstant() {
        for (space in listOf("", " ")) {
            val prefix = "2026-02-01T10:00:00$space"
            val original = "---\ndate: ${prefix}+01:00\n---\n"
            for (sign in listOf("+", "-")) {
                for (minute in 0..59) {
                    val value = prefix + sign + "00:" + minute.toString().padStart(2, '0')
                    val written = patch(original) { it.with("date", value) }
                    val literal = if (minute in 1..29) "'$value'" else value
                    assertEquals("---\ndate: $literal\n---\n", written)
                    assertEquals(value, independentYaml(written)["date"])
                }
            }
        }
    }

    @Test fun yamlNumericAndCalendarEditsKeepUnrepresentableValuesAsText() {
        for ((old, value) in listOf("1.0" to "1.0e-324", "1e3" to "1e-999",
            "1_000" to "9_007_199_254_740_993", "2026-01-30" to "0099-01-01",
            "2026-01-30 10:00:00 +0100" to "2026-02-31 10:00:00 +0100")) {
            val actual = patch("---\nv: $old\n---\n") { it.with("v", value) }
            assertEquals("---\nv: '$value'\n---\n", actual)
            assertEquals(value, independentYaml(actual)["v"])
        }
        for (value in listOf("0XDEAD", "0O755", "0B101", "1e1_0", "1e_10")) {
            assertFalse(value, yamlPlainSafe(value))
            assertEquals("tags: ['$value']\n", renderYamlList("tags", listOf(value), null, true, "", "\n"))
        }
    }

    @Test fun yamlKnownCompatibleLiteralsKeepPlainStyle() {
        fun check(key: String, old: String, value: String, oldLoaded: Any?, newLoaded: Any?) {
            val input = "---\n$key: $old\n---\n"
            assertEquals(oldLoaded, independentYaml(input)[key])
            val result = patch(input) { it.with(key, value) }
            assertEquals("---\n$key: $value\n---\n", result)
            assertEquals(newLoaded, independentYaml(result)[key])
        }
        check("draft", "false", "true", false, true)
        check("draft", "Off", "YES", "Off", "YES") // Both are booleans in YAML 1.1.
        check("summary", "Null", "NULL", "Null", "NULL") // Both are null in YAML 1.1 and 1.2 Core.
        check("weight", "-12", "42", -12, 42)
        check("weight", "+12", "0x2a", "+12", "0x2a") // Both are integers outside Engine's JSON schema.
        check("weight", "1.25", "1.5e+2", 1.25, 150.0)
        check("date", "2026-01-30", "2028-02-29", "2026-01-30", "2028-02-29")
        check("date", "2026-01-30T12:00:00Z", "2026-02-01 07:30:00.125+02:00",
            "2026-01-30T12:00:00Z", "2026-02-01 07:30:00.125+02:00")
    }

    @Test fun yamlSexagesimalStringsAreQuotedInScalarAndSharedListRenderers() {
        val values = listOf("10:20", "1_0:20", "1:20.1_2", "+1_0:02:09.2_3", "-1_0:02:09", "0:20", "1:20._")
        val quoted = values.map { "'$it'" }
        for ((value, rendered) in values.zip(quoted)) {
            assertTrue(value, !yamlPlainSafe(value))
            val existing = patch("---\ntitle: sample\n---\n") { it.with("title", value) }
            assertEquals("---\ntitle: $rendered\n---\n", existing)
            assertEquals(value, independentYaml(existing)["title"])
            val missing = patch("---\n---\n") { it.with("title", value) }
            assertEquals("---\ntitle: \"$value\"\n---\n", missing)
            assertEquals(value, independentYaml(missing)["title"])
        }
        val inline = "tags: [${quoted.joinToString(", ")}]\n"
        val block = quoted.joinToString("\n", prefix = "tags:\n", postfix = "\n") { "  - $it" }
        for ((header, rendered) in listOf("tags: []\n" to inline, "tags:\n  - old\n" to block)) {
            val result = patch("---\n$header---\n") { it.withList("tags", values) }
            assertEquals("---\n$rendered---\n", result)
            assertEquals(values, independentYaml(result)["tags"])
        }
        for ((isInline, rendered) in listOf(true to inline, false to block)) {
            val result = renderYamlList("tags", values, null, inline = isInline, prefix = "  - ", eol = "\n")
            assertEquals(rendered, result)
            assertEquals(values, independentYaml("---\n$result---\n")["tags"])
        }
        for (string in listOf(".", "+.", "e1", ".e2")) {
            val input = "---\ntitle: sample\n---\n"
            assertEquals("---\ntitle: '$string'\n---\n", patch(input) { it.with("title", string) })
        }
        assertTrue(yamlPlainSafe("1:60"))
        assertTrue(yamlPlainSafe("section 1_0:20"))
    }
}
