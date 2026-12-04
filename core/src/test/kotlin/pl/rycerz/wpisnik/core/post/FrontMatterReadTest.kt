package pl.rycerz.wpisnik.core.post

import org.junit.Assert.*
import org.junit.Test

class FrontMatterReadTest {
    private fun fixture(name: String) = javaClass.getResource("/fixtures/frontmatter/$name")!!.readText()
    private fun parsed(text: String) = FrontMatter.parse(text) ?: error("parse returned null")

    @Test fun importedNoteReadsAsGrayMatterWroteIt() {
        val f = fixture("imported-note.md"); val p = parsed(f); val fm = p.frontMatter
        assertEquals(FrontMatter.Format.YAML, fm.format)
        assertEquals(listOf("title", "description", "publishDate", "sourceUrl", "language", "tags", "draft", "author"), fm.keys)
        assertEquals("Rano mgła nad zatoką, po południu słońce i wiatr od morza...", fm.scalar("title"))
        assertEquals("Rano mgła nad zatoką, po południu słońce i wiatr od morza. Rozbiliśmy się na małym parkingu przy plaży i zostaliśmy do wieczora, bo nikt nas nie ...", fm.scalar("description"))
        assertEquals("2025-09-14T08:12:45.000Z", fm.scalar("publishDate"))
        assertEquals(listOf("vanlife", "microblog", "pl"), fm.list("tags"))
        assertNull(fm.scalar("tags")); assertNull(fm.list("title")); assertEquals("false", fm.scalar("draft"))
        assertTrue(p.body.contains("od morza.  \n  \nRozbiliśmy"))
        assertTrue(p.body.endsWith("[#vanlife](/tags/vanlife) [#microblog](/tags/microblog)\n"))
        assertEquals(f, fm.text + p.body)
    }

    @Test fun handwrittenPostWithDoubleQuotesAndInlineList() {
        val fm = parsed(fixture("handwritten-post.md")).frontMatter
        assertEquals(listOf("title", "description", "publishDate", "tags", "author", "language"), fm.keys)
        assertEquals("Notes from a slow week in the hills", fm.scalar("title"))
        assertEquals("2 Apr 2026", fm.scalar("publishDate"))
        assertEquals(listOf("travel", "van", "en"), fm.list("tags"))
    }

    @Test fun fourDateFormatsReadAsWritten() {
        assertEquals(listOf("2020-03-23", "2024-04-02T12:36:26.837Z", "30 January 2026", "2 Apr 2026"),
            listOf("date-plain.md", "date-iso.md", "date-long.md", "date-short.md").map { parsed(fixture(it)).frontMatter.scalar("publishDate") })
    }

    @Test fun zolaTomlWithTaxonomiesTable() {
        val f = fixture("zola-taxonomies.md"); val p = parsed(f); val fm = p.frontMatter
        assertEquals(FrontMatter.Format.TOML, fm.format)
        assertEquals(listOf("title", "date", "draft", "taxonomies", "taxonomies.tags"), fm.keys)
        assertEquals("A walk along the old railway", fm.scalar("title"))
        assertEquals("2026-01-30", fm.scalar("date")); assertEquals("false", fm.scalar("draft"))
        assertEquals(listOf("walks", "railway"), fm.list("taxonomies.tags"))
        assertEquals(f, fm.text + p.body)
    }

