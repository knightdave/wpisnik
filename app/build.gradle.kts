import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.roborazzi)
}

android {
    namespace = "pl.rycerz.wpisnik"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()
    defaultConfig {
        applicationId = "pl.rycerz.wpisnik"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = System.getenv("WPISNIK_VERSION_CODE")?.toInt() ?: 1
        versionName = System.getenv("WPISNIK_VERSION_NAME") ?: "dev"
    }

    // Release signing needs all four variables; with none set the release APK is unsigned.
    val signingVars = listOf("WPISNIK_KEYSTORE_FILE", "WPISNIK_KEYSTORE_PASSWORD", "WPISNIK_KEY_ALIAS", "WPISNIK_KEY_PASSWORD")
    val signingEnv = signingVars.associateWith { System.getenv(it)?.takeIf(String::isNotEmpty) }
    val missingSigning = signingEnv.filterValues { it == null }.keys
    if (missingSigning.isNotEmpty() && missingSigning.size < signingVars.size) {
        throw GradleException("Release signing is partly configured. Missing or empty: ${missingSigning.joinToString()}")
    }
    val signRelease = missingSigning.isEmpty()
    signingConfigs {
        if (signRelease) {
            create("release") {
                storeFile = file(signingEnv.getValue("WPISNIK_KEYSTORE_FILE")!!)
                storePassword = signingEnv["WPISNIK_KEYSTORE_PASSWORD"]
                keyAlias = signingEnv["WPISNIK_KEY_ALIAS"]
                keyPassword = signingEnv["WPISNIK_KEY_PASSWORD"]
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    androidResources { generateLocaleConfig = true }
    buildFeatures { compose = true }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (signRelease) signingConfig = signingConfigs.getByName("release")
        }
    }
    // Third-party license texts ship verbatim from the repository's licenses/ directory.
    sourceSets.getByName("main").assets.directories.add(rootProject.file("licenses").path)

    packaging { resources { excludes += setOf("plugin.properties", "OSGI-INF/l10n/plugin.properties") } }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.forkEvery = 1
            // Let the tests' own 60 s watchdogs fail first and name the blocked operation.
            it.systemProperty("kotlinx.coroutines.test.default_timeout", "180s")
            it.testLogging {
                events("failed")
                exceptionFormat = TestExceptionFormat.FULL
            }
        }
    }
}

val robolectricRuntime by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}
val robolectricJars = layout.buildDirectory.dir("robolectric-jars")
val syncRobolectricJars by tasks.registering(Sync::class) {
    from(robolectricRuntime)
    into(robolectricJars)
}
tasks.withType<Test>().configureEach {
    dependsOn(syncRobolectricJars)
    inputs.dir(robolectricJars)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", robolectricJars.get().asFile.absolutePath)
    // Complementary filters, so new outbox and screen tests join their shard without a class list.
    val outboxTests = "pl.rycerz.wpisnik.outbox.*"
    val screenTests = "pl.rycerz.wpisnik.ui.*"
    val homeScreenTests = "pl.rycerz.wpisnik.ui.home.*"
    when (val shard = providers.gradleProperty("wpisnikAppShard").getOrElse("all")) {
        "all" -> Unit
        "outbox" -> filter { includeTestsMatching(outboxTests) }
        "screens" -> filter {
            includeTestsMatching(screenTests)
            excludeTestsMatching(homeScreenTests)
        }
        "screens-home" -> filter { includeTestsMatching(homeScreenTests) }
        "rest" -> filter {
            excludeTestsMatching(outboxTests)
            excludeTestsMatching(screenTests)
        }
        else -> error("Unknown app test shard: $shard")
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.commonmark)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.work.runtime)

    // Robolectric 4.18.1 DefaultSdkProvider: SDK 37 (17, build 16653203, instrumentation i7).
    robolectricRuntime("org.robolectric:android-all-instrumented:17-robolectric-16653203-i7")
    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.androidx.test.espresso.core)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

tasks.register("printReleaseRuntimeModules") {
    val modules = configurations.getByName("releaseRuntimeClasspath").incoming.resolutionResult.rootComponent.map { root ->
        val pending = ArrayDeque(listOf(root))
        val seen = mutableSetOf<org.gradle.api.artifacts.component.ComponentIdentifier>()
        val coordinates = sortedSetOf<String>()
        while (pending.isNotEmpty()) {
            val component = pending.removeFirst()
            val id = component.id
            if (!seen.add(id)) continue
            if (id is org.gradle.api.artifacts.component.ModuleComponentIdentifier) {
                coordinates.add("${id.group}:${id.module}")
            }
            for (dependency in component.dependencies) {
                when (dependency) {
                    is org.gradle.api.artifacts.result.ResolvedDependencyResult -> pending.add(dependency.selected)
                    is org.gradle.api.artifacts.result.UnresolvedDependencyResult -> throw dependency.failure
                }
            }
        }
        coordinates.joinToString("\n")
    }
    inputs.property("modules", modules)
    doLast { println(inputs.properties.getValue("modules")) }
}
