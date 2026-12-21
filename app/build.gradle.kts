import java.util.Properties

plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.serialization)
    alias(libs.plugins.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.metro)
}

if (gradle.startParameter.taskNames.any { it.contains("google", true) }) {
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.crashlytics")
}

val baseVersion = "3.2.2"
val immersionRelease = 10

fun computeGitCommitHash(): String {
    val envHash = System.getenv("COMMIT_HASH")
    if (!envHash.isNullOrBlank()) {
        return envHash.take(7)
    }
    val gitHash = try {
        providers.exec {
            commandLine("git", "rev-parse", "HEAD")
        }.standardOutput.asText.get().trim().take(7)
    } catch (e: Exception) {
        try {
            providers.exec {
                commandLine("git", "rev-parse", "--verify", "--short=7", "HEAD")
            }.standardOutput.asText.get().trim()
        } catch (e2: Exception) {
            ""
        }
    }
    if (gitHash.isNotEmpty()) {
        return gitHash
    }
    val fallbackHash = System.getenv("GITHUB_SHA")
    if (!fallbackHash.isNullOrBlank()) {
        return fallbackHash.take(7)
    }
    return ""
}

val gitCommitHash = computeGitCommitHash()

// One fixed key for every build that users install. Without it each CI run signs with a
// freshly generated debug key, and Android refuses to update over an install signed with
// another key, so the in-app updater could only work after an uninstall.
// CI: IMMERSION_KEYSTORE_FILE + IMMERSION_KEYSTORE_PASSWORD (decoded from repo secrets).
// Local: keystore.properties in the repo root (gitignored) with storeFile + storePassword.
val immersionSigning: Pair<File, String>? = run {
    val envFile = System.getenv("IMMERSION_KEYSTORE_FILE")
    val envPass = System.getenv("IMMERSION_KEYSTORE_PASSWORD")
    if (!envFile.isNullOrBlank() && !envPass.isNullOrBlank()) {
        return@run file(envFile) to envPass
    }
    val propsFile = rootProject.file("keystore.properties")
    if (!propsFile.exists()) return@run null
    val props = Properties().apply { propsFile.inputStream().use { load(it) } }
    val store = props.getProperty("storeFile") ?: return@run null
    val pass = props.getProperty("storePassword") ?: return@run null
    rootProject.file(store) to pass
}?.takeIf { it.first.exists() }

