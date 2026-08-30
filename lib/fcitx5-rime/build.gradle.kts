/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
// Qiwo: build the rime addon as a library compiled into the main app,
// instead of a separate plugin apk. Native sources are reused from
// plugin/rime/src/main/cpp to keep submodule layout identical to upstream.
plugins {
    id("org.fcitx.fcitx5.android.lib-convention")
    id("org.fcitx.fcitx5.android.native-lib-convention")
}

android {
    namespace = "org.fcitx.fcitx5.android.lib.fcitx5_rime"

    defaultConfig {
        @Suppress("UnstableApiUsage")
        externalNativeBuild {
            cmake {
                targets(
                    "rime"
                )
            }
        }
    }

    prefab {
        create("rime") {
            libraryName = "librime"
            // no headers
        }
    }
}

dependencies {
    implementation(project(":lib:fcitx5"))
}
