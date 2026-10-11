/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.assistant

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.LifecycleCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.qiwo.sync.*
import org.fcitx.fcitx5.android.qiwo.update.UpdateChecker
import org.json.JSONObject

/** Platform capabilities for the shared assistant command contract. */
class AssistantCommands(private val activity: Activity, private val lifecycle: LifecycleCoroutineScope) {
    private var update: UpdateChecker.Result.NewVersion? = null
    private val metadata by lazy { JSONObject(activity.assets.open("assistant/source.json").bufferedReader().use { it.readText() }) }
    private fun config(value: JSONObject): WebDavConfig {
        val minutes = value.optInt("autoSyncMinutes", 0)
        require(minutes == 0 || minutes >= WebDavConfig.MIN_AUTO_SYNC_MINUTES) { "定时同步间隔至少 15 分钟，0 表示关闭" }
        return WebDavConfig(serverUrl=value.getString("serverUrl").trim(), remotePath=value.getString("remotePath").trim(),
            username=value.getString("username").trim(), password=value.getString("password"), deviceId=QiwoSync.safeDeviceId(value.getString("deviceId")),
            autoSync=minutes>0, autoSyncMinutes=if(minutes>0) minutes else WebDavConfig.DEFAULT_AUTO_SYNC_MINUTES)
    }
    private fun configJson(value: WebDavConfig) = JSONObject().put("serverUrl", value.serverUrl).put("remotePath", value.remotePath)
        .put("username", value.username).put("password", value.password).put("deviceId", value.deviceId)
        .put("autoSyncMinutes", if(value.autoSync) value.autoSyncMinutes else 0)

    suspend fun invoke(command: String, args: JSONObject): Any? = when(command) {
        "startup_action" -> JSONObject.NULL
        "frontend_info" -> {
            val info=SharedCore.invoke("core_info") as JSONObject
            check(info.getInt("api")==1 && info.getString("version")==metadata.getString("version") &&
                info.getString("sourceCommit")==metadata.getString("sourceCommit")) { "助手组件版本不一致，请重新安装完整输入法" }
            JSONObject().put("frontend", "qiwo-android").put("imeVersion", BuildConfig.VERSION_NAME)
                .put("companionVersion", metadata.getString("version")).put("userDir", QiwoSync.rimeUserDir.absolutePath)
                .put("cleanupSupported", true).put("syncApplySupported", true).put("systemInstall", true)
        }
        "load_config" -> configJson(QiwoSync.loadConfig())
        "save_config" -> { QiwoSync.saveConfigSafely(config(args.getJSONObject("config"))); JSONObject.NULL }
        "probe" -> {
            val result=QiwoSync.probe(config(args.getJSONObject("config")))
            JSONObject().put("ok", result.first).put("text", result.second)
        }
        "sync_pending_state" -> (SharedCore.invoke(command) as JSONObject).apply {
            put("nativeTask", AssistantTasks.snapshot() ?: JSONObject.NULL)
        }
        "run_sync" -> {
            val mode=when(args.getString("mode")) { "sync"->SyncMode.Sync;"push"->SyncMode.Push;"pull"->SyncMode.Pull;else->error("未知同步模式") }
            val current=config(args.getJSONObject("config"))
            check(configJson(current).toString() == configJson(QiwoSync.loadConfig()).toString()) { "同步配置已变化，请重新保存后操作" }
            AssistantTasks.start("sync") {
                val result=QiwoSync.run(mode, withUserDict=mode==SyncMode.Sync)
                check(!result.hasErrors) { result.errors.joinToString("；") }
                "文件同步完成。"+result.messages.joinToString("；")
            }
        }
        "merge_pending_sync" -> AssistantTasks.start("merge") {
            AssistantTasks.phase("waiting-merge");QiwoSync.mergePending()
        }
        "redeploy" -> AssistantTasks.start("deploy") {
            AssistantTasks.phase("waiting-deploy");QiwoSync.deployPending(force=args.optBoolean("force", false))
        }
        "cancel_native_sync" -> AssistantTasks.cancel(args.getString("id"))
        "inspect_sync_content", "preview_sync_cleanup" -> QiwoSync.withExclusiveTask { SharedCore.invoke(command, args) }
        "execute_sync_cleanup" -> {
            check(args.optBoolean("otherSyncPaused")) { "请先暂停其他设备同步" }
            QiwoSync.withMaintenanceLease {
                withContext(kotlinx.coroutines.NonCancellable) {
                    AssistantTasks.track("cleanup", { (it as JSONObject).optBoolean("complete") }) {
                        AssistantTasks.phase("management");SharedCore.invoke(command, args)
                    }
                }
            }
        }
        "cancel_sync_cleanup" -> SharedCore.invoke(command,args)
        "apply_android_settings" -> QiwoSync.withExclusiveTask {
            val configuration=QiwoSync.loadConfig()
            val client=WebDavClient(configuration.remoteUrl ?: error("请配置 WebDAV"), configuration.username, configuration.password)
            QiwoSync.awaitInputIdle()
            org.fcitx.fcitx5.android.daemon.FcitxDaemon.stopFcitx()
            try {
                if (!PlatformSync.downloadAndApply(client)) {
                    org.fcitx.fcitx5.android.daemon.FcitxDaemon.startFcitx()
                    JSONObject().put("ok", false).put("text", "没有可应用的 Android 设置")
                } else {
                    withContext(Dispatchers.Main) {
                        org.fcitx.fcitx5.android.utils.AppUtil.showRestartNotification(activity)
                    }
                    kotlinx.coroutines.delay(400)
                    org.fcitx.fcitx5.android.utils.AppUtil.exit()
                    JSONObject().put("ok", true).put("text", "Android 设置已应用，请重新打开输入法")
                }
            } catch(error: Throwable) {
                org.fcitx.fcitx5.android.daemon.FcitxDaemon.startFcitx();throw error
            }
        }
        "check_update" -> {
            when(val result=UpdateChecker.check(BuildConfig.VERSION_NAME)) {
                is UpdateChecker.Result.NewVersion -> {
                    update=result
                    JSONObject().put("ok",true).put("text", "齐我助手随 Android 应用更新。发现输入法 ${result.version}")
                        .put("url", result.url).put("canInstall", result.apkUrl != null && result.apkSha256 != null).put("imeVersion",result.version)
                }
                is UpdateChecker.Result.UpToDate -> JSONObject().put("ok",true).put("text", "助手 ${metadata.getString("version")}；Android 输入法已是最新（${result.current}）")
                is UpdateChecker.Result.Failed -> JSONObject().put("ok",false).put("text", result.message)
            }
        }
        "install_ime_update" -> {
            val latest=update ?: error("请先检查更新")
            check(latest.version==args.getString("version")) { "更新版本已变化，请重新检查" }
            withContext(Dispatchers.Main) { UpdateChecker.installFromAssistant(activity,lifecycle,latest) }
            JSONObject().put("ok",true).put("text", "Android 更新下载已开始，请按系统提示确认安装")
        }
        "open_url" -> {
            val uri=Uri.parse(args.getString("url"))
            check(uri.scheme=="https" && uri.host=="github.com" && uri.path?.startsWith("/LeaWron/qiwo-releases/")==true) { "只允许打开官方发布页" }
            withContext(Dispatchers.Main) { activity.startActivity(Intent(Intent.ACTION_VIEW,uri)) }
            JSONObject.NULL
        }
        else -> error("Android 助手不支持该操作")
    }
}
