package pl.rycerz.wpisnik.ui.setup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import pl.rycerz.wpisnik.core.git.RemoteAddress
import pl.rycerz.wpisnik.core.post.PostFile
import pl.rycerz.wpisnik.core.site.DraftRule
import pl.rycerz.wpisnik.core.site.Folder
import pl.rycerz.wpisnik.core.site.MediaRule
import pl.rycerz.wpisnik.core.site.Presets
import pl.rycerz.wpisnik.core.site.SiteLearn
import pl.rycerz.wpisnik.core.site.SiteProfile
import pl.rycerz.wpisnik.core.site.folder
import pl.rycerz.wpisnik.data.ChildRepository
import pl.rycerz.wpisnik.data.ConnectOutcome
import pl.rycerz.wpisnik.data.Site
import pl.rycerz.wpisnik.data.SiteStore
import pl.rycerz.wpisnik.workedExample
import java.time.OffsetDateTime

class FoldersViewModelTest {
    @get:Rule val tmp = TemporaryFolder()
    private val profile = workedExample
    private val counts = mapOf("src/content/post" to 6, "src/content/pleroma" to 4, "src/content/tag" to 2)
    private val time = OffsetDateTime.parse("2026-12-02T14:05:12+01:00")
    private fun sample(f: Folder) = PostFile.NewPost("A rainy day at the old bridge", "A rainy day at the old bridge.", listOf("travel"), f.languages.firstOrNull(), false, time, "x\n")
    private var saved: Site? = null
    private fun vm() = FoldersViewModel(Site("git@git.example.org:ola/blog.git", "main", profile), counts, ::sample) { saved = it; true }

    @Test fun independentPostAndPhotoSelectionsKeepTheSiteAddress() {
        val model = vm()
        val post = "writing/notes"
        val image = "pictures/images"
        fun checked(root: String, path: String): ConnectOutcome.Ready {
            val remote = RemoteAddress.parse("https://git.example.org/$root.git")!!
            val child = ChildRepository(root, remote.url, null, remote.url, null, "main",
                "1".repeat(40), "2".repeat(40), "cache-$root", "login-$root", null)
            val found = profile.folders.first().copy(path = path)
            val options = profile.copy(folders = listOf(found), defaultFolder = path)
            return ConnectOutcome.Ready(remote, "main", options, mapOf(path to 2), listOf(root, path), child.generation,
                links = listOf("$root/nested"), child = child)
        }
        model.useRepositories(FolderRepositories(listOf("writing", "pictures"), enabled = true))
        model.setSiteUrl("https://example.org/site/")
        model.setMedia(image)
        assertFalse(model.done())
        model.connected(checked("pictures", image), media = true)
        assertFalse(model.state.value.profile.folder(image).listed)
        model.connected(checked("writing", post), media = false)
        model.setDefault(post)
        val state = model.state.value
        assertTrue(state.previewPath.startsWith("$post/"))
        assertEquals(2, state.counts[post])
        assertEquals("https://example.org/site/blog/a-rainy-day-at-the-old-bridge/", state.links.first().address)
        model.setMedia("pictures/nested/assets")
        assertFalse(model.done())
        model.setMedia(image)
        assertTrue(model.done())
        assertEquals(image, saved!!.profile.media.folder)
        assertEquals(post, saved!!.profile.defaultFolder)
        assertEquals(listOf("pictures", "writing"), saved!!.children.map { it.path })

        model.setMedia(profile.media.folder)
        assertTrue(model.done())
        assertEquals(listOf("writing"), saved!!.children.map { it.path })
        model.useRepositories(model.state.value.repositories.copy(stale = setOf("writing")))
        assertFalse(model.done())
        model.setDefault(profile.defaultFolder)
        assertFalse(model.done())
        model.setListed(post, false)
        assertTrue(model.done())
        assertTrue(saved!!.children.isEmpty())
    }

    @Test fun siteLinksShowEachListedPatternAndRefuseUnsafeChanges() {
        val m = vm()
        val path = profile.defaultFolder
        val other = "src/content/pleroma"
        assertTrue(m.state.value.links.isEmpty())
        m.setSiteUrl("git@example.org:ola/blog.git")
        assertFalse(m.state.value.canFinish)
        assertFalse(m.done())
        m.setSiteUrl("https://example.org/site/")
        assertEquals(listOf(path, other), m.state.value.links.map { it.path })
        val sample = "https://example.org/site/blog/a-rainy-day-at-the-old-bridge/"
        assertEquals(sample, m.state.value.links.first().address)
        m.setPermalink(path, "//elsewhere.example.org/{slug}")
        assertFalse(m.state.value.links.first().valid)
        assertFalse(m.done())
        m.setPermalink(path, "/{title}/")
        assertFalse(m.done())
        m.setPermalink(path, "/notes/{day}/{slug}/")
        assertEquals(sample.replace("/blog/", "/notes/02/"), m.state.value.links.first().address)
        assertEquals(sample, m.state.value.links.last().address)
        m.setPermalink(other, "")
        assertNull(m.state.value.links.last().address)
        assertTrue(m.done())
        assertEquals("https://example.org/site/", saved!!.profile.siteUrl)
        assertEquals("/notes/{day}/{slug}/", saved!!.profile.folder(path).permalink)
        assertEquals("", saved!!.profile.folder(other).permalink)
        assertNull(saved!!.profile.folder("src/content/tag").permalink)
        m.setSiteUrl("")
        assertTrue(m.done())
        assertNull(saved!!.profile.siteUrl)
        assertTrue(m.state.value.links.isEmpty())
    }