    @Test fun hugoAndJekyllShapes() {
        for (n in listOf("hugo-yaml.md", "hugo-toml.md", "hugo-bundle-index.md", "jekyll-post.md")) { val f = fixture(n); val p = parsed(f); assertEquals(n, f, p.frontMatter.text + p.body) }
        val y = parsed(fixture("hugo-yaml.md")).frontMatter
        assertEquals("2026-01-30T10:00:00+01:00", y.scalar("date")); assertEquals(listOf("ferry", "travel"), y.list("tags"))
        val t = parsed(fixture("hugo-toml.md")).frontMatter
        assertEquals(FrontMatter.Format.TOML, t.format); assertEquals(listOf("title", "date", "draft", "tags", "params", "params.author"), t.keys)
        assertEquals("2026-01-30T10:00:00+01:00", t.scalar("date")); assertEquals("Ola", t.scalar("params.author")); assertEquals(listOf("ferry", "travel"), t.list("tags"))
        val b = parsed(fixture("hugo-bundle-index.md")); assertEquals("true", b.frontMatter.scalar("draft")); assertTrue(b.body.contains("![The deck](deck.webp)"))
        val j = parsed(fixture("jekyll-post.md")).frontMatter
        assertEquals("2026-01-30 10:00:00 +0100", j.scalar("date")); assertEquals("true", j.scalar("published")); assertEquals(listOf("sea", "lighthouse"), j.list("tags"))
    }

    @Test fun crlfAndByteOrderMarkAreKept() {
        val lf = fixture("handwritten-post.md")
        for (input in listOf(lf.replace("\n", "\r\n"), "\uFEFF" + lf)) {
            val p = parsed(input)
            assertEquals("Notes from a slow week in the hills", p.frontMatter.scalar("title"))
            assertEquals(listOf("travel", "van", "en"), p.frontMatter.list("tags"))
            assertEquals(input, p.frontMatter.text + p.body)
        }
        assertTrue(parsed("\uFEFF" + lf).frontMatter.text.startsWith("\uFEFF---"))
    }

    @Test fun commentAndNestedMapAreReadAroundNotThrough() {
        val fm = parsed(fixture("comment-and-map.md")).frontMatter
        assertEquals(listOf("title", "layout", "author", "tags"), fm.keys)
        assertEquals("post", fm.scalar("layout"))
        assertNull(fm.scalar("author")); assertNull(fm.list("author"))
        assertEquals(listOf("gear", "lists"), fm.list("tags"))
        assertEquals("layout: post\n", fm.spanText("layout"))
    }

    @Test fun valueForms() {
        val fm = parsed("---\na: \"say \\\"hi\\\"\"\nb: 'it''s'\nc: plain # note\nd: []\ne: [x, \"y, z\", 'w']\nf: &anchor v\ng: |\n  one\n  two\nh: |-\n  one\n  two\ni: {k: v}\n---\n").frontMatter
        assertEquals("say \"hi\"", fm.scalar("a")); assertEquals("it's", fm.scalar("b")); assertEquals("plain", fm.scalar("c"))
        assertEquals(emptyList<String>(), fm.list("d")); assertEquals(listOf("x", "y, z", "w"), fm.list("e"))
        assertNull(fm.scalar("f")); assertEquals("one\ntwo\n", fm.scalar("g")); assertEquals("one\ntwo", fm.scalar("h")); assertNull(fm.scalar("i"))
    }

    // Review Focus 1
    @Test fun unreadableFrontMatterIsNull() {
        assertNull(FrontMatter.parse(fixture("no-front-matter.md")))
        assertNull(FrontMatter.parse("---\ntitle: x\n\nno closing line\n"))
        assertNull(FrontMatter.parse("---\ntitle: x\nfree text at column zero\n---\n"))
        assertNull(FrontMatter.parse("---\ntitle: x\ntitle: y\n---\n"))
        assertNull(FrontMatter.parse("---\n? complex key\n---\n"))
        assertNull(FrontMatter.parse("+++\ntitle = \"x\"\n[[extra]]\nname = \"y\"\n+++\n"))
        assertNull(FrontMatter.parse("---\ntitle: x\n+++\n"))
    }

