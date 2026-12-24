package org.wisteria.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.webkit.JavascriptInterface
import org.json.JSONArray
import org.json.JSONObject
import org.wisteria.mobile.Mobile
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * The desktop App API re-implemented over the mobile engine: one
 * @JavascriptInterface entry (Call) dispatching JSON in/out. Return
 * shapes mirror the Go structs the shared frontend was written against
 * (core.Profile, core.Subscription, core.Status, core.LogLine,
 * core.WisteriaDiag). Thrown exceptions become {"__error": msg} and
 * surface as frontend toasts, like Wails rejections.
 */
class WisteriaBridge(activity: MainActivity) {

    private val activityRef = java.lang.ref.WeakReference(activity)
    private val appContext: Context = activity.applicationContext

    private val context: Context get() = appContext
    private val store by lazy { AndroidStore(context) }

    private fun liveActivity(): MainActivity? =
        activityRef.get()?.takeIf { !it.isFinishing && !it.isDestroyed }

    companion object {
        val VERSION: String = BuildConfig.VERSION_NAME

        private val asyncPool = java.util.concurrent.Executors.newFixedThreadPool(4) {
            Thread(it, "wisteria-bridge").apply { isDaemon = true }
        }

        private val ioPool = java.util.concurrent.Executors.newFixedThreadPool(4) {
            Thread(it, "wisteria-io").apply { isDaemon = true }
        }
        private const val MAX_SUB_BYTES = 4 shl 20
        private const val APPS_TTL_MS = 60_000L
        private const val EXT_IP_FAIL_COOLDOWN_MS = 10_000L
        private const val RELEASES_URL = "https://github.com/qqkane/wisteria-app/releases"

        fun staticStatusJson(
            state: String,
            type: String,
            error: String? = null,
            startedAt: Long = 0,
            attempt: Int = 0,
            lastErr: String = "",
        ): JSONObject =
            JSONObject()
                .put("state", state)
                .put("profile_id", EngineHub.profileId)
                .put("profile_name", EngineHub.profileName)
                .put("type", type)
                .put("started_at", if (startedAt > 0) AndroidStore.epochIso(startedAt) else "")
                .put("sys_proxy", false)
                .put("auto_profile", EngineHub.autoProfile)
                .put("tun", state == "connected")
                .put("attempt", attempt)
                .put("last_err", lastErr)
                .put("error", error ?: JSONObject.NULL)
    }

    // ---- JS entry point ----

    @JavascriptInterface
    fun Call(name: String, argsJson: String): String {
        return try {
            val args = try { JSONArray(argsJson) } catch (_: Exception) { JSONArray() }
            val result = dispatch(name, args)
            result?.toString() ?: "null"
        } catch (e: Throwable) {
            val msg = e.message ?: e.toString()
            EngineHub.appLog("✕ $name: $msg")
            JSONObject().put("__error", msg).toString()
        }
    }

    @JavascriptInterface
    fun CallAsync(reqId: String, name: String, argsJson: String) {
        val json = argsJson.ifBlank { "[]" }
        val task = Runnable {
            val reply = try {
                val args = try { JSONArray(json) } catch (_: Exception) { JSONArray() }
                dispatch(name, args)?.toString() ?: "null"
            } catch (t: Throwable) {
                val msg = t.message ?: t.toString()
                EngineHub.appLog("✕ $name: $msg")
                JSONObject().put("__error", msg).toString()
            }
            val act = liveActivity() ?: return@Runnable
            act.evalJs(
                "window.__wisteriaResolve && window.__wisteriaResolve(" +
                    "${JSONObject.quote(reqId)}, ${JSONObject.quote(reply)})"
            )
        }
        try {
            asyncPool.execute(task)
        } catch (_: Throwable) {
            try { task.run() } catch (_: Throwable) {}
        }
    }

    private fun err(msg: String): IllegalStateException = IllegalStateException(msg)

    private fun dispatch(name: String, args: JSONArray): Any? = when (name) {
        // ---- state / logs ----
        "GetState" -> statusJson()
        "GetLogs" -> EngineHub.logsSince(args.optLong(0))
        "GetCoreHealth" -> EngineHub.lastHealth ?: JSONObject()
            .put("active", false)
            .put("state", EngineHub.engineState)
            .put("attempt", EngineHub.retryAttempt)
            .put("last_err", EngineHub.lastError)
        "GetWisteriaDiag" -> diagJson()
        "Version" -> JSONObject.quote(VERSION)
        "GetExternalIP" -> externalIP()

        // ---- profiles ----
        "ListProfiles" -> stripPrivateKeys(enrichProfiles(store.listProfiles()))
        "GetActiveID" -> JSONObject.quote(store.activeId())
        "SetActive" -> { store.setActive(args.getString(0)); null }
        "Connect" -> { connect(args.getString(0)); null }
        "Disconnect" -> { disconnect(); null }
        "DeleteProfile" -> { deleteProfile(args.getString(0)); null }
        "SetProfilePreset" -> { setProfilePreset(args.getString(0), args.optString(1)); null }
        "PingProfile" -> { pingProfile(args.getString(0)); null }
        "AddLinks" -> addLinks(args.getString(0))
        "AddManual" -> addManual(args.getJSONObject(0))
        "ImportTOML" -> throw err("Импорт TOML пока только в десктоп-версии — используйте ссылку wisteria://")

        // ---- subscriptions ----
        "ListSubscriptions" -> store.listSubs()
        "AddSubscription" -> addSubscription(args.getString(0))
        "RefreshSubscription" -> refreshSubscription(args.getString(0))
        "DeleteSubscription" -> { deleteSubscription(args.getString(0)); null }
        "ImportFromClipboard" -> importFromClipboard()
        "CopyToClipboard" -> { copyToClipboard(args.optString(0)); null }

        // ---- settings ----
        "GetSettings" -> store.settings()
        "SaveSettings" -> {
            val old = store.settings()
            val next = args.getJSONObject(0)
            store.saveSettings(next)
            liveActivity()?.applyThemeFromSettings()
            maybeReconnect(old, next)
            null
        }
        // ---- vpn screen extras ----
        "GetTrafficStats" -> trafficStats()
        "TestTunnel" -> testTunnel()
        // ---- profiles power features ----
        "PingAllProfiles" -> pingAllProfiles()
        "EditProfile" -> editProfile(args.getJSONObject(0))
        "GetShareLink" -> JSONObject.quote(shareLink(args.getString(0)))
        // ---- logs / backup / system ----
        "ShareLogs" -> { shareLogs(); null }
        "ShareText" -> { shareText(args.getString(0), args.optString(1, "Wisteria")); null }
        "ExportBackup" -> { liveActivity()?.exportBackup() ?: throw err("приложение в фоне — откройте его"); null }
        "ImportBackup" -> { liveActivity()?.importBackup() ?: throw err("приложение в фоне — откройте его"); null }
        "GetBackupJson" -> JSONObject.quote(backupJson())
        "GetBatteryStatus" -> batteryStatus()
        "OpenBatterySettings" -> { openBatterySettings(); null }
        "OpenVpnSettings" -> { openVpnSettings(); null }
        "ListApps" -> listApps(args.optBoolean(0, false))
        "ListRuApps" -> listRuApps()
        "ClearLogs" -> { EngineHub.clearLogs(); null }
        "GetAutostart" -> store.autostart()
        "SetAutostart" -> { store.setAutostart(args.getBoolean(0)); null }
        "GetDeviceInfo" -> JSONObject()
            .put("id", store.deviceId())
            .put("name", store.deviceName())
            .put("os", store.deviceOs())

        // ---- desktop-only, honest stubs ----
        "IsElevated" -> false
        "DetectCores" -> JSONObject()
            .put("wisteria_found", false).put("wisteria_path", "")
            .put("singbox_found", false).put("singbox_path", "")
            .put("xray_found", false).put("xray_path", "")
        "CheckAppUpdate" -> checkAppUpdate()
        "ApplyAppUpdate" -> { openReleasePage(args.optString(0)); null }
        "RestartApp" -> { liveActivity()?.restartApp(); null }
        "CheckCoreUpdate" -> JSONObject().put("current", "-").put("latest", "-").put("has_update", false)
        "UpdateCore" -> throw err("Ядра встроены в приложение (sing-box) — обновление не требуется")

        else -> throw err("неизвестный метод: $name")
    }