    @Test fun siteLinkPreviewUsesTheDateWrittenToTheFile() {
        val m = vm()
        m.bindPreview({ f -> sample(f).copy(time = OffsetDateTime.parse("2026-03-01T00:05:00+01:00")) }, { "" })
        m.setSiteUrl("https://example.org")
        m.setPermalink(profile.defaultFolder, "/{year}/{month}/{day}/{slug}/")
        val link = m.state.value.links.first()
        assertEquals("2026-02-28", link.day)
        assertEquals("https://example.org/2026/02/28/a-rainy-day-at-the-old-bridge/", link.address)
        assertTrue(m.done())
        assertNull(saved!!.profile.folder("src/content/pleroma").permalink)
    }

    @Test fun siteLinksNeverSaveAnInvalidHiddenPattern() {
        val m = vm()
        val path = "src/content/pleroma"
        m.setSiteUrl("https://example.org")
        m.setPermalink(path, "/../{slug}")
        assertFalse(m.done())
        m.setListed(path, false)
        assertTrue(m.done())
        assertNull(saved!!.profile.folder(path).permalink)
        m.setListed(path, true)
        assertFalse(m.done())
        m.setSiteUrl("")
        assertTrue(m.done())
        assertNull(saved!!.profile.folder(path).permalink)
    }

