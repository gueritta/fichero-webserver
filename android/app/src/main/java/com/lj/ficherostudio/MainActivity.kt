package com.lj.ficherostudio

import android.annotation.SuppressLint
import java.io.ByteArrayInputStream
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebChromeClient
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import kotlin.concurrent.thread
import androidx.appcompat.app.AppCompatActivity

/**
 * Fichero Studio — coquille WebView.
 *
 * Au démarrage on sonde le serveur Node local (http://127.0.0.1:3000/) : s'il répond, la
 * WebView charge cette URL (origine http → API + Web Bluetooth disponibles). Sinon on
 * affiche les assets embarqués (file:///android_asset/www/index.html) et on réessaie
 * toutes les 2 s jusqu'à ce que le serveur soit prêt.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var advertiser: MdnsAdvertiser? = null
    private var ble: BleBridge? = null

    /**
     * True while the loaded page comes from the bundled assets (file://).
     * Written on the UI thread (onPageStarted/onPageFinished/loadStudioWithFallback) and read
     * from the WebView's background thread in shouldInterceptRequest — a plain @Volatile
     * boolean, because any WebView method (e.g. view.url) throws off the main thread there.
     */
    @Volatile private var isFileOrigin = false

    override fun onDestroy() {
        host = null
        advertiser?.stop()
        ble?.disconnect()
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        host = this

        val serverUrl = intent.getStringExtra(EXTRA_SERVER) ?: ServerConfig.get(this)
        ServerConfig.set(this, serverUrl)

        // Barre d'état solide : la fenêtre est dessinée SOUS elle (pas de edge-to-edge).
        window.setDecorFitsSystemWindows(true)

        val root = androidx.coordinatorlayout.widget.CoordinatorLayout(this)
        root.setBackgroundColor(0xFF111214.toInt())
        root.fitsSystemWindows = true

        webView = WebView(this)
        root.addView(
            webView,
            androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(
                androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams.MATCH_PARENT,
                androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(root)

        // Fond solide de la barre d'état (couleur du studio) + icônes claires
        window.statusBarColor = 0xFF111214.toInt()
        window.navigationBarColor = 0xFF111214.toInt()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            window.insetsController?.setSystemBarsAppearance(
                0,
                android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            )
        }

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowContentAccess = false
            allowFileAccess = true
            allowFileAccessFromFileURLs = true
            allowUniversalAccessFromFileURLs = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            setSupportZoom(true)
            builtInZoomControls = false
            displayZoomControls = false
        }
        WebView.setWebContentsDebuggingEnabled(true)
        webView.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onPermissionRequest(request: android.webkit.PermissionRequest?) {
                // Web Bluetooth / micro / caméra : on accorde la demande de l'utilisateur
                runOnUiThread { request?.grant(request.resources) }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                // Only proxy when running from file:// assets (server not yet reachable).
                // On the http origin the WebView already reaches the Node server natively,
                // and must NOT be intercepted: shouldInterceptRequest cannot forward
                // POST/PUT request bodies, which silently breaks /api/assets/image,
                // /api/assets/font, /api/scene, and /api/preview (empty-body 400/502s).
                //
                // NB: of all WebView methods this callback runs on a background thread
                // (ThreadPoolForeground), so `view.url` is NOT safe here — it calls
                // checkThread() and throws (webview: "All WebView methods must be called
                // on the same thread"). Use the main-thread-maintained field instead.
                if (!isFileOrigin) return null
                val path = request.url.path ?: return null
                if (!path.startsWith("/api/")) return null

                // /api/proxy?url=… — hot-link-blocked vendor images, fetched server-side
                // (the catalogue) and returned as bytes. <img src> loads go through the
                // WebView network stack (not fetch()), so they must be answered here.
                // Runs on this background thread — blocking network I/O is fine.
                if (path == "/api/proxy") {
                    if (!(request.method.equals("GET", true) || request.method.equals("HEAD", true))) {
                        return WebResourceResponse(
                            "application/json", "utf-8", 405, "Method Not Allowed",
                            mapOf("Cache-Control" to "no-store"),
                            ByteArrayInputStream("{\"error\":\"GET only\"}".toByteArray()),
                        )
                    }
                    val target = request.url.getQueryParameter("url") ?: ""
                    val r = LocalStudioApi.proxyFetch(target)
                    val bytes = r[0] as ByteArray
                    val mime = r[1] as String
                    val status = r[2] as Int
                    val err = r[3] as String?
                    val body = if (err != null && bytes.isEmpty()) err.toByteArray() else bytes
                    return WebResourceResponse(
                        mime,
                        if (mime.startsWith("image/") || mime == "application/pdf") null else "utf-8",
                        status,
                        if (status in 200..299) "OK" else "Error",
                        mapOf(
                            "Cache-Control" to "public, max-age=86400",
                            "Access-Control-Allow-Origin" to "*",
                        ),
                        ByteArrayInputStream(body),
                    )
                }

                // Binary asset GETs (images/fonts) are loaded by the WebView network stack
                // (<img src>, FontFace url()), not by our fetch shim — answer them locally.
                if (request.method.equals("GET", true) || request.method.equals("HEAD", true)) {
                    val file = LocalStudioApi.resolveAssetFile(this@MainActivity, path)
                    if (file != null) {
                        return WebResourceResponse(
                            LocalStudioApi.mimeFor(file.name),
                            null,
                            200,
                            "OK",
                            mapOf(
                                "Cache-Control" to "public, max-age=31536000, immutable",
                                "X-Content-Type-Options" to "nosniff",
                                "Access-Control-Allow-Origin" to "*",
                            ),
                            file.inputStream(),
                        )
                    }
                    if (path.startsWith("/api/assets/images/") || path.startsWith("/api/assets/fonts/")) {
                        return WebResourceResponse(
                            "application/json",
                            "utf-8",
                            404,
                            "Not Found",
                            mapOf("Cache-Control" to "no-store"),
                            ByteArrayInputStream("{\"error\":\"Asset not found on disk\"}".toByteArray()),
                        )
                    }
                }
                // Everything else (JSON endpoints, POST/PUT bodies) is answered by the JS
                // shim in assets/www/assets/fichero-local-api.js -> FicheroHost.*; returning
                // null lets the request reach the page untouched.
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                isFileOrigin = url.orEmpty().startsWith("file://")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isFileOrigin = url.orEmpty().startsWith("file://")
                // diagnostic : le JS peut lire window.__ficheroBridge
                view?.evaluateJavascript(
                    "window.__ficheroBridge = !!(window.AndroidBle && window.AndroidBle.write);",
                    null,
                )
                android.util.Log.i("FicheroBle", "page=$url bridge=${ble?.isAvailable()}")
            }
        }

        webView.isVerticalScrollBarEnabled = false
        webView.setBackgroundColor(0xFF111214.toInt())

        // Permissions Bluetooth (Android 12+) : indispensables pour Web Bluetooth.
        Permissions.ensureBluetooth(this)

        // Pont BLE natif : remplace navigator.bluetooth (absent des WebView Android).
        ble = BleBridge(this)
        webView.addJavascriptInterface(ble!!, "AndroidBle")
        // Debug : le JS peut lire window.FicheroHost.bleAvailable()
        ble?.also { b -> Log.i("FicheroBle", "bridge attached, isAvailable=${b.isAvailable()}") }

        // FicheroHost = local stand-in for the Node studio server (/api/...) used when the
        // page runs from the bundled file:// assets. The JSON endpoints are answered by
        // assets/www/assets/fichero-local-api.js (fetch shim) -> these methods; binary
        // asset GETs are served in shouldInterceptRequest.
        AppContextHolder.ctx = applicationContext
        webView.addJavascriptInterface(LocalStudioApi, "FicheroHost")

        // Charge le serveur local du téléphone (Node, port 3000) : origine http →
        // Web Bluetooth disponible. Si le serveur ne répond pas encore, on affiche
        // les assets embarqués et on réessaie.
        loadStudioWithFallback()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })
    }

    /** Ouvre la découverte Bluetooth (utilisée par le pont BleBridge). */
    fun pickBluetoothDevice() {
        val a = (getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter
        if (a == null || !a.isEnabled) {
            webView.evaluateJavascript("window.__ficheroBleNotify && window.__ficheroBleNotify('error','bluetooth-off')", null)
            return
        }
        ble?.pick()
    }

    /** Essaie http://127.0.0.1:3000/ ; sinon assets, puis retente dans 2 s. */
    private fun loadStudioWithFallback() {
        val url = "http://127.0.0.1:$SERVER_PORT/"
        thread(name = "fichero-probe") {
            val ok = runCatching {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 700
                c.readTimeout = 700
                c.requestMethod = "HEAD"
                c.responseCode in 200..399
            }.getOrDefault(false)
            runOnUiThread {
                if (ok) {
                    if (webView.url == null || !webView.url!!.startsWith(url)) {
                        isFileOrigin = false
                        webView.loadUrl(url)
                    }
                    advertiser = MdnsAdvertiser(this)
                    advertiser?.start(SERVICE_NAME, SERVER_PORT)
                } else {
                    if (webView.url == null) {
                        isFileOrigin = true
                        webView.loadUrl("file:///android_asset/www/index.html")
                    }
                    // réessaie tant que le serveur local n'est pas prêt ; dès qu'il répond
                    // on repasse sur http:// (origine qui autorise Web Bluetooth)
                    webView.postDelayed({ loadStudioWithFallback() }, 2000)
                }
            }
        }
    }

    companion object {
        @JvmStatic var host: MainActivity? = null
        fun emitJs(js: String) { host?.webView?.evaluateJavascript(js, null) }
        const val EXTRA_SERVER = "fichero_server"
        const val SERVICE_NAME = "Fichero Studio"
        const val SERVER_PORT = 3000
    }
}
