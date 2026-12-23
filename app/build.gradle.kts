import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
}

val releaseSigningPropertiesPath = System.getenv("AMULE_RELEASE_SIGNING_PROPERTIES")
val releaseSigningProperties = Properties().apply {
    if (!releaseSigningPropertiesPath.isNullOrBlank()) {
        FileInputStream(releaseSigningPropertiesPath).use(::load)
    }
}
val releaseSigningConfigured = releaseSigningProperties.containsKey("storeFile")
val releaseTaskRequested = gradle.startParameter.taskNames.any {
    it.contains("release", ignoreCase = true)
}
if (releaseTaskRequested && !releaseSigningConfigured) {
    throw GradleException("Set AMULE_RELEASE_SIGNING_PROPERTIES to the protected release signing properties file.")
}

android {
    namespace = "uk.xgdl.amuleprobe"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    signingConfigs {
        create("release") {
            if (releaseSigningConfigured) {
                storeFile = file(releaseSigningProperties.getProperty("storeFile"))
                storePassword = releaseSigningProperties.getProperty("storePassword")
                keyAlias = releaseSigningProperties.getProperty("keyAlias")
                keyPassword = releaseSigningProperties.getProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "uk.xgdl.amuleprobe"
        minSdk = 33
        targetSdk = 36
        versionCode = 12
        versionName = "0.1.11"
        val corePin = rootProject.file("native-core/core-pin.txt")
        val bundledCore = corePin.readLines()
                .firstOrNull { it.startsWith("tag=") }
                ?.removePrefix("tag=")?.trim()
                .orEmpty()
        if (bundledCore.isEmpty()) {
            throw GradleException("Set tag= in native-core/core-pin.txt; the About screen states the bundled core.")
        }
        resValue("string", "bundled_core_version", bundledCore)
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    if (providers.gradleProperty("androidExporterTestHost").orNull == "true") {
        sourceSets.getByName("main").jniLibs.setSrcDirs(emptyList<String>())
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildTypes {
        getByName("release") {
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

dependencies {
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.4.0")
}