android {
    namespace = "ani.dantotsu"
    compileSdk = 37
    compileSdkMinor = 2

    signingConfigs {
        immersionSigning?.let { (storeFile, password) ->
            create("immersion") {
                this.storeFile = storeFile
                storePassword = password
                keyAlias = "immersion"
                keyPassword = password
            }
        }
    }
    val installSigning = signingConfigs.findByName("immersion") ?: signingConfigs.getByName("debug")

    defaultConfig {
        applicationId = "ani.dantotsu"
        minSdk = 26
        targetSdk = 36

        val releaseName = "$baseVersion-immersion.$immersionRelease"
        versionName = if (gitCommitHash.isNotEmpty()) "$releaseName+$gitCommitHash" else releaseName
        versionCode = baseVersion.split(".")
            //noinspection WrongGradleMethod
            .map { it.toInt() * 100 }
            .joinToString("")
            .toInt() + immersionRelease

        signingConfig = installSigning
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    flavorDimensions += "store"

    productFlavors {
        create("fdroid") {
            dimension = "store"
            versionNameSuffix = "-fdroid"
        }
        create("google") {
            dimension = "store"
            isDefault = true
        }
    }

    buildTypes {
        create("alpha") {
            applicationIdSuffix = ".beta"
            versionNameSuffix = "-alpha01"
            manifestPlaceholders["icon_placeholder"] = "@mipmap/ic_launcher_alpha"
            manifestPlaceholders["icon_placeholder_round"] = "@mipmap/ic_launcher_alpha_round"
            isDebuggable = true
            isJniDebuggable = true
            isMinifyEnabled = false
            isShrinkResources = false
            isDefault = true
            signingConfig = installSigning
        }

        getByName("debug") {
            applicationIdSuffix = ".beta"
            versionNameSuffix = "-beta01"
            manifestPlaceholders["icon_placeholder"] = "@mipmap/ic_launcher_beta"
            manifestPlaceholders["icon_placeholder_round"] = "@mipmap/ic_launcher_beta_round"
            isDebuggable = false
            signingConfig = installSigning
        }

        getByName("release") {
            manifestPlaceholders["icon_placeholder"] = "@mipmap/ic_launcher"
            manifestPlaceholders["icon_placeholder_round"] = "@mipmap/ic_launcher_round"
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        viewBinding = true
        compose = true
        buildConfig = true
        aidl = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts.add("**/libavcodec.so")
            pickFirsts.add("**/libavdevice.so")
            pickFirsts.add("**/libavfilter.so")
            pickFirsts.add("**/libavformat.so")
            pickFirsts.add("**/libavutil.so")
            pickFirsts.add("**/libswresample.so")
            pickFirsts.add("**/libswscale.so")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.addAll(
            "-XXLanguage:+ContextParameters",
            "-Xmulti-platform"
        )
    }
}

configurations.all {
    exclude(group = "org.json", module = "json")
}

dependencies {
    // ffmpeg-kit for NativeVideoDownloader
    implementation(libs.ffmpeg.kit)

    testImplementation(libs.junit)

    // MPV Android Lib & Cast & MPD Parser
    implementation(libs.mpv.lib)
    implementation(libs.gms.cast)
    implementation(libs.mediarouter)
    implementation(libs.mpd.parser)
    implementation(libs.stax.api)

    // QR codes for signing in on a TV from a phone
    implementation(libs.qrcodegen)

    // Firebase
    add("googleImplementation", platform(libs.firebase.bom))
    add("googleImplementation", libs.bundles.firebase)

    // AndroidX
    implementation(libs.bundles.androidx)
    implementation(libs.androidx.webkit)

    // Kotlin
    implementation(libs.kotlin.reflect)
    implementation(libs.kotlin.stdlib)
    implementation("com.github.Akariusedyeet:exttracker:231ccea")

    // Core libs
    implementation(libs.bundles.misc)
    implementation(libs.metro.runtime)
    implementation(libs.bundles.sqldelight)
    implementation(libs.androidx.profileInstaller)

    // Shizuku
    implementation(libs.bundles.shizuku)

    // Glide
    implementation(libs.bundles.glide)
    ksp(libs.glide.ksp)

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    // UI
    implementation(libs.material)
    implementation(libs.materialKolor)
    implementation(libs.kenburns)
    implementation(libs.subsampling)
    implementation(libs.gesture)
    implementation(libs.webgpuviewer)
    implementation(libs.image.decoder)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.activity.compose)
    debugImplementation(libs.androidx.compose.ui.tooling)
    implementation(libs.mlkit.text.japanese)
    implementation(libs.mlkit.text)
    implementation(libs.onnxruntime.android)
    implementation(libs.play.services.base)
    // Readium Kotlin Toolkit
    implementation(libs.readium.shared)
    implementation(libs.readium.streamer)
    implementation(libs.readium.navigator)
    implementation(libs.readium.navigator.media.tts)
    implementation(libs.readium.adapter.pdfium.document)
    implementation(libs.readium.adapter.pdfium.navigator)
    implementation(libs.dialogs)
    implementation(libs.charts)

    implementation(libs.bundles.markwon)
    implementation(libs.bundles.groupie)
    implementation(libs.bundles.rx)
    implementation(libs.bundles.okhttp)
    implementation(libs.okio)

    // Archive support (local source)
    implementation(libs.libarchive)
    implementation(libs.xmlutil.core)
    implementation(libs.xmlutil.serialization)

    // libtorrent
    implementation(libs.libtorrent4j)
    implementation(libs.libtorrent4j.android.arm)
    implementation(libs.libtorrent4j.android.arm64)
    implementation(libs.libtorrent4j.android.x86)
    implementation(libs.libtorrent4j.android.x86.x64)

    // LeakCanary & Plumber (Active in Debug, Alpha, and Release builds for memory leak diagnosis)
    implementation(libs.leakcanary.android)
    implementation(libs.leakcanary.plumber)
}
