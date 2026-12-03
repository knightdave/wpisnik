import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-test-fixtures`
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(libs.jgit)
    implementation(libs.jgit.ssh.apache) {
        exclude(group = "org.apache.sshd", module = "sshd-sftp")
    }
    implementation(libs.sshd.osgi)
    implementation(libs.eddsa)
    testFixturesImplementation(libs.sshd.osgi)
    testFixturesImplementation(libs.eddsa)
    testImplementation(libs.junit)
}

tasks.test {
    testLogging {
        events("failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}
