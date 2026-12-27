package app.windbro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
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
 *  Unlike the old build, this app is NOT excluded from the tunnel: API and
 *  ping traffic go through the VPN like everything else (libbox protects
 *  its own outbound sockets via [autoDetectInterfaceControl]). That also
 *  makes the post-connect public-IP probe meaningful: "Connected" is only
 *  reported after a real HTTPS probe through the tunnel returns a public
 *  IP. If the probe fails, the tunnel is torn down and the state is
 *  Failed — never a false-positive Connected. */
class TunnelService : VpnService(), PlatformInterface, CommandServerHandler {

    private var server: CommandServer? = null
    private var tun: ParcelFileDescriptor? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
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

            if (server == null) {
                Libbox.setup(SetupOptions().also {
                    it.basePath = filesDir.path
                    it.workingPath = filesDir.path
                    it.tempPath = cacheDir.path
                })
                server = Libbox.newCommandServer(this, this).also { it.start() }
            }
            val config = SingBoxConfig.build(
                hosts = resolved,
                creds = pending.creds,
                allowLan = pending.allowLan,
                logPath = store.engineLogFile().absolutePath,
                cachePath = store.cacheFile().absolutePath,
            )
            server!!.startOrReloadService(config.toString(), OverrideOptions())
            if (gen != generation) return
            TunnelBus.transition(ConnectionState.Probing(pending.centerKey))
            val publicIp = probePublicIp()
            if (gen != generation) return
            if (publicIp == null) {
                store.appendDiagnostic("probe failed for ${pending.centerKey}; tearing down")
                shutdown(toDisconnected = false)
                TunnelBus.force(
                    ConnectionState.Failed(
                        pending.centerKey,
                        "tunnel started but the public-IP probe failed",
                    )
                )
                return
            }
            store.appendDiagnostic("connected ${pending.centerKey} ip=$publicIp")
            TunnelBus.transition(
                ConnectionState.Connected(pending.centerKey, publicIp, System.currentTimeMillis())
            )
            startForegroundWithNotification(pending.centerTitle)
        } catch (e: Exception) {
            if (gen != generation) return
            store.appendDiagnostic("connect failed: ${e.javaClass.simpleName} ${e.message}")
            shutdown(toDisconnected = false)
            TunnelBus.force(
                ConnectionState.Failed(pending.centerKey, Redact.text(e.message ?: "connect failed"))
            )
        }
    }

    /** HTTPS probe through the tunnel. Retries while routes settle. */
    private fun probePublicIp(attempts: Int = 10): String? {
        val endpoints = listOf(
            "https://api.ipify.org",
            "https://icanhazip.com",
            "https://1.1.1.1/cdn-cgi/trace",
        )
        repeat(attempts) { attempt ->
            for (endpoint in endpoints) {
                val ip = runCatching {
                    val conn = URL(endpoint).openConnection() as HttpURLConnection
                    try {
                        conn.instanceFollowRedirects = false
                        conn.connectTimeout = 4_000
                        conn.readTimeout = 4_000
                        conn.setRequestProperty("User-Agent", "WindBro/2.0")
                        if (conn.responseCode != 200) return@runCatching null
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                            .take(4096)
                        parseProbeIp(body)
                    } finally {
                        conn.disconnect()
                    }
                }.getOrNull()
                if (ip != null) return ip
            }
            if (attempt < attempts - 1) Thread.sleep(1_500)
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
            .setContentTitle("WindBro")
            .setContentText(title)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(null, "Disconnect", stopIntent).build()
            )
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, FOREGROUND_SERVICE_TYPE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    // --- PlatformInterface ---
    override fun openTun(options: TunOptions): Int {
        val builder = Builder().setSession("WindBro").setMtu(options.getMTU())
        for (list in listOf(options.getInet4Address(), options.getInet6Address())) {
            while (list.hasNext()) {
                list.next().let { builder.addAddress(it.address(), it.prefix()) }
            }
        }
        val dns = options.getDNSServerAddress()
        while (dns.hasNext()) builder.addDnsServer(dns.next())
        builder.addRoute("0.0.0.0", 0).addRoute("::", 0)
        builder.setBlocking(false)
        // Deliberately no addDisallowedApplication(packageName): our own
        // traffic goes through the tunnel too.
        runCatching { tun?.close() }
        tun = builder.establish() ?: error("VPN permission missing")
        return tun!!.fd
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        check(protect(fd)) { "protect failed" }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                val name = lp.interfaceName ?: return
                val index = runCatching { JavaNetworkInterface.getByName(name)?.index }
                    .getOrNull() ?: return
                listener.updateDefaultInterface(name, index, false, false)
            }
            override fun onLost(network: Network) =
                listener.updateDefaultInterface("", -1, false, false)
        }
        cm.registerDefaultNetworkCallback(cb)
        callback = cb
    }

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
            JavaNetworkInterface.getNetworkInterfaces().toList().map { j ->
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
        // android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
        private const val FOREGROUND_SERVICE_TYPE = 1024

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
