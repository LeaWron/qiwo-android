plugins {
    id("org.fcitx.fcitx5.android.app-convention")
    id("org.fcitx.fcitx5.android.native-app-convention")
    id("org.fcitx.fcitx5.android.build-metadata")
    id("org.fcitx.fcitx5.android.data-descriptor")
    id("org.fcitx.fcitx5.android.fcitx-component")
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "org.fcitx.fcitx5.android"

    defaultConfig {
        applicationId = "com.qiwo.inputmethod"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        @Suppress("UnstableApiUsage")
        externalNativeBuild {
            cmake {
                targets(
                    // jni
                    "native-lib",
                    // copy fcitx5 built-in addon libraries
                    "copy-fcitx5-modules",
                    // android specific modules
                    "androidfrontend",
                    "androidkeyboard",
                    "androidnotification"
                )
            }
        }
    }

    packaging.jniLibs.keepDebugSymbols += "**/libqiwo_assistant_core.so"

    buildFeatures {
        viewBinding = true
        resValues = true
    }

    buildTypes {
        release {
            resValue("mipmap", "app_icon", "@mipmap/ic_launcher")
            resValue("mipmap", "app_icon_round", "@mipmap/ic_launcher_round")
            resValue("string", "app_name", "@string/app_name_release")
            proguardFile("proguard-rules.pro")
        }
        debug {
            resValue("mipmap", "app_icon", "@mipmap/ic_launcher_debug")
            resValue("mipmap", "app_icon_round", "@mipmap/ic_launcher_round_debug")
            resValue("string", "app_name", "@string/app_name_debug")
        }
    }

    androidResources {
        @Suppress("UnstableApiUsage")
        generateLocaleConfig = true
    }
}

fcitxComponent {
    includeLibs = listOf(
        "fcitx5",
        "fcitx5-lua",
        "libime",
        "fcitx5-chinese-addons",
        // Qiwo: rime is compiled into the app instead of a plugin apk
        "fcitx5-rime"
    )
    // exclude (delete immediately after install) tables that nobody would use
    excludeFiles = listOf("cangjie", "erbi", "qxm", "wanfeng").map {
        "usr/share/fcitx5/inputmethod/$it.conf"
    }
    installPrebuiltAssets = true
    replaceConfigDirectories = mapOf("fcitx5-rime" to listOf("usr/share/rime-data"))
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    ksp(project(":codegen"))
    implementation(project(":lib:fcitx5"))
    implementation(project(":lib:fcitx5-lua"))
    implementation(project(":lib:libime"))
    implementation(project(":lib:fcitx5-chinese-addons"))
    implementation(project(":lib:fcitx5-rime"))
    implementation(project(":lib:common"))
    implementation(libs.kotlinx.coroutines)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.snakeyaml)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.autofill)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.coordinatorlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.lifecycle.livedata)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.common)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.navigation.fragment)
    implementation(libs.androidx.navigation.ui)
    implementation(libs.androidx.paging)
    implementation(libs.androidx.preference)
    implementation(libs.androidx.recyclerview)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    implementation(libs.androidx.startup)
    implementation(libs.androidx.viewpager2)
    implementation(libs.androidx.work)
    implementation(libs.material)
    implementation(libs.arrow.core)
    implementation(libs.arrow.functions)
    implementation(libs.imagecropper)
    implementation(libs.flexbox)
    implementation(libs.dependency)
    implementation(libs.timber)
    implementation(libs.splitties.bitflags)
    implementation(libs.splitties.dimensions)
    implementation(libs.splitties.resources)
    implementation(libs.splitties.views.dsl)
    implementation(libs.splitties.views.dsl.appcompat)
    implementation(libs.splitties.views.dsl.constraintlayout)
    implementation(libs.splitties.views.dsl.coordinatorlayout)
    implementation(libs.splitties.views.dsl.recyclerview)
    implementation(libs.splitties.views.recyclerview)
    implementation(libs.aboutlibraries.core)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.lifecycle.testing)
    androidTestImplementation(libs.junit)
}

configurations {
    all {
        // remove Baseline Profile Installer or whatever it is...
        exclude(group = "androidx.profileinstaller", module = "profileinstaller")
        // remove unwanted splitties libraries...
        exclude(group = "com.louiscad.splitties", module = "splitties-appctx")
        exclude(group = "com.louiscad.splitties", module = "splitties-systemservices")
    }
}

// Package the same pinned assistant UI and Rust core used by desktop hosts.
val assistantSource = rootProject.file("qiwo-companion")
// Allow a local build to supply pinned UI assets without restoring deleted source files.
val assistantUi = providers.environmentVariable("QIWO_ASSISTANT_UI_DIR")
    .map { rootProject.file(it) }.getOrElse(assistantSource.resolve("dist"))
val assistantAssets = objects.directoryProperty().convention(layout.buildDirectory.dir("generated/qiwo-assistant/assets"))
val assistantLibraries = objects.directoryProperty().convention(layout.buildDirectory.dir("generated/qiwo-assistant/jniLibs"))
val buildSharedAssistant by tasks.registering(Exec::class) {
    inputs.property("assistantAbis", project.buildAbiOverride ?: Versions.supportedABIs.joinToString(","))
    inputs.property("assistantCommit", providers.exec {
        commandLine("git", "-C", assistantSource, "rev-parse", "HEAD")
    }.standardOutput.asText.map { it.trim() })
    inputs.dir(assistantUi)
    inputs.dir(assistantSource.resolve("mobile-core/src"))
    inputs.file(assistantSource.resolve("mobile-core/Cargo.toml"))
    inputs.file(assistantSource.resolve("mobile-core/Cargo.lock"))
    inputs.dir(assistantSource.resolve("qiwo-sync-core/qiwo-sync/src"))
    inputs.file(rootProject.file("tools/build-assistant.py"))
    outputs.dir(assistantAssets)
    outputs.dir(assistantLibraries)
    doFirst {
        commandLine("python3", rootProject.file("tools/build-assistant.py"),
            "--source", assistantSource,
            "--ui", assistantUi,
            "--ndk", androidComponents.sdkComponents.ndkDirectory.get().asFile,
            "--assets", assistantAssets.get().asFile,
            "--libraries", assistantLibraries.get().asFile,
            "--abis", (project.buildAbiOverride ?: Versions.supportedABIs.joinToString(",")))
    }
}
androidComponents.onVariants { variant ->
    variant.sources.assets?.addGeneratedSourceDirectory(buildSharedAssistant) { assistantAssets }
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildSharedAssistant) { assistantLibraries }
}
tasks.named("preBuild") { dependsOn(buildSharedAssistant) }

// Fail the release build before delivery if a descriptor and packaged assets disagree.
val checkReleaseApkAssets by tasks.registering(Exec::class) {
    dependsOn("packageRelease")
    doFirst {
        val apks = layout.buildDirectory.dir("outputs/apk/release").get().asFile
            .listFiles { file -> file.extension == "apk" }?.sortedBy { it.name }.orEmpty()
        check(apks.isNotEmpty()) { "No release APKs to validate" }
        commandLine(listOf("python3", rootProject.file("tools/check-apk-assets.py")) + apks)
    }
}
tasks.matching { it.name == "assembleRelease" }.configureEach {
    dependsOn(checkReleaseApkAssets)
}
