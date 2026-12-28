package app.windbro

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
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface as JavaNetworkInterface
import java.net.URL
import java.util.concurrent.Executors

/** VpnService + sing-box libbox TUN.
 *
 *  Connection semantics match the original client, which connects on
 *  the user's phone: this app is excluded from the TUN
 *  (addDisallowedApplication), auto_detect_interface is false, and
 *  outbound sockets are protected via [autoDetectInterfaceControl].
 *  "Connected" is only reported after a real CONNECT+TLS probe
 *  through the proxy returns a public IP; if it fails the tunnel is
 *  torn down and the state is Failed with the underlying reason. */
class TunnelService : VpnService(), PlatformInterface, CommandServerHandler {

    private var server: CommandServer? = null
    private var tun: ParcelFileDescriptor? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0
    @Volatile private var probePool: java.util.concurrent.ExecutorService? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // Invalidate any in-flight connect and interrupt host
                // probing immediately, not after the worker queue drains.
                generation++
                probePool?.shutdownNow()
                worker.execute { shutdown(toDisconnected = true) }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val pending = PendingConfig.take()
                if (pending == null) {
                    TunnelBus.force(ConnectionState.Failed(null, "missing tunnel configuration"))
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundWithNotification(pending.centerTitle)
                val gen = ++generation
                worker.execute { connect(pending, gen) }
                return START_STICKY
            }
            else -> {
                // System restart (always-on VPN / process recreation) with no
                // configuration: we hold no stored proxy credentials, so we
                // cannot silently reconnect. Report honestly; the user opens
                // the app and reconnects. Android's own "block connections
                // without VPN" setting is the kill switch in the meantime.
                TunnelBus.force(
                    ConnectionState.Failed(null, "service restarted by system; open WindBro to reconnect")
                )
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private fun connect(pending: PendingConfig.Config, gen: Int) {
        val store = Store(this)
        try {
            if (!TunnelBus.transition(ConnectionState.Connecting(pending.centerKey))) {
                TunnelBus.force(ConnectionState.Connecting(pending.centerKey))
            }
            val resolved = pending.hostnames.mapNotNull { host ->
                val valid = Validation.validateProxyHostname(host) ?: return@mapNotNull null
                val ip = runCatching {
                    InetAddress.getAllByName(valid).first { it is Inet4Address }.hostAddress
                }.getOrNull() ?: return@mapNotNull null
                SingBoxConfig.ResolvedHost(valid, ip)
            }
            require(resolved.isNotEmpty()) { "could not resolve any server for this location" }

            // Pick the fastest host BEFORE the tunnel starts, by a real
            // CONNECT+TLS probe through each candidate in parallel, then
            // fix that single host for the whole session. No urltest:
            // the exit IP cannot change mid-connection, so long-lived
            // sessions (Telegram) are not dropped into "Connecting…"
            // and uploads are not killed by a host switch.
            TunnelBus.transition(ConnectionState.Probing(pending.centerKey))
            val selection = selectFastestHost(resolved, pending.creds)
            if (gen != generation) return
            val chosen = selection?.first
            val publicIp = selection?.second
            if (chosen == null || publicIp == null) {
                val reason = selection?.third ?: "no host answered the probe"
                store.appendDiagnostic(
                    "probe failed for ${pending.centerKey}: $reason; not starting tunnel"
                )
                shutdown(toDisconnected = false)
                TunnelBus.force(
                    ConnectionState.Failed(
                        pending.centerKey,
                        "اتصال برقرار نشد؛ بررسی IP ناموفق بود ($reason)",
                    )
                )
                return
            }

            if (server == null) {
                Libbox.setup(SetupOptions().also {
                    it.basePath = filesDir.path
                    it.workingPath = filesDir.path
                    it.tempPath = cacheDir.path
                })
                server = Libbox.newCommandServer(this, this).also { it.start() }
            }
            val config = SingBoxConfig.build(
                hosts = listOf(chosen),
                creds = pending.creds,
                allowLan = pending.allowLan,
                logPath = store.engineLogFile().absolutePath,
                cachePath = store.cacheFile().absolutePath,
            )
            server!!.startOrReloadService(config.toString(), OverrideOptions())
            if (gen != generation) return
            store.appendDiagnostic(
                "connected ${pending.centerKey} host=${chosen.hostname} ip=$publicIp"
            )
            val sinceMs = System.currentTimeMillis()
            TunnelBus.transition(
                ConnectionState.Connected(pending.centerKey, publicIp, sinceMs)
            )
            startForegroundWithNotification(pending.centerTitle)
            startWatchdog(pending, chosen, publicIp, sinceMs, gen)
        } catch (e: Exception) {
            if (gen != generation) return
            store.appendDiagnostic("connect failed: ${e.javaClass.simpleName} ${e.message}")
            shutdown(toDisconnected = false)
            TunnelBus.force(
                ConnectionState.Failed(pending.centerKey, Redact.text(e.message ?: "connect failed"))
            )
        }
    }

    /** One candidate host's probe outcome. */
    internal data class HostProbe(
        val host: SingBoxConfig.ResolvedHost,
        val publicIp: String?,
        val elapsedMs: Long,
        val error: String?,
    )

    /**
     * Probes every candidate host in parallel (real CONNECT+TLS
     * through the proxy to api.ipify.org — the exact outbound path
     * sing-box will use) and returns the fastest answering host with
     * its public IP, so the reported IP is the session's fixed exit
     * IP. Two rounds at most; null when no host answers.
     */
    private fun selectFastestHost(
        hosts: List<SingBoxConfig.ResolvedHost>,
        creds: ProxyCreds,
    ): Triple<SingBoxConfig.ResolvedHost?, String?, String>? {
        val auth = android.util.Base64.encodeToString(
            "${creds.username}:${creds.password}".toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP,
        )
        var lastError = "no attempt"
        repeat(2) { attempt ->
            val pool = Executors.newFixedThreadPool(hosts.size.coerceAtLeast(1))
            probePool = pool
            try {
                val futures = hosts.map { host -> pool.submit<HostProbe> { probeOne(host, auth) } }
                val probes = futures.mapNotNull { future ->
                    runCatching { future.get(20, java.util.concurrent.TimeUnit.SECONDS) }
                        .getOrNull()
                }
                probes.firstOrNull { it.error != null }?.let { lastError = it.error!! }
                val best = chooseFastest(probes)
                if (best != null) return Triple(best.host, best.publicIp, "ok via ${best.host.hostname}")
            } finally {
                pool.shutdownNow()
                if (probePool === pool) probePool = null
            }
            if (attempt == 0) Thread.sleep(1_500)
        }
        return Triple(null, null, lastError)
    }

    private fun probeOne(host: SingBoxConfig.ResolvedHost, auth: String): HostProbe {
        val startedNs = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - startedNs) / 1_000_000
        return runCatching {
            val factory = javax.net.ssl.SSLSocketFactory.getDefault()
                as javax.net.ssl.SSLSocketFactory
            val raw = java.net.Socket()
            raw.connect(java.net.InetSocketAddress(host.ipv4, 443), 5_000)
            val ssl = factory.createSocket(raw, host.hostname, 443, true)
                as javax.net.ssl.SSLSocket
            ssl.soTimeout = 5_000
            ssl.startHandshake()
            val out = ssl.outputStream
            out.write(
                ("CONNECT api.ipify.org:443 HTTP/1.1\r\n" +
                    "Host: api.ipify.org:443\r\n" +
                    "Proxy-Authorization: Basic $auth\r\n" +
                    "Proxy-Connection: keep-alive\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            out.flush()
            val input = ssl.inputStream
            val header = StringBuilder()
            var prev = 0
            while (header.length < 8192) {
                val b = input.read()
                if (b < 0) break
                header.append(b.toChar())
                if (prev == '\r'.code && header.endsWith("\n\r\n")) break
                prev = b
            }
            val statusLine = header.lineSequence().firstOrNull() ?: ""
            if (!statusLine.contains(" 200")) {
                ssl.close()
                return HostProbe(host, null, elapsedMs(), "${host.hostname} CONNECT $statusLine")
            }
            val inner = factory.createSocket(ssl, "api.ipify.org", 443, true)
                as javax.net.ssl.SSLSocket
            inner.soTimeout = 5_000
            inner.startHandshake()
            inner.outputStream.write(
                ("GET / HTTP/1.1\r\nHost: api.ipify.org\r\n" +
                    "User-Agent: Badban/2.0\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            inner.outputStream.flush()
            val body = inner.inputStream.bufferedReader().use { it.readText() }.take(4096)
            inner.close()
            val ip = parseProbeIp(body.substringAfter("\r\n\r\n", body))
            HostProbe(host, ip, elapsedMs(), if (ip == null) "${host.hostname} bad probe body" else null)
        }.getOrElse { e ->
            HostProbe(
                host, null, elapsedMs(),
                "${host.hostname} ${e.javaClass.simpleName}: " +
                    Redact.text(e.message ?: "").take(120),
            )
        }
    }


    /**
     * Connection watchdog: every 30s a light probe through the SAME
     * pinned host (fresh CONNECT+TLS; existing app connections are
     * untouched and the host never switches).
     * - Same exit IP: healthy.
     * - Different exit IP: Windscribe rotated it server-side; update
     *   the displayed IP, keep the tunnel up.
     * - Two consecutive probe failures: the tunnel is dead even if it
     *   still looks connected — reconnect to the same pinned host
     *   with backoff (max 5 attempts), showing Reconnecting, and
     *   only then report Failed honestly. Never a false Connected.
     */
    private fun startWatchdog(
        pending: PendingConfig.Config,
        host: SingBoxConfig.ResolvedHost,
        initialIp: String,
        sinceMs: Long,
        gen: Int,
    ) {
        val auth = android.util.Base64.encodeToString(
            "${pending.creds.username}:${pending.creds.password}"
                .toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP,
        )
        Thread {
            val store = Store(this)
            var currentIp = initialIp
            var failures = 0
            while (gen == generation) {
                Thread.sleep(WatchdogPolicy.PROBE_INTERVAL_MS)
                if (gen != generation) break
                if (TunnelBus.state.value !is ConnectionState.Connected) break
                var probe = probeOne(host, auth)
                if (probe.publicIp == null) {
                    failures++
                    if (WatchdogPolicy.decide(null, currentIp, failures) ==
                        WatchdogPolicy.Action.CONFIRM_FAILURE
                    ) {
                        Thread.sleep(WatchdogPolicy.CONFIRM_DELAY_MS)
                        if (gen != generation) break
                        probe = probeOne(host, auth)
                        if (probe.publicIp == null) failures++
                    }
                } else {
                    failures = 0
                }
                when (WatchdogPolicy.decide(probe.publicIp, currentIp, failures)) {
                    WatchdogPolicy.Action.HEALTHY -> Unit
                    WatchdogPolicy.Action.UPDATE_IP -> {
                        val newIp = probe.publicIp!!
                        store.appendDiagnostic(
                            "watchdog: exit IP changed $currentIp -> $newIp " +
                                "via pinned host ${host.hostname}"
                        )
                        currentIp = newIp
                        TunnelBus.transition(
                            ConnectionState.Connected(pending.centerKey, newIp, sinceMs)
                        )
                    }
                    WatchdogPolicy.Action.CONFIRM_FAILURE -> Unit
                    WatchdogPolicy.Action.RECONNECT -> {
                        val recoveredIp = reconnectSameHost(pending, host, auth, gen)
                        if (gen != generation) break
                        if (recoveredIp == null) break // Failed already reported
                        currentIp = recoveredIp
                        failures = 0
                        TunnelBus.transition(
                            ConnectionState.Connected(pending.centerKey, recoveredIp, sinceMs)
                        )
                    }
                }
            }
        }.apply { isDaemon = true; name = "badban-watchdog" }.start()
    }

    /** Reconnects to the same pinned host only. Returns the (possibly
     *  same) exit IP, or null after reporting Failed. */
    private fun reconnectSameHost(
        pending: PendingConfig.Config,
        host: SingBoxConfig.ResolvedHost,
        auth: String,
        gen: Int,
    ): String? {
        val store = Store(this)
        for (attempt in 1..WatchdogPolicy.MAX_RECONNECT_ATTEMPTS) {
            if (gen != generation) return null
            TunnelBus.transition(ConnectionState.Reconnecting(pending.centerKey, attempt))
            store.appendDiagnostic(
                "watchdog: tunnel dead, reconnect attempt $attempt to pinned ${host.hostname}"
            )
            runCatching { server?.closeService() }
            Thread.sleep(WatchdogPolicy.backoffMs(attempt))
            if (gen != generation) return null
            val probe = probeOne(host, auth)
            val ip = probe.publicIp ?: continue
            val started = runCatching {
                if (server == null) {
                    server = Libbox.newCommandServer(this, this).also { it.start() }
                }
                val config = SingBoxConfig.build(
                    hosts = listOf(host),
                    creds = pending.creds,
                    allowLan = pending.allowLan,
                    logPath = store.engineLogFile().absolutePath,
                    cachePath = store.cacheFile().absolutePath,
                )
                server!!.startOrReloadService(config.toString(), OverrideOptions())
            }.isSuccess
            if (started) {
                store.appendDiagnostic(
                    "watchdog: reconnected to ${host.hostname} ip=$ip attempt=$attempt"
                )
                return ip
            }
        }
        if (gen == generation) {
            store.appendDiagnostic("watchdog: reconnect failed after " +
                "${WatchdogPolicy.MAX_RECONNECT_ATTEMPTS} attempts to ${host.hostname}")
            worker.execute { shutdown(toDisconnected = false) }
            TunnelBus.force(
                ConnectionState.Failed(
                    pending.centerKey,
                    "اتصال قطع شد و اتصال مجدد به همان سرور هم موفق نبود؛ دوباره وصل شو",
                )
            )
        }
        return null
    }

    private fun shutdown(toDisconnected: Boolean) {
        generation++
        runCatching { server?.closeService() }
        runCatching { server?.close() }
        server = null
        runCatching { tun?.close() }
        tun = null
        callback?.let { cb ->
            runCatching {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
            }
        }
        callback = null
        if (toDisconnected) {
            val current = TunnelBus.state.value
            if (current !is ConnectionState.Disconnecting) {
                TunnelBus.force(ConnectionState.Disconnecting(null))
            }
            TunnelBus.transition(ConnectionState.Disconnected)
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onRevoke() {
        // Another VPN took over or the user revoked permission.
        worker.execute {
            shutdown(toDisconnected = false)
            TunnelBus.force(ConnectionState.Disconnected)
        }
    }

    override fun onDestroy() {
        worker.execute { shutdown(toDisconnected = true) }
        super.onDestroy()
    }

    private fun startForegroundWithNotification(title: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "WindBro VPN", NotificationManager.IMPORTANCE_LOW)
        )
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, TunnelService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Badban")
            .setContentText(title)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(null, "Disconnect", stopIntent).build()
            )
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // --- PlatformInterface ---
    override fun openTun(options: TunOptions): Int {
        val builder = Builder().setSession("Badban").setMtu(options.getMTU())
        for (list in listOf(options.getInet4Address(), options.getInet6Address())) {
            while (list.hasNext()) {
                list.next().let { builder.addAddress(it.address(), it.prefix()) }
            }
        }
        val dns = options.getDNSServerAddress()
        while (dns.hasNext()) builder.addDnsServer(dns.next())
        builder.addRoute("0.0.0.0", 0).addRoute("::", 0)
        builder.setBlocking(false)
        // Exactly like the original client, which connects on the
        // user's phone: our own app is excluded from the TUN, so API
        // calls and the proxy connection itself can never loop into
        // the tunnel. The public-IP probe therefore goes *through
        // the proxy* explicitly (CONNECT + TLS), not through the TUN.
        builder.addDisallowedApplication(packageName)
        runCatching { tun?.close() }
        tun = builder.establish() ?: error("VPN permission missing")
        return tun!!.fd
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        check(protect(fd)) { "protect failed" }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        // CRITICAL (beta.4 real-phone bug): this app is inside its own
        // TUN, so the *default* network is the VPN itself. Reporting
        // that interface to sing-box makes its proxy outbound dial
        // through the TUN — a loop that blackholes every connection
        // (probe failed on every server). The original client avoided
        // this by excluding itself from the VPN. We instead monitor
        // only non-VPN networks and never report a TUN interface.
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                val caps = cm.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return
                val name = lp.interfaceName ?: return
                if (isTunInterface(name)) return
                val index = runCatching { JavaNetworkInterface.getByName(name)?.index }
                    .getOrNull() ?: return
                listener.updateDefaultInterface(name, index, false, false)
            }
            override fun onLost(network: Network) {
                val caps = cm.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return
                listener.updateDefaultInterface("", -1, false, false)
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        cm.registerNetworkCallback(request, cb)
        callback = cb
    }

    private fun isTunInterface(name: String): Boolean =
        name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("utun")

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        callback?.let { cb ->
            runCatching {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(cb)
            }
        }
        callback = null
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val items = runCatching {
            JavaNetworkInterface.getNetworkInterfaces().toList()
                    .filter { !isTunInterface(it.name) }.map { j ->
                io.nekohasekai.libbox.NetworkInterface().also {
                    it.index = j.index
                    it.name = j.name
                    it.mtu = runCatching { j.mtu }.getOrDefault(1500)
                    it.addresses = strings(j.interfaceAddresses.map { a ->
                        "${a.address.hostAddress!!.substringBefore('%')}/${a.networkPrefixLength}"
                    })
                    it.flags = if (j.isUp) 1 or 64 else 0 // IFF_UP | IFF_RUNNING
                    it.type = Libbox.InterfaceTypeOther
                    it.dnsServer = strings(emptyList())
                    it.gateway = strings(emptyList())
                }
            }
        }.getOrDefault(emptyList()).iterator()
        return object : NetworkInterfaceIterator {
            override fun hasNext(): Boolean = items.hasNext()
            override fun next(): io.nekohasekai.libbox.NetworkInterface = items.next()
        }
    }

    private fun strings(list: List<String>): StringIterator = object : StringIterator {
        private var i = 0
        override fun len(): Int = list.size
        override fun hasNext(): Boolean = i < list.size
        override fun next(): String = list[i++]
    }

    private fun unsupported(): Nothing = throw UnsupportedOperationException()
    override fun localDNSTransport(): LocalDNSTransport? = null
    override fun findConnectionOwner(
        protocol: Int, sourceAddress: String?, sourcePort: Int,
        destinationAddress: String?, destinationPort: Int,
    ): ConnectionOwner = unsupported()
    override fun underNetworkExtension(): Boolean = false
    override fun underAppStore(): Boolean = false
    override fun includeAllNetworks(): Boolean = false
    override fun readWIFIState(): WIFIState? = null
    override fun clearDNSCache() {}
    override fun sendNotification(notification: io.nekohasekai.libbox.Notification?) {}
    override fun cancelNotification(identifier: String?, typeID: Int) {}
    override fun startNeighborMonitor(listener: NeighborUpdateListener?) {}
    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) {}
    override fun registerMyInterface(name: String?) {}
    override fun usePlatformShell(): Boolean = false
    override fun checkPlatformShell() { unsupported() }
    override fun openShellSession(
        user: PlatformUser?, command: String?, environ: StringIterator?,
        term: String?, rows: Int, cols: Int,
    ): ShellSession = unsupported()
    override fun lookupUser(username: String?): PlatformUser = unsupported()
    override fun lookupSFTPServer(): String = unsupported()
    override fun readSystemSSHHostKey(): String = unsupported()
    override fun tailscaleHostname(): String = ""
    override fun usePlatformBridge(): Boolean = false
    override fun createBridge(options: BridgeOptions?): BridgeSession = unsupported()
    override fun connectSSHAgent(): Int = unsupported()

    // --- CommandServerHandler ---
    override fun serviceStop() {
        worker.execute { shutdown(toDisconnected = true) }
    }
    override fun serviceReload() {}
    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()
    override fun setSystemProxyEnabled(enabled: Boolean) {}
    override fun triggerNativeCrash() {}
    override fun writeDebugMessage(message: String?) {
        // Engine debug output is redacted before it touches disk/logcat.
        android.util.Log.d("WindBro", Redact.text(message ?: ""))
    }

    companion object {
        const val ACTION_START = "app.windbro.START"
        const val ACTION_STOP = "app.windbro.STOP"
        private const val CHANNEL_ID = "vpn"
        private const val NOTIFICATION_ID = 1

        /** Fastest successful probe; failures never win. Unit-tested. */
        internal fun chooseFastest(probes: List<HostProbe>): HostProbe? =
            probes.filter { it.publicIp != null }.minByOrNull { it.elapsedMs }

        internal fun parseProbeIp(body: String): String? {
            val candidate = body.lineSequence()
                .firstOrNull { it.startsWith("ip=") }?.removePrefix("ip=")
                ?: body.trim()
            val ip = candidate.trim()
            return when {
                SingBoxConfig.isIpv4(ip) -> ip
                ip.contains(':') && ip.length <= 45 &&
                    ip.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' } -> ip
                else -> null
            }
        }
    }
}

/** In-memory handoff of tunnel configuration. Proxy credentials never go
 *  into an Intent (which the system may persist) or onto disk. */
object PendingConfig {
    class Config(
        val centerKey: String,
        val centerTitle: String,
        val hostnames: List<String>,
        val creds: ProxyCreds,
        val allowLan: Boolean,
    )

    @Volatile private var pending: Config? = null

    fun put(config: Config) { pending = config }
    fun take(): Config? = pending.also { pending = null }
    fun clear() { pending = null }
}

class RealTunnelController(private val context: Context) : TunnelController {
    override fun connect(center: DataCenter, creds: ProxyCreds, allowLan: Boolean) {
        PendingConfig.put(
            PendingConfig.Config(
                centerKey = center.key,
                centerTitle = "${center.countryName} · ${center.title}",
                hostnames = center.hosts.map { it.hostname },
                creds = creds,
                allowLan = allowLan,
            )
        )
        val intent = Intent(context, TunnelService::class.java)
            .setAction(TunnelService.ACTION_START)
        context.startForegroundService(intent)
    }

    override fun disconnect() {
        PendingConfig.clear()
        val intent = Intent(context, TunnelService::class.java)
            .setAction(TunnelService.ACTION_STOP)
        runCatching { context.startService(intent) }
            .onFailure { TunnelBus.force(ConnectionState.Disconnected) }
    }
}
