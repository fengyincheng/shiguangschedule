package com.xingheyuzhuan.shiguangschedule.ui.campus

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebChromeClient
import com.xingheyuzhuan.shiguangschedule.ui.schoolselection.web.WebCompatDelegate
import android.webkit.WebResourceRequest
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

private class AndroidCampusClient(private val session: CampusSessionStore) : CampusClient {
    override suspend fun post(path: String, fields: Map<String,String>): String = withContext(Dispatchers.IO) {
        session.restore()
        require(path.startsWith("/") && !path.startsWith("//"))
        var requestUrl = session.base + path
        val visited = mutableSetOf<String>()
        val body = fields.entries.joinToString("&") { URLEncoder.encode(it.key,"UTF-8") + "=" + URLEncoder.encode(it.value,"UTF-8") }
        repeat(5) {
            if (!visited.add(requestUrl)) throw CampusLoginRequired()
            val connection = URL(requestUrl).openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 20000; connection.readTimeout = 30000
                connection.requestMethod = "POST"; connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                connection.setRequestProperty("User-Agent", session.userAgent)
                connection.setRequestProperty("Referer", requestUrl.substringBefore('?'))
                CookieManager.getInstance().getCookie(requestUrl)?.let { cookie -> connection.setRequestProperty("Cookie", cookie) }
                connection.outputStream.use { stream -> stream.write(body.toByteArray(Charsets.UTF_8)) }
                val status = connection.responseCode
                connection.headerFields.entries.filter { entry -> entry.key?.equals("Set-Cookie", true) == true }.flatMap { entry -> entry.value }.forEach { cookie ->
                    CookieManager.getInstance().setCookie(requestUrl, cookie)
                }
                CookieManager.getInstance().flush()
                if (status == 401 || status == 403) throw CampusLoginRequired()
                if (status in listOf(301,302,303,307,308)) {
                    val location = connection.getHeaderField("Location")?.takeIf { value -> value.isNotBlank() }
                        ?: throw CampusLoginRequired()
                    val target = URL(URL(requestUrl), location).toString()
                    // Only replay the query to the same API on a recognized school route.
                    // Authentication pages must be opened interactively in WebView.
                    val next = campusQueryRedirect(target, path)
                    if (next == null) {
                        if (campusLoginRedirect(target)) throw CampusLoginRequired()
                        error("刷新请求被教务入口重定向，请重新打开教务登录页后重试")
                    }
                    requestUrl = next
                } else {
                    check(status == 200) { "教务系统返回 HTTP $status，请稍后重试" }
                    val result = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader -> reader.readText() }
                    responseObject(result)
                    session.observe(requestUrl)
                    session.save()
                    return@withContext result
                }
            } finally { connection.disconnect() }
        }
        throw CampusLoginRequired()
    }
}
@Composable actual fun rememberCampusClient(): CampusClient {
    val context=LocalContext.current.applicationContext
    return remember(context) { AndroidCampusClient(CampusSessionStore(context)) }
}
@SuppressLint("SetJavaScriptEnabled")
@Composable actual fun CampusLogin(onClose: () -> Unit) {
    val context=LocalContext.current.applicationContext
    val session=remember(context){CampusSessionStore(context)}
    var web by remember { mutableStateOf<WebView?>(null) }
    var desktopMode by rememberSaveable { mutableStateOf(false) }
    val currentDesktopMode = rememberUpdatedState(desktopMode)
    var delegate by remember { mutableStateOf<WebCompatDelegate?>(null) }
    var hint by remember { mutableStateOf("完成学校登录后，点击完成") }
    DisposableEffect(Unit) { onDispose { CookieManager.getInstance().flush(); session.save(); web?.destroy() } }
    Dialog(onDismissRequest=onClose, properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement=Arrangement.SpaceBetween) {
                    TextButton(onClick={ web?.loadUrl(GDOU_LOGIN_URL) }) { Text("重新打开") }
                    TextButton(onClick={
                        desktopMode=!desktopMode
                        delegate?.enhanceSettings(desktopMode)
                        web?.let { view ->
                            view.setInitialScale(if(desktopMode) 100 else 0)
                            view.loadUrl(view.url?.takeIf { it.isNotBlank() && it != "about:blank" } ?: GDOU_LOGIN_URL)
                        }
                    }) { Text(if(desktopMode) "切换手机模式" else "切换电脑模式") }
                    TextButton(onClick={ CookieManager.getInstance().flush(); onClose() }) { Text("完成") }
                }
                Text(hint, modifier=Modifier.padding(horizontal=16.dp, vertical=8.dp), style=MaterialTheme.typography.bodySmall)
                AndroidView(modifier=Modifier.weight(1f).fillMaxWidth(), factory={ context ->
                    WebView(context).apply {
                        web=this
                        setInitialScale(if(desktopMode) 100 else 0)
                        settings.javaScriptEnabled=true; settings.domStorageEnabled=true
                        settings.allowFileAccess=false; settings.allowContentAccess=false
                        CookieManager.getInstance().setAcceptCookie(true)
                        val compat=WebCompatDelegate(this).enhanceSettings(desktopMode)
                        delegate=compat
                        webChromeClient=compat.wrapWebChromeClient(WebChromeClient()){}
                        webViewClient=compat.wrapWebViewClient(object: WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                val uri=request.url
                                return uri.scheme !in listOf("http", "https") || !(uri.host == "gdou.edu.cn" || uri.host?.endsWith(".gdou.edu.cn") == true)
                            }
                            override fun onPageFinished(view: WebView, url: String) {
                                session.observe(url,view.settings.userAgentString)
                                if (campusBase(url) != null && "/xtgl/index" in url) hint="已进入教务系统，点击完成后刷新"
                                CookieManager.getInstance().flush()
                            }
                        }, {currentDesktopMode.value})
                        session.restore()
                        loadUrl(GDOU_LOGIN_URL)
                    }
                })
            }
        }
    }
}