    @Test fun shapesOutsideTheSubsetAreRefused() {
        listOf(
            "---\ntitle: one\n  two\n---\n",                     // multi-line plain scalar
            "---\ntitle: \"one\n  two\"\n---\n",                 // multi-line quoted scalar
            "---\ntitle: \"open\n---\n",                         // unclosed quote
            "---\ntags: [a, b\n---\n",                           // unclosed bracket
            "---\ntags: [a,\n  b\n]\n---\n",                     // column-zero closing bracket in YAML
            "---\ntitle: \"bad \\q escape\"\n---\n",             // unknown escape
            "---\ntitle: \"x\" trailing\n---\n",                 // text after the closing quote
            "---\ntags:\n\t- a\n---\n",                          // tab indentation
            "---\r\ntitle: x\ndate: 2026-01-01\r\n---\r\n",      // mixed line endings
            "+++\ntitle = \"\"\"long\"\"\"\n+++\n",              // multi-line TOML string
            "+++\na.b = 1\n+++\n",                               // dotted TOML key
            "+++\nauthor = { name = \"Ola\" }\n+++\n",           // inline table
            "---\nd: >\n  one\n    more\n  two\n---\n",          // folded block with more-indented content
            "---\nd: |\n    one\n  two\n---\n",                  // block line indented less than the first
            "---\nd: |+\n  one\n---\n",                          // block header outside the subset
            "---\ntitle: a\u2028b\n---\n", "---\ntitle: 'a\u0085b'\n---\n",   // literal YAML 1.1 line breaks
        ).forEach { assertNull(it, FrontMatter.parse(it)) }
    }

    @Test fun styleIsHowTheValueIsWritten() {
        val fm = parsed("---\na: x\nb: 'x'\nc: \"x\"\nd: >-\n  x\ne: [a, 'b']\nf:\n  - \"a\"\ng: []\nh:\n  k: v\n---\n").frontMatter
        assertEquals(listOf("plain", "single", "double", "block", "inline plain", "block double", "inline plain", null),
            listOf("a", "b", "c", "d", "e", "f", "g", "h").map { fm.style(it) })
        assertNull(fm.style("missing"))
        val t = parsed(fixture("zola-taxonomies.md")).frontMatter
        assertEquals(listOf("double", "plain", "plain", null, "inline double"), t.keys.map { t.style(it) })
    }

    @Test fun tomlLiteralsCommentsAndTables() {
        val fm = parsed("+++\npath = 'C:\\x\\y'\nnote = \"a\\tb\" # why\ntags = [\n  \"a\",\n  \"b\",\n]\n\n[extra]\nk = 1\n+++\n").frontMatter
        assertEquals("C:\\x\\y", fm.scalar("path")); assertEquals("a\tb", fm.scalar("note"))
        assertEquals(listOf("a", "b"), fm.list("tags")); assertEquals(listOf("path", "note", "tags", "extra", "extra.k"), fm.keys)
        assertEquals("v", parsed("---\nt: \"v\" # why\n---\n").frontMatter.scalar("t"))
    }

    @Test fun decodeIsStrictAndKeepsTheByteOrderMark() {
        val bytes = "\uFEFF---\ntitle: ą\n---\n".toByteArray()
        assertEquals("\uFEFF---\ntitle: ą\n---\n", FrontMatter.decode(bytes))
        assertNull(FrontMatter.decode(byteArrayOf(0x2D, 0x2D, 0x2D, 0x0A, 0xC3.toByte(), 0x28)))   // a broken two-byte sequence
        val raw = fixture("no-front-matter.md").toByteArray()
        assertNull(FrontMatter.parse(FrontMatter.decode(raw)!!)); assertArrayEquals(raw, FrontMatter.decode(raw)!!.toByteArray())
    }

    // Tests beyond the brief's minimum: edges of the subset the brief describes.

