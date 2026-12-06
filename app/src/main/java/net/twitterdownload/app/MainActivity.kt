package net.twitterdownload.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import net.twitterdownload.app.download.TaskStore
import org.json.JSONObject

/**
 * 单 Activity + 本地 WebView 前台界面。
 * UI 全在 assets/web 下，原生层只负责解析、下载与事件回推。
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private var pendingSharedText: String? = null

    /** WebView 页面是否已加载完成（决定分享文本能否注入） */
    private var pageReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // 仅用于加载 android_asset 下的本地页面；禁止 file:// 跨域与 content:// 访问
            settings.allowFileAccess = true
            settings.allowContentAccess = false
            settings.setAllowFileAccessFromFileURLs(false)
            settings.setAllowUniversalAccessFromFileURLs(false)
            settings.setSupportZoom(false)
            settings.builtInZoomControls = false
            settings.mediaPlaybackRequiresUserGesture = true
            settings.userAgentString = settings.userAgentString + " TwitterDownload/1.0"

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // 页面就绪后才能安全注入分享文本（冷启动时此前会丢失）
                    pageReady = true
                    flushSharedText()
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url?.toString() ?: return false
                    if (target.startsWith("file://")) return false
                    // 外部链接（如打开推文）交给系统浏览器
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target))) }
                    return true
                }

                /** 图片/视频缩略图改由原生 base64 回传，这里不再拦截虚拟域名。 */


            }

            // assets 随 APK 更新，禁止沿用旧缓存（覆盖安装后界面不刷新的常见原因）
            clearCache(true)

            addJavascriptInterface(WebBridge(this@MainActivity), "Native")
            loadUrl("file:///android_asset/web/index.html")
        }

        setContentView(webView)
        WebBridge.attach(webView)
        handleShareIntent(intent)
        requestRuntimePermissions()

        // 提前在后台读取下载记录，避免首次进入下载页时主线程读盘
        Thread { TaskStore.init(applicationContext) }.start()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
        if (::webView.isInitialized) WebBridge.attach(webView)
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) WebBridge.attach(webView)
    }

    override fun onDestroy() {
        WebBridge.detach()
        if (::webView.isInitialized) {
            runCatching { webView.destroy() }
        }
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && ::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        if (text.isEmpty()) return
        // 分享内容常带描述文字，交给前端按链接规则处理
        pendingSharedText = text
        flushSharedText()
    }

    /** 页面就绪后才注入，避免冷启动时 JS 尚未加载导致文本丢失。 */
    private fun flushSharedText() {
        val text = pendingSharedText ?: return
        if (!pageReady || !::webView.isInitialized) return
        pendingSharedText = null
        val js = "window.__native && window.__native.setInput(${JSONObject.quote(text)});"
        webView.post { runCatching { webView.evaluateJavascript(js, null) } }
    }

    private fun requestRuntimePermissions() {
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wanted += Manifest.permission.POST_NOTIFICATIONS
            wanted += Manifest.permission.READ_MEDIA_IMAGES
            wanted += Manifest.permission.READ_MEDIA_VIDEO
            if (Build.VERSION.SDK_INT >= 34) {
                wanted += "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"
            }
        } else if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            wanted += Manifest.permission.WRITE_EXTERNAL_STORAGE
            wanted += Manifest.permission.READ_EXTERNAL_STORAGE
        } else {
            // Android 10~12：读取 MediaStore 需要该权限
            wanted += Manifest.permission.READ_EXTERNAL_STORAGE
        }
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    companion object {
        private const val REQUEST_PERMISSIONS = 1001
    }
}
