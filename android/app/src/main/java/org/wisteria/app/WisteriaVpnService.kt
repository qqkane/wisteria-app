package org.wisteria.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONArray
import org.json.JSONObject
import org.wisteria.mobile.Callback
import org.wisteria.mobile.Mobile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * VPN frontend for the two embedded Go engines. The wisteria engine gets
 * its tun fd upfront (Builder.establish() → Mobile.start); the sing-box
 * engine (vless/vmess/trojan/ss/hysteria2/tuic) asks for it itself through
 * Callback.onOpenTun once the box core boots. Both engines push
 * state/log events through EngineHub, which the webview bridge serves to
 * the shared frontend.
 *
 * The service tears everything down: the fds stay owned here, Go never
 * closes them. Every socket the engines open is bound to the VPN
 * interface unless the Protect / ProtectNet callback allows it out and
 * binds it to a physical network.
 */
class WisteriaVpnService : VpnService() {

    companion object {
        const val ACTION_CONNECT = "org.wisteria.app.CONNECT"
        const val ACTION_DISCONNECT = "org.wisteria.app.DISCONNECT"
        const val ACTION_RECONNECT = "org.wisteria.app.RECONNECT"
        const val EXTRA_PROFILE_ID = "profile_id"
        private const val CHANNEL_ID = "vpn"
        private const val NOTIF_ID = 1
        private const val TUN_ADDRESS = "10.8.0.2"
        private const val TUN_PREFIX = 24
        private const val TUN_ADDRESS6 = "fdfe:dcba:9876::1"
        private const val TUN_PREFIX6 = 126
        private const val TUN_MTU = 1400
        private const val DNS = DnsAuto.DEFAULT_DNS_HOST

        /**
         * Cap for `Builder.excludeRoute` prefixes: each one inflates the
         * LinkProperties parcel that ConnectivityService sends to
         * NetworkMonitor, and ~8664 RU prefixes push it past the Binder
         * limit (the network then never gets VALIDATED). 2000 keeps the
         * parcel far below 1 MB on every API level.
         */
        private const val MAX_EXCLUDED_ROUTES = 2000

        /**
         * Returns physical internet-capable networks in deterministic order:
         * validated networks first, then unvalidated fallback networks,
         * ordered by transport preference (Wi-Fi/Ethernet before Cellular)
         * and networkHandle so netIndex 0, 1, 2… map stably across dials.
         */
        @Suppress("DEPRECATION")
        fun physicalNetworks(cm: ConnectivityManager): List<Network> {
            data class Candidate(
                val net: Network,
                val validated: Boolean,
                val transportRank: Int,
                val handle: Long,
            )
            val list = ArrayList<Candidate>(4)
            try {
                for (n in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(n) ?: continue
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)) continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                    val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    val rank = when {
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 0
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 1
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
                        else -> 3
                    }
                    list.add(Candidate(n, validated, rank, n.networkHandle))
                }
            } catch (_: Throwable) {
            }
            list.sortWith(
                compareByDescending<Candidate> { it.validated }
                    .thenBy { it.transportRank }
                    .thenBy { it.handle }
            )
            return list.map { it.net }
        }

        /**
         * Selects the networks handed to VpnService.setUnderlyingNetworks:
         * prefer validated networks when at least one exists so a captive or
         * broken Wi-Fi does not taint the VPN while LTE is validated, falling
         * back to all internet-capable physical networks when ISP filtering
         * prevents OS validation probes.
         */
        fun underlyingCandidates(cm: ConnectivityManager, nets: List<Network>): List<Network> {
            val validated = nets.filter { n ->
                try {
                    cm.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                } catch (_: Throwable) {
                    false
                }
            }
            return if (validated.isNotEmpty()) validated else nets
        }

        /**
         * Opens an HTTP connection directly over the primary physical network
         * (bypassing any dead/reconnecting TUN interface) so subscription
         * refreshes succeed even while the tunnel is struggling to connect.
         */
        fun openPhysicalConnection(context: Context, url: URL): HttpURLConnection {
            try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val net = cm?.let { physicalNetworks(it).firstOrNull() }
                if (net != null) {
                    return net.openConnection(url) as HttpURLConnection
                }
            } catch (_: Throwable) {
            }
            return url.openConnection() as HttpURLConnection
        }
    }

    @Volatile
    private var tun: ParcelFileDescriptor? = null
    @Volatile
    private var boxTun: ParcelFileDescriptor? = null
    private var boxNetCallback: ConnectivityManager.NetworkCallback? = null

    private var wisteriaNetCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var lastActiveNetHandle: Long? = null
    private var lastUnderlyingHandles: List<Long>? = null
    private val underlyingLock = Any()
    @Volatile
    private var lastLinkSignature: String? = null
    @Volatile
    private var lastNetAvailable: Boolean = true
    @Volatile
    private var wasOffline: Boolean = false
    @Volatile
    private var netSwitchFuture: ScheduledFuture<*>? = null
    private val netSwitchLock = Any()

    @Volatile
    private var lastNotifText: String = ""

    private val executor = Executors.newSingleThreadExecutor()
    private var engineIsBox = false
    private var engineIsL4 = false

    private val engineLock = Any()
    private var starting = false
    private val stateLock = Any()
    private var teardownEpoch = 0L

    @Volatile
    private var sessionStartEpoch = 0L

    private val cancelEpoch = AtomicLong(0L)

    private val watchdogExec = Executors.newSingleThreadScheduledExecutor()
    private var watchdogFuture: ScheduledFuture<*>? = null
    private val backoffSecs = intArrayOf(1, 2, 4, 8, 16, 30)
    private var reconnectStep = 0

    private val reconnectQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private val tearingDownDepth = AtomicInteger(0)
    private val isTearingDown: Boolean get() = tearingDownDepth.get() > 0

    @Volatile
    private var userStopped = true

    private fun startWatchdog() {
        stopWatchdog()
        watchdogFuture = watchdogExec.scheduleWithFixedDelay({
            try {
                if (!userStopped) {
                    val st = JSONObject(Mobile.status()).optString("state")
                    val running = synchronized(stateLock) { tun != null || boxTun != null || engineIsBox || engineIsL4 }
                    if (running && (st == "disconnected" || st == "idle")) {
                        EngineHub.appLog("watchdog: движок упал (state=$st) — автопереподключение")
                        scheduleReconnect()
                    }
                }
            } catch (_: Throwable) {
            }
        }, 2000L, 2000L, TimeUnit.MILLISECONDS)
    }

    private fun stopWatchdog() {
        watchdogFuture?.cancel(false)
        watchdogFuture = null
    }

    private val autoTriedIds = java.util.Collections.synchronizedSet(HashSet<String>())

    private fun pickAutoCandidate(store: AndroidStore, excludeId: String = ""): JSONObject? {
        val arr = store.listProfiles()
        val list = ArrayList<Pair<Int, JSONObject>>(arr.length())
        for (i in 0 until arr.length()) {
            val p = arr.getJSONObject(i)
            val id = p.optString("id")
            if (id.isEmpty() || id == AndroidStore.AUTO_PROFILE_ID) continue
            list.add(i to p)
        }
        if (list.isEmpty()) return null
        fun tier(ms: Long): Int = when {
            ms > 0L -> 0
            ms == 0L -> 1
            else -> 2
        }
        list.sortWith { a, b ->
            val la = a.second.optLong("latency_ms", 0L)
            val lb = b.second.optLong("latency_ms", 0L)
            val ta = tier(la)
            val tb = tier(lb)
            if (ta != tb) ta.compareTo(tb)
            else if (ta == 0 && la != lb) la.compareTo(lb)
            else a.first.compareTo(b.first)
        }
        if (list.size == 1) return list[0].second
        for ((_, p) in list) {
            val id = p.optString("id")
            if (id != excludeId && !autoTriedIds.contains(id)) {
                autoTriedIds.add(id)
                return p
            }
        }
        autoTriedIds.clear()
        for ((_, p) in list) {
            val id = p.optString("id")
            if (id != excludeId) {
                autoTriedIds.add(id)
                return p
            }
        }
        val first = list[0].second
        autoTriedIds.add(first.optString("id"))
        return first
    }

    private fun scheduleReconnect() {
        if (userStopped) return
        if (!reconnectQueued.compareAndSet(false, true)) return
        val delay = backoffSecs[min(reconnectStep, backoffSecs.size - 1)]
        reconnectStep++
        val epoch = cancelEpoch.get()
        val failedId = EngineHub.profileId
        EngineHub.appLog("автопереподключение через ${delay}с (попытка $reconnectStep)")
        watchdogExec.schedule({
            if (userStopped) { reconnectQueued.set(false); return@schedule }
            executor.execute {
                if (userStopped) { reconnectQueued.set(false); return@execute }
                if (cancelEpoch.get() != epoch) { reconnectQueued.set(false); return@execute }
                val wasAuto = EngineHub.autoProfile
                teardown()
                if (wasAuto) {
                    val store = AndroidStore(this)
                    val next = pickAutoCandidate(store, failedId)
                    if (next != null) {
                        EngineHub.autoProfile = true
                        EngineHub.appLog("автопрофиль: переключаюсь на «${next.optString("name")}»")
                        connect(next.optString("id"), epoch, fgsRequired = false, keepAuto = true)
                        return@execute
                    }
                }
                connect("", epoch, fgsRequired = false, keepAuto = wasAuto)
            }
        }, delay.toLong(), TimeUnit.SECONDS)
    }

    private val callback = object : Callback {
        override fun onLog(line: String?) {
            try {
                EngineHub.coreLog(line ?: "")
            } catch (t: Throwable) {
                android.util.Log.w("WisteriaVpn", "onLog", t)
            }
        }

        override fun onState(state: String?) {
            try {
                if (state == "rejected") {
                    userStopped = true
                    EngineHub.updateEngineState("disconnected", 0, "Сервер отклонил рукопожатие")
                    EngineHub.pushEvent(
                        "state",
                        statusJson("disconnected", "Сервер отклонил рукопожатие — проверьте ключ или обновите ссылку"),
                    )
                    updateNotification("disconnected")
                    WisteriaTileService.refresh(this@WisteriaVpnService)
                    teardown(pushState = false)
                    stopSelf()
                    return
                }
                val eng = try {
                    JSONObject(Mobile.status())
                } catch (_: Throwable) {
                    JSONObject()
                }
                val attempt = eng.optInt("attempt", 0)
                val lastErr = eng.optString("last_err", "")
                val since = eng.optLong("since", 0L)
                val mapped = when (state) {
                    "connecting", "retrying", "no_network" -> "connecting"
                    "connected" -> "connected"
                    else -> "disconnected"
                }
                if (mapped == "connected") {
                    sessionStartEpoch = if (since > 0L) since else (System.currentTimeMillis() / 1000)
                } else {
                    sessionStartEpoch = 0L
                }
                EngineHub.updateEngineState(mapped, attempt, lastErr)
                if (!userStopped || mapped == "disconnected") {
                    EngineHub.pushEvent(
                        "state",
                        statusJson(
                            mapped,
                            error = if (mapped == "connecting" && lastErr.isNotEmpty()) lastErr else null,
                            attempt = attempt,
                            lastErr = lastErr,
                        ),
                    )
                }
                if (mapped == "connected") {
                    reconnectStep = 0
                    reconnectQueued.set(false)
                    runCatching {
                        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                        val nets = cm?.let { underlyingCandidates(it, physicalNetworks(it)) } ?: emptyList()
                        updateUnderlyingNetworks(nets)
                    }
                    WisteriaBridgeHolder.instance?.onConnectedCheckIP()
                }
                if (mapped == "connecting") reconnectQueued.set(false)
                updateNotification(mapped)
                WisteriaTileService.refresh(this@WisteriaVpnService)
                if (mapped == "disconnected" && !userStopped && !isTearingDown) scheduleReconnect()
            } catch (t: Throwable) {
                android.util.Log.w("WisteriaVpn", "onState", t)
            }
        }

        override fun protect(fd: Long): Boolean = try {
            this@WisteriaVpnService.protect(fd.toInt())
        } catch (_: Throwable) {
            false
        }

        override fun protectNet(fd: Long, netIndex: Int): Boolean = try {
            if (!this@WisteriaVpnService.protect(fd.toInt())) {
                false
            } else {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val nets = cm?.let { physicalNetworks(it) } ?: emptyList()
                when {
                    nets.isEmpty() -> netIndex == 0
                    netIndex < 0 || netIndex >= nets.size -> false
                    else -> {
                        // fromFd dups the fd and closes only the dup on exit,
                        // binding the underlying socket to the target physical
                        // network (e.g. Wi-Fi at 0, 4G LTE at 1) without closing
                        // Go's own descriptor.
                        ParcelFileDescriptor.fromFd(fd.toInt()).use { dup ->
                            nets[netIndex].bindSocket(dup.fileDescriptor)
                        }
                        true
                    }
                }
            }
        } catch (_: Throwable) {
            false
        }

        override fun onOpenTun(optionsJson: String?): Int {
            try {
                val opts = try { JSONObject(optionsJson ?: "{}") } catch (_: Exception) { JSONObject() }
                // Wisteria L4 bypasses RU/custom CIDRs inside sing-box (see
                // startWisteriaL4), never via Builder.excludeRoute: ~8664
                // excluded prefixes make the LinkProperties parcel exceed
                // the Binder limit, ConnectivityService fails to notify
                // NetworkMonitor and the VPN network never becomes VALIDATED.
                val isWisteriaL4 = EngineHub.profileType == "wisteria"
                synchronized(stateLock) {
                    if (isTearingDown || userStopped) return -1
                    val builder = Builder()
                        .setSession(EngineHub.profileName.ifEmpty { "Wisteria" })
                        .setMtu(opts.optInt("mtu", TUN_MTU))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
                    for (key in listOf("inet4", "inet6")) {
                        val arr = opts.optJSONArray(key) ?: continue
                        for (i in 0 until arr.length()) {
                            val cidr = arr.optString(i)
                            val slash = cidr.lastIndexOf('/')
                            if (slash <= 0) continue
                            val addr = cidr.substring(0, slash)
                            val bits = cidr.substring(slash + 1).toIntOrNull() ?: continue
                            builder.addAddress(addr, bits)
                        }
                    }
                    val routes = opts.optJSONArray("routes")
                    if (routes != null && routes.length() > 0) {
                        for (i in 0 until routes.length()) {
                            val cidr = routes.optString(i)
                            val slash = cidr.lastIndexOf('/')
                            if (slash <= 0) continue
                            val addr = cidr.substring(0, slash)
                            val bits = cidr.substring(slash + 1).toIntOrNull() ?: continue
                            builder.addRoute(addr, bits)
                        }
                    } else {
                        builder.addRoute("0.0.0.0", 0)
                    }
                    // In L4 Wisteria mode, point Android's TUN DNS to 172.19.0.2
                    // (not 8.8.8.8) so Private DNS Auto probes 172.19.0.2:853,
                    // gets rejected immediately by sing-box, and falls back to
                    // plain DNS on :53 intercepted by hijack-dns.
                    builder.addDnsServer(
                        if (isWisteriaL4) SingboxLinks.WISTERIA_L4_TUN_DNS else tunDns()
                    )
                    applySplitApps(builder)
                    val pfd = builder.establish() ?: return -1
                    if (isTearingDown || userStopped) {
                        runCatching { pfd.close() }
                        return -1
                    }
                    boxTun = pfd
                    return pfd.fd
                }
            } catch (t: Throwable) {
                android.util.Log.w("WisteriaVpn", "onOpenTun", t)
                EngineHub.coreLog("tun: ${t.message ?: t.javaClass.simpleName}")
                return -1
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        EngineHub.init(applicationContext)
        RuRoutes.warmUp(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                // Ensure FGS contract is satisfied synchronously if started via
                // startForegroundService(), and bump cancelEpoch immediately
                // before aborting any in-flight connect(). Final teardown and
                // stopSelf(startId) are serialized on executor and guarded by
                // disconnectEpoch so a fast Disconnect -> Connect cannot be
                // killed by the previous disconnect.
                tryStartForeground("disconnected")
                userStopped = true
                EngineHub.autoProfile = false
                autoTriedIds.clear()
                val disconnectEpoch = cancelEpoch.incrementAndGet()
                stopWatchdog()
                Thread(Runnable {
                    if (cancelEpoch.get() != disconnectEpoch || !userStopped) return@Runnable
                    runCatching { Mobile.stop() }
                    if (cancelEpoch.get() != disconnectEpoch || !userStopped) return@Runnable
                    runCatching { Mobile.boxStop() }
                    try {
                        executor.execute {
                            if (cancelEpoch.get() != disconnectEpoch || !userStopped) return@execute
                            teardown()
                            if (cancelEpoch.get() == disconnectEpoch && userStopped) {
                                stopSelf(startId)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }, "wisteria-disconnect").apply { isDaemon = true }.start()
            }
            ACTION_RECONNECT -> {
                val epoch = cancelEpoch.incrementAndGet()
                tryStartForeground(currentStatusWord())
                executor.execute {
                    if (userStopped || cancelEpoch.get() != epoch) {
                        if (userStopped) stopSelf(startId)
                        return@execute
                    }
                    teardown(pushState = true, keepForeground = true)
                    connect("", epoch, fgsRequired = false)
                }
            }
            else -> {
                val id = intent?.getStringExtra(EXTRA_PROFILE_ID).orEmpty()
                val epoch = cancelEpoch.incrementAndGet()
                val fgsRequired = intent != null
                if (fgsRequired) {
                    // Satisfy Android's 5 s startForegroundService() contract
                    // synchronously before queuing onto executor, which may be
                    // busy in a previous connect/teardown/RuRoutes parse.
                    tryStartForeground(currentStatusWord())
                }
                executor.execute { connect(id, epoch, fgsRequired) }
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        userStopped = true
        cancelEpoch.incrementAndGet()
        stopWatchdog()
        executor.execute {
            teardown()
            stopSelf()
        }
    }

    override fun onDestroy() {
        userStopped = true
        cancelEpoch.incrementAndGet()
        stopWatchdog()
        synchronized(netSwitchLock) {
            netSwitchFuture?.cancel(false)
            netSwitchFuture = null
        }
        unregisterWisteriaNetworkMonitor()
        unregisterBoxNetworkMonitor()
        watchdogExec.shutdownNow()
        executor.shutdownNow()
        // Never block the main thread on engineLock (connect/boxStart may hold
        // it briefly); finish engine stop and fd teardown off-thread.
        Thread({
            teardown(pushState = false)
        }, "wisteria-destroy").apply { isDaemon = true }.start()
        super.onDestroy()
    }

    private fun connect(profileIdParam: String, myCancelEpoch: Long, fgsRequired: Boolean = true, keepAuto: Boolean = false) {
        if (cancelEpoch.get() != myCancelEpoch) return
        val store = AndroidStore(this)
        val rawTarget = profileIdParam.ifEmpty {
            store.activeId().ifEmpty { EngineHub.profileId }
        }
        val targetId = if (rawTarget == AndroidStore.AUTO_PROFILE_ID) {
            autoTriedIds.clear()
            val picked = pickAutoCandidate(store)
            if (picked != null) {
                EngineHub.autoProfile = true
                EngineHub.appLog("автопрофиль: выбран «${picked.optString("name")}»")
                picked.optString("id")
            } else {
                ""
            }
        } else {
            EngineHub.autoProfile = keepAuto
            if (!keepAuto) autoTriedIds.clear()
            rawTarget
        }

        var switchFrom: String? = null
        var myEpoch: Long = synchronized(stateLock) {
            when {
                starting -> -1L
                tun != null || boxTun != null || engineIsBox || engineIsL4 -> {
                    if (targetId.isNotEmpty() && targetId == EngineHub.profileId) {
                        -1L
                    } else {
                        switchFrom = EngineHub.profileId
                        starting = true
                        teardownEpoch
                    }
                }
                else -> {
                    starting = true
                    teardownEpoch
                }
            }
        }
        if (myEpoch < 0L) {
            if (!tryStartForeground(currentStatusWord()) && fgsRequired) {
                stopSelf()
            }
            return
        }
        if (!tryStartForeground() && fgsRequired) {
            synchronized(stateLock) { starting = false }
            EngineHub.appLog("подключение: приложение в фоне — откройте его и повторите")
            abortSession(null, "приложение в фоне — откройте его для подключения")
            return
        }
        try {
            if (switchFrom != null) {
                if (cancelEpoch.get() != myCancelEpoch) return
                EngineHub.appLog("переключение профиля — перезапуск сессии")
                teardown(pushState = true, keepForeground = true)
                myEpoch = synchronized(stateLock) { teardownEpoch }
            }

            val id = targetId
            val profile = store.profile(id)
                ?: run {
                    EngineHub.appLog("подключение: профиль не найден")
                    abortSession("", "профиль не найден")
                    return
                }

            if (cancelEpoch.get() != myCancelEpoch) return

            synchronized(engineLock) {
                if (cancelEpoch.get() != myCancelEpoch) return

                userStopped = false
                sessionStartEpoch = 0L
                reconnectStep = 0
                reconnectQueued.set(false)

                if (profile.optString("type") == "wisteria") {
                    startWisteria(profile, myEpoch)
                } else {
                    startBox(profile, myEpoch)
                }
            }
        } catch (e: Throwable) {
            android.util.Log.d("WisteriaVpn", "connect failed", e)
            EngineHub.appLog("подключение не удалось: ${trimErr(e.message)}")
            abortSession("", trimErr(e.message) ?: e.javaClass.simpleName)
        } finally {
            synchronized(stateLock) { starting = false }
        }
    }

    private fun abortSession(type: String?, message: String) {
        userStopped = true
        sessionStartEpoch = 0
        stopWatchdog()
        EngineHub.updateEngineState("disconnected", 0, message)
        EngineHub.pushEvent("state", statusJson("disconnected", message, type))
        WisteriaTileService.refresh(this)
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    private fun epochChanged(myEpoch: Long): Boolean =
        synchronized(stateLock) { teardownEpoch != myEpoch }

    private fun presetOf(profile: JSONObject, settings: JSONObject): String {
        val per = profile.optJSONObject("fields")?.optString("preset").orEmpty()
        val v = per.ifEmpty { settings.optString("wisteria_preset", "stealth") }
        return when (v) { "fast", "balance", "stealth" -> v; else -> "stealth" }
    }

    private fun buildWisteriaConfig(profile: JSONObject, settings: JSONObject): JSONObject {
        val cfg = JSONObject()
            .put("priv", profile.optString("client_priv"))
            .put("name", profile.optString("name"))
            .put("preset", presetOf(profile, settings))
            .put("servers", TlsTransport.engineServers(profile))
            .put("quietHealth", settings.optBoolean("quiet_health"))
            .put("intlsShaping", settings.optBoolean("intls_shaping"))
        settings.optString("tls_fingerprint").trim().takeIf { it.isNotEmpty() }?.let {
            cfg.put("tlsFingerprint", it)
        }
        profile.optJSONObject("fields")?.let { fields ->
            fields.optString("min_pad").toIntOrNull()?.takeIf { it > 0 }?.let { cfg.put("min_pad", it) }
            fields.optString("max_pad").toIntOrNull()?.takeIf { it > 0 }?.let { cfg.put("max_pad", it) }
            fields.optString("mimic").toIntOrNull()?.takeIf { it != 0 }?.let { cfg.put("mimic", it) }
            fields.optString("obf_mu").toDoubleOrNull()?.takeIf { it != 0.0 }?.let { cfg.put("obf_mu", it) }
            fields.optString("obf_sigma").toDoubleOrNull()?.takeIf { it != 0.0 }?.let { cfg.put("obf_sigma", it) }
            fields.optString("pow").toIntOrNull()?.takeIf { it > 0 }?.let { cfg.put("pow", it) }
        }
        return cfg
    }

    private fun startWisteria(profile: JSONObject, myEpoch: Long) {
        val settings = AndroidStore(this).settings()
        val useLegacyL3 = settings.optBoolean("wisteria_l3_tun", false)
        if (!useLegacyL3) {
            startWisteriaL4(profile, settings, myEpoch)
            return
        }
        val bypassRU = !settings.optBoolean("no_bypass_ru", false)
        val customCidrs = settings.optString("wisteria_direct_cidrs")
        val canExclude = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        var exclusions: List<android.net.IpPrefix> = if (canExclude) {
            val out = ArrayList<android.net.IpPrefix>(8000)
            if (bypassRU) out.addAll(RuRoutes.ipv4(this))
            out.addAll(RuRoutes.parseList(customCidrs))
            out
        } else {
            emptyList()
        }
        // The full RU list (~8664 prefixes) is too big for the LinkProperties
        // parcel: ConnectivityService then fails with TransactionTooLargeException
        // notifying NetworkMonitor and the VPN network never becomes VALIDATED.
        // L3 has no in-engine bypass, so drop the exclusions instead of
        // breaking connectivity (L4 carries the bypass in sing-box).
        if (exclusions.size > MAX_EXCLUDED_ROUTES) {
            EngineHub.appLog(
                "маршрутизация: ${exclusions.size} исключений слишком много для Android " +
                    "($MAX_EXCLUDED_ROUTES) — обход подсетей отключён, иначе сеть не пройдёт валидацию"
            )
            exclusions = emptyList()
        }
        if (!canExclude && (bypassRU || customCidrs.isNotBlank())) {
            EngineHub.appLog(
                "маршрутизация: обход по подсетям требует Android 13+ " +
                    "(на этом устройстве весь трафик идёт в туннель)"
            )
        }

        fun buildBuilder(useExclusions: Boolean): Builder {
            val b = Builder()
                .addAddress(TUN_ADDRESS, TUN_PREFIX)
                .addAddress(TUN_ADDRESS6, TUN_PREFIX6)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer(tunDns())
                .setMtu(TUN_MTU)
                .setSession(profile.optString("name").ifEmpty { "Wisteria" })
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) b.setMetered(false)
            applySplitApps(b)
            if (useExclusions) {
                for (prefix in exclusions) {
                    try {
                        b.excludeRoute(prefix)
                    } catch (e: Exception) {
                        android.util.Log.w("WisteriaVpn", "excludeRoute $prefix", e)
                    }
                }
            }
            return b
        }

        val started = System.currentTimeMillis()
        val fd = establishGuarded(::buildBuilder)
        if (fd == null) {
            EngineHub.appLog("VpnService.establish() вернул null — согласие на VPN отозвано?")
            abortSession("wisteria", "VpnService: согласие на VPN не выдано")
            return
        }
        if (exclusions.isNotEmpty()) {
            EngineHub.appLog(
                "маршрутизация: ${exclusions.size} подсетей идут напрямую " +
                    "(${System.currentTimeMillis() - started} мс)"
            )
        }
        synchronized(stateLock) {
            engineIsBox = false
            engineIsL4 = false
            tun = fd
        }
        EngineHub.resetDiag()
        EngineHub.profileId = profile.optString("id")
        EngineHub.profileName = profile.optString("name")
        EngineHub.profileType = "wisteria"
        EngineHub.updateEngineState("connecting", 1, "")
        EngineHub.appLog("подключение к «${EngineHub.profileName}» (L3 TUN)…")

        val cfg = buildWisteriaConfig(profile, settings)

        EngineHub.pushEvent("state", statusJson("connecting", attempt = 1))
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val nets = cm?.let { physicalNetworks(it) } ?: emptyList()
            val hasNet = nets.isNotEmpty()
            lastNetAvailable = hasNet
            wasOffline = !hasNet
            runCatching {
                val underlying = cm?.let { underlyingCandidates(it, nets) } ?: emptyList()
                updateUnderlyingNetworks(underlying, force = true)
            }
            Mobile.setNetworkAvailable(hasNet)
            Mobile.start(cfg.toString(), fd.fd.toLong(), callback)
            registerWisteriaNetworkMonitor()
            if (epochChanged(myEpoch)) {
                EngineHub.appLog("отмена пришла во время запуска — останавливаю")
                teardown(pushState = true)
                stopSelf()
            } else {
                startWatchdog()
            }
        } catch (e: Exception) {
            EngineHub.coreLog("start failed: ${e.message}")
            teardown(pushState = false)
            abortSession("wisteria", trimErr(e.message) ?: e.javaClass.simpleName)
        }
    }

    private fun startWisteriaL4(profile: JSONObject, settings: JSONObject, myEpoch: Long) {
        val name = profile.optString("name").ifEmpty { "Wisteria" }
        // RU bypass + custom direct CIDRs go into sing-box as an ip_cidr ->
        // direct rule, not into Builder.excludeRoute (see onOpenTun).
        val ruDirectIps = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (!settings.optBoolean("no_bypass_ru", false)) {
                ruDirectIps.addAll(RuRoutes.ipv4Cidrs(this))
            }
            ruDirectIps.addAll(RuRoutes.cidrStrings(RuRoutes.parseList(settings.optString("wisteria_direct_cidrs"))))
        } else if (!settings.optBoolean("no_bypass_ru", false) ||
            settings.optString("wisteria_direct_cidrs").isNotBlank()
        ) {
            EngineHub.appLog(
                "маршрутизация: обход по подсетям требует Android 13+ " +
                    "(на этом устройстве весь трафик идёт в туннель)"
            )
        }
        val directDns = if (!settings.optBoolean("no_auto_dns", false)) {
            DnsAuto.selectDirectDns(onLog = { EngineHub.appLog(it) })
        } else {
            DnsAuto.DEFAULT_DNS_HOST
        }
        val boxCfg = try {
            SingboxLinks.buildWisteriaL4Config(
                name,
                settings,
                cachePath = "${filesDir.absolutePath}/cache.db",
                rulesetPaths = Rulesets.paths(this),
                ruDirectIps = ruDirectIps,
                directDns = directDns,
            )
        } catch (e: Exception) {
            EngineHub.appLog("конфиг L4: ${e.message}")
            abortSession("wisteria", "конфиг L4: ${trimErr(e.message)}")
            return
        }
        if (ruDirectIps.isNotEmpty()) {
            EngineHub.appLog("маршрутизация: ${ruDirectIps.size} подсетей идут напрямую через sing-box")
        }
        synchronized(stateLock) {
            engineIsBox = false
            engineIsL4 = true
        }
        EngineHub.resetDiag()
        EngineHub.profileId = profile.optString("id")
        EngineHub.profileName = name
        EngineHub.profileType = "wisteria"
        EngineHub.updateEngineState("connecting", 1, "")
        EngineHub.appLog("подключение к «${EngineHub.profileName}» (экспериментальный режим L4 TUN: sing-box → SOCKS5)…")

        val cfg = buildWisteriaConfig(profile, settings)

        EngineHub.pushEvent("state", statusJson("connecting", attempt = 1))
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val nets = cm?.let { physicalNetworks(it) } ?: emptyList()
            val hasNet = nets.isNotEmpty()
            lastNetAvailable = hasNet
            wasOffline = !hasNet
            runCatching {
                val underlying = cm?.let { underlyingCandidates(it, nets) } ?: emptyList()
                updateUnderlyingNetworks(underlying, force = true)
            }
            Mobile.setNetworkAvailable(hasNet)
            Mobile.startL4(cfg.toString(), boxCfg, callback)
            registerBoxNetworkMonitor(notifyWisteria = true)
            if (epochChanged(myEpoch)) {
                EngineHub.appLog("отмена пришла во время запуска — останавливаю")
                teardown(pushState = true)
                stopSelf()
            } else {
                startWatchdog()
            }
        } catch (e: Exception) {
            EngineHub.coreLog("startL4 failed: ${e.message}")
            teardown(pushState = false)
            abortSession("wisteria", trimErr(e.message) ?: e.javaClass.simpleName)
        }
    }

    private fun isBinderOverflow(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is android.os.TransactionTooLargeException) return true
            val m = (cur.message ?: "").lowercase()
            if (m.contains("transactiontoolarge") || m.contains("too many routes") ||
                m.contains("too many addresses") || m.contains("too large")
            ) return true
            cur = cur.cause
        }
        return false
    }

    private fun establishGuarded(build: (Boolean) -> Builder): ParcelFileDescriptor? = try {
        build(true).establish()
    } catch (t: Throwable) {
        if (!isBinderOverflow(t)) throw t
        EngineHub.appLog(
            "маршрутизация: список исключений слишком велик для системы " +
                "(${t.javaClass.simpleName}) — поднимаю туннель без обхода подсетей"
        )
        android.util.Log.w("WisteriaVpn", "establish with exclusions failed, retrying plain", t)
        build(false).establish()
    }

    private fun startBox(profile: JSONObject, myEpoch: Long) {
        val raw = profile.optString("raw")
        val name = profile.optString("name").ifEmpty { "Wisteria" }
        val boxSettings = AndroidStore(this).settings()
        val directDns = if (!boxSettings.optBoolean("no_auto_dns", false)) {
            DnsAuto.selectDirectDns(onLog = { EngineHub.appLog(it) })
        } else {
            DnsAuto.DEFAULT_DNS_HOST
        }
        val config = try {
            SingboxLinks.buildConfig(
                raw,
                name,
                boxSettings,
                cachePath = "${filesDir.absolutePath}/cache.db",
                rulesetPaths = Rulesets.paths(this),
                directDns = directDns,
            )
        } catch (e: Exception) {
            EngineHub.appLog("профиль повреждён: ${e.message}")
            abortSession(profile.optString("type"), "профиль повреждён: ${trimErr(e.message)}")
            return
        }
        engineIsBox = true
        EngineHub.resetDiag()
        EngineHub.profileId = profile.optString("id")
        EngineHub.profileName = name
        EngineHub.profileType = profile.optString("type")
        EngineHub.updateEngineState("connecting", 1, "")
        EngineHub.appLog("подключение к «$name» (${EngineHub.profileType}, sing-box ${boxVersion()})…")
        EngineHub.pushEvent("state", statusJson("connecting", attempt = 1))
        try {
            Mobile.boxStart(config, callback)
            registerBoxNetworkMonitor()
            if (epochChanged(myEpoch)) {
                EngineHub.appLog("отмена пришла во время запуска — останавливаю")
                teardown(pushState = true)
                stopSelf()
            } else {
                startWatchdog()
            }
        } catch (e: Exception) {
            EngineHub.coreLog("sing-box: ${e.message}")
            teardown(pushState = false)
            abortSession(EngineHub.profileType, trimErr(e.message) ?: e.javaClass.simpleName)
        }
    }

    private fun boxVersion(): String =
        try { Mobile.boxVersion() } catch (_: Throwable) { "-" }

    private fun trimErr(msg: String?): String? {
        val m = msg?.trim().orEmpty()
        if (m.isEmpty()) return null
        return if (m.length <= 160) m else m.take(157) + "…"
    }

    private fun physicalNetwork(cm: ConnectivityManager): Network? =
        physicalNetworks(cm).firstOrNull()

    private fun nonVpnNetworkRequest(): NetworkRequest =
        NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

    private fun registerBoxNetworkMonitor(notifyWisteria: Boolean = false) {
        unregisterBoxNetworkMonitor()
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (notifyWisteria) {
            val initialNet = try { physicalNetwork(cm) } catch (_: Throwable) { null }
            lastActiveNetHandle = initialNet?.networkHandle
            lastLinkSignature = initialNet?.let { linkSignature(cm, it) }
        }

        fun reportDefault() {
            if (userStopped || isTearingDown) return
            val nets = try {
                physicalNetworks(cm)
            } catch (_: Throwable) {
                emptyList()
            }
            val hasNet = nets.isNotEmpty()
            runCatching {
                updateUnderlyingNetworks(if (hasNet) underlyingCandidates(cm, nets) else emptyList())
            }
            if (notifyWisteria) {
                if (hasNet != lastNetAvailable) {
                    lastNetAvailable = hasNet
                    runCatching { Mobile.setNetworkAvailable(hasNet) }
                }
                if (!hasNet) {
                    wasOffline = true
                    lastActiveNetHandle = null
                    lastLinkSignature = null
                } else {
                    val primary = nets.first()
                    val currentHandle = primary.networkHandle
                    val currentSig = linkSignature(cm, primary)
                    val recoveredFromOffline = wasOffline
                    wasOffline = false
                    val changed = recoveredFromOffline ||
                        (lastActiveNetHandle != null && (currentHandle != lastActiveNetHandle || currentSig != lastLinkSignature))
                    lastActiveNetHandle = currentHandle
                    lastLinkSignature = currentSig
                    if (recoveredFromOffline) {
                        runCatching { Mobile.kickRetry() }
                    } else if (changed) {
                        val engState = try {
                            JSONObject(Mobile.status()).optString("state")
                        } catch (_: Throwable) {
                            ""
                        }
                        if (engState != "connected") {
                            runCatching { Mobile.kickRetry() }
                        }
                    }
                }
            }
            val active = nets.firstOrNull() ?: run {
                runCatching { Mobile.boxUpdateDefaultInterface("", -1, false, false) }
                return
            }
            val name = cm.getLinkProperties(active)?.interfaceName
            if (name.isNullOrEmpty()) {
                runCatching { Mobile.boxUpdateDefaultInterface("", -1, false, false) }
                return
            }
            val idx = try {
                java.net.NetworkInterface.getByName(name)?.index ?: -1
            } catch (_: Exception) { -1 }
            val caps = cm.getNetworkCapabilities(active)
            val expensive =
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
            runCatching { Mobile.boxUpdateDefaultInterface(name, idx, expensive, false) }
        }

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                reportDefault()
            }

            override fun onLost(network: Network) {
                reportDefault()
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                reportDefault()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                reportDefault()
            }
        }
        boxNetCallback = cb
        try {
            cm.registerNetworkCallback(nonVpnNetworkRequest(), cb)
            reportDefault()
        } catch (e: Exception) {
            EngineHub.coreLog("network monitor: ${e.message}")
        }
    }

    private fun unregisterBoxNetworkMonitor() {
        boxNetCallback?.let {
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(it)
            } catch (_: Throwable) {
            }
        }
        boxNetCallback = null
        synchronized(underlyingLock) {
            lastUnderlyingHandles = null
        }
    }

    private fun updateUnderlyingNetworks(nets: List<Network>, force: Boolean = false) {
        val handles = nets.map { it.networkHandle }
        synchronized(underlyingLock) {
            if (!force && handles == lastUnderlyingHandles) return
            lastUnderlyingHandles = handles
            // Empty array explicitly tells Android the VPN currently has no
            // backing network (passing null would mean "inherit system default").
            setUnderlyingNetworks(nets.toTypedArray())
        }
    }

    /**
     * Stable identity of the active physical network: transport type,
     * interface name, IPv4 addresses and IPv4 default gateway. Intentionally
     * excludes ephemeral IPv6 SLAAC/RA addresses, full route tables and DNS
     * lists so routine LTE/Wi-Fi link-property ticks do not trigger full VPN
     * teardowns and reconnect storms.
     */
    private fun linkSignature(cm: ConnectivityManager, net: Network): String {
        val lp = try { cm.getLinkProperties(net) } catch (_: Throwable) { null } ?: return ""
        val caps = try { cm.getNetworkCapabilities(net) } catch (_: Throwable) { null }
        val transport = when {
            caps == null -> "u"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "e"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "w"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "c"
            else -> "o"
        }
        val ifName = lp.interfaceName.orEmpty()
        val ipv4Addrs = lp.linkAddresses
            .mapNotNull { la ->
                val a = la.address
                if (a is java.net.Inet4Address && !a.isLoopbackAddress) "${a.hostAddress}/${la.prefixLength}" else null
            }
            .sorted()
            .joinToString(",")
        val ipv4DefaultGw = lp.routes
            .filter { r ->
                r.isDefaultRoute && (r.gateway is java.net.Inet4Address || r.destination?.address is java.net.Inet4Address)
            }
            .map { r -> r.gateway?.hostAddress.orEmpty() }
            .sorted()
            .joinToString(",")
        return "$transport|$ifName|$ipv4Addrs|$ipv4DefaultGw"
    }

    /**
     * Physical-network watchdog for the native wisteria engine. Watches
     * availability, capability validation (captive-portal / Wi-Fi without
     * internet while 4G LTE is up) and interface/IPv4 changes:
     *  - updates VpnService.setUnderlyingNetworks so system/apps see the real
     *    backing network capabilities;
     *  - when all physical networks disappear, pauses Go's dial loop via
     *    Mobile.setNetworkAvailable(false) and marks offline so recovery
     *    re-establishes a dead session;
     *  - when a better/different physical network or IPv4 link change
     *    appears while connecting, calls Mobile.kickRetry();
     *  - when an already-connected session's underlying network switches or
     *    recovers from offline, rebuilds the session after a 600 ms debounce.
     */
    private fun registerWisteriaNetworkMonitor() {
        unregisterWisteriaNetworkMonitor()
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val initialNet = try { physicalNetwork(cm) } catch (_: Throwable) { null }
        lastActiveNetHandle = initialNet?.networkHandle
        lastLinkSignature = initialNet?.let { linkSignature(cm, it) }
        wasOffline = initialNet == null
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onNetworkChanged()
            override fun onLost(network: Network) = onNetworkChanged()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = onNetworkChanged()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = onNetworkChanged()

            private fun onNetworkChanged() {
                if (userStopped || isTearingDown) return
                val nets = try {
                    physicalNetworks(cm)
                } catch (_: Throwable) {
                    emptyList()
                }
                val hasNet = nets.isNotEmpty()
                runCatching {
                    val underlying = if (hasNet) underlyingCandidates(cm, nets) else emptyList()
                    updateUnderlyingNetworks(underlying)
                }
                if (hasNet != lastNetAvailable) {
                    lastNetAvailable = hasNet
                    try {
                        Mobile.setNetworkAvailable(hasNet)
                    } catch (_: Throwable) {
                    }
                }
                if (!hasNet) {
                    wasOffline = true
                    lastActiveNetHandle = null
                    lastLinkSignature = null
                    synchronized(netSwitchLock) {
                        netSwitchFuture?.cancel(false)
                        netSwitchFuture = null
                    }
                    return
                }
                val primary = nets.first()
                val currentHandle = primary.networkHandle
                val currentSig = linkSignature(cm, primary)
                val recoveredFromOffline = wasOffline
                wasOffline = false
                if (!recoveredFromOffline && currentHandle == lastActiveNetHandle && currentSig == lastLinkSignature) return
                lastActiveNetHandle = currentHandle
                lastLinkSignature = currentSig

                val engState = try {
                    JSONObject(Mobile.status()).optString("state")
                } catch (_: Throwable) {
                    ""
                }
                if (engState != "connected") {
                    try {
                        Mobile.kickRetry()
                    } catch (_: Throwable) {
                    }
                    return
                }

                synchronized(netSwitchLock) {
                    netSwitchFuture?.cancel(false)
                    netSwitchFuture = try {
                        watchdogExec.schedule({
                            executor.execute {
                                if (userStopped || isTearingDown) return@execute
                                val epoch = cancelEpoch.get()
                                val wasAuto = EngineHub.autoProfile
                                EngineHub.appLog("сеть изменилась — переподключение")
                                reconnectStep = 0
                                reconnectQueued.set(false)
                                teardown(pushState = true, keepForeground = true)
                                connect("", epoch, fgsRequired = false, keepAuto = wasAuto)
                            }
                        }, 600L, TimeUnit.MILLISECONDS)
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
        }
        wisteriaNetCallback = cb
        try {
            cm.registerNetworkCallback(nonVpnNetworkRequest(), cb)
        } catch (e: Exception) {
            EngineHub.coreLog("network monitor: ${e.message}")
        }
    }

    private fun unregisterWisteriaNetworkMonitor() {
        wisteriaNetCallback?.let {
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(it)
            } catch (_: Throwable) {
            }
        }
        wisteriaNetCallback = null
        lastActiveNetHandle = null
        synchronized(underlyingLock) {
            lastUnderlyingHandles = null
        }
        lastLinkSignature = null
        wasOffline = false
        synchronized(netSwitchLock) {
            netSwitchFuture?.cancel(false)
            netSwitchFuture = null
        }
    }

    private fun teardown(pushState: Boolean = true, keepForeground: Boolean = false) {
        stopWatchdog()
        tearingDownDepth.incrementAndGet()
        try {
            // Cancel any in-flight Go dial/handshake/pump immediately without
            // waiting on engineLock if connect() is still running.
            runCatching { Mobile.stop() }
            runCatching { Mobile.boxStop() }
            synchronized(engineLock) {
                val (wasBox, boxFd, tunFd) = synchronized(stateLock) {
                    teardownEpoch++
                    val snap = Triple(engineIsBox, boxTun, tun)
                    boxTun = null
                    engineIsBox = false
                    engineIsL4 = false
                    tun = null
                    snap
                }
                EngineHub.profileId = ""
                EngineHub.profileName = ""
                EngineHub.profileType = ""
                EngineHub.autoProfile = false
                EngineHub.updateEngineState("disconnected", 0, "")
                sessionStartEpoch = 0
                lastNotifText = ""
                if (pushState) EngineHub.pushEvent("state", statusJson("disconnected"))
                WisteriaTileService.refresh(this)
                unregisterBoxNetworkMonitor()
                unregisterWisteriaNetworkMonitor()
                if (wasBox) {
                    runCatching { Mobile.boxStop() }
                } else {
                    runCatching { Mobile.stop() }
                }
                runCatching { boxFd?.close() }
                runCatching { tunFd?.close() }
                if (!keepForeground) {
                    try {
                        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    } catch (_: Throwable) {
                    }
                }
            }
        } finally {
            tearingDownDepth.decrementAndGet()
        }
    }

    private fun statusJson(
        state: String,
        error: String? = null,
        type: String? = null,
        attempt: Int = 0,
        lastErr: String = "",
    ): JSONObject =
        WisteriaBridge.staticStatusJson(
            state,
            type ?: if (state == "disconnected") "" else EngineHub.profileType,
            error,
            sessionStartEpoch,
            attempt,
            lastErr,
        )

    private fun currentStatusWord(): String = try {
        when (JSONObject(Mobile.status()).optString("state")) {
            "connected" -> "connected"
            else -> "connecting"
        }
    } catch (_: Throwable) {
        "connecting"
    }

    private fun applySplitApps(builder: Builder) {
        val s = AndroidStore(this).settings()
        val mode = s.optString("split_mode", "off")
        if (mode != "bypass" && mode != "only") return
        val arr = s.optJSONArray("split_apps") ?: JSONArray()
        if (mode == "only" && arr.length() == 0) {
            EngineHub.appLog("split-tunnel: «только выбранные» с пустым списком — весь трафик идёт в туннель")
            return
        }
        var added = 0
        for (i in 0 until arr.length()) {
            val pkg = arr.optString(i)
            if (pkg.isEmpty() || pkg == packageName) continue
            try {
                if (mode == "only") builder.addAllowedApplication(pkg)
                else builder.addDisallowedApplication(pkg)
                added++
            } catch (e: Exception) {
                android.util.Log.w("WisteriaVpn", "split $pkg", e)
            }
        }
        if (added > 0) {
            EngineHub.appLog(
                "split-tunnel: ${if (mode == "only") "в туннель только" else "мимо туннеля"} $added прил."
            )
        }
    }

    private fun tunDns(): String =
        SingboxLinks.parseTunDns(AndroidStore(this).settings().optString("remote_dns", ""), DNS)

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Wisteria VPN", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun startForegroundWith(state: String = "connecting") {
        lastNotifText = notificationText(state)
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(state),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            else
                0
        )
    }

    private fun tryStartForeground(state: String = "connecting"): Boolean = try {
        startForegroundWith(state)
        true
    } catch (t: Throwable) {
        android.util.Log.w("WisteriaVpn", "startForeground", t)
        false
    }

    private fun notificationText(state: String): String {
        val word = when (state) {
            "connected" -> getString(R.string.status_connected)
            "connecting" -> getString(R.string.status_connecting)
            else -> getString(R.string.status_idle)
        }
        val name = EngineHub.profileName.trim()
        return if (name.isNotEmpty() && state != "disconnected") "$word · $name" else word
    }

    private fun updateNotification(state: String) {
        val text = notificationText(state)
        if (text == lastNotifText) return
        lastNotifText = text
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_ID, buildNotification(state))
    }

    private fun buildNotification(state: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val disconnectIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this, 1,
                Intent(this, WisteriaVpnService::class.java).setAction(ACTION_DISCONNECT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this, 1,
                Intent(this, WisteriaVpnService::class.java).setAction(ACTION_DISCONNECT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("Wisteria")
            .setContentText(notificationText(state))
            .setContentIntent(contentIntent)
            .addAction(0, getString(R.string.notif_disconnect), disconnectIntent)
            .setOngoing(true)
            .build()
    }
}

object WisteriaBridgeHolder {
    @Volatile
    var instance: WisteriaBridge? = null
}

object VpnConsentHolder {
    @Volatile
    var pendingId: String? = null
}