    // ---- state ----

    fun statusJson(): JSONObject {
        val engine = try {
            JSONObject(Mobile.status())
        } catch (t: Throwable) {
            JSONObject().put("state", "idle")
        }
        val running = isRunning(engine)
        val mapped = mapState(engine.optString("state"))
        val attempt = engine.optInt("attempt", 0)
        val lastErr = engine.optString("last_err", "")
        val out = JSONObject()
        out.put("state", mapped)
        out.put("profile_id", if (running) EngineHub.profileId else "")
        out.put("profile_name", if (running) EngineHub.profileName else "")
        out.put("type", if (running) EngineHub.profileType.ifEmpty { "wisteria" } else "")
        val since = engine.optLong("since", 0)
        out.put("started_at", if (since > 0) AndroidStore.epochIso(since) else "")
        out.put("sys_proxy", false)
        out.put("auto_profile", EngineHub.autoProfile)
        out.put("tun", mapped == "connected")
        out.put("attempt", attempt)
        out.put("last_err", lastErr)
        if (mapped == "connecting" && lastErr.isNotEmpty()) {
            out.put("error", lastErr)
        }
        if (running) {
            out.put("socks_addr", engine.optString("endpoint"))
        }
        return out
    }

    private fun isRunning(engine: JSONObject): Boolean =
        engine.optString("state") in setOf("connecting", "connected", "retrying", "no_network")

    private fun mapState(s: String): String = when (s) {
        "connecting", "retrying", "no_network" -> "connecting"
        "connected" -> "connected"
        else -> "disconnected"
    }

    // ---- connect / disconnect ----

    private fun connect(id: String) {
        if (id == AndroidStore.AUTO_PROFILE_ID) {
            if (store.listProfiles().length() == 0) throw err("нет профилей для автоподключения")
        } else {
            store.profile(id) ?: throw err("профиль не найден")
        }
        store.setActive(id)
        val consent = VpnService.prepare(context)
        if (consent != null) {
            VpnConsentHolder.pendingId = id
            val act = liveActivity()
            if (act != null) act.requestVpnConsent(id)
            else VpnConsentHolder.pendingId = null
            return
        }
        startConnectService(id)
    }

    private fun startConnectService(id: String) {
        val intent = Intent(context, WisteriaVpnService::class.java)
            .setAction(WisteriaVpnService.ACTION_CONNECT)
            .putExtra(WisteriaVpnService.EXTRA_PROFILE_ID, id)
        try {
            context.startForegroundService(intent)
        } catch (t: Throwable) {
            EngineHub.appLog("запуск VPN-сервиса: ${t.message}")
            EngineHub.pushEvent(
                "state",
                staticStatusJson(
                    "disconnected", "", error = "откройте приложение и повторите подключение",
                ),
            )
        }
    }

    private fun disconnect() {
        VpnConsentHolder.pendingId = null
        if (!running()) return
        val intent = Intent(context, WisteriaVpnService::class.java)
            .setAction(WisteriaVpnService.ACTION_DISCONNECT)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    fun onVpnConsentGranted(profileId: String) {
        if (VpnConsentHolder.pendingId != profileId) {
            VpnConsentHolder.pendingId = null
            return
        }
        VpnConsentHolder.pendingId = null
        startConnectService(profileId)
    }

    // ---- profiles ----

    private fun setProfilePreset(id: String, preset: String) {
        if (preset.isNotEmpty() && preset !in listOf("fast", "balance", "stealth")) throw err("unknown preset $preset")
        val p = store.profile(id) ?: throw err("profile not found")
        val fields = p.optJSONObject("fields") ?: JSONObject().also { p.put("fields", it) }
        if (preset.isEmpty()) fields.remove("preset") else fields.put("preset", preset)
        store.updateProfile(p)
        if (id == EngineHub.profileId && running()) {
            EngineHub.appLog("пресет изменён — переподключение")
            reconnectService()
        }
    }

    private fun deleteProfile(id: String) {
        if (id == EngineHub.profileId && running()) {
            throw err("профиль подключён — сначала отключитесь")
        }
        if (!store.deleteProfile(id)) throw err("профиль не найден")
        EngineHub.appLog("профиль удалён")
        pushProfiles()
    }

    private fun deleteSubscription(id: String) {
        val running = EngineHub.profileId
        if (running.isNotEmpty() && running()) {
            val profiles = store.listProfiles()
            for (i in 0 until profiles.length()) {
                val p = profiles.getJSONObject(i)
                if (p.optString("id") == running && p.optString("sub_id") == id) {
                    throw err("подписка подключена — сначала отключитесь")
                }
            }
        }
        store.deleteSub(id)
        EngineHub.appLog("подписка удалена вместе с её профилями")
        pushProfiles()
    }

    private fun pingProfile(id: String) {
        val p = store.profile(id) ?: throw err("профиль не найден")
        ioPool.execute {
            val lat = pingOne(p)
            store.updateProfileLatency(id, lat)
            pushProfiles()
        }
    }

    // The WebView needs client_pub for display; the private half stays in
    // the Kotlin store. A page script (or an XSS in profile names/links)
    // must not be able to read every profile's private key through the
    // bridge.
    private fun stripPrivateKeys(arr: JSONArray): JSONArray {
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.remove("client_priv")
        }
        return arr
    }

