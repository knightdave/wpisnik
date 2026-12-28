package pl.rycerz.wpisnik.devicetest

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.media.ExifInterface
import android.net.Uri
import android.os.Process
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Real, temporary cross-app grants. Each phase ends with a force-stop by the scenario runner. */
@RunWith(AndroidJUnit4::class)
class SharePhotosScenario {
    private val source get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val ui by lazy { AppDriver(UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())) }

    private fun phase(name: String, checks: CheckLog.() -> Unit) {
        val nonce = requireNotNull(InstrumentationRegistry.getArguments().getString("nonce"))
        require(nonce.matches(Regex("[0-9A-Za-z-]{1,64}")))
        val log = CheckLog { Log.i("WpisnikCheck", it) }
        log.line("WPISNIK-START scenario-$name pid=${Process.myPid()} nonce=$nonce")
        log.checks()
        log.done()
        assertEquals("failed checks in $name", log.total, log.passed)
    }

    private val files = listOf("turn.jpg", "small.heic", "small.avif", "large.png")
    private fun samples() {
        val jpeg = File(source.cacheDir, files.first())
        val bitmap = Bitmap.createBitmap(800, 400, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xff114c82.toInt())
            jpeg.outputStream().use { require(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        } finally {
            bitmap.recycle()
        }
        ExifInterface(jpeg).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, "N")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "1/1,2/1,3/1")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, "E")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "4/1,5/1,6/1")
            setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "synthetic-gps-marker")
            saveAttributes()
        }
        require(ExifInterface(jpeg).getLatLong(FloatArray(2)))
        for (name in files.drop(1)) {
            source.assets.open("photos/$name").use { input ->
                File(source.cacheDir, name).outputStream().use { input.copyTo(it) }
            }
        }
    }

    private fun share(caption: String, names: List<String>) {
        val uris = names.mapTo(arrayListOf()) { Uri.parse("content://${source.packageName}.photos/$it") }
        val single = names.size == 1
        val intent = Intent(if (single) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE)
            .setPackage(APP_PACKAGE).setType("image/*")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(Intent.EXTRA_TEXT, caption)
        if (single) intent.putExtra(Intent.EXTRA_STREAM, uris.first())
        else intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        intent.clipData = ClipData.newRawUri("Sample", uris.first()).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        source.startActivity(intent)
    }

    private fun editor(caption: String) {
        require(ui.await(60_000) {
            check(!ui.hasText("Could not open the shared post.")) { "import failed" }
            ui.hasText(caption) && ui.hasRes("composer-text") && ui.hasRes("photo-edit-0")
        }) { ui.screen() }
    }

    @Test fun photos() = phase("photos") {
        check(1, "cold-photo") {
            samples()
            share(DRAFT, files.take(1))
            editor(DRAFT)
            "one JPEG and a caption opened in the editor"
        }
        check(2, "share-group") {
            share(POST, files)
            ui.waitText("Open shared post?", 90_000)
            ui.tap("Open")
            editor(POST)
            require(ui.hasRes("photo-edit-1"))
            // Do not leave original data available to a worker or a subsequent process.
            for (file in files) require(File(source.cacheDir, file).delete())
            "switched drafts, removed all original files"
        }
        check(3, "photo-description") {
            ui.tapEnabled("photo-edit-0")
            ui.waitText("Describe this photo")
            ui.describePhoto("A blue tile")
            ui.waitText("A blue tile")
            ui.tapReady("Done")
            require(ui.waitGone(10_000) { ui.hasText("Describe this photo") })
            "first image described"
        }
        check(4, "queued-photos") {
            ui.tapEnabled("composer-send")
            ui.waitText("Undo")
            require(ui.waitGone(15_000) { ui.hasText("Undo") })
            expectQueue()
            "four photos waiting, the first draft still unfinished"
        }
    }

    private fun expectQueue() {
        ui.openPhone()
        require(ui.await(30_000) {
            val waiting = ui.cardRowWords(POST)
            val draft = ui.cardRowWords(DRAFT)
            "Waiting for connection" in waiting && "4 photos" in waiting &&
                "Unfinished" in draft && "1 photo" in draft
        }) { ui.screen() }
    }

    @Test fun restart() = phase("restart") {
        check(1, "offline-restart") {
            ui.launch()
            expectQueue()
            "both posts and their photo counts survived restart offline"
        }
    }

    private fun exercisePhotoLimit() {
        // Two frames with different pixels and delays. Repeat the URI to exercise all fifty logical slots.
        val file = File(source.cacheDir, "loop.gif")
        file.writeBytes(("47494638396101000100800000000000ffffff21ff0b4e45545343415045322e300301000000" +
            "21f90400050000002c0000000001000100000202440100" +
            "21f904000c0000002c00000000010001000002024c01003b").hexToByteArray())
        val caption = "Fifty harbour lights."
        share(caption, List(50) { file.name })
        ui.waitText("Open shared post?", 30_000)
        ui.tapReady("Open")
        editor(caption)
        require(file.delete())
        ui.tapEnabled("photo-remove-0")
        ui.waitText("Photo removed")
        ui.tapReady("Undo")
        require(ui.waitGone(10_000) { ui.hasText("Photo removed") })
        ui.tapEnabled("photo-edit-0")
        ui.waitText("Describe this photo")
        ui.describePhoto("A flashing light")
        ui.waitText("A flashing light")
        ui.tapReady("Place in text here")
        require(ui.waitGone(10_000) { ui.hasText("Describe this photo") })
        require(ui.await(10_000) {
            val text = ui.waitResText("composer-text")
            caption in text && "![A flashing light](" in text && ".gif)" in text
        }) { ui.screen() }
        // A finger puts the next one beside it, as a grid, and takes it back to the end.
        ui.drag("photo-edit-1", "text-photo-edit-0")
        val pair = Regex("""!\[A flashing light]\(\S+\.gif\)\n!\[]\(\S+\.gif\)""")
        require(ui.await(10_000) { pair.containsMatchIn(ui.waitResText("composer-text")) }) { ui.screen() }
        ui.drag("text-photo-edit-1", "photos-at-end")
        require(ui.waitGone(10_000) { ui.hasRes("text-photo-edit-1") }) { ui.screen() }
        ui.tapEnabled("composer-add-photo")
        ui.tapReady("Choose photos")
        ui.waitText("A post can have up to 50 photos.")
        ui.tapReady("Dismiss notice")
        require(ui.waitGone(10_000) { ui.hasText("A post can have up to 50 photos.") })
    }

    @Test fun published() = phase("published") {
        check(1, "sent-photos") {
            ui.launch()
            require(ui.await(180_000) {
                val row = ui.rowTitles().firstOrNull()
                row != null && row.startsWith("Quiet bay") && ui.siteRowContains(row, "Sent") &&
                    ui.siteRowContains(row, "4 photos")
            }) { ui.screen() }
            "site row marked Sent with four photos"
        }
        check(2, "other-draft") {
            ui.openPhone()
            require(ui.cardRowWords(POST).isEmpty()) { ui.screen() }
            require("Unfinished" in ui.cardRowWords(DRAFT)) { ui.screen() }
            ui.tap(DRAFT)
            editor(DRAFT)
            exercisePhotoLimit()
            "reopened the first draft, restored a removed GIF, placed it, dragged another beside it and back, and checked the limit"
        }
    }

    private fun held(label: String) {
        ui.openPhone()
        require(ui.await(35_000) { label in ui.cardRowWords(POST) }) {
            ui.screen()
        }
        ui.openTimeline()
        require(!ui.siteRowContains(POST, "Sent")) { ui.screen() }
        ui.openPhone()
    }

    private fun sent(title: String) {
        ui.openTimeline()
        require(ui.await(40_000) {
            ui.rowTitles().any { it.startsWith(title) && ui.siteRowContains(it, "Sent") } &&
                ui.queueEmpty()
        }) { ui.screen() }
    }

    @Test fun untrusted() = phase("untrusted") {
        check(1, "tracked-photo") {
            samples()
            share(POST, files.take(1))
            editor(POST)
            for (file in files) require(File(source.cacheDir, file).delete())
            ui.tapEnabled("composer-send")
            held("Photo server approval")
            "tracked photo awaits approval"
        }
        check(2, "reject-ca") {
            ui.tap("Review")
            ui.waitText("Use this photo server?")
            val origin = requireNotNull(InstrumentationRegistry.getArguments().getString("address"))
            ui.waitText(origin)
            ui.tapReady("Allow and retry")
            held("Check photo server")
            "the installed app refused the fixture certificate"
        }
    }

    @Test fun missing() = phase("missing") {
        check(1, "service-missing") {
            ui.launch()
            held("Check photo server")
            ui.tapOutbox("Retry")
            held("No Git LFS service")
            "photo held after the batch endpoint returned 404"
        }
    }

    @Test fun uploaded() = phase("uploaded") {
        check(1, "restore-photo") {
            ui.launch()
            held("No Git LFS service")
            ui.tap(POST)
            editor(POST)
            "reopened the saved words and photo without the source grant"
        }
        check(2, "send-pointer") {
            ui.tapEnabled("composer-send")
            sent("Quiet bay")
            "sent after restoring the service"
        }
    }

    @Test fun paused() = phase("paused") {
        check(1, "connect-writing") {
            ui.launch()
            ui.tapDesc("Settings")
            ui.tap("site")
            ui.tap("Where posts go")
            ui.tap("New posts go to")
            ui.tap("writing")
            ui.waitText("Connect to this repository?")
            ui.waitText("Branch preview")
            ui.tapReady("Use site key")
            ui.tapReady("writing/src/content/post, 12 posts", 30_000)
            ui.tapReady("Done")
            ui.waitText("Settings")
            ui.tapDesc("Back")
            ui.waitResText("post-row", 20_000)
            "confirmed the writing repository and its preview branch"
        }
        check(2, "site-refusal") {
            ui.tapDesc("New post")
            ui.waitText("Write your post")
            ui.typeInto("composer-text", "Rain on the pier. Nobody fished.")
            ui.tapEnabled("composer-send")
            ui.openPhone()
            ui.waitText("Check write access and branch rules for the site’s own repository before retrying.", 45_000)
            ui.waitText("Retry")
            "the folder was published and the site update was held"
        }
    }

    @Test fun finished() = phase("finished") {
        check(1, "resume-site") {
            ui.launch()
            ui.openPhone()
            ui.waitText("Check write access and branch rules for the site’s own repository before retrying.")
            ui.tapOutbox("Retry")
            sent("Rain on the pier")
            "resumed the site update after restart"
        }
    }

    private companion object {
        const val DRAFT = "Harbour wall."
        const val POST = "Quiet bay. Two small boats."
    }
}