    @Test fun previewIsBuiltFromTheDefaultFoldersTemplate() {
        val s = vm().state.value
        assertEquals("src/content/post/a-rainy-day-at-the-old-bridge.md", s.previewPath)
        assertEquals("title: \"A rainy day at the old bridge\"\ndescription: \"A rainy day at the old bridge.\"\npublishDate: \"2026-12-02T13:05:12.000Z\"\n" +
            "tags: [\"travel\", \"en\"]\nauthor: \"Ola\"\nlanguage: \"en\"", s.previewLines)
        assertNull(s.previewNote)
    }
    @Test fun changesAreSavedOnDone() {
        val m = vm(); m.setDefault("src/content/pleroma"); m.setListed("src/content/tag", true); m.setListed("src/content/pleroma", false)
        assertTrue(m.state.value.previewLines.contains("tags:\n  - travel\n  - pl\ndraft: false"))
        assertTrue(m.done()); val p = saved!!.profile
        assertEquals("src/content/pleroma", p.defaultFolder); assertTrue(p.folder("src/content/pleroma").listed)
        assertTrue(p.folder("src/content/tag").listed); assertFalse(p.folder("src/content/tag").detected)
    }
    @Test fun photoFolderAndAddressChangeTogether() {
        val m = vm(); m.setMedia("public/images")
        assertEquals(MediaRule("public/images", "/images", "sha256-sharded"), m.state.value.profile.media)
        m.setMediaPrefix("//cdn.example.org/img"); assertFalse(m.state.value.canFinish); assertFalse(m.done()); assertNull(saved)
        m.setMediaPrefix(" /img "); assertTrue(m.done()); assertEquals(MediaRule("public/images", "/img", "sha256-sharded"), saved!!.profile.media)
        saved = null
        for (bad in listOf("../outside", "/srv/media", ".git/media", "public/./media")) {
            m.setMedia(bad); assertFalse(bad, m.state.value.canFinish); assertFalse(bad, m.done()); assertNull(bad, saved)
        }
        m.setMedia("assets/img"); assertEquals(MediaRule("assets/img", "/assets/img", "sha256-sharded"), m.state.value.profile.media); assertTrue(m.done())
        val beside = FoldersViewModel(Site("git@git.example.org:ola/blog.git", "main", profile.copy(media = MediaRule("", "", "beside-post"))), counts, ::sample) { saved = it; true }
        assertTrue(beside.state.value.canFinish); assertTrue(beside.done()); assertEquals(MediaRule("", "", "beside-post"), saved!!.profile.media)
    }
    // R4-5: two setups and a late Done; the first adoption wins and keeps its site, profile and repository
    @Test fun aLateDoneFromAnotherSetupReplacesNothing() {
        val store = SiteStore(tmp.newFolder("site")); val g1 = store.newGeneration(); val g2 = store.newGeneration()
        fun entry(gen: String, address: String) = FoldersViewModel(Site(address, null, profile, resolvedBranch = "main", generation = gen), counts, ::sample, store::create)
        val a = entry(g1.name, "git@git.example.org:ola/blog.git"); val b = entry(g2.name, "git@git.example.org:ola/other.git")
        b.setDefault("src/content/pleroma"); assertTrue(a.done()); assertFalse(b.done())
        val kept = store.load()!!; assertEquals(g1.name, kept.generation); assertEquals("git@git.example.org:ola/blog.git", kept.address)
        assertEquals("src/content/post", kept.profile.defaultFolder); assertTrue(g1.isDirectory)
    }
    @Test fun unknownPhotoFolderIsAskedAndNoPostFolderIsReported() {
        val plain = SiteProfile("plain", listOf(Folder("docs", false, "yaml", Presets.all.last().template, "{slug}.md", false, null, null, null, emptyList(), false),
            Folder("posts", true, "yaml", Presets.all.last().template, "{slug}.md", false, null, null, null, emptyList(), false)), "posts", MediaRule("", "", "slug-n"), null, null)
        val m = FoldersViewModel(Site("git@git.example.org:ola/blog.git", "main", plain), mapOf("docs" to 3, "posts" to 0), ::sample) { saved = it; true }
        assertTrue(m.state.value.noneFound); assertFalse(m.state.value.canFinish); assertFalse(m.done()); assertNull(saved)
        m.setMedia("static/uploads"); assertEquals(MediaRule("static/uploads", "/uploads", "slug-n"), m.state.value.profile.media)
        assertTrue(m.state.value.canFinish); assertTrue(m.done())
    }
    // Contract addition 9 (c): the owner's case, src/content/post
    @Test fun draftSwitchOffersDraftWithThePresetKey() {
        val m = vm(); assertEquals(listOf("src/content/post", "src/content/pleroma"), m.state.value.switchable); assertNull(m.state.value.previewDraft)
        m.setDraftSwitch("src/content/post", true)
        val post = m.state.value.profile.folder("src/content/post")
        assertTrue(post.draftSwitch); assertEquals(DraftRule("draft", "true", "false"), post.draft); assertEquals("draft: true", m.state.value.previewDraft)
        assertNull(m.state.value.profile.folder("src/content/pleroma").draft)                          // one switch per folder
        assertEquals(listOf("src/content/post", "src/content/pleroma"), m.state.value.switchable)       // still there, to be turned off
        assertTrue(m.done()); assertTrue(SiteStore(tmp.root).save(saved!!))
        assertEquals(post, SiteStore(tmp.root).load()!!.profile.folder("src/content/post"))             // stored with the folder
        m.setDraftSwitch("src/content/post", false)
        assertFalse(m.state.value.profile.folder("src/content/post").draftSwitch)
        assertNull(m.state.value.profile.folder("src/content/post").draft); assertNull(m.state.value.previewDraft)
    }
    @Test fun draftPreviewOnlyDiffersByDraftEvenWhenTheClockAdvances() {
        var nextTime = time
        val model = FoldersViewModel(Site("git@git.example.org:ola/blog.git", null, profile), counts, { folder ->
            sample(folder).copy(time = nextTime).also { nextTime = nextTime.plusNanos(1_000_000) }
        }) { true }
        model.setDraftSwitch(profile.defaultFolder, true)
        assertEquals("draft: true", model.state.value.previewDraft)
    }

    @Test fun aRuleTheSiteGivesIsNeverSwitched() {
        val rule = DraftRule("draft", "true", "false")
        for (name in listOf("hugo", "jekyll", "zola")) {
            val preset = Presets.all.single { it.generator == name }
            val empty = SiteLearn.learn(preset, emptyList()) { null }
            val site = Site("git@git.example.org:ola/blog.git", "main", empty)
            val model = FoldersViewModel(site, emptyMap(), ::sample) { true }
            val folder = empty.folder(empty.defaultFolder)
            val draft = PostFile.render(folder, sample(folder).copy(draft = true))
            val state = model.state.value
            assertEquals(draft.path, state.previewPath)
            assertTrue(preset.generator, state.previewDraft in frontMatterLines(draft.text))
            assertTrue(state.switchable.isEmpty())
            model.setDraftSwitch(folder.path, false)
            assertEquals(preset.draft, model.state.value.profile.folder(folder.path).draft)
        }
        val sampled = workedExample.copy(folders = workedExample.folders.map { if (it.path == "src/content/pleroma") it.copy(draft = rule) else it })
        val n = FoldersViewModel(Site("git@git.example.org:ola/blog.git", "main", sampled), counts, ::sample) { true }
        assertEquals(listOf("src/content/post"), n.state.value.switchable)                               // rule (b) holds in pleroma: no switch there
        n.setDefault("src/content/pleroma"); assertEquals("draft: true", n.state.value.previewDraft)      // the sampled draft: false becomes draft: true
    }
}
