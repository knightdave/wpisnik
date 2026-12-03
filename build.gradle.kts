import java.nio.file.Files
import java.nio.file.LinkOption

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

subprojects {
    tasks.withType<Test>().configureEach {
        val base = layout.buildDirectory.dir("wpisnik-test").get().asFile.absolutePath
        val label = "${project.name}-$name-"
        val path = System.getenv("PATH") ?: "/usr/bin:/bin"
        doFirst {
            val b = java.nio.file.Path.of(base)
            Files.createDirectories(b)
            val root = Files.createTempDirectory(b, label)
            val home = root.resolve("home"); val tmp = root.resolve("tmp")
            Files.createDirectory(home); Files.createDirectory(tmp)
            val t = this as org.gradle.process.JavaForkOptions
            t.setEnvironment(mapOf("PATH" to path, "HOME" to home.toString(), "LC_ALL" to "C", "TZ" to "UTC"))
            t.systemProperty("user.home", home.toString()); t.systemProperty("java.io.tmpdir", tmp.toString())
        }
        doLast {
            val root = java.nio.file.Path.of((this as org.gradle.process.JavaForkOptions).systemProperties["user.home"] as String).parent
            check(root.parent == java.nio.file.Path.of(base) && !Files.isSymbolicLink(root)) { "refusing to delete $root" }
            Files.walk(root).use { s -> s.sorted(java.util.Comparator.reverseOrder()).forEach(Files::delete) }
            check(!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) { "left $root" }
        }
    }
}