    @Test fun spansCoverTheBlockAndKeepTheirLineEndings() {
        val fm = parsed(fixture("imported-note.md")).frontMatter
        assertEquals("description: >-\n  Rano mgła nad zatoką, po południu słońce i wiatr od morza. Rozbiliśmy się\n" +
            "  na małym parkingu przy plaży i zostaliśmy do wieczora, bo nikt nas nie\n  ...\n", fm.spanText("description"))
        assertEquals("tags:\n  - vanlife\n  - microblog\n  - pl\n", fm.spanText("tags"))
        assertNull(fm.spanText("missing"))
        val crlf = parsed(fixture("comment-and-map.md").replace("\n", "\r\n")).frontMatter
        assertEquals("author:\r\n  name: Ola\r\n  email: ola@example.invalid\r\n", crlf.spanText("author"))
        assertEquals("tags:\r\n- gear\r\n- lists\r\n", crlf.spanText("tags"))
        assertEquals(listOf("gear", "lists"), crlf.list("tags"))
        val z = parsed(fixture("zola-taxonomies.md")).frontMatter
        assertEquals("draft = false\n", z.spanText("draft"))
        assertEquals("[taxonomies]\ntags = [\"walks\", \"railway\"]\n", z.spanText("taxonomies"))
        assertEquals("tags = [\"walks\", \"railway\"]\n", z.spanText("taxonomies.tags"))
        assertTrue(z.text.startsWith("+++\n") && z.text.endsWith("+++\n"))
    }

    @Test fun blankLinesBelongToASpanOnlyWhenItContinues() {
        val fm = parsed("---\na: x\n\n# c\nb:\n  - one\n\n  - two\n\nc: |\n  l1\n\n  l2\n\n\nd: y\n---\nbody\n").frontMatter
        assertEquals("a: x\n", fm.spanText("a"))
        assertEquals("b:\n  - one\n\n  - two\n", fm.spanText("b"))
        assertEquals(listOf("one", "two"), fm.list("b"))
        assertEquals("c: |\n  l1\n\n  l2\n", fm.spanText("c"))
        assertEquals("l1\n\nl2\n", fm.scalar("c"))
        assertEquals("y", fm.scalar("d"))
    }

    @Test fun blockScalarsFoldAndKeepLikeYaml() {
        val fm = parsed("---\na: >\n  one\n  two\n\n  three\nb: >-\n  one\n\n\n  two\nc: |\n  # not a comment\n  x: y\n" +
            "d: >- # why\n  v\ne: |\n\n  after a blank\nf: |-\n---\n").frontMatter
        assertEquals("one two\nthree\n", fm.scalar("a"))
        assertEquals("one\n\ntwo", fm.scalar("b"))
        assertEquals("# not a comment\nx: y\n", fm.scalar("c"))
        assertEquals("v", fm.scalar("d"))
        assertEquals("\nafter a blank\n", fm.scalar("e"))
        assertEquals("", fm.scalar("f"))
        val nbsp = parsed("---\nexcerpt: |-\n  \u00a0\n---\n")
        assertEquals("\u00a0", nbsp.frontMatter.scalar("excerpt"))
        assertEquals(List(6) { "block" }, fm.keys.map { fm.style(it) })
    }

    @Test fun escapesAreReadAndLiteralLineBreaksAreNot() {
        val fm = parsed("---\na: \"x\\u2028y\\/z\\\\\\n\\t\\r\"\nb: 'say \"hi\" \\n'\nc: [\"\\u0105\", 'it''s']\n---\n").frontMatter
        assertEquals("x\u2028y/z\\\n\t\r", fm.scalar("a"))
        assertEquals("say \"hi\" \\n", fm.scalar("b"))
        assertEquals(listOf("ą", "it's"), fm.list("c"))
        assertEquals("inline double", fm.style("c"))
        val t = parsed("+++\na = \"\\u0105\\\"\"\nb = 'no \\escapes \"here\"'\n+++\n").frontMatter
        assertEquals("ą\"", t.scalar("a")); assertEquals("no \\escapes \"here\"", t.scalar("b"))
        assertEquals(listOf("double", "single"), t.keys.map { t.style(it) })
        assertNull(FrontMatter.parse("---\ntitle: \"a\u2029b\"\n---\n"))
        assertNotNull(FrontMatter.parse("+++\ntitle = \"a\u2028b\"\n+++\n"))
    }

