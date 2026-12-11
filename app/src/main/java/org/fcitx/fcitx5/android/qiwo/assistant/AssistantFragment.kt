/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.fcitx.fcitx5.android.qiwo.assistant

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream

/** Only packaged first-party HTML can access the assistant command bridge. */
class AssistantFragment : Fragment() {
    private var web: WebView? = null
    internal val mountedWebView: WebView? get() = web?.takeIf { it.parent === view }
    private var componentIdentity = ""
    private var componentAssets: android.content.res.AssetManager? = null
    private val origin = "https://qiwo-assistant.invalid"
    private fun blocked() = WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return android.widget.FrameLayout(inflater.context)
    }

    private fun showComponent(component: AssistantPlugin.Component) {
        val container = view as? android.widget.FrameLayout ?: return
        val commands = AssistantCommands(requireActivity(), viewLifecycleOwner.lifecycleScope)
        componentIdentity=component.identity
        componentAssets=component.assets
        val view=WebView(requireContext())
        web=view
        view.settings.apply {
            javaScriptEnabled=true
            allowFileAccess=false;allowContentAccess=false
            javaScriptCanOpenWindowsAutomatically=false
            mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
            domStorageEnabled=false
            setSupportMultipleWindows(false)
        }
        view.webChromeClient=WebChromeClient()
        view.webViewClient=object: WebViewClient() {
            override fun shouldInterceptRequest(webView: WebView, request: WebResourceRequest): WebResourceResponse {
                val url=request.url
                if(url.scheme!="https" || url.host!="qiwo-assistant.invalid" || request.method!="GET") return blocked()
                val name=when(url.path) { "/"->"index.html";"/mobile-host.js"->"mobile-host.js";else->return blocked() }
                val mime=if(name.endsWith(".js")) "text/javascript" else "text/html"
                val bytes=componentAssets!!.open("assistant/$name").use { it.readBytes() }
                return WebResourceResponse(mime,"UTF-8",200,"OK",mapOf("Content-Security-Policy" to
                    "default-src 'none'; script-src 'self' 'unsafe-inline'; style-src 'unsafe-inline'; frame-src 'none'; object-src 'none'"),ByteArrayInputStream(bytes))
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // A renderer failure must not terminate the input method or an ongoing native write.
                if (web===view) web=null
                view.removeJavascriptInterface("QiwoAndroid")
                val parent=view.parent as? ViewGroup
                parent?.removeView(view)
                view.destroy()
                parent?.addView(android.widget.TextView(context ?: return true).apply {
                    text="助手页面进程已退出，请返回后重新打开助手。同步和待处理记录保留。"
                    setPadding(32,32,32,32)
                })
                return true
            }
            override fun shouldOverrideUrlLoading(webView: WebView, request: WebResourceRequest): Boolean {
                // Navigate through the native release-page command; no remote page ever obtains this bridge.
                if(request.url.toString()=="$origin/") return false
                return true
            }
        }
        view.addJavascriptInterface(object {
            @JavascriptInterface fun postMessage(message: String) {
                if(message.length>1024*1024) return
                val request=runCatching { JSONObject(message) }.getOrNull() ?: return
                val id=request.optString("id")
                if(!id.matches(Regex("[0-9]{1,20}"))) return
                lifecycleScope.launch {
                    val response=JSONObject().put("id",id)
                    try {
                        val result=withContext(Dispatchers.IO) {
                            commands.invoke(request.getString("command"),request.optJSONObject("args") ?: JSONObject())
                        }
                        response.put("ok",true).put("value",result ?: JSONObject.NULL)
                    } catch (error: Throwable) {
                        response.put("ok",false).put("error",error.message ?: "助手操作失败")
                    }
                    val current=web
                    if(current===view) current.evaluateJavascript("window.__QIWO_ASSISTANT__.complete(${response});",null)
                }
            }
        },"QiwoAndroid")
        view.loadUrl("$origin/")
        container.removeAllViews()
        container.addView(view)
    }
    override fun onResume() {
        super.onResume()
        // The OS installer leaves the host APK intact. Re-entering the page selects the newly installed signed plugin.
        val host = requireContext().applicationContext
        val container = requireView() as android.widget.FrameLayout
        viewLifecycleOwner.lifecycleScope.launch {
            val component = withContext(Dispatchers.IO) { runCatching { AssistantPlugin.resolve(host) } }
                .getOrElse {
                    if (web == null) {
                        container.removeAllViews()
                        container.addView(android.widget.TextView(host).apply { text = it.message ?: "助手插件无法加载" })
                    }
                    return@launch
                }
            if (web == null) showComponent(component)
            else if (component.identity != componentIdentity && !org.fcitx.fcitx5.android.qiwo.sync.QiwoSync.isBusy() && !AssistantTasks.isRunning()) {
                componentIdentity = component.identity
                componentAssets = component.assets
                web?.reload()
            }
        }
    }
    override fun onDestroyView() {
        web?.apply { removeJavascriptInterface("QiwoAndroid");stopLoading();destroy() }
        web=null
        super.onDestroyView()
    }
}
