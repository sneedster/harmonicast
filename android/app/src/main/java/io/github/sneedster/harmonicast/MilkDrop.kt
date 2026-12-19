package io.github.sneedster.harmonicast

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Only bundled code runs in the TV renderer. Neither media URLs nor a
 * Javascript interface are exposed. The room page uses the same scripts. */
internal fun milkDropScripts(context: Context): String =
    listOf("engine", "presets", "player").joinToString("\n;\n") { name ->
        context.assets.open("milkdrop/$name.js").bufferedReader().use { it.readText() }
    }

@SuppressLint("SetJavaScriptEnabled")
private fun tvRenderer(context: Context, ready: (Boolean) -> Unit): WebView = WebView(context).apply {
    isFocusable = false
    isFocusableInTouchMode = false
    isClickable = false
    importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
    settings.apply {
        allowFileAccess = false
        allowContentAccess = false
        blockNetworkLoads = true
        javaScriptEnabled = true
        javaScriptCanOpenWindowsAutomatically = false
    }
    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
        override fun onPageFinished(view: WebView, url: String) {
            view.evaluateJavascript("!!window.milk", { ready(it == "true") })
        }
        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            ready(false)
            return true
        }
    }
}

@Composable
internal fun MilkDropLayer(playing: Boolean, advance: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var foreground by remember { mutableStateOf(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var failed by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    val view = remember(context) { runCatching { tvRenderer(context) { ok -> ready = ok; failed = !ok } }.getOrNull() }
    if (view == null || failed) {
        DemoVisualizer(DemoScene.STARFIELD, false, playing, modifier)
        return
    }
    DisposableEffect(view, owner) {
        val observer = LifecycleEventObserver { _, _ ->
            foreground = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (foreground) view.onResume() else view.onPause()
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            view.stopLoading()
            view.destroy()
        }
    }
    AndroidView(factory = { view }, modifier = modifier)
    LaunchedEffect(view) {
        val js = withContext(Dispatchers.IO) { runCatching { milkDropScripts(context) }.getOrNull() }
        if (js == null || js.contains("</script", ignoreCase = true)) {
            failed = true
            return@LaunchedEffect
        }
        val html = """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:">
            <body style="background:black;margin:0;overflow:hidden"><canvas style="width:100vw;height:100vh"></canvas>
            <script>$js
            window.milk=HarmonicastMilk.create(document.querySelector('canvas'),function(){},function(){window.milk=null});
            </script>"""
        view.loadDataWithBaseURL("https://visualizer.invalid/", html, "text/html", "utf-8", null)
    }
    val running = ready && playing && foreground
    DisposableEffect(running) {
        DemoAudio.captureWave = running
        onDispose { DemoAudio.captureWave = false }
    }
    LaunchedEffect(ready, advance) {
        if (ready && advance != 0) view.evaluateJavascript("if(window.milk)milk.next()", null)
    }
    LaunchedEffect(ready, running) {
        if (!ready) return@LaunchedEffect
        view.evaluateJavascript("if(window.milk)milk.play($running)", null)
        var sent: ByteArray? = null
        var busy = false
        while (running && isActive) {
            val wave = DemoAudio.wave
            if (!busy && wave !== sent) {
                sent = wave
                val data = android.util.Base64.encodeToString(wave, android.util.Base64.NO_WRAP)
                busy = true
                view.evaluateJavascript("window.milk ? (milk.pcm('$data'),true) : false") {
                    busy = false
                    if (it == "false") failed = true
                }
            }
            delay(42)
        }
    }
}