    private fun enrichProfiles(arr: JSONArray): JSONArray {
        for (i in 0 until arr.length()) {
            val p = arr.getJSONObject(i)
            if (p.optString("type") == "wisteria" && p.optString("client_pub").isEmpty()) {
                val priv = p.optString("client_priv")
                if (priv.isNotEmpty()) {
                    try {
                        val pub = Mobile.myPublicKey(priv)
                        if (pub.isNotEmpty()) p.put("client_pub", pub)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        return arr
    }

    private fun addLinks(text: String): JSONObject {
        var subCount = 0
        val added = JSONArray()
        val errors = JSONArray()
        for (rawLine in text.split("\n")) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            if (line.startsWith("http://") || line.startsWith("https://")) {
                try {
                    val sub = store.addSub(line)
                    if (sub != null) {
                        subCount++
                        fetchSubAsync(sub)
                    }
                } catch (e: Exception) {
                    errors.put(JSONObject().put("line", shorten(maskUrl(line))).put("error", e.message ?: "ошибка подписки"))
                }
                continue
            }
            if (!line.contains("://")) continue
            if (SingboxLinks.handles(line)) {
                try {
                    val p = SingboxLinks.parseProfile(line)
                    if (p == null) {
                        errors.put(JSONObject().put("line", shorten(line)).put("error", "не удалось разобрать ссылку"))
                    } else {
                        p.put("latency_ms", 0)
                        val saved = store.addProfile(p)
                        if (saved != null) added.put(saved)
                    }
                } catch (e: Exception) {
                    errors.put(JSONObject().put("line", shorten(line)).put("error", e.message ?: "не распознано"))
                }
                continue
            }
            try {
                val entries = JSONArray(Mobile.parseLinks(line))
                for (j in 0 until entries.length()) {
                    val entry = entries.getJSONObject(j)
                    val rawKey = entry.optString("key").trim()
                    val isInvite = rawKey.isEmpty()
                    val clientPriv: String
                    val clientPub: String
                    if (isInvite) {
                        val kp = JSONObject(Mobile.generateKeypair())
                        clientPriv = kp.optString("priv")
                        clientPub = kp.optString("pub")
                    } else {
                        clientPriv = rawKey
                        clientPub = try { Mobile.myPublicKey(rawKey) } catch (_: Throwable) { "" }
                    }
                    val servers = entry.optJSONArray("servers")
                    if (servers == null || servers.length() == 0) {
                        errors.put(JSONObject().put("line", shorten(line)).put("error", "в ссылке нет серверов"))
                        continue
                    }
                    val (host, port) = splitEndpoint(servers.getJSONObject(0).optString("endpoint"))
                        ?: continue
                    val p = JSONObject()
                        .put("name", entry.optString("name").ifEmpty { host })
                        .put("type", "wisteria")
                        .put("host", host)
                        .put("port", port)
                        .put("raw", line)
                        .put("client_priv", clientPriv)
                        .put("client_pub", clientPub)
                        .put("invite", isInvite)
                        .put("servers", servers)
                        .put("latency_ms", 0)
                    val fields = extractWisteriaFields(entry, null)
                    if (fields.length() > 0) p.put("fields", fields)
                    TlsTransport.applyPrimaryTls(p, servers)
                    val saved = store.addProfile(p)
                    if (saved != null) added.put(saved)
                }
            } catch (e: Exception) {
                errors.put(JSONObject().put("line", shorten(line)).put("error", e.message ?: "не распознано"))
            }
        }
        if (added.length() > 0) {
            EngineHub.appLog("импорт: профилей ${added.length()}")
            pushProfiles()
        }
        return JSONObject().put("subscriptions", subCount).put("added", added).put("errors", errors)
    }

    private fun addManual(o: JSONObject): JSONObject {
        val type = o.optString("type")
        if (type != "wisteria") {
            throw err("тип «$type» пока работает только в десктоп-версии (Android: wisteria)")
        }
        val host = o.optString("host").trim()
        val port = o.optInt("port", 0)
        if (host.isEmpty() || port <= 0) throw err("укажите адрес и порт сервера")
        val tls = o.optString("transport").trim() == "tls"
        val existing = store.listProfiles()
        for (i in 0 until existing.length()) {
            val p = existing.getJSONObject(i)
            if (p.optString("type") == "wisteria" &&
                p.optString("host") == host && p.optInt("port", 0) == port &&
                (p.optString("transport") == "tls") == tls
            ) {
                throw err("такой профиль уже есть")
            }
        }
        val fields = o.optJSONObject("fields") ?: JSONObject()
        val priv = fields.optString("priv")
        val keypair = if (priv.isEmpty()) {
            JSONObject(Mobile.generateKeypair())
        } else {
            JSONObject().put("priv", priv).put("pub", Mobile.myPublicKey(priv))
        }
        val p = JSONObject()
            .put("name", o.optString("name").ifEmpty { host })
            .put("type", "wisteria")
            .put("host", host)
            .put("port", port)
            .put("client_priv", keypair.optString("priv"))
            .put("client_pub", keypair.optString("pub"))
            .put("invite", priv.isEmpty())
            .put("latency_ms", 0)
        fields.optString("pub").takeIf { it.isNotEmpty() }?.let { p.put("pub", it) }
        val obs = JSONObject()
        for (key in listOf("min_pad", "max_pad", "mimic", "obf_mu", "obf_sigma")) {
            val v = fields.optString(key).trim()
            if (v.isNotEmpty()) obs.put(key, v)
        }
        fields.optJSONObject("obs")?.let { src ->
            for (key in listOf("min_pad", "max_pad", "mimic", "obf_mu", "obf_sigma")) {
                if (!obs.has(key)) src.optString(key).takeIf { it.isNotEmpty() }?.let { obs.put(key, it) }
            }
        }
        if (obs.length() > 0) p.put("fields", obs)
        o.optString("transport").takeIf { it.isNotEmpty() }?.let { p.put("transport", it) }
        o.optString("tls_sni").takeIf { it.isNotEmpty() }?.let { p.put("tls_sni", it.trim()) }
        if (o.optBoolean("tls_insecure")) p.put("tls_insecure", true)
        val saved = store.addProfile(p) ?: throw err("такой профиль уже есть")
        EngineHub.appLog("профиль «${saved.optString("name")}» добавлен вручную")
        pushProfiles()
        return saved
    }

    // ---- subscriptions ----

    private fun addSubscription(url: String): JSONObject {
        val sub = store.addSub(url.trim()) ?: throw err("такая подписка уже есть")
        EngineHub.appLog("подписка добавлена: ${sub.optString("name")}")
        fetchSubAsync(sub)
        return sub
    }

    private fun refreshSubscription(id: String): JSONObject {
        val sub = store.sub(id) ?: throw err("подписка не найдена")
        fetchSubAsync(sub)
        return sub
    }

    private fun fetchSubAsync(sub: JSONObject) {
        ioPool.execute {
            try {
                fetchIntoSub(sub)
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                try {
                    sub.put("error", msg)
                    store.updateSub(sub)
                } catch (_: Throwable) {
                }
                EngineHub.appLog("подписка «${sub.optString("name")}»: $msg")
            }
            pushProfiles()
        }
    }

    private fun fetchIntoSub(sub: JSONObject): JSONObject {
        // Bypass a non-connected/reconnecting TUN interface so subscriptions can
        // refresh and pull fresh mirrors even when the active server is down.
        val bypassTun = EngineHub.engineState != "connected"
        val res = httpGetWithHeaders(sub.optString("url"), MAX_SUB_BYTES, 15_000, usePhysicalNet = bypassTun, deviceHeaders = true)
        val text = decodeSubBody(res.body)
        if (SubscriptionMeta.looksLikeHtml(text)) {
            throw err("сервер вернул HTML-страницу вместо списка ссылок — подписка не изменена")
        }

        val sbProfiles = mutableListOf<JSONObject>()
        val rest = StringBuilder()
        for (rawLine in text.split("\n")) {
            val line = rawLine.trim()
            if (line.isNotEmpty() && SingboxLinks.handles(line)) {
                try {
                    SingboxLinks.parseProfile(line)?.let { sbProfiles.add(it) }
                } catch (_: Exception) {
                }
            } else {
                rest.append(rawLine).append("\n")
            }
        }
        val entries = try {
            if (rest.isNotBlank()) JSONArray(Mobile.parseLinks(rest.toString())) else JSONArray()
        } catch (e: Exception) {
            EngineHub.appLog("подписка: ссылки wisteria не разобраны (${e.message})")
            JSONArray()
        }

        if (sbProfiles.isEmpty() && entries.length() == 0) {
            throw err("в подписке не найдено ни одной рабочей ссылки — профили сохранены")
        }

        SubscriptionMeta.apply(sub, res.headers)

        val old = JSONArray()
        val profiles = store.listProfiles()
        for (i in 0 until profiles.length()) {
            val p = profiles.getJSONObject(i)
            if (p.optString("sub_id") == sub.optString("id")) old.put(p)
        }
        val keyByEndpoint = HashMap<String, String>()
        val presetByEndpoint = HashMap<String, String>()
        for (i in 0 until old.length()) {
            val p = old.getJSONObject(i)
            val ep = p.optString("host") + ":" + p.optInt("port")
            if (p.optString("client_priv").isNotEmpty()) {
                keyByEndpoint[ep] = p.optString("client_priv")
            }
            val prevPreset = p.optJSONObject("fields")?.optString("preset").orEmpty()
            if (prevPreset.isNotEmpty()) {
                presetByEndpoint[ep] = prevPreset
            }
        }
        val activeId = store.activeId()
        var keptActiveEndpoint: String? = null
        var keptActiveBoxKey: String? = null
        for (i in 0 until old.length()) {
            val p = old.getJSONObject(i)
            if (p.optString("id") == activeId && activeId.isNotEmpty()) {
                keptActiveEndpoint = p.optString("host") + ":" + p.optInt("port")
                keptActiveBoxKey = p.optString("type") + "|" + keptActiveEndpoint
                break
            }
        }

        for (i in 0 until old.length()) {
            val p = old.getJSONObject(i)
            if (p.optString("id") != activeId) store.deleteProfile(p.optString("id"))
        }

        var count = if (keptActiveEndpoint != null) 1 else 0
        for (j in 0 until entries.length()) {
            val entry = entries.getJSONObject(j)
            val servers = entry.optJSONArray("servers") ?: continue
            if (servers.length() == 0) continue
            val (host, port) = splitEndpoint(servers.getJSONObject(0).optString("endpoint")) ?: continue
            val ep = "$host:$port"
            val rawKey = entry.optString("key").trim()
            if (keptActiveEndpoint != null && keptActiveEndpoint == ep) {
                store.profile(activeId)?.let { activeProf ->
                    activeProf.put("name", entry.optString("name").ifEmpty { host })
                    activeProf.put("servers", servers)
                    if (rawKey.isNotEmpty() && rawKey != activeProf.optString("client_priv")) {
                        val rotatedPub = try { Mobile.myPublicKey(rawKey) } catch (_: Throwable) { "" }
                        if (rotatedPub.isNotEmpty()) {
                            activeProf.put("client_priv", rawKey)
                            activeProf.put("client_pub", rotatedPub)
                            activeProf.put("invite", false)
                        }
                    }
                    val fields = extractWisteriaFields(entry, presetByEndpoint[ep])
                    if (fields.length() > 0) activeProf.put("fields", fields)
                    else activeProf.remove("fields")
                    activeProf.remove("transport")
                    activeProf.remove("tls_sni")
                    activeProf.remove("tls_insecure")
                    TlsTransport.applyPrimaryTls(activeProf, servers)
                    store.updateProfile(activeProf)
                }
                continue
            }
            val savedPriv = keyByEndpoint[ep].orEmpty()
            val isInvite = rawKey.isEmpty()
            val clientPriv: String
            val clientPub: String
            if (!isInvite) {
                val subPub = try { Mobile.myPublicKey(rawKey) } catch (_: Throwable) { "" }
                if (subPub.isNotEmpty() || savedPriv.isEmpty()) {
                    clientPriv = rawKey
                    clientPub = subPub
                } else {
                    clientPriv = savedPriv
                    clientPub = try { Mobile.myPublicKey(savedPriv) } catch (_: Throwable) { "" }
                }
            } else if (savedPriv.isNotEmpty()) {
                clientPriv = savedPriv
                clientPub = try { Mobile.myPublicKey(savedPriv) } catch (_: Throwable) { "" }
            } else {
                val kp = JSONObject(Mobile.generateKeypair())
                clientPriv = kp.optString("priv")
                clientPub = kp.optString("pub")
            }
            val p = JSONObject()
                .put("name", entry.optString("name").ifEmpty { host })
                .put("type", "wisteria")
                .put("host", host)
                .put("port", port)
                .put("raw", "")
                .put("sub_id", sub.optString("id"))
                .put("client_priv", clientPriv)
                .put("client_pub", clientPub)
                .put("invite", isInvite)
                .put("servers", servers)
                .put("latency_ms", 0)
            val fields = extractWisteriaFields(entry, presetByEndpoint[ep])
            if (fields.length() > 0) {
                p.put("fields", fields)
            }
            TlsTransport.applyPrimaryTls(p, servers)
            store.addProfile(p)?.let { count++ }
        }
        for (p in sbProfiles) {
            p.put("sub_id", sub.optString("id")).put("latency_ms", 0)
            val ep = p.optString("host") + ":" + p.optInt("port")
            if (keptActiveBoxKey != null && keptActiveBoxKey == p.optString("type") + "|" + ep) {
                store.profile(activeId)?.let { activeProf ->
                    activeProf.put("name", p.optString("name").ifEmpty { activeProf.optString("name") })
                    activeProf.put("host", p.optString("host"))
                    activeProf.put("port", p.optInt("port"))
                    activeProf.put("raw", p.optString("raw"))
                    if (p.has("_plugin")) activeProf.put("_plugin", p.optString("_plugin"))
                    else activeProf.remove("_plugin")
                    store.updateProfile(activeProf)
                }
                continue
            }
            store.addProfile(p)?.let { count++ }
        }
        sub.put("count", count).put("updated_at", AndroidStore.nowIso()).put("error", "")
        store.updateSub(sub)
        EngineHub.appLog("подписка «${sub.optString("name")}» обновлена: профилей $count")
        pushProfiles()
        return sub
    }

    private fun importFromClipboard(): JSONObject {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = cm?.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
        if (text.isBlank()) throw err("буфер обмена пуст")

        var subCount = 0
        val links = StringBuilder()
        for (rawLine in text.split("\n")) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("http://") || line.startsWith("https://")) {
                try {
                    val sub = store.addSub(line)
                    if (sub != null) {
                        subCount++
                        fetchSubAsync(sub)
                    }
                } catch (e: Exception) {
                    EngineHub.appLog("подписка ${maskUrl(line)}: ${e.message}")
                }
            } else {
                links.append(line).append("\n")
            }
        }
        val res = if (links.isNotEmpty()) addLinks(links.toString())
        else JSONObject().put("added", JSONArray()).put("errors", JSONArray())
        return res.put("subscriptions", subCount)
    }

    private fun copyToClipboard(text: String) {
        if (text.isEmpty()) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText("Wisteria logs", text)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                cm.setPrimaryClip(clip)
            } catch (_: Throwable) {
            }
        }
    }

    // ---- external IP / diag ----

    private val extIpChecking = java.util.concurrent.atomic.AtomicBoolean(false)
    private val extIpNextAllowedMs = java.util.concurrent.atomic.AtomicLong(0L)

    private fun requestExtIP(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now < extIpNextAllowedMs.get()) return
        if (!extIpChecking.compareAndSet(false, true)) return
        ioPool.execute {
            try {
                val mirrors = listOf(
                    "https://api.ipify.org",
                    "https://ipinfo.io/ip",
                    "https://ifconfig.me/ip",
                )
                var ip = ""
                var lastError: Exception? = null
                for (m in mirrors) {
                    try {
                        ip = httpGet(m, 1024, 10_000).trim()
                        if (ip.isNotEmpty()) break
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
                if (ip.isNotEmpty()) {
                    extIpNextAllowedMs.set(0L)
                    EngineHub.pushEvent("extip", JSONObject().put("ip", ip))
                } else {
                    // Rate-limit follow-up probes from the UI's 3 s poll to
                    // at most once per cooldown instead of spawning retry
                    // threads on every failure.
                    extIpNextAllowedMs.set(System.currentTimeMillis() + EXT_IP_FAIL_COOLDOWN_MS)
                    EngineHub.pushEvent("extip", JSONObject().put("error", lastError?.message ?: "пустой ответ"))
                }
            } catch (e: Exception) {
                extIpNextAllowedMs.set(System.currentTimeMillis() + EXT_IP_FAIL_COOLDOWN_MS)
                EngineHub.pushEvent("extip", JSONObject().put("error", e.message ?: ""))
            } finally {
                extIpChecking.set(false)
            }
        }
    }

    private fun externalIP(): String {
        if (!isRunning(JSONObject(Mobile.status()))) throw err("нет активного подключения")
        if (store.settings().optString("split_mode") == "only") {
            EngineHub.pushEvent(
                "extip",
                JSONObject()
                    .put("mode_only", true)
                    .put("error", "режим «только выбранные»: приложение вне туннеля, внешний IP — реальный")
            )
            return ""
        }
        requestExtIP(force = false)
        return ""
    }

    fun onConnectedCheckIP() {
        val s = store.settings()
        if (!s.optBoolean("check_ext_ip", true)) return
        if (s.optString("split_mode") == "only") return
        extIpNextAllowedMs.set(0L)
        requestExtIP(force = true)
    }

    private fun diagJson(): JSONObject {
        val st = statusJson()
        val active = st.optString("state") != "disconnected"
        val out = JSONObject()
            .put("active", active)
            .put("status", st)
            .put("servers", diagServersJson(st))
            .put("updated", System.nanoTime())
        val events = EngineHub.diagEventsJson()
        out.put("events", events)
        var lastKind = ""
        if (events.length() > 0) lastKind = events.getJSONObject(events.length() - 1).optString("kind")
        out.put("last_kind", lastKind)
        return out
    }

    private fun diagServersJson(st: JSONObject): JSONArray {
        if (st.optString("state") == "disconnected") return JSONArray()
        val prof = store.profile(EngineHub.profileId) ?: return JSONArray()
        val connected = st.optString("state") == "connected"
        val activeEndpoint = st.optString("socks_addr").trim()
        val primary = endpointOf(prof)
        val latency = prof.optLong("latency_ms", 0)
        val endpoints = LinkedHashSet<String>()
        prof.optJSONArray("servers")?.let { arr ->
            for (i in 0 until arr.length()) {
                val ep = arr.getJSONObject(i).optString("endpoint")
                if (ep.isNotEmpty()) endpoints.add(ep)
            }
        }
        if (primary.isNotEmpty()) endpoints.add(primary)
        if (activeEndpoint.isNotEmpty()) endpoints.add(activeEndpoint)
        val out = JSONArray()
        for (ep in endpoints) {
            val isActive = activeEndpoint.isNotEmpty() && ep == activeEndpoint
            val isPrimary = ep == primary
            out.put(
                JSONObject()
                    .put("endpoint", ep)
                    .put("rtt_ms", if ((isActive || isPrimary) && latency > 0) latency else 0)
                    .put("reachable", connected && (isActive || (activeEndpoint.isEmpty() && isPrimary)))
                    .put("active", isActive)
                    .put("failures", if (isActive || isPrimary) EngineHub.retryEvents else 0)
            )
        }
        return out
    }

    // ---- live traffic ----
    private val trafficLock = Any()
    private var trafficSessionKey = ""
    private var trafficBaseRx = -1L
    private var trafficBaseTx = -1L
    private var trafficLastRx = -1L
    private var trafficLastTx = -1L
    private var trafficLastAt = 0L

    private fun rxBytes(): Long {
        val uid = try {
            android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid())
        } catch (_: Throwable) {
            android.net.TrafficStats.UNSUPPORTED.toLong()
        }
        if (uid >= 0) return uid
        val total = try {
            android.net.TrafficStats.getTotalRxBytes()
        } catch (_: Throwable) {
            -1L
        }
        return if (total >= 0) total else -1L
    }

    private fun txBytes(): Long {
        val uid = try {
            android.net.TrafficStats.getUidTxBytes(android.os.Process.myUid())
        } catch (_: Throwable) {
            android.net.TrafficStats.UNSUPPORTED.toLong()
        }
        if (uid >= 0) return uid
        val total = try {
            android.net.TrafficStats.getTotalTxBytes()
        } catch (_: Throwable) {
            -1L
        }
        return if (total >= 0) total else -1L
    }

    private fun trafficStats(): JSONObject {
        val now = System.currentTimeMillis()
        val st = try { JSONObject(Mobile.status()) } catch (_: Throwable) { JSONObject() }
        val running = isRunning(st)
        val out = JSONObject()
        if (!running) {
            synchronized(trafficLock) {
                trafficSessionKey = ""
                trafficBaseRx = -1L
                trafficBaseTx = -1L
                trafficLastRx = -1L
                trafficLastTx = -1L
                trafficLastAt = 0L
            }
            return out.put("ok", false)
                .put("rx_speed", 0).put("tx_speed", 0)
                .put("rx_total", 0).put("tx_total", 0)
        }
        val key = EngineHub.profileId + "@" + st.optString("started_at", st.optString("since", ""))
        val rx = rxBytes()
        val tx = txBytes()
        val down: Long
        val up: Long
        val rxTotal: Long
        val txTotal: Long
        synchronized(trafficLock) {
            if (key != trafficSessionKey) {
                trafficSessionKey = key
                trafficBaseRx = rx
                trafficBaseTx = tx
                trafficLastRx = rx
                trafficLastTx = tx
                trafficLastAt = now
            }
            val dt = if (trafficLastAt > 0) now - trafficLastAt else 0
            down = if (rx >= 0 && trafficLastRx >= 0 && dt > 0) {
                ((rx - trafficLastRx).coerceAtLeast(0) * 1000 / dt)
            } else 0
            up = if (tx >= 0 && trafficLastTx >= 0 && dt > 0) {
                ((tx - trafficLastTx).coerceAtLeast(0) * 1000 / dt)
            } else 0
            trafficLastRx = rx
            trafficLastTx = tx
            trafficLastAt = now
            rxTotal = if (rx >= 0 && trafficBaseRx >= 0) (rx - trafficBaseRx).coerceAtLeast(0) else 0
            txTotal = if (tx >= 0 && trafficBaseTx >= 0) (tx - trafficBaseTx).coerceAtLeast(0) else 0
        }
        return out.put("ok", rx >= 0)
            .put("rx_speed", down)
            .put("tx_speed", up)
            .put("rx_total", rxTotal)
            .put("tx_total", txTotal)
    }

    private fun testTunnel(): JSONObject {
        val started = System.nanoTime()
        return try {
            val conn = URL("https://www.gstatic.com/generate_204").openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "WisteriaAndroid/$VERSION")
            try {
                val code = conn.responseCode
                val ms = (System.nanoTime() - started) / 1_000_000
                if (code in 200..399) {
                    JSONObject().put("ok", true).put("rtt_ms", ms).put("status", code)
                } else {
                    JSONObject().put("ok", false).put("error", "HTTP $code")
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: Throwable) {
            JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
        }
    }

    // ---- ping all / edit / share ----

    private fun pingOne(p: JSONObject): Long = try {
        val type = p.optString("type")
        if (type == "hysteria2" || type == "tuic") {
            0L
        } else if (type == "wisteria") {
            Mobile.ping(endpointOf(p))
        } else {
            tcpPing(p.optString("host"), p.optInt("port", 443))
        }
    } catch (_: Throwable) {
        -1L
    }

    private fun pingAllProfiles(): JSONArray {
        val list = store.listProfiles()
        val n = list.length()
        val results = java.util.Collections.synchronizedList(ArrayList<JSONObject>(n))
        val workers = maxOf(1, minOf(6, n))
        val pool = java.util.concurrent.Executors.newFixedThreadPool(workers) { r ->
            Thread(r, "wisteria-ping").apply { isDaemon = true }
        }
        try {
            val futures = ArrayList<java.util.concurrent.Future<*>>(n)
            for (i in 0 until n) {
                val p = list.getJSONObject(i)
                val id = p.optString("id")
                futures.add(pool.submit {
                    val lat = pingOne(p)
                    store.updateProfileLatency(id, lat)
                    results.add(JSONObject().put("id", id).put("latency_ms", lat))
                })
            }
            for (f in futures) {
                try {
                    f.get()
                } catch (_: Throwable) {
                }
            }
        } finally {
            pool.shutdown()
        }
        pushProfiles()
        val out = JSONArray()
        for (r in results) out.put(r)
        return out
    }

    private fun editProfile(o: JSONObject): JSONObject {
        val id = o.optString("id")
        val p = store.profile(id) ?: throw err("профиль не найден")
        val name = o.optString("name").trim()
        if (name.isNotEmpty()) p.put("name", name)
        val host = o.optString("host").trim()
        if (host.isNotEmpty()) p.put("host", host)
        val port = o.optInt("port", 0)
        if (port in 1..65535) p.put("port", port)
        val servers = p.optJSONArray("servers")
        if (servers != null && servers.length() > 0) {
            val row = servers.getJSONObject(0)
            val h = if (host.isNotEmpty()) host else p.optString("host")
            val prt = if (port in 1..65535) port else p.optInt("port", 0)
            row.put("endpoint", if (prt > 0) "$h:$prt" else h)
            if (o.has("transport")) {
                if (o.optString("transport") == "tls") row.put("transport", "tls") else row.remove("transport")
            }
            if (o.has("tls_sni")) {
                val sni = o.optString("tls_sni").trim()
                if (sni.isEmpty()) row.remove("tls_sni") else row.put("tls_sni", sni)
            }
            if (o.has("tls_insecure")) {
                if (o.optBoolean("tls_insecure")) row.put("tls_insecure", true) else row.remove("tls_insecure")
            }
            p.put("servers", servers)
            p.remove("transport")
            p.remove("tls_sni")
            p.remove("tls_insecure")
            TlsTransport.applyPrimaryTls(p, servers)
        } else {
            if (o.has("transport")) p.put("transport", o.optString("transport"))
            if (o.has("tls_sni")) p.put("tls_sni", o.optString("tls_sni").trim())
            if (o.has("tls_insecure")) p.put("tls_insecure", o.optBoolean("tls_insecure"))
        }
        TlsTransport.normalizeTls(p)
        store.updateProfile(p)
        EngineHub.appLog("профиль «${p.optString("name")}» изменён")
        if (id == EngineHub.profileId && running()) {
            EngineHub.appLog("профиль активен — переподключение")
            reconnectService()
        }
        pushProfiles()
        return p
    }

    private fun shareLink(id: String): String {
        val p = store.profile(id) ?: throw err("профиль не найден")
        val raw = p.optString("raw")
        if (raw.isNotEmpty()) return raw
        throw err("у этого профиля нет share-ссылки — он добавлен вручную или из подписки")
    }

    // ---- logs sharing / backup ----

    private fun shareText(text: String, subject: String) {
        if (text.isEmpty()) throw err("нечего отправлять")
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(Intent.createChooser(send, subject).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            throw err("некому поделиться: ${t.message}")
        }
    }

    private fun shareLogs(): String {
        val lines = EngineHub.logsSince(0)
        val sb = StringBuilder()
        sb.append("Wisteria ").append(VERSION).append(" · state=")
            .append(try { JSONObject(Mobile.status()).optString("state") } catch (_: Throwable) { "?" })
            .append("\n--- logs ---\n")
        for (i in 0 until lines.length()) {
            val l = lines.getJSONObject(i)
            sb.append(l.optString("at")).append(" [").append(l.optString("tag")).append("] ")
                .append(l.optString("text")).append('\n')
        }
        val text = sb.toString()
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Wisteria logs")
            putExtra(Intent.EXTRA_TEXT, text)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(Intent.createChooser(send, "Wisteria logs").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            throw err("некому поделиться: ${t.message}")
        }
        return text
    }

    internal fun backupJson(): String {
        val out = JSONObject()
            .put("format", "wisteria-android-backup")
            .put("version", 1)
            .put("exported_at", AndroidStore.nowIso())
            .put("app_version", VERSION)
            .put("profiles", store.listProfiles())
            .put("subs", store.listSubs())
            .put("settings", store.settings())
            .put("active", store.activeId())
            .put("autostart", store.autostart())
        return out.toString(2)
    }

    internal fun restoreBackup(text: String): JSONObject {
        val o = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw err("это не файл резервной копии Wisteria")
        }
        if (o.optString("format") != "wisteria-android-backup") {
            throw err("это не файл резервной копии Wisteria")
        }
        // Ids arrive from a file the user picked: they end up in data-id
        // attributes and store keys. Generated ids are UUID/hex, so anything
        // outside [A-Za-z0-9_-] is not ours — skip it instead of importing
        // an id that could carry markup into the privileged WebView.
        val safeId = Regex("^[A-Za-z0-9_-]{1,64}$")
        val profiles = o.optJSONArray("profiles") ?: JSONArray()
        val subs = o.optJSONArray("subs") ?: JSONArray()
        var pAdd = 0
        var sAdd = 0
        val subIdMap = HashMap<String, String>()
        for (i in 0 until subs.length()) {
            val s = subs.getJSONObject(i)
            val url = s.optString("url")
            if (url.isEmpty()) continue
            val oldId = s.optString("id").takeIf { it.isNotEmpty() && safeId.matches(it) } ?: ""
            val created = store.addSub(url)
            if (created == null) {
                val all = store.listSubs()
                for (j in 0 until all.length()) {
                    val ex = all.getJSONObject(j)
                    if (ex.optString("url") == url) {
                        if (oldId.isNotEmpty()) subIdMap[oldId] = ex.optString("id")
                        break
                    }
                }
                continue
            }
            s.put("id", created.optString("id"))
            if (oldId.isNotEmpty()) subIdMap[oldId] = created.optString("id")
            store.updateSub(s)
            sAdd++
        }
        for (i in 0 until profiles.length()) {
            val p = profiles.getJSONObject(i)
            val pid = p.optString("id")
            if (pid.isEmpty() || !safeId.matches(pid)) continue
            if (store.profile(pid) != null) continue
            subIdMap[p.optString("sub_id")]?.let { p.put("sub_id", it) }
            try {
                if (store.addProfile(p) != null) pAdd++
            } catch (_: Throwable) {
            }
        }
        if (o.has("settings")) {
            val cur = store.settings()
            val src = o.optJSONObject("settings") ?: JSONObject()
            src.keys().forEach { k -> if (cur.has(k)) cur.put(k, src.opt(k)) }
            store.saveSettings(cur)
        }
        val active = o.optString("active")
        if (active.isNotEmpty() && store.profile(active) != null) store.setActive(active)
        if (o.has("autostart")) store.setAutostart(o.optBoolean("autostart"))
        EngineHub.appLog("восстановление: профилей $pAdd, подписок $sAdd")
        pushProfiles()
        return JSONObject().put("profiles", pAdd).put("subs", sAdd)
    }

    // ---- battery / system settings ----

    private fun batteryStatus(): JSONObject {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val ignoring = try {
            pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        } catch (_: Throwable) {
            false
        }
        return JSONObject().put("ignoring", ignoring)
    }

    private fun openBatterySettings() {
        val intent = Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            try {
                context.startActivity(
                    Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                        .setData(Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (t: Throwable) {
                throw err("настройки батареи недоступны: ${t.message}")
            }
        }
    }

    private fun openVpnSettings() {
        try {
            context.startActivity(
                Intent(android.provider.Settings.ACTION_VPN_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (t: Throwable) {
            throw err("настройки VPN недоступны: ${t.message}")
        }
    }

    private fun pushProfiles() {
        EngineHub.pushEvent("profiles", null)
    }

    private fun tcpPing(host: String, port: Int): Long {
        val start = System.nanoTime()
        java.net.Socket().use { s ->
            s.connect(java.net.InetSocketAddress(host, if (port in 1..65535) port else 443), 3000)
        }
        return (System.nanoTime() - start) / 1_000_000
    }

    fun endpointOf(p: JSONObject): String {
        val host = p.optString("host")
        val port = p.optInt("port", 0)
        return if (port > 0) "$host:$port" else host
    }

    private fun maskUrl(u: String): String = u.substringBefore('?').substringBefore('#')

    private fun shorten(s: String): String =
        if (s.length <= 42) s else s.take(42) + "…"

    private fun splitEndpoint(ep: String): Pair<String, Int>? {
        val idx = ep.lastIndexOf(':')
        if (idx <= 0 || idx == ep.length - 1) return null
        val port = ep.substring(idx + 1).toIntOrNull() ?: return null
        if (port <= 0 || port > 65535) return null
        val host = ep.substring(0, idx).removePrefix("[").removeSuffix("]")
        if (host.isEmpty()) return null
        return host to port
    }

    // ---- split tunnel / live reconnect ----

    @Volatile
    private var appsCache: JSONArray? = null

    @Volatile
    private var appsCacheAt = 0L

    private fun listApps(force: Boolean = false): JSONArray {
        val now = System.currentTimeMillis()
        appsCache?.let { if (!force && now - appsCacheAt < APPS_TTL_MS) return it }
        val pm = context.packageManager
        val rows = ArrayList<Pair<String, String>>()
        for (ai in pm.getInstalledApplications(0)) {
            if (ai.packageName == context.packageName) continue
            val launchable = pm.getLaunchIntentForPackage(ai.packageName) != null
            val userApp = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0
            if (!launchable && !userApp) continue
            rows.add(ai.packageName to pm.getApplicationLabel(ai).toString())
        }
        rows.sortBy { it.second.lowercase() }
        val out = JSONArray()
        for ((pkg, label) in rows) out.put(JSONObject().put("pkg", pkg).put("label", label))
        appsCache = out
        appsCacheAt = now
        return out
    }

    private fun running(): Boolean = try {
        isRunning(JSONObject(Mobile.status()))
    } catch (_: Throwable) {
        false
    }

    private fun listRuApps(): JSONArray {
        val out = JSONArray()
        for ((pkg, label) in RuApps.installed(context)) {
            out.put(JSONObject().put("pkg", pkg).put("label", label))
        }
        return out
    }

    private fun effPreset(s: JSONObject): String {
        val per = store.profile(EngineHub.profileId)
            ?.optJSONObject("fields")?.optString("preset").orEmpty()
        val v = per.ifEmpty { s.optString("wisteria_preset", "stealth") }
        return when (v) { "fast", "balance", "stealth" -> v; else -> "stealth" }
    }

    private fun maybeReconnect(old: JSONObject, next: JSONObject) {
        if (!running()) return
        val splitChanged =
            old.optString("split_mode", "off") != next.optString("split_mode", "off") ||
                (old.optJSONArray("split_apps")?.toString() ?: "[]") !=
                (next.optJSONArray("split_apps")?.toString() ?: "[]")
        val routesChanged =
            old.optBoolean("no_bypass_ru", false) != next.optBoolean("no_bypass_ru", false) ||
                old.optString("wisteria_direct_cidrs") != next.optString("wisteria_direct_cidrs")
        val presetChanged = effPreset(old) != effPreset(next)
        val wisteriaChanged = EngineHub.profileType == "wisteria" && (
            old.optBoolean("quiet_health", false) != next.optBoolean("quiet_health", false) ||
                old.optBoolean("intls_shaping", true) != next.optBoolean("intls_shaping", true) ||
                old.optString("tls_fingerprint").trim() != next.optString("tls_fingerprint").trim() ||
                old.optString("remote_dns").trim() != next.optString("remote_dns").trim() ||
                old.optBoolean("no_auto_dns", false) != next.optBoolean("no_auto_dns", false) ||
                old.optBoolean("wisteria_l3_tun", false) != next.optBoolean("wisteria_l3_tun", false)
            )
        val boxSettings = listOf(
            "bypass_lan", "route_direct", "route_block", "remote_dns", "no_auto_dns",
            "log_level", "tun_stack", "tun_strict_route",
        )
        val usesBoxPipeline = EngineHub.profileType.isNotEmpty() && (
            EngineHub.profileType != "wisteria" || !old.optBoolean("wisteria_l3_tun", false)
            )
        val boxChanged = usesBoxPipeline &&
            boxSettings.any { old.optString(it) != next.optString(it) }
        if (splitChanged || routesChanged || presetChanged || wisteriaChanged || boxChanged) {
            EngineHub.appLog("настройки маршрутизации изменены — переподключение")
            reconnectService()
        }
    }

    private fun reconnectService() {
        val intent = Intent(context, WisteriaVpnService::class.java)
            .setAction(WisteriaVpnService.ACTION_RECONNECT)
        try {
            context.startService(intent)
        } catch (t: Throwable) {
            try {
                context.startForegroundService(intent)
            } catch (t2: Throwable) {
                EngineHub.appLog("переподключение: ${t2.message ?: t.message}")
            }
        }
    }

    fun connectActive() {
        val id = store.activeId()
        if (id.isEmpty()) {
            EngineHub.appLog("тайл: нет активного профиля — выберите его в приложении")
            return
        }
        connect(id)
    }

    fun importDeepLink(uri: String): JSONObject {
        val blank = JSONObject().put("added", JSONArray()).put("errors", JSONArray())
        if (uri.isBlank()) return blank
        val res = addLinks(uri)
        val added = res.optJSONArray("added")?.length() ?: 0
        EngineHub.appLog(if (added > 0) "deep link: профиль добавлен" else "deep link: ссылка не распознана")
        return res
    }

    fun toggleFromShortcut() {
        if (running()) {
            disconnect()
        } else {
            connectActive()
        }
    }

    fun connectFromShortcut(id: String) {
        if (store.profile(id) == null) {
            EngineHub.appLog("ярлык: профиль больше не существует")
            return
        }
        connect(id)
    }

    // ---- app self-update: APK from the public GitHub release ----

    private fun extractWisteriaFields(entry: JSONObject, presetOverride: String?): JSONObject {
        val fields = JSONObject()
        val linkLvl = entry.optString("lvl").trim().takeIf { it in listOf("fast", "balance", "stealth") }
        val effPreset = presetOverride?.takeIf { it in listOf("fast", "balance", "stealth") } ?: linkLvl
        if (!effPreset.isNullOrEmpty()) {
            fields.put("preset", effPreset)
        }
        entry.optJSONObject("obf")?.let { obf ->
            for (k in listOf(
                "min_pad", "max_pad", "mimic", "obf_mu", "obf_sigma",
                "jitter_us", "jitter_ms", "coalesce_ms", "filler_min",
                "filler_max", "filler_ratio", "dir_balance", "rekey", "pow",
            )) {
                val v = obf.optString(k).trim()
                if (v.isNotEmpty()) fields.put(k, v)
            }
        }
        val powTop = entry.optInt("pow", 0)
        if (powTop > 0 && !fields.has("pow")) {
            fields.put("pow", powTop.toString())
        }
        return fields
    }

    private fun splitVersion(v: String): Pair<List<Int>, List<String>> {
        val clean = v.trim().lowercase().removePrefix("v").substringBefore("+")
        val dash = clean.indexOf('-')
        val coreStr = if (dash >= 0) clean.substring(0, dash) else clean
        val preStr = if (dash >= 0) clean.substring(dash + 1) else ""
        val core = coreStr.split(".").map { part ->
            val digits = part.takeWhile { it in '0'..'9' }
            digits.toIntOrNull() ?: 0
        }
        val pre = if (preStr.isEmpty()) emptyList() else preStr.split(".")
        return core to pre
    }

    private fun cmpVersions(a: String, b: String): Int {
        val (ac, ap) = splitVersion(a)
        val (bc, bp) = splitVersion(b)
        for (i in 0 until maxOf(ac.size, bc.size)) {
            val x = ac.getOrNull(i) ?: 0
            val y = bc.getOrNull(i) ?: 0
            if (x != y) return x.compareTo(y)
        }
        if (ap.isEmpty() && bp.isEmpty()) return 0
        if (ap.isEmpty()) return 1 // stable release > prerelease
        if (bp.isEmpty()) return -1
        for (i in 0 until maxOf(ap.size, bp.size)) {
            val ai = ap.getOrNull(i) ?: return -1
            val bi = bp.getOrNull(i) ?: return 1
            val an = ai.toIntOrNull()
            val bn = bi.toIntOrNull()
            if (an != null && bn != null) {
                if (an != bn) return an.compareTo(bn)
            } else if ((an != null) != (bn != null)) {
                return if (an != null) -1 else 1
            } else if (ai != bi) {
                return ai.compareTo(bi)
            }
        }
        return 0
    }

    private fun latestAppRelease(): JSONObject =
        JSONObject(httpGet("https://api.github.com/repos/qqkane/wisteria-app/releases/latest", 1 shl 20, 15000))

    private fun checkAppUpdate(): JSONObject {
        val rel = latestAppRelease()
        val latest = rel.optString("tag_name", "").removePrefix("v")
        val htmlUrl = rel.optString("html_url", "").ifEmpty {
            if (latest.isNotEmpty()) "$RELEASES_URL/tag/v$latest" else "$RELEASES_URL/latest"
        }
        return JSONObject()
            .put("current", VERSION)
            .put("latest", latest)
            .put("has_update", cmpVersions(VERSION, latest) < 0)
            .put("url", htmlUrl)
    }

    private fun openReleasePage(target: String) {
        val clean = target.trim()
        val url = when {
            clean.startsWith("https://") || clean.startsWith("http://") -> clean
            clean.isNotEmpty() -> "$RELEASES_URL/tag/v${clean.removePrefix("v")}"
            else -> "$RELEASES_URL/latest"
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            liveActivity()?.startActivity(intent)
        }
    }

    internal class HttpResponse(val status: Int, val headers: Map<String, String>, val body: String)

    private fun httpGet(url: String, maxBytes: Int, timeoutMs: Int): String =
        httpGetWithHeaders(url, maxBytes, timeoutMs).body

    internal fun httpGetWithHeaders(
        url: String,
        maxBytes: Int,
        timeoutMs: Int,
        usePhysicalNet: Boolean = false,
        // The HWID triplet is for OUR subscription endpoint (peer device
        // binding), never for third parties: sending it to ipify/GitHub on
        // every unrelated GET leaked a stable device identifier.
        deviceHeaders: Boolean = false,
    ): HttpResponse {
        val targetUrl = URL(url)
        val conn = if (usePhysicalNet) {
            WisteriaVpnService.openPhysicalConnection(context, targetUrl)
        } else {
            targetUrl.openConnection() as HttpURLConnection
        }
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "WisteriaAndroid/$VERSION")
        conn.setRequestProperty("Accept", "*/*")
        if (deviceHeaders) {
            conn.setRequestProperty("X-Device-ID", store.deviceId())
            conn.setRequestProperty("X-Device-Name", store.deviceName())
            conn.setRequestProperty("X-Device-OS", store.deviceOs())
        }
        try {
            if (conn.responseCode == 403) {
                throw err("доступ запрещён (403) — возможно, превышен лимит устройств для этой ссылки")
            }
            if (conn.responseCode !in 200..299) throw err("HTTP ${conn.responseCode}")
            val headers = HashMap<String, String>()
            for ((k, v) in conn.headerFields) {
                if (k == null || v == null || v.isEmpty()) continue
                headers[k] = v[0]
            }
            val input = conn.inputStream
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var n: Int
            while (input.read(buf).also { n = it } > 0) {
                out.write(buf, 0, n)
                if (out.size() > maxBytes) {
                    val limit = if (maxBytes >= 1 shl 20) "${maxBytes shr 20} МБ" else "${maxBytes / 1024} КБ"
                    throw err("ответ больше $limit")
                }
            }
            return HttpResponse(conn.responseCode, headers, out.toString("UTF-8"))
        } finally {
            conn.disconnect()
        }
    }

    internal fun decodeSubBody(body: String): String {
        val trimmed = body.trim()
        if (trimmed.contains("://")) return trimmed
        val compact = trimmed.replace(Regex("\\s"), "")
        return try {
            String(SingboxLinks.b64decodeBytes(compact), Charsets.UTF_8)
        } catch (_: Exception) {
            throw err("подписка: не список ссылок и не base64")
        }
    }
}
