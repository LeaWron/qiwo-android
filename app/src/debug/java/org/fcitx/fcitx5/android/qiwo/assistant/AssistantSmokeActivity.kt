/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.assistant
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
class AssistantSmokeActivity: AppCompatActivity() {
    lateinit var assistant: AssistantFragment
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val container=FrameLayout(this).apply { id=View.generateViewId() }
        setContentView(container)
        if (intent.getBooleanExtra("nativeOnly",false)) return
        assistant=AssistantFragment()
        supportFragmentManager.beginTransaction().add(container.id,assistant).commitNow()
    }
    fun webView(): WebView? = assistant.mountedWebView
}