    @Test fun emptyBlocksAndAClosingLineAtTheEndOfTheFile() {
        val empty = parsed("---\n---\nbody\n")
        assertEquals(emptyList<String>(), empty.frontMatter.keys)
        assertEquals("---\n---\n", empty.frontMatter.text); assertEquals("body\n", empty.body)
        val eof = parsed("+++\ntitle = 'x'\n+++")
        assertEquals("x", eof.frontMatter.scalar("title")); assertEquals("", eof.body)
        val noValue = parsed("---\na:\nb: # nothing\n---\n").frontMatter
        assertEquals(listOf("a", "b"), noValue.keys)
        assertNull(noValue.scalar("a")); assertNull(noValue.list("a")); assertNull(noValue.style("b"))
    }

    @Test fun listsInTheirFormsAndOpaqueValues() {
        val fm = parsed("---\na: [ ]\nb: [x, y,]\nc:\n  - 'q'\n  - plain\nd: [one,\n  \"two\",\n  three]\n" +
            "original: &ref value\ne: *ref\nf: !tag v\ng:\n  - [x]\n---\n").frontMatter
        assertEquals(emptyList<String>(), fm.list("a")); assertEquals(listOf("x", "y"), fm.list("b"))
        assertEquals(listOf("q", "plain"), fm.list("c")); assertEquals("block single", fm.style("c"))
        assertEquals(listOf("one", "two", "three"), fm.list("d")); assertEquals("inline plain", fm.style("d"))
        assertNull(fm.scalar("e")); assertNull(fm.style("e")); assertNull(fm.scalar("f")); assertNull(fm.list("f"))
        assertNull(fm.list("g")); assertNull(fm.style("g"))
        val t = parsed("+++\nn = [1, 2]\nempty = []\nm = [\n# a comment\n  'x', # trailing\n]\n+++\n").frontMatter
        assertEquals(listOf("1", "2"), t.list("n")); assertEquals(emptyList<String>(), t.list("empty"))
        assertEquals(listOf("x"), t.list("m"))
        assertEquals(listOf("inline plain", "inline plain", "inline single"), t.keys.map { t.style(it) })
    }

