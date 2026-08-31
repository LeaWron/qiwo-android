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
