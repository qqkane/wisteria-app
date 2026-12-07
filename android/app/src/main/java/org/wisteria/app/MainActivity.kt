package org.wisteria.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.max
import org.json.JSONObject

/**
 * Hosts the shared frontend (the desktop «Наша Сеть» UI) from assets and
 * exposes the Kotlin bridge to it as window.WisteriaAndroid. The
 * android-shim.js loaded by the page wires that object into the
 * window.go/window.runtime shapes the frontend already speaks.
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_VPN = 41
        private const val REQ_NOTIF = 42
        private const val REQ_EXPORT = 43
        private const val REQ_IMPORT = 44
        private const val TAG = "WisteriaUI"

        /** Set by the QS tile when it cannot start the tunnel itself (VPN
         *  consent pending / no active profile): the activity connects on
         *  launch instead. */
        const val EXTRA_AUTO_CONNECT = "org.wisteria.app.AUTO_CONNECT"

        /** Launcher-shortcut actions. */
        const val ACTION_SHORTCUT_TOGGLE = "org.wisteria.app.SHORTCUT_TOGGLE"
        const val ACTION_SHORTCUT_CONNECT = "org.wisteria.app.SHORTCUT_CONNECT"
    }

    private lateinit var web: WebView
    private lateinit var bridge: WisteriaBridge

    private var rootView: android.widget.FrameLayout? = null
    private var emitter: ((String, String) -> Unit)? = null

    @Volatile
    private var navInsetPx: Int = -1

    @Volatile
    private var pageReady = false

    private fun pushSafeInsetJs() {
        val px = navInsetPx
        if (px < 0 || !pageReady || isFinishing || isDestroyed) return
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                web.evaluateJavascript(
                    "document.documentElement.style.setProperty('--sat-bottom','${px}px')", null
                )
            }
        }
    }

    fun applyThemeFromSettings() {
        val themeId = try {
            AndroidStore(this).settings().optString("theme", "lilac")
        } catch (_: Throwable) {
            "lilac"
        }
        val light = themeId == "arctic"
        val bg = when (themeId) {
            "arctic" -> "#e8f0f8"
            "neon-dark" -> "#0d0d12"
            "warm-sand" -> "#1a1610"
            "sunset" -> "#1a0a14"
            "matrix" -> "#000000"
            "mono" -> "#0e0e0e"
            else -> "#14101f"
        }
        try {
            val color = Color.parseColor(bg)
            window.statusBarColor = color
            window.navigationBarColor = color
            rootView?.setBackgroundColor(color)
            web.setBackgroundColor(color)
        } catch (_: Throwable) {
        }
        try {
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
        } catch (_: Throwable) {
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EngineHub.init(applicationContext)
        RuRoutes.warmUp(applicationContext)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#14101f"))
        web.overScrollMode = android.view.View.OVER_SCROLL_NEVER
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                pageReady = true
                pushSafeInsetJs()
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                if (scheme == "file") return false
                if (scheme != "http" && scheme != "https") return true
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (_: Exception) {
                }
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                Log.d(TAG, "${m.message()} @${m.lineNumber()}")
                return true
            }
        }
        bridge = WisteriaBridge(this)
        WisteriaBridgeHolder.instance = bridge
        web.addJavascriptInterface(bridge, "WisteriaAndroid")
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = android.widget.FrameLayout(this)
        rootView = root
        root.setBackgroundColor(Color.parseColor("#14101f"))
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        root.addView(
            web,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        val density = resources.displayMetrics.density
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            root.setPadding(bars.left, bars.top, bars.right, max(0, ime.bottom - bars.bottom))
            navInsetPx = (bars.bottom / density).toInt()
            pushSafeInsetJs()
            WindowInsetsCompat.Builder(insets)
                .setInsets(WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, 0))
                .build()
        }
        setContentView(root)

        emitter = { event, payload ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    web.evaluateJavascript(
                        "window.__wisteriaEmit && window.__wisteriaEmit(${JSONObject.quote(event)}, $payload)", null
                    )
                }
            }
        }
        EngineHub.emitters += emitter!!

        web.loadUrl("file:///android_asset/ui/index.html")
        applyThemeFromSettings()
        handleAutoConnect(intent)
        handleIntentExtras(intent)
        refreshShortcuts()

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    fun requestVpnConsent(profileId: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val intent = VpnService.prepare(this) ?: run {
                bridge.onVpnConsentGranted(profileId)
                return@runOnUiThread
            }
            startActivityForResult(intent, REQ_VPN)
        }
    }

    private fun handleAutoConnect(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_AUTO_CONNECT, false) != true) return
        i.removeExtra(EXTRA_AUTO_CONNECT)
        bridge.connectActive()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAutoConnect(intent)
        handleIntentExtras(intent)
    }

    private fun handleIntentExtras(intent: Intent?) {
        if (intent == null) return
        val data = intent.data
        if (data != null) {
            intent.data = null
            val uri = data.toString()
            Thread {
                try {
                    val res = bridge.importDeepLink(uri)
                    val added = res.optJSONArray("added")?.length() ?: 0
                    EngineHub.pushEvent(
                        "deeplink",
                        JSONObject().put("added", added).put("ok", added > 0)
                    )
                } catch (t: Throwable) {
                    EngineHub.appLog("deep link: ${t.message}")
                    EngineHub.pushEvent("deeplink", JSONObject().put("added", 0).put("ok", false))
                }
            }.start()
            return
        }
        when (intent.action) {
            ACTION_SHORTCUT_TOGGLE -> {
                intent.action = null
                Thread { bridge.toggleFromShortcut() }.start()
            }
            ACTION_SHORTCUT_CONNECT -> {
                val id = intent.getStringExtra(WisteriaVpnService.EXTRA_PROFILE_ID).orEmpty()
                intent.action = null
                intent.removeExtra(WisteriaVpnService.EXTRA_PROFILE_ID)
                if (id.isNotEmpty()) {
                    Thread {
                        try {
                            bridge.connectFromShortcut(id)
                        } catch (t: Throwable) {
                            EngineHub.appLog("ярлык: ${t.message}")
                        }
                    }.start()
                }
            }
        }
    }

    fun exportBackup() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val name = "wisteria-backup-" +
                java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date()) + ".json"
            try {
                startActivityForResult(
                    Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/json")
                        .putExtra(Intent.EXTRA_TITLE, name),
                    REQ_EXPORT,
                )
            } catch (t: Throwable) {
                EngineHub.appLog("экспорт: ${t.message}")
            }
        }
    }

    fun importBackup() {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            try {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*"),
                    REQ_IMPORT,
                )
            } catch (t: Throwable) {
                EngineHub.appLog("импорт: ${t.message}")
            }
        }
    }

    private fun writeBackup(uri: android.net.Uri?) {
        if (uri == null) return
        Thread {
            try {
                val json = bridge.backupJson()
                contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                EngineHub.appLog("резервная копия сохранена")
                EngineHub.pushEvent("backup", JSONObject().put("ok", true).put("action", "export"))
            } catch (t: Throwable) {
                EngineHub.appLog("экспорт: ${t.message}")
                EngineHub.pushEvent("backup", JSONObject().put("ok", false).put("action", "export").put("error", t.message))
            }
        }.start()
    }

    private fun readBackup(uri: android.net.Uri?) {
        if (uri == null) return
        Thread {
            try {
                val text = contentResolver.openInputStream(uri)?.use {
                    it.readBytes().toString(Charsets.UTF_8)
                } ?: ""
                if (text.isBlank()) throw IllegalStateException("пустой файл")
                val res = bridge.restoreBackup(text)
                EngineHub.pushEvent(
                    "backup",
                    JSONObject().put("ok", true).put("action", "import")
                        .put("profiles", res.optInt("profiles")).put("subs", res.optInt("subs"))
                )
            } catch (t: Throwable) {
                EngineHub.appLog("импорт: ${t.message}")
                EngineHub.pushEvent("backup", JSONObject().put("ok", false).put("action", "import").put("error", t.message))
            }
        }.start()
    }

    private fun refreshShortcuts() {
        try {
            val icon = androidx.core.graphics.drawable.IconCompat.createWithResource(this, R.mipmap.ic_launcher)
            val list = ArrayList<androidx.core.content.pm.ShortcutInfoCompat>()
            list.add(
                androidx.core.content.pm.ShortcutInfoCompat.Builder(this, "toggle")
                    .setShortLabel(getString(R.string.shortcut_toggle))
                    .setIcon(icon)
                    .setIntent(
                        Intent(this, MainActivity::class.java)
                            .setAction(ACTION_SHORTCUT_TOGGLE)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    .build()
            )
            val profiles = AndroidStore(this).listProfiles()
            var n = 0
            for (i in 0 until profiles.length()) {
                if (n >= 2) break
                val p = profiles.getJSONObject(i)
                val id = p.optString("id")
                if (id.isEmpty()) continue
                val name = p.optString("name").ifEmpty { p.optString("host") }.take(40)
                list.add(
                    androidx.core.content.pm.ShortcutInfoCompat.Builder(this, "p$id")
                        .setShortLabel(name)
                        .setIcon(icon)
                        .setIntent(
                            Intent(this, MainActivity::class.java)
                                .setAction(ACTION_SHORTCUT_CONNECT)
                                .putExtra(WisteriaVpnService.EXTRA_PROFILE_ID, id)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                        .build()
                )
                n++
            }
            androidx.core.content.pm.ShortcutManagerCompat.setDynamicShortcuts(this, list)
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "shortcuts", t)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_EXPORT -> if (resultCode == RESULT_OK) writeBackup(data?.data)
            REQ_IMPORT -> if (resultCode == RESULT_OK) readBackup(data?.data)
        }
        if (requestCode == REQ_VPN) {
            val id = VpnConsentHolder.pendingId
            VpnConsentHolder.pendingId = null
            if (resultCode == RESULT_OK && id != null) {
                bridge.onVpnConsentGranted(id)
            } else {
                EngineHub.appLog("согласие на VPN не выдано")
                EngineHub.pushEvent("state", WisteriaBridge.staticStatusJson("disconnected", ""))
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.__wisteriaBack ? window.__wisteriaBack() : 'false'") { handled ->
            if (handled != "\"true\"") super.onBackPressed()
        }
    }

    fun restartApp() {
        val intent = Intent(this, MainActivity::class.java)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startActivity(intent)
        finishAffinity()
    }

    fun evalJs(js: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            try {
                web.evaluateJavascript(js, null)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onDestroy() {
        emitter?.let { EngineHub.emitters -= it }
        emitter = null
        if (WisteriaBridgeHolder.instance === bridge) {
            WisteriaBridgeHolder.instance = null
        }
        try {
            web.removeJavascriptInterface("WisteriaAndroid")
            web.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