    @Test fun moreShapesOutsideTheSubsetAreRefused() {
        listOf(
            "---\n",                                             // nothing after the opening line
            "---",                                               // no line ending on the opening line
            "--- \ntitle: x\n---\n",                             // text after the opening delimiter
            "\uFEFF\uFEFF---\ntitle: x\n---\n",                  // two byte order marks
            "+++\ntitle = 'x'\n---\n",                           // opened by +++, closed by ---
            "---\r\ntitle: x\r\n---\n",                          // closing line ends differently
            "---\ntitle: x\r\n---\n",                            // a CRLF line in an LF block
            "---\ntitle: a\rb\n---\n",                           // a lone carriage return
            "---\ntitle:x\n---\n",                               // no space after the colon
            "---\n  title: x\n---\n",                            // indented line before any key
            "---\ntitle: x\n  # indented comment after a plain value\n---\n",
            "---\ntags:\n# c\n- a\n---\n",                       // column-0 item after a comment
            "---\ntags:\n  - a\n- b\n---\n",                     // column-0 item after an indented one
            "---\ntags:\n  - a\n \t - b\n---\n",                 // tab inside the leading whitespace
            "---\ntitle: a: b\n---\n",                           // a mapping inside a plain value
            "---\ntitle: @x\n---\n",                             // reserved indicator
            "---\ntitle: 'x' 'y'\n---\n",                        // two quoted values
            "---\ntitle: 'open\n---\n",                          // unclosed single quote
            "---\ntitle: \"x\"# no space\n---\n",                // comment without a space before it
            "---\ntitle: \"\\x41\"\n---\n",                      // escape outside the subset
            "---\ntitle: \"\\ud800\"\n---\n",                    // escaped lone surrogate
            "---\ntitle: \"\\u00\"\n---\n",                      // short unicode escape
            "---\nd: >2\n  x\n---\n", "---\nd: >+\n  x\n---\n", "---\nd: | trailing\n  x\n---\n",
            "---\nd: |\n  x\n   \n  y\n---\n",                   // whitespace-only line deeper than the block
            "---\ntags: [a, [b]]\n---\n",                        // nested flow list
            "---\ntags: [a] b\n---\n",                           // text after the closing bracket
            "---\ntags: [a,, b]\n---\n",                         // empty item
            "---\ntags: [a\n  b]\n---\n",                        // an item broken over two lines
            "---\ntags: [a,\n# c\n  b]\n---\n",                  // column-0 comment inside an open list
            "---\ntags:\n  - a\n  -b\n---\n",                    // item without a space
            "---\ntags:\n  - a\n    - b\n---\n",                 // nested block list
            "---\ntitle: x\u0001\n---\n",                        // control character
            "+++\ntitle = 'x'\ntitle = 'y'\n+++\n",              // duplicate TOML key
            "+++\n[t]\na = 1\n[t]\nb = 2\n+++\n",                // duplicate table
            "+++\nt = 1\n[t]\na = 1\n+++\n",                     // table named like a root key
            "+++\n\"quoted\" = 1\n+++\n",                        // quoted key
            "+++\na = '''x'''\n+++\n",                           // multi-line literal string
            "+++\na = \"\\b\"\n+++\n",                           // TOML escape outside the subset
            "+++\na = hello\n+++\n",                             // not a TOML value
            "+++\na =\n+++\n",                                   // no value
            "+++\n  a = 1\n+++\n",                               // indented key
            "+++\n[a.b]\nc = 1\n+++\n",                          // dotted table name
            "+++\na = [1, {b = 2}]\n+++\n",                      // inline table inside an array
            "+++\na = [1,\n+++\n",                               // array never closed
            "+++\na = \"x\" y\n+++\n",                           // text after a string
        ).forEach { assertNull(it, FrontMatter.parse(it)) }
    }

    @Test fun opaqueYamlFieldsPreserveTheirSpanAndRejectIncompleteValues() {
        val nested = "author:\n  # legacy metadata\n  name: Ola\n"
        val fm = parsed("---\n" + nested + "tags: &words [one, 'two']\n---\nbody").frontMatter
        assertEquals(nested, fm.spanText("author"))
        assertNull(fm.scalar("author"))
        assertNull(fm.list("tags"))
        for (value in listOf("&words [one", "!str \"unterminated", "*words extra")) {
            assertNull(value, FrontMatter.parse("---\nkey: $value\n---\n"))
        }
    }

    @Test fun opaqueFlowMapsKeepPlainQuotesAndOriginalBytes() {
        val line = "meta: {author: O'Neil, more: [one, {name: 'two, three'}]} # keep\n"
        val fm = parsed("---\n" + line + "title: Hello\n---\nbody").frontMatter
        assertEquals(line, fm.spanText("meta"))
        assertNull(fm.scalar("meta"))
        assertEquals("Hello", fm.scalar("title"))
    }

    @Test fun opaqueFlowMapsRejectInvalidEntriesAndDuplicateKeys() {
        for (map in listOf("{a: b,,}", "{a: b, 'a': c}", "{child: {a: b, a: c}}",
            "{a: [one,,two]}", "{a: 'one' 'two'}", "{a: one: two}")) {
            assertNull(map, FrontMatter.parse("---\nmeta: $map\n---\n"))
        }
    }

    @Test fun indentedCommentsBelongToTheirBlockList() {
        val span = "tags:\n  # inherited labels\n  - notes\n  # second item\n  - books\n"
        val fm = parsed("---\n" + span + "# unrelated\ntitle: Hello\n---\n").frontMatter
        assertEquals(listOf("notes", "books"), fm.list("tags"))
        assertEquals(span, fm.spanText("tags"))
    }

