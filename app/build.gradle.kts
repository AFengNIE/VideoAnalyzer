import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

val userGradlePropertiesFile = layout.file(provider { gradle.gradleUserHomeDir.resolve("gradle.properties") })
val userSigningProperties = Properties().apply {
    providers.fileContents(userGradlePropertiesFile).asText.orNull?.reader()?.use { load(it) }
}

fun signingInput(propertyName: String, environmentName: String): String? =
    providers.environmentVariable(environmentName).orNull?.takeIf { it.isNotBlank() }
        ?: userSigningProperties.getProperty(propertyName)?.takeIf { it.isNotBlank() }

val releaseStorePath = signingInput("videoanalyzer.release.storeFile", "VIDEOANALYZER_RELEASE_STORE_FILE")
val releaseStorePassword = signingInput("videoanalyzer.release.storePassword", "VIDEOANALYZER_RELEASE_STORE_PASSWORD")
val releaseKeyAlias = signingInput("videoanalyzer.release.keyAlias", "VIDEOANALYZER_RELEASE_KEY_ALIAS")
val releaseKeyPassword = signingInput("videoanalyzer.release.keyPassword", "VIDEOANALYZER_RELEASE_KEY_PASSWORD")
val releaseStoreFile = releaseStorePath?.let(::File)?.takeIf { it.isAbsolute && it.isFile }
    ?.let { runCatching { it.toPath().toRealPath().toFile() }.getOrNull() }
val releaseSigningProblem = when {
    listOf(releaseStorePath, releaseStorePassword, releaseKeyAlias, releaseKeyPassword).any { it == null } ->
        "Set the VideoAnalyzer release keystore path, store password, key alias, and key password in Gradle user properties or the environment."
    releaseStoreFile == null -> "The VideoAnalyzer release keystore must be an existing file at an absolute path."
    releaseStoreFile.toPath().startsWith(rootDir.toPath().toRealPath()) ->
        "The VideoAnalyzer release keystore must be outside the project directory."
    else -> null
}

val checkVideoAnalyzerReleaseSigning = tasks.register("checkVideoAnalyzerReleaseSigning") {
    doLast {
        releaseSigningProblem?.let { throw GradleException(it) }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    dependsOn(checkVideoAnalyzerReleaseSigning)
}

android {
    namespace = "com.example.videoanalyzer"
    compileSdk {
        version = release(37)
    }
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.example.videoanalyzer"
        minSdk = 24
        targetSdk = 37
        versionCode = 9
        versionName = "2.1.0"

        ndk {
            abiFilters.add("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                arguments.add("-DANDROID_STL=c++_static")
            }
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    val videoAnalyzerReleaseSigning = if (releaseSigningProblem == null) {
        signingConfigs.create("videoAnalyzerRelease") {
            storeFile = releaseStoreFile
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    } else null

    buildTypes {
        debug {
            externalNativeBuild {
                cmake {
                    arguments.add("-DVIDEOANALYZER_LIVE_DECODE=ON")
                    arguments.add("-DVIDEOANALYZER_AUDIO=ON")
                }
            }
        }
        if (providers.gradleProperty("videoanalyzer.liveDecode").orNull == "true") create("stageB") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".decode"
            versionNameSuffix = "-preview"
            externalNativeBuild {
                cmake {
                    arguments.remove("-DVIDEOANALYZER_AUDIO=ON")
                }
            }
        }
        if (providers.gradleProperty("videoanalyzer.audioLab").orNull == "true") create("audioLab") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".avtest"
            versionNameSuffix = "-avtest"
        }
        release {
            signingConfig = videoAnalyzerReleaseSigning
            externalNativeBuild {
                cmake {
                    arguments.add("-DVIDEOANALYZER_LIVE_DECODE=ON")
                    arguments.add("-DVIDEOANALYZER_AUDIO=ON")
                }
            }
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.outputs.forEach { output ->
            output.outputFileName.set("VideoAnalyzer-2.1.0.apk")
        }
    }
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
