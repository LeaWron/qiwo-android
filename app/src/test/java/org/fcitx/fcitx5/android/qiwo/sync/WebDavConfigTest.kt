/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Qiwo
 */
package org.fcitx.fcitx5.android.qiwo.sync

import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 凭据必须落在应用内部存储，且旧位置那份要被真正删掉。
 *
 * rime 用户目录是 `getExternalFilesDir()`，即 /sdcard/Android/data/<pkg>/…。
 * minSdk 是 23，Android 10 以下没有分区存储，任何拿到 READ_EXTERNAL_STORAGE
 * 的应用都能读那里的文件——而 webdav.ini 里是明文密码。只把新写入改到内部
 * 存储是不够的：已经升级上来的用户，旧的那份会一直留在外部存储上。
 */
class WebDavConfigTest {

    private lateinit var internalDir: File
    private lateinit var externalDir: File

    @Before
    fun setUp() {
        internalDir = Files.createTempDirectory("qiwo-internal").toFile()
        externalDir = Files.createTempDirectory("qiwo-external").toFile()
    }

    @After
    fun tearDown() {
        internalDir.deleteRecursively()
        externalDir.deleteRecursively()
    }

    private fun iniIn(dir: File) = File(dir, SyncConstants.WEBDAV_INI)

    private fun sample() = WebDavConfig(
        serverUrl = "https://dav.example.com",
        remotePath = "qiwo",
        username = "alice",
        password = "s3cr3t",
        deviceId = "android-pixel",
        autoSync = true
    )

    @Test
    fun savesIntoTheGivenDirectoryAndReadsBack() {
        sample().save(internalDir)
        Assert.assertTrue("配置必须写进传入的目录", iniIn(internalDir).isFile)
        Assert.assertEquals(sample(), WebDavConfig.load(internalDir))
    }

    @Test
    fun missingConfigYieldsDefaults() {
        Assert.assertEquals(WebDavConfig(), WebDavConfig.load(internalDir))
    }

    @Test
    fun customAutoSyncIntervalSurvivesReload() {
        val config = sample().copy(autoSyncMinutes = 45)
        config.save(internalDir)
        Assert.assertEquals(config, WebDavConfig.load(internalDir))
    }

    @Test
    fun oldAndInvalidIntervalsKeepTheSixHourDefault() {
        sample().save(internalDir)
        val file = iniIn(internalDir)
        val legacy = file.readText().lineSequence()
            .filterNot { it.startsWith("auto_sync_minutes=") }.joinToString("\n")
        for (value in listOf(null, "", "invalid", "0", "14", "-15", "999999999999")) {
            file.writeText(legacy + (value?.let { "\nauto_sync_minutes=$it\n" } ?: ""))
            val loaded = WebDavConfig.load(internalDir)
            Assert.assertTrue(loaded.autoSync)
            Assert.assertEquals(360, loaded.autoSyncMinutes)
        }
        file.writeText("$legacy\nauto_sync_minutes=15\n")
        Assert.assertEquals(15, WebDavConfig.load(internalDir).autoSyncMinutes)
    }

    /** 关键性质：迁移必须把外部存储上那份**删掉**，不是只停止写入。 */
    @Test
    fun migratesFromTheLegacyExternalLocationAndRemovesIt() {
        sample().save(externalDir)
        Assert.assertTrue(iniIn(externalDir).isFile)

        val loaded = WebDavConfig.load(internalDir, legacyDir = externalDir)

        Assert.assertEquals("迁移后内容不能丢", sample(), loaded)
        Assert.assertTrue("必须写到内部存储", iniIn(internalDir).isFile)
        Assert.assertFalse(
            "外部存储上的明文密码必须被删除",
            iniIn(externalDir).exists()
        )
    }

    @Test
    fun internalConfigWinsAndLegacyIsNotConsulted() {
        sample().save(internalDir)
        WebDavConfig(serverUrl = "https://stale.example.com").save(externalDir)

        val loaded = WebDavConfig.load(internalDir, legacyDir = externalDir)

        Assert.assertEquals("https://dav.example.com", loaded.serverUrl)
        // 内部已有配置时不动旧文件——这条路径不该有副作用
        Assert.assertTrue(iniIn(externalDir).isFile)
    }

    @Test
    fun missingLegacyIsNotAnError() {
        Assert.assertEquals(
            WebDavConfig(),
            WebDavConfig.load(internalDir, legacyDir = externalDir)
        )
    }

    /**
     * 上面几条验的是 WebDavConfig 会把配置写进「传进来的目录」，但传进来的到底
     * 是不是内部存储由 QiwoSync 决定——而它取 appContext，JVM 单测里拿不到，
     * 所以那处改回 getExternalFilesDir() 不会有任何测试变红。
     *
     * 只能断言源码。qiwo-win / qiwo-mac / qiwo-ibus 对同类无法运行时观察的性质
     * 用的也是这个办法。
     */
    @Test
    fun credentialsAreConfiguredToLiveInInternalStorage() {
        val source = File(
            "src/main/java/org/fcitx/fcitx5/android/qiwo/sync/QiwoSync.kt"
        )
        Assert.assertTrue(
            "找不到 QiwoSync.kt（工作目录是 ${File(".").absolutePath}）",
            source.isFile
        )
        val text = source.readText()
        Assert.assertTrue(
            "configDir 必须是内部存储 appContext.filesDir",
            Regex("""val configDir:\s*File\s*\n\s*get\(\) = appContext\.filesDir""")
                .containsMatchIn(text)
        )
        Assert.assertTrue(
            "loadConfig 必须传 legacyDir 以迁移外部存储上的旧凭据",
            text.contains("legacyDir = rimeUserDir")
        )
        Assert.assertFalse(
            "凭据不得再写回 rime 用户目录（那在外部存储）",
            text.contains("config.save(rimeUserDir)")
        )
    }
}
