/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.qiwo.inputmethod.plugin.assistant;
import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.content.ComponentName;
import android.app.AlertDialog;
public final class AssistantActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        String host = BuildConfig.MAIN_APPLICATION_ID;
        try {
            if (getPackageManager().checkSignatures(getPackageName(), host) != android.content.pm.PackageManager.SIGNATURE_MATCH)
                throw new IllegalStateException("请先安装与助手同签名的齐我输入法");
            if (getPackageManager().getApplicationInfo(host, android.content.pm.PackageManager.GET_META_DATA).metaData.getInt("com.qiwo.assistant.HOST_API", 0) != 1)
                throw new IllegalStateException("输入法版本不支持助手插件");
            startActivity(new Intent(host + ".assistant.OPEN").setComponent(
                new ComponentName(host, "org.fcitx.fcitx5.android.ui.main.MainActivity")));
            finish();
        } catch (Exception error) {
            new AlertDialog.Builder(this).setTitle("齐我助手")
                .setMessage("请先安装支持助手插件的齐我输入法（0.2.11 或更新版本）。")
                .setPositiveButton("关闭", (dialog, which) -> finish()).show();
        }
    }
}
