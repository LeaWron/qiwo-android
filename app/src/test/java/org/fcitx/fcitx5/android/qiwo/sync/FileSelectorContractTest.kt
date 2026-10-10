/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert
import org.junit.Test

/**
 * 跨端同步范围契约。
 *
 * 用例文件是 qiwo-sync-core 的 `qiwo-sync/tests/fixtures/file_selector_cases.jsonl`
 * 的**逐字节副本**，Rust 侧由 `tests/file_selector_contract.rs` 跑同一份。
 *
 * 在此之前两边的同步范围靠 FileSelector.kt 顶部一句「与 qiwo-sync-core 严格一致」
 * 的注释维系，没有任何东西检查它——改了一边不改另一边，就会变成一端上传的文件
 * 另一端拒收。
 */
class FileSelectorContractTest {

    private val fixture = "/qiwo/sync/file_selector_cases.jsonl"

    /**
     * 用例文件按 LF 归一化后的 SHA-256。
     *
     * qiwo-sync-core 的 `tests/file_selector_contract.rs` 断言同一个常量。
     * 只改一边，另一个仓库下次构建就会红——这正是目的：两份副本必须一起动。
     */
    private val casesSha256 =
        "52249476ba41ed6bf2663ab8c6171d757ec66f2885786edc71642be7b50d74f3"

    @Test
    fun sharedContractFileIsUnchangedOnBothSides() {
        val bytes = javaClass.getResourceAsStream(fixture)?.readBytes()
            ?: Assert.fail("缺少契约用例文件 $fixture").let { return }
        val normalized = String(bytes, Charsets.UTF_8).replace("\r\n", "\n")
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        Assert.assertEquals(
            "契约用例文件已变更。请把 qiwo-sync-core 的 " +
                "qiwo-sync/tests/fixtures/file_selector_cases.jsonl 同步过来，" +
                "并在两个仓库里同时更新 casesSha256。",
            casesSha256,
            digest
        )
    }

    private val deviceIdFixture = "/qiwo/sync/device_id_cases.jsonl"

    /** 见 [casesSha256]；qiwo-sync-core 的 DEVICE_ID_CASES_SHA256 断言同一个值。 */
    private val deviceIdCasesSha256 =
        "5471a6d4bb96916d62d21cabb644ff965a61afa883e82bd0621d50b13b15e562"

    private fun readFixture(name: String): String =
        javaClass.getResourceAsStream(name)?.bufferedReader()?.readText()
            ?: throw AssertionError("缺少契约用例文件 $name")

    private fun sha256Lf(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.replace("\r\n", "\n").toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * 设备标识会成为 sync/<id>/ 目录名、WebDAV 路径的一段，以及
     * installation.yaml 里 installation_id 的值。两端算法必须完全一致，
     * 否则同一个设备名在桌面和 Android 上会分裂成两个快照目录。
     */
    @Test
    fun safeDeviceIdMatchesTheSharedContract() {
        val failures = mutableListOf<String>()
        var checked = 0

        readFixture(deviceIdFixture).lineSequence().forEachIndexed { index, line ->
            if (line.isBlank()) return@forEachIndexed
            val case = Json.parseToJsonElement(line).jsonObject
            val input = case.getValue("input").jsonPrimitive.content
            val expected = case.getValue("expected").jsonPrimitive.content
            val why = case["why"]?.jsonPrimitive?.content.orEmpty()

            checked++
            val actual = QiwoSync.safeDeviceId(input)
            if (actual != expected) {
                failures += "第 ${index + 1} 行: \"$input\" -> \"$actual\"，应为 \"$expected\"（$why）"
            }
        }

        Assert.assertTrue("契约用例文件为空", checked > 0)
        Assert.assertTrue(
            "$checked 条设备标识用例中有 ${failures.size} 条不符：\n" + failures.joinToString("\n"),
            failures.isEmpty()
        )
    }

    @Test
    fun deviceIdContractFileIsUnchangedOnBothSides() {
        Assert.assertEquals(
            "设备标识契约用例已变更。请把 qiwo-sync-core 的 " +
                "qiwo-sync/tests/fixtures/device_id_cases.jsonl 同步过来，" +
                "并在两个仓库里同时更新 deviceIdCasesSha256。",
            deviceIdCasesSha256,
            sha256Lf(readFixture(deviceIdFixture))
        )
    }

    @Test
    fun fileSelectorMatchesTheSharedContract() {
        val raw = javaClass.getResourceAsStream(fixture)
            ?.bufferedReader()?.readText()
            ?: Assert.fail("缺少契约用例文件 $fixture").let { return }

        val failures = mutableListOf<String>()
        var checked = 0

        raw.lineSequence().forEachIndexed { index, line ->
            if (line.isBlank()) return@forEachIndexed

            val case = Json.parseToJsonElement(line).jsonObject
            val path = case.getValue("path").jsonPrimitive.content
            val expected = case.getValue("sync").jsonPrimitive.content.toBoolean()
            val why = case["why"]?.jsonPrimitive?.content.orEmpty()

            checked++
            val actual = FileSelector.shouldSync(path)
            if (actual != expected) {
                failures += "第 ${index + 1} 行: \"$path\" -> $actual，应为 $expected（$why）"
            }
        }

        Assert.assertTrue("契约用例文件为空", checked > 0)
        Assert.assertTrue(
            "$checked 条契约用例中有 ${failures.size} 条不符：\n" + failures.joinToString("\n"),
            failures.isEmpty()
        )
    }
}