    @Test fun yamlFlowCommentsStartAtTokenBoundaries() {
        val fm = parsed("---\ntags: [real,# note\n  a#b, '#tag']\n---\n").frontMatter
        assertEquals(listOf("real", "a#b", "#tag"), fm.list("tags"))
        assertNull(FrontMatter.parse("---\ntags: [#private]\n---\n"))
    }

    @Test fun yamlVerbatimTagsMustClose() {
        assertNull(FrontMatter.parse("---\na: !<foo value\n---\n"))
        val fm = parsed("---\na: !<tag:example.org,2026:name> value\n---\n").frontMatter
        assertNull(fm.scalar("a"))
        assertNull(fm.style("a"))
    }

    @Test fun flowMapCommentsCannotSupplyAValueOrClosingBrace() {
        assertNull(FrontMatter.parse("---\nmeta: {\"key\":# note}\ntitle: Hello\n---\n"))
        val line = "meta: {\"key\": \"# note\", link: path#fragment}\n"
        assertEquals(line, parsed("---\n" + line + "---\n").frontMatter.spanText("meta"))
    }

    @Test fun tagEscapesMustBeCompleteUtf8InEitherSpelling() {
        for (tag in listOf("!bad%QZ", "!bad%", "!<tag:example.org,test%FF>",
            "!bad%C3", "!bad%C3x%A9", "!missing!handle", "!!")) {
            assertNull(tag, FrontMatter.parse("---\nmeta: $tag data\ntitle: Hello\n---\n"))
        }
        for (tag in listOf("!", "!!str", "!caf%C3%A9", "!<tag:example.org,2026:caf%C3%A9>")) {
            val line = "meta: $tag data\n"
            val fm = parsed("---\n" + line + "---\n").frontMatter
            assertEquals(line, fm.spanText("meta"))
            assertNull(fm.scalar("meta"))
        }
    }

    @Test fun opaqueMapsRefuseAmbiguousKeyTypesAndKeepQuotedStringKeys() {
        for (map in listOf("{0: a, -0: b}", "{true: a, TRUE: b}", "{1: a}", "{~: a}")) {
            assertNull(map, FrontMatter.parse("---\nmeta: $map\ntitle: Hello\n---\n"))
        }
        val line = "meta: {'0': a, '-0': b, 'true': c}\n"
        assertEquals(line, parsed("---\n" + line + "---\n").frontMatter.spanText("meta"))
    }

    @Test fun opaqueCollectionsRetainDecoratedValues() {
        val line = "meta: {author: &name Ola, editor: *name, more: [!!str A, !<tag:x> {label: z}]}\n"
        val fm = parsed("---\n" + line + "title: Hello\n---\n").frontMatter
        assertEquals(line, fm.spanText("meta"))
        assertNull(fm.scalar("meta"))
        assertEquals("Hello", fm.scalar("title"))
        for (map in listOf("{k: *name extra}", "{k: &a &b value}", "{k: !bad%QZ data}")) {
            assertNull(map, FrontMatter.parse("---\nmeta: $map\n---\n"))
        }
    }

    @Test fun aliasesRequireAnEarlierAnchorInTheSameDocument() {
        val fm = parsed("---\nmeta: {owner: &name Ola}\nref: *name\n---\n").frontMatter
        assertNull(fm.scalar("ref"))
        assertEquals("ref: *name\n", fm.spanText("ref"))
        for (fields in listOf("ref: *name", "ref: *later\nowner: &later Ola",
            "meta: {owner: *later, editor: &later Ola}")) {
            assertNull(fields, FrontMatter.parse("---\n$fields\ntitle: Hello\n---\n"))
        }
    }

    @Test fun blockMappingsUseTheSameStringKeyRuleAsFlowMappings() {
        for (fields in listOf("true: a\nTrue: b", "meta:\n  null: a\n  Null: b", "yes: a\non: b")) {
            assertNull(fields, FrontMatter.parse("---\n$fields\n---\n"))
        }
        assertEquals("a", parsed("---\non_call: a\n---\n").frontMatter.scalar("on_call"))
    }

