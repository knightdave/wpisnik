plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "pl.rycerz.wpisnik.devicetest"
    compileSdk {
        version = release(libs.versions.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.compileSdkMinor.get().toInt()
        }
    }
    buildToolsVersion = libs.versions.buildTools.get()
    defaultConfig {
        applicationId = "pl.rycerz.wpisnik.devicetest"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    packaging { resources { excludes += setOf("plugin.properties", "OSGI-INF/l10n/plugin.properties") } }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.jgit)
    testImplementation(libs.junit)
    testImplementation(testFixtures(project(":core")))
}
