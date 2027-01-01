import java.io.FileInputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.detekt)
    alias(libs.plugins.kotlin.compose)
}

private val runeVoxCommit = "1c866b6acca891327be6c5fca94a42edb5c7f9cc"
private val runeVoxDirectory = providers.gradleProperty("runevoxDirectory")
    .orElse(providers.environmentVariable("RUNEVOX_DIRECTORY"))
    .map(rootProject::file)
    .getOrElse(rootProject.file("../runevox"))
private val runeVoxModelsDirectory = providers.gradleProperty("runevoxModelsDir")
    .orElse(providers.environmentVariable("RUNEVOX_MODELS_DIR"))
    .map(rootProject::file)
    .getOrElse(rootProject.file("../runevox-models"))

// The RuneVox commit lists every model file it was tested with.
private val runeVoxModelHashes = providers.provider {
    runeVoxDirectory.resolve("crates/v8-models.sha256").readLines().associate { line ->
        val (sha256, path) = line.split("  ")
        path to sha256
    }
}

private val abis = listOf("arm64-v8a", "x86_64")
private val noticeNames = listOf("LICENSE", "CREDITS")
private val generatedLibraries = layout.buildDirectory.dir("generated/runevox/jniLibs")
private val generatedModels = layout.buildDirectory.dir("generated/runevox/models")
private val generatedNotices = layout.buildDirectory.dir("generated/runevox/assets")

private val verifyRuneVox = tasks.register("verifyRuneVox") {
    val repoDir = runeVoxDirectory
    val commit = runeVoxCommit
    val modelsDir = runeVoxModelsDirectory
    val modelHashes = runeVoxModelHashes
    val notices = listOf(runeVoxDirectory, rootDir).flatMap { noticeNames.map(it::resolve) }
    doLast {
        fun git(vararg args: String): String {
            val process = ProcessBuilder("git", "-C", repoDir.path, *args)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText().trim()
            require(process.waitFor() == 0) { "git failed in $repoDir: $output" }
            return output
        }
        val head = git("rev-parse", "HEAD")
        require(head == commit) { "Expected RuneVox $commit in $repoDir, found $head" }
        val changes = git("status", "--porcelain", "--untracked-files=all")
        require(changes.isEmpty()) { "RuneVox has uncommitted changes in $repoDir:\n$changes" }
        // Git doesn't report files left out of a sparse checkout, and Sync skips missing files.
        for (notice in notices) {
            require(notice.isFile) { "License notice is missing: $notice" }
        }

        val digest = MessageDigest.getInstance("SHA-256")
        for ((path, sha256) in modelHashes.get()) {
            val model = modelsDir.resolve(path)
            require(model.isFile) { "RuneVox model is missing: $model" }
            require(HexFormat.of().formatHex(digest.digest(model.readBytes())) == sha256) {
                "RuneVox model doesn't match its SHA-256: $model"
            }
        }
    }
}

private val stageRuneVoxModels = tasks.register<Sync>("stageRuneVoxModels") {
    dependsOn(verifyRuneVox)
    val modelHashes = runeVoxModelHashes
    from(runeVoxModelsDirectory) {
        include { it.isDirectory || it.relativePath.pathString in modelHashes.get() }
    }
    into(generatedModels)
    includeEmptyDirs = false
    // A read-only source must not break the next build.
    dirPermissions { unix("rwxr-xr-x") }
    filePermissions { unix("rw-r--r--") }
}

private val stageNotices = tasks.register<Sync>("stageNotices") {
    dependsOn(verifyRuneVox)
    from(noticeNames.map(runeVoxDirectory::resolve)) {
        into("licenses/runevox")
    }
    from(noticeNames.map(rootDir::resolve)) {
        into("licenses/speechservices")
    }
    into(generatedNotices)
    filePermissions { unix("rw-r--r--") }
}

private val buildRuneVox = tasks.register<Exec>("buildRuneVox") {
    dependsOn(verifyRuneVox)
    val ndk = androidComponents.sdkComponents.ndkDirectory
    val output = generatedLibraries
    val cargoTarget = layout.buildDirectory.dir("runevox-cargo-target")
    val targets = abis
    workingDir(runeVoxDirectory)
    outputs.dir(output)
    outputs.upToDateWhen { false } // Cargo decides what to rebuild.
    doFirst {
        output.get().asFile.deleteRecursively()
        environment("ANDROID_NDK_ROOT", ndk.get().asFile.path)
        environment("CARGO_TARGET_DIR", cargoTarget.get().asFile.path)
        commandLine(listOf("bash", "android/build-native.sh", output.get().asFile.path) + targets)
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

detekt {
    basePath.set(rootDir)
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("detekt.yml"))
    ignoredBuildTypes = listOf("release")
    parallel = true
}

android {
    val keystorePropertiesFile = rootProject.file("keystore.properties")
    val useKeystoreProperties = keystorePropertiesFile.canRead()
    val keystoreProperties = Properties()
    if (useKeystoreProperties) {
        keystoreProperties.load(FileInputStream(keystorePropertiesFile))
    }

    if (useKeystoreProperties) {
        signingConfigs {
            create("release") {
                storeFile = rootProject.file(keystoreProperties["storeFile"]!!)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
                enableV4Signing = true
            }
        }
    }

    namespace = "app.grapheneos.speechservices"
    compileSdk = 37
    compileSdkMinor = 2
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"
    testBuildType = providers.gradleProperty("testBuildType").getOrElse("debug")

    defaultConfig {
        applicationId = "app.grapheneos.speechservices"
        minSdk = 36
        targetSdk = 37
        versionCode = 4
        versionName = versionCode.toString()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    splits {
        abi {
            isEnable = true
            reset()
            include(*abis.toTypedArray())
            isUniversalApk = false
        }
    }

    buildFeatures {
        compose = true
    }

    androidResources {
        @Suppress("UnstableApiUsage")
        generateLocaleConfig = true
        @Suppress("UnstableApiUsage")
        localeFilters += listOf("en")
        noCompress += listOf("tensors", "bin", "runevox", "rvvoice")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (useKeystoreProperties) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        create("staging") {
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            signingConfig = signingConfigs.getByName("debug")
            testProguardFile("test-proguard-rules.pro")
            if (providers.gradleProperty("testBuildType").orNull == "staging") {
                proguardFile("staging-proguard-rules.pro")
            }
        }
    }

    sourceSets.getByName("main") {
        jniLibs.directories.add(generatedLibraries.get().asFile.absolutePath)
        assets.directories.add(generatedModels.get().asFile.absolutePath)
        assets.directories.add(generatedNotices.get().asFile.absolutePath)
    }
}

tasks.named("preBuild").configure {
    dependsOn(buildRuneVox, stageRuneVoxModels, stageNotices)
}

dependencies {
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