    @Test fun mixedCaseStringKeysRemainReadableAcrossMappingForms() {
        val line = "meta: {nUlL: ordinary, tRuE: ordinary, oFf: ordinary}\n"
        val header = "---\nnUlL: ordinary\nnested:\n  yEs: ordinary\n" + line + "title: Hello\n---\n"
        val fm = parsed(header).frontMatter
        assertEquals("ordinary", fm.scalar("nUlL"))
        assertEquals("Hello", fm.scalar("title"))
        assertEquals(line, fm.spanText("meta"))
        for (typed in listOf("null", "Null", "NULL", "true", "True", "TRUE", "off", "Off", "OFF", "Y")) {
            assertNull(typed, FrontMatter.parse("---\n$typed: a\n---\n"))
        }
    }

    @Test fun yamlUnicodeEscapesDenoteIndividualScalarValues() {
        assertNull(FrontMatter.parse("---\na: \"\\ud83d\\ude00\"\n---\n"))
        assertEquals("😀", parsed("---\na: \"😀\"\n---\n").frontMatter.scalar("a"))
        assertEquals("ą", parsed("---\na: \"\\u0105\"\n---\n").frontMatter.scalar("a"))
    }

    @Test fun verbatimTagsMustBeSpecificLocalNamesOrAbsoluteUris() {
        for (tag in listOf("!<!>", "!<$:?>", "!<relative>")) {
            assertNull(tag, FrontMatter.parse("---\na: $tag data\n---\n"))
        }
        for (tag in listOf("!", "!<!local>", "!<tag:example.org,2026:name>")) {
            val line = "a: $tag data\n"
            val fm = parsed("---\n" + line + "---\n").frontMatter
            assertEquals(line, fm.spanText("a"))
            assertNull(fm.scalar("a"))
        }
    }

    @Test fun flowTagsNeedSeparationFromCommasAndClosingDelimiters() {
        for (tag in listOf("!!str", "!<tag:x>")) {
            for (ending in listOf(", b: Jim}", "}", "]}")) {
                val prefix = if (ending == "]}") "meta: {nested: [" else "meta: {author: "
                val joined = prefix + tag + ending + "\n"
                assertNull(joined, FrontMatter.parse("---\n" + joined + "title: Hello\n---\n"))
                val separated = prefix + tag + " " + ending + "\n"
                assertEquals(separated, parsed("---\n" + separated + "---\n").frontMatter.spanText("meta"))
            }
        }
        val aliases = "meta: {author: &name Ola, aliases: [*name,*name]}\n"
        assertEquals(aliases, parsed("---\n" + aliases + "---\n").frontMatter.spanText("meta"))
    }

    @Test fun tomlEscapesEachRepresentOneUnicodeScalar() {
        assertNull(FrontMatter.parse("+++\na = \"\\uD83D\\uDE00\"\n+++\n"))
        assertEquals("😀", parsed("+++\na = \"😀\"\n+++\n").frontMatter.scalar("a"))
    }

    @Test fun tomlTimeRangeAndTableCommentsAreCheckedOnPhysicalLines() {
        assertNull(FrontMatter.parse("+++\na = 2026-04-04T06:07:60Z\n+++\n"))
        val fm = parsed("+++\n[a] # one\u2028two\nk = 06:07:59\n+++\n").frontMatter
        assertEquals("06:07:59", fm.scalar("a.k"))
    }

    @Test fun tomlBareValuesAsWritten() {
        val t = parsed("+++\na = 1979-05-27 07:32:00Z\nb = -1_000\nc = 3.5e2\nd = true\ne = 07:32:00\nf = 0xff#c\n+++\n").frontMatter
        assertEquals(listOf("1979-05-27 07:32:00Z", "-1_000", "3.5e2", "true", "07:32:00", "0xff"), t.keys.map { t.scalar(it) })
        assertEquals(List(6) { "plain" }, t.keys.map { t.style(it) })
    }
}
