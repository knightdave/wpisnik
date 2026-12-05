import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
}

kotlin { jvmToolchain(21) }

dependencies {
    api(libs.kotlinx.serialization.json)
    implementation(libs.commonmark)
    implementation(libs.jgit)
    implementation(libs.jgit.ssh.apache) {
        exclude(group = "org.apache.sshd", module = "sshd-sftp")
    }
    implementation(libs.sshd.osgi)
    implementation(libs.eddsa)
    testFixturesImplementation(libs.sshd.osgi)
    testFixturesImplementation(libs.eddsa)
    testImplementation(libs.junit)
    testImplementation(libs.snakeyaml.engine)
}

tasks.test {
    // Complementary filters, so newly discovered tests run without updating a class list.
    val readSuite = "pl.rycerz.wpisnik.core.git.JGitPublisherReadTest"
    when (val shard = providers.gradleProperty("wpisnikCoreShard").getOrElse("all")) {
        "all" -> Unit
        "core-read" -> filter { includeTestsMatching(readSuite) }
        "core-rest" -> filter { excludeTestsMatching(readSuite) }
        else -> error("Unknown core test shard: $shard")
    }
    testLogging {
        events("failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}
