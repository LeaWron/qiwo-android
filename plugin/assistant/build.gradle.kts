plugins {
    id("org.fcitx.fcitx5.android.app-convention")
    id("org.fcitx.fcitx5.android.plugin-app-convention")
}
val assistantVersion = providers.gradleProperty("assistantVersion").getOrElse("0.1.18-rc1")
// Independent from the input method's version code. RC builds leave space for the final release.
val versionParts = assistantVersion.substringBefore('-').split('.').map { it.toInt() }
require(versionParts.size == 3 && versionParts[0] in 0..99 && versionParts[1] in 0..99 && versionParts[2] in 0..99)
val stage = if (assistantVersion.contains("-rc")) assistantVersion.substringAfter("-rc").toInt().also { require(it in 1..89) } else 90
val assistantBaseCode = versionParts[0]*1000000 + versionParts[1]*10000 + versionParts[2]*100 + stage
android {
    namespace = "com.qiwo.inputmethod.plugin.assistant"
    ndkVersion = Versions.defaultNDK
    defaultConfig {
        applicationId = "com.qiwo.inputmethod.plugin.assistant"
        versionName = assistantVersion
        versionCode = assistantBaseCode * 10 + 2
    }
    buildTypes { release { proguardFile("proguard-rules.pro") } }
    packaging.jniLibs.useLegacyPackaging = true
    packaging.jniLibs.keepDebugSymbols += "**/libqiwo_assistant_core.so"
    splits.abi {
        isEnable = true; isUniversalApk = false; reset()
        (project.buildAbiOverride?.split(",") ?: Versions.supportedABIs).forEach { include(it) }
    }
}
androidComponents.onVariants { variant ->
    variant.outputs.forEach { output ->
        val abi = output.filters.find { it.filterType == com.android.build.api.variant.FilterConfiguration.FilterType.ABI }?.identifier
        val id = when (abi) { "armeabi-v7a" -> 1; "arm64-v8a" -> 2; "x86" -> 3; "x86_64" -> 4; else -> 0 }
        output.versionCode.set(assistantBaseCode * 10 + id)
    }
}
// Package the same pinned assistant UI and Rust core used by desktop hosts.
val assistantSource = rootProject.file("qiwo-companion")
val assistantAssets = objects.directoryProperty().convention(layout.buildDirectory.dir("generated/qiwo-assistant/assets"))
val assistantLibraries = objects.directoryProperty().convention(layout.buildDirectory.dir("generated/qiwo-assistant/jniLibs"))
val buildSharedAssistant by tasks.registering(Exec::class) {
    inputs.property("assistantAbis", project.buildAbiOverride ?: Versions.supportedABIs.joinToString(","))
    inputs.property("assistantCommit", providers.exec {
        commandLine("git", "-C", assistantSource, "rev-parse", "HEAD")
    }.standardOutput.asText.map { it.trim() })
    inputs.dir(assistantSource.resolve("dist"))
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
