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
    /** Running Aether chain (bridge + process) in Aether mode;
     *  stopped on disconnect/shutdown/fallback. Disconnect always
     *  wins: shutdown() stops it before anything else. */
    @Volatile private var aetherChain: AetherChain? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var probePool: java.util.concurrent.ExecutorService? = null
    /** Live probe sockets; closing them on disconnect unblocks a
     *  probe immediately instead of waiting out its timeouts. */
    private val probeSockets: MutableSet<java.net.Socket> =
        java.util.Collections.newSetFromMap(
            java.util.concurrent.ConcurrentHashMap<java.net.Socket, Boolean>()
        )

    private fun closeProbeSockets() {
        probeSockets.forEach { runCatching { it.close() } }
        probeSockets.clear()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // Disconnect always wins, even mid-connect: invalidate
                // the epoch, kill probe sockets, and tear down NOW on
                // a side thread — never queued behind a blocking
                // connect on the worker.
                TunnelBus.invalidate()
                probePool?.shutdownNow()
                closeProbeSockets()
                Thread { shutdown(toDisconnected = true) }
                    .apply { isDaemon = true }.start()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                // startForegroundService() contract: startForeground
                // must be called promptly on EVERY start, even if
                // the pending config turns out missing/stale —
                // otherwise Android kills the app with
                // ForegroundServiceDidNotStartInTimeException.
                startForegroundWithNotification("Badban")
                val pending = PendingConfig.take()
                if (pending == null) {
                    TunnelBus.force(
                        ConnectionState.Failed(
                            null,
                            ErrorClassifier.friendly(
                                ApiException.InvalidResponse("invalid response"),
                                Store(this).language,
                            ),
                        )
                    )
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundWithNotification(pending.centerTitle)
                val gen = TunnelBus.beginAttempt()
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
                    ConnectionState.Failed(
                        null,
                        if (Store(this).language == "en") {
                            "Service restarted by the system; open Badban to reconnect"
                        } else {
                            "سرویس توسط سیستم ری‌استارت شد؛ برای اتصال دوباره Badban را باز کن"
                        },
                    )
                )
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private fun connect(pending: PendingConfig.Config, gen: Long) {
        val store = Store(this)
        try {
            if (!TunnelBus.transition(
                    ConnectionState.Connecting(pending.centerKey, pending.mode)
                )
            ) {
                TunnelBus.force(ConnectionState.Connecting(pending.centerKey, pending.mode))
            }
            if (pending.mode == TunnelMode.AETHER_ONLY) {
                connectAetherOnly(pending, gen, store)
                return
            }
            val creds = requireNotNull(pending.creds) { "windscribe credentials missing" }
            val testMode = BuildConfig.DEBUG && pending.testProxyIp != null &&
                pending.testProxyPort > 0
            val resolved = if (testMode) {
                listOf(
                    SingBoxConfig.ResolvedHost(
                        pending.hostnames.first(), pending.testProxyIp!!
                    )
                )
            } else pending.hostnames.mapNotNull { host ->
                val valid = Validation.validateProxyHostname(host) ?: return@mapNotNull null
                val ip = runCatching {
                    InetAddress.getAllByName(valid).first { it is Inet4Address }.hostAddress
                }.getOrNull() ?: return@mapNotNull null
                SingBoxConfig.ResolvedHost(valid, ip)
            }
            if (!TunnelBus.isCurrent(gen)) return
            require(resolved.isNotEmpty()) { "could not resolve any server for this location" }

            // Pick the fastest host BEFORE the tunnel starts, by a real
            // CONNECT+TLS probe through each candidate in parallel, then
            // fix that single host for the whole session. No urltest:
            // the exit IP cannot change mid-connection, so long-lived
            // sessions (Telegram) are not dropped into "Connecting…"
            // and uploads are not killed by a host switch.
            TunnelBus.transition(ConnectionState.Probing(pending.centerKey, pending.mode))
            val selection = if (testMode) {
                Triple(resolved.first(), "127.0.0.1", "mock proxy (debug test)")
            } else {
                selectFastestHost(resolved, creds, gen)
            }
            if (!TunnelBus.isCurrent(gen)) return
            val chosen = selection?.first
            val publicIp = selection?.second
            if (chosen == null || publicIp == null) {
                val reason = selection?.third ?: "no host answered the probe"
                store.appendDiagnostic(
                    "probe failed for ${pending.centerKey}: $reason; not starting tunnel"
                )
                shutdown(toDisconnected = false)
                if (TunnelBus.isCurrent(gen)) {
                    TunnelBus.force(
                        ConnectionState.Failed(
                            pending.centerKey,
                            ErrorClassifier.friendly(
                                ApiException.Network("probe failed: $reason"),
                                store.language,
                            ),
                        )
                    )
                }
                return
            }

            // Aether mode (beta.11): start bridge + Aether and verify
            // the WARP exit through its SOCKS5 BEFORE the TUN starts,
            // so app traffic never enters a half-ready tunnel. Any
            // failure falls back to the exact beta.10 TCP-only config;
            // the connection itself never breaks because of Aether.
            var viaAether = false
            var fallback = false
            var exitIp = publicIp
            var chain: AetherChain? = null
            if (pending.mode == TunnelMode.WINDSCRIBE_AETHER) {
                if (!testMode && AetherPolicy.shouldSkip(
                        System.currentTimeMillis(),
                        store.aetherFailureAtMs,
                        store.aetherFailureCenterKey,
                        pending.centerKey,
                    )
                ) {
                    fallback = true
                    store.appendDiagnostic(
                        "aether skipped (failure cooldown) for ${pending.centerKey}; TCP-only fallback"
                    )
                } else {
                    val candidate = AetherChain(this) { store.appendDiagnostic(it) }
                    try {
                        val deadlineMs = if (pending.testAetherDeadlineMs > 0) {
                            pending.testAetherDeadlineMs
                        } else {
                            AetherPolicy.deadlineMs(candidate.hasIdentity())
                        }
                        val trace = candidate.start(
                            proxyIp = chosen.ipv4,
                            proxyPort = if (testMode) pending.testProxyPort else 443,
                            proxyHostname = chosen.hostname,
                            proxyTls = !testMode,
                            creds = creds,
                            deadlineMs = deadlineMs,
                            isCurrent = { TunnelBus.isCurrent(gen) },
                            socketRegistry = probeSockets,
                        )
                        chain = candidate
                        aetherChain = candidate
                        viaAether = true
                        exitIp = trace.ip
                        store.clearAetherFailure()
                    } catch (e: AetherCancelled) {
                        return
                    } catch (e: Exception) {
                        fallback = true
                        if (!testMode) store.recordAetherFailure(pending.centerKey)
                        store.appendDiagnostic(
                            "aether failed, TCP-only fallback: " +
                                Redact.text(e.message ?: e.javaClass.simpleName)
                        )
                        android.util.Log.w(
                            "BadbanTunnel",
                            "aether failed, TCP-only fallback: " +
                                Redact.text(e.message ?: ""),
                        )
                    }
                }
            }
            if (!TunnelBus.isCurrent(gen)) {
                chain?.stop()
                if (aetherChain === chain) aetherChain = null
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
                creds = creds,
                allowLan = pending.allowLan,
                logPath = store.engineLogFile().absolutePath,
                cachePath = store.cacheFile().absolutePath,
                proxyPort = if (testMode) pending.testProxyPort else 443,
                proxyTls = !testMode,
                aetherSocksPort = chain?.socksPort,
            )
            server!!.startOrReloadService(config.toString(), OverrideOptions())
            if (!TunnelBus.isCurrent(gen)) {
                // Disconnect landed while the engine was starting:
                // it wins, the just-started engine goes straight down.
                runCatching { server?.closeService() }
                chain?.stop()
                if (aetherChain === chain) aetherChain = null
                return
            }
            store.appendDiagnostic(
                "connected ${pending.centerKey} host=${chosen.hostname} ip=$exitIp " +
                    "viaAether=$viaAether fallback=$fallback"
            )
            android.util.Log.i(
                "BadbanTunnel",
                "engine started center=${pending.centerKey} host=${chosen.hostname}",
            )
            val sinceMs = System.currentTimeMillis()
            TunnelBus.transition(
                ConnectionState.Connected(
                    pending.centerKey, exitIp, sinceMs,
                    viaAether = viaAether, fallback = fallback,
                    mode = if (viaAether) TunnelMode.WINDSCRIBE_AETHER
                    else TunnelMode.WINDSCRIBE_TCP,
                )
            )
            startForegroundWithNotification(pending.centerTitle)
            // No watchdog in the emulator tunnel test: it probes the
            // real proxy path, which the mock deliberately is not.
            if (!testMode) {
                startWatchdog(
                    pending, chosen, exitIp, sinceMs, gen, viaAether, fallback
                )
            }
        } catch (e: Exception) {
            if (!TunnelBus.isCurrent(gen)) return
            store.appendDiagnostic("connect failed: ${e.javaClass.simpleName} ${e.message}")
            android.util.Log.e(
                "BadbanTunnel",
                "connect failed: ${e.javaClass.simpleName}: " +
                    Redact.text(e.message ?: ""),
            )
            shutdown(toDisconnected = false)
            if (TunnelBus.isCurrent(gen)) {
                TunnelBus.force(
                    ConnectionState.Failed(
                        pending.centerKey,
                        ErrorClassifier.friendly(e, store.language),
                    )
                )
            }
        }
    }

    /**
     * Aether tab (default client, no account): direct connect with
     * the exact protocol the user selected (beta.14: MASQUE HTTP/2
     * default, MASQUE HTTP/3, WireGuard, gool, mim) and the saved
     * scanned endpoint pinned when it belongs to that protocol.
     * --tls-verify mandatory, ECH off. No silent switch to another
     * protocol: failure is honest and names the protocol. The WARP
     * exit is verified through Aether's SOCKS5 before the TUN
     * starts, exactly like the combined mode.
     */
    private fun connectAetherOnly(pending: PendingConfig.Config, gen: Long, store: Store) {
        TunnelBus.transition(
            ConnectionState.Probing(pending.centerKey, TunnelMode.AETHER_ONLY)
        )
        val protocol = pending.aetherProtocol
        val endpoint = pending.aetherEndpoint
        val candidate = AetherChain(this) { store.appendDiagnostic(it) }
        val trace: WarpTrace
        try {
            val deadlineMs = if (pending.testAetherDeadlineMs > 0) {
                pending.testAetherDeadlineMs
            } else {
                AetherPolicy.protocolDeadlineMs(candidate.hasIdentity(), protocol)
            }
            trace = candidate.startProtocol(
                protocol = protocol,
                endpoint = endpoint,
                deadlineMs = deadlineMs,
                isCurrent = { TunnelBus.isCurrent(gen) },
                socketRegistry = probeSockets,
            )
        } catch (e: AetherCancelled) {
            return
        } catch (e: Exception) {
            store.appendDiagnostic(
                "aether protocol=${protocol.key} endpoint=${endpoint ?: "scan"} failed: " +
                    Redact.text(e.message ?: e.javaClass.simpleName)
            )
            android.util.Log.w(
                "BadbanTunnel",
                "aether protocol=${protocol.key} failed: " +
                    Redact.text(e.message ?: ""),
            )
            if (!TunnelBus.isCurrent(gen)) return
            shutdown(toDisconnected = false)
            if (TunnelBus.isCurrent(gen)) {
                TunnelBus.force(
                    ConnectionState.Failed(
                        pending.centerKey,
                        if (store.language == "en") {
                            "Aether could not connect with ${protocolLabel(protocol, "en")}. " +
                                "Try another protocol, scan for an endpoint in Settings, " +
                                "or use the Windscribe tab."
                        } else {
                            "Aether با پروتکل ${protocolLabel(protocol, "fa")} وصل نشد. " +
                                "یک پروتکل دیگر را امتحان کن، در تنظیمات اندپوینت اسکن کن، " +
                                "یا از تب Windscribe استفاده کن."
                        },
                        TunnelMode.AETHER_ONLY,
                    )
                )
            }
            return
        }
        val chain = candidate
        aetherChain = candidate
        if (!TunnelBus.isCurrent(gen)) {
            chain.stop()
            if (aetherChain === chain) aetherChain = null
            return
        }
        val started = runCatching { startEngineAetherOnly(pending, chain, store) }
        if (started.isFailure || !TunnelBus.isCurrent(gen)) {
            runCatching { server?.closeService() }
            chain.stop()
            if (aetherChain === chain) aetherChain = null
            if (!TunnelBus.isCurrent(gen)) return
            shutdown(toDisconnected = false)
            TunnelBus.force(
                ConnectionState.Failed(
                    pending.centerKey,
                    ErrorClassifier.friendly(
                        started.exceptionOrNull() as? Exception
                            ?: ApiException.Network("engine start failed"),
                        store.language,
                    ),
                    TunnelMode.AETHER_ONLY,
                )
            )
            return
        }
        store.appendDiagnostic(
            "connected aether-only protocol=${protocol.key} " +
                "endpoint=${endpoint ?: "scan"} ip=${trace.ip} loc=${trace.loc ?: "?"}"
        )
        android.util.Log.i(
            "BadbanTunnel",
            "engine started aether-only protocol=${protocol.key} ip=${trace.ip}",
        )
        val sinceMs = System.currentTimeMillis()
        TunnelBus.transition(
            ConnectionState.Connected(
                pending.centerKey, trace.ip, sinceMs,
                viaAether = true, fallback = false,
                mode = TunnelMode.AETHER_ONLY,
            )
        )
        startForegroundWithNotification(pending.centerTitle)
        val testMode = BuildConfig.DEBUG && pending.testProxyIp != null &&
            pending.testProxyPort > 0
        if (!testMode) startWatchdogAetherOnly(pending, trace.ip, sinceMs, gen)
    }

    private fun startEngineAetherOnly(
        pending: PendingConfig.Config, chain: AetherChain, store: Store,
    ) {
        if (server == null) {
            Libbox.setup(SetupOptions().also {
                it.basePath = filesDir.path
                it.workingPath = filesDir.path
                it.tempPath = cacheDir.path
            })
            server = Libbox.newCommandServer(this, this).also { it.start() }
        }
        val config = SingBoxConfig.build(
            hosts = emptyList(),
            creds = null,
            allowLan = pending.allowLan,
            logPath = store.engineLogFile().absolutePath,
            cachePath = store.cacheFile().absolutePath,
            aetherSocksPort = chain.socksPort,
            aetherOnly = true,
        )
        server!!.startOrReloadService(config.toString(), OverrideOptions())
    }

    /** Watchdog for Aether-only: probe the WARP exit through the
     *  SOCKS5; on confirmed death restart direct Aether (h2, then
     *  h3) and reload the engine. No Windscribe leg exists here, so
     *  there is no TCP-only fallback to pretend with. */
    private fun startWatchdogAetherOnly(
        pending: PendingConfig.Config, initialIp: String, sinceMs: Long, gen: Long,
    ) {
        Thread {
            val store = Store(this)
            var currentIp = initialIp
            var failures = 0
            while (TunnelBus.isCurrent(gen)) {
                if (!sleepWhileCurrent(gen, WatchdogPolicy.PROBE_INTERVAL_MS)) break
                if (!TunnelBus.isCurrent(gen)) break
                if (TunnelBus.state.value !is ConnectionState.Connected) break
                var probeIp = probeAetherIp()
                if (probeIp == null) {
                    failures++
                    if (WatchdogPolicy.decide(null, currentIp, failures) ==
                        WatchdogPolicy.Action.CONFIRM_FAILURE
                    ) {
                        if (!sleepWhileCurrent(gen, WatchdogPolicy.CONFIRM_DELAY_MS)) break
                        if (!TunnelBus.isCurrent(gen)) break
                        probeIp = probeAetherIp()
                        if (probeIp == null) failures++
                    }
                } else {
                    failures = 0
                }
                when (WatchdogPolicy.decide(probeIp, currentIp, failures)) {
                    WatchdogPolicy.Action.HEALTHY,
                    WatchdogPolicy.Action.CONFIRM_FAILURE -> Unit
                    WatchdogPolicy.Action.UPDATE_IP -> {
                        val newIp = probeIp!!
                        store.appendDiagnostic(
                            "watchdog aether-only: exit IP changed $currentIp -> $newIp"
                        )
                        currentIp = newIp
                        TunnelBus.transition(
                            ConnectionState.Connected(
                                pending.centerKey, newIp, sinceMs,
                                viaAether = true, mode = TunnelMode.AETHER_ONLY,
                            )
                        )
                    }
                    WatchdogPolicy.Action.RECONNECT -> {
                        val recovered = reconnectAetherOnly(pending, store, gen)
                        if (!TunnelBus.isCurrent(gen)) break
                        if (recovered == null) break // Failed already reported
                        currentIp = recovered
                        failures = 0
                        TunnelBus.transition(
                            ConnectionState.Connected(
                                pending.centerKey, recovered, sinceMs,
                                viaAether = true, mode = TunnelMode.AETHER_ONLY,
                            )
                        )
                    }
                }
            }
        }.apply { isDaemon = true; name = "badban-watchdog-aether" }.start()
    }

    private fun probeAetherIp(): String? {
        val chain = aetherChain ?: return null
        if (!chain.isAlive()) return null
        return runCatching {
            val trace = SocksProbe.warpTrace(chain.socksPort, 10_000, probeSockets)
            if (trace.warpOn) trace.ip else null
        }.getOrNull()
    }

    private fun reconnectAetherOnly(
        pending: PendingConfig.Config, store: Store, gen: Long,
    ): String? {
        for (attempt in 1..WatchdogPolicy.MAX_RECONNECT_ATTEMPTS) {
            if (!TunnelBus.isCurrent(gen)) return null
            TunnelBus.transition(
                ConnectionState.Reconnecting(
                    pending.centerKey, attempt, TunnelMode.AETHER_ONLY,
                )
            )
            store.appendDiagnostic("watchdog aether-only: reconnect attempt $attempt")
            runCatching { server?.closeService() }
            runCatching { aetherChain?.stop() }
            aetherChain = null
            if (!sleepWhileCurrent(gen, WatchdogPolicy.backoffMs(attempt))) return null
            run {
                if (!TunnelBus.isCurrent(gen)) return null
                val candidate = AetherChain(this) { store.appendDiagnostic(it) }
                val trace = try {
                    candidate.startProtocol(
                        protocol = pending.aetherProtocol,
                        endpoint = pending.aetherEndpoint,
                        deadlineMs = AetherPolicy.protocolDeadlineMs(
                            candidate.hasIdentity(), pending.aetherProtocol,
                        ),
                        isCurrent = { TunnelBus.isCurrent(gen) },
                        socketRegistry = probeSockets,
                    )
                } catch (e: AetherCancelled) {
                    return null
                } catch (e: Exception) {
                    store.appendDiagnostic(
                        "watchdog aether-only: protocol=${pending.aetherProtocol.key} " +
                            "failed attempt=$attempt: " +
                            Redact.text(e.message ?: e.javaClass.simpleName)
                    )
                    null
                } ?: return@run
                if (!TunnelBus.isCurrent(gen)) {
                    candidate.stop()
                    return null
                }
                val started = runCatching {
                    startEngineAetherOnly(pending, candidate, store)
                    if (!TunnelBus.isCurrent(gen)) {
                        runCatching { server?.closeService() }
                        candidate.stop()
                        error("cancelled")
                    }
                }.isSuccess
                if (started) {
                    aetherChain = candidate
                    store.appendDiagnostic(
                        "watchdog aether-only: reconnected " +
                            "protocol=${pending.aetherProtocol.key} " +
                            "ip=${trace.ip} attempt=$attempt"
                    )
                    return trace.ip
                }
                candidate.stop()
            }
        }
        if (TunnelBus.isCurrent(gen)) {
            store.appendDiagnostic("watchdog aether-only: reconnect failed")
            Thread { shutdown(toDisconnected = false) }
                .apply { isDaemon = true }.start()
            TunnelBus.force(
                ConnectionState.Failed(
                    pending.centerKey,
                    if (store.language == "en") {
                        "Aether connection dropped and reconnecting failed; connect again"
                    } else {
                        "اتصال Aether قطع شد و اتصال مجدد هم موفق نبود؛ دوباره وصل شو"
                    },
                    TunnelMode.AETHER_ONLY,
                )
            )
        }
        return null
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
        gen: Long,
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
                    runCatching { future.get(15, java.util.concurrent.TimeUnit.SECONDS) }
                        .getOrNull()
                }
                probes.firstOrNull { it.error != null }?.let { lastError = it.error!! }
                val best = chooseFastest(probes)
                if (best != null) return Triple(best.host, best.publicIp, "ok via ${best.host.hostname}")
            } finally {
                pool.shutdownNow()
                if (probePool === pool) probePool = null
            }
            if (!TunnelBus.isCurrent(gen)) return Triple(null, null, "cancelled")
            if (attempt == 0) Thread.sleep(1_500)
        }
        return Triple(null, null, lastError)
    }

    private fun probeOne(host: SingBoxConfig.ResolvedHost, auth: String): HostProbe {
        val startedNs = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - startedNs) / 1_000_000
        val opened = mutableListOf<java.net.Socket>()
        return try {
            val factory = javax.net.ssl.SSLSocketFactory.getDefault()
                as javax.net.ssl.SSLSocketFactory
            val raw = java.net.Socket()
            opened += raw; probeSockets += raw
            raw.connect(java.net.InetSocketAddress(host.ipv4, 443), 4_000)
            val ssl = factory.createSocket(raw, host.hostname, 443, true)
                as javax.net.ssl.SSLSocket
            opened += ssl; probeSockets += ssl
            ssl.soTimeout = 4_000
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
                return HostProbe(host, null, elapsedMs(), "${host.hostname} CONNECT $statusLine")
            }
            val inner = factory.createSocket(ssl, "api.ipify.org", 443, true)
                as javax.net.ssl.SSLSocket
            opened += inner; probeSockets += inner
            inner.soTimeout = 4_000
            inner.startHandshake()
            inner.outputStream.write(
                ("GET / HTTP/1.1\r\nHost: api.ipify.org\r\n" +
                    "User-Agent: Badban/2.0\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            inner.outputStream.flush()
            val body = inner.inputStream.bufferedReader().use { it.readText() }.take(4096)
            val ip = parseProbeIp(body.substringAfter("\r\n\r\n", body))
            HostProbe(host, ip, elapsedMs(), if (ip == null) "${host.hostname} bad probe body" else null)
        } catch (e: Exception) {
            HostProbe(
                host, null, elapsedMs(),
                "${host.hostname} ${e.javaClass.simpleName}: " +
                    Redact.text(e.message ?: "").take(120),
            )
        } finally {
            opened.forEach { socket ->
                probeSockets -= socket
                runCatching { socket.close() }
            }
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
        gen: Long,
        initialViaAether: Boolean,
        initialFallback: Boolean,
    ) {
        val auth = android.util.Base64.encodeToString(
            "${pending.creds!!.username}:${pending.creds.password}"
                .toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP,
        )
        Thread {
            val store = Store(this)
            var currentIp = initialIp
            var viaAether = initialViaAether
            var fallback = initialFallback
            var failures = 0
            while (TunnelBus.isCurrent(gen)) {
                if (!sleepWhileCurrent(gen, WatchdogPolicy.PROBE_INTERVAL_MS)) break
                if (!TunnelBus.isCurrent(gen)) break
                if (TunnelBus.state.value !is ConnectionState.Connected) break
                var probeIp = probeCurrentIp(viaAether, host, auth)
                if (probeIp == null) {
                    failures++
                    if (WatchdogPolicy.decide(null, currentIp, failures) ==
                        WatchdogPolicy.Action.CONFIRM_FAILURE
                    ) {
                        if (!sleepWhileCurrent(gen, WatchdogPolicy.CONFIRM_DELAY_MS)) break
                        if (!TunnelBus.isCurrent(gen)) break
                        probeIp = probeCurrentIp(viaAether, host, auth)
                        if (probeIp == null) failures++
                    }
                } else {
                    failures = 0
                }
                when (WatchdogPolicy.decide(probeIp, currentIp, failures)) {
                    WatchdogPolicy.Action.HEALTHY -> Unit
                    WatchdogPolicy.Action.UPDATE_IP -> {
                        val newIp = probeIp!!
                        store.appendDiagnostic(
                            "watchdog: exit IP changed $currentIp -> $newIp " +
                                "via pinned host ${host.hostname} viaAether=$viaAether"
                        )
                        currentIp = newIp
                        TunnelBus.transition(
                            ConnectionState.Connected(
                                pending.centerKey, newIp, sinceMs,
                                viaAether = viaAether, fallback = fallback,
                            )
                        )
                    }
                    WatchdogPolicy.Action.CONFIRM_FAILURE -> Unit
                    WatchdogPolicy.Action.RECONNECT -> {
                        // In Aether mode, first try the live fallback:
                        // if the Windscribe leg itself is still alive,
                        // reload sing-box TCP-only and keep the tunnel
                        // up instead of dropping everything.
                        val fallbackIp = if (viaAether) {
                            fallbackToTcp(pending, host, auth, gen)
                        } else {
                            null
                        }
                        if (!TunnelBus.isCurrent(gen)) break
                        if (fallbackIp != null) {
                            viaAether = false
                            fallback = true
                            currentIp = fallbackIp
                            failures = 0
                            store.recordAetherFailure(pending.centerKey)
                            TunnelBus.transition(
                                ConnectionState.Connected(
                                    pending.centerKey, fallbackIp, sinceMs,
                                    viaAether = false, fallback = true,
                                )
                            )
                            continue
                        }
                        val recovered = reconnectSameHost(pending, host, auth, gen)
                        if (!TunnelBus.isCurrent(gen)) break
                        if (recovered == null) break // Failed already reported
                        currentIp = recovered.first
                        viaAether = recovered.second
                        fallback = recovered.third
                        failures = 0
                        TunnelBus.transition(
                            ConnectionState.Connected(
                                pending.centerKey, recovered.first, sinceMs,
                                viaAether = viaAether, fallback = fallback,
                            )
                        )
                    }
                }
            }
        }.apply { isDaemon = true; name = "badban-watchdog" }.start()
    }

    /** Watchdog probe for the current mode: through Aether's SOCKS5
     *  (WARP trace) in Aether mode, else the pinned-host CONNECT
     *  probe. Null means the current exit path did not answer. */
    private fun probeCurrentIp(
        viaAether: Boolean,
        host: SingBoxConfig.ResolvedHost,
        auth: String,
    ): String? {
        if (!viaAether) return probeOne(host, auth).publicIp
        val chain = aetherChain ?: return null
        if (!chain.isAlive()) return null
        return runCatching {
            val trace = SocksProbe.warpTrace(chain.socksPort, 10_000, probeSockets)
            if (trace.warpOn) trace.ip else null
        }.getOrNull()
    }

    /** Live Aether -> TCP-only fallback without dropping the TUN:
     *  probe the Windscribe leg, reload sing-box with the http
     *  outbound config, stop the Aether chain. Returns the
     *  Windscribe exit IP, or null when the leg itself is dead (the
     *  caller then does the full same-host reconnect). */
    private fun fallbackToTcp(
        pending: PendingConfig.Config,
        host: SingBoxConfig.ResolvedHost,
        auth: String,
        gen: Long,
    ): String? {
        val store = Store(this)
        val ip = probeOne(host, auth).publicIp ?: return null
        if (!TunnelBus.isCurrent(gen)) return null
        val reloaded = runCatching {
            val config = SingBoxConfig.build(
                hosts = listOf(host),
                creds = pending.creds!!,
                allowLan = pending.allowLan,
                logPath = store.engineLogFile().absolutePath,
                cachePath = store.cacheFile().absolutePath,
            )
            server!!.startOrReloadService(config.toString(), OverrideOptions())
        }.isSuccess
        if (!reloaded) return null
        runCatching { aetherChain?.stop() }
        aetherChain = null
        store.appendDiagnostic(
            "watchdog: aether path dead, live fallback to TCP-only ip=$ip"
        )
        android.util.Log.w("BadbanTunnel", "aether dead, live TCP-only fallback")
        return ip
    }

    /** Reconnects to the same pinned host only. Returns
     *  (exitIp, viaAether, fallback), or null after reporting
     *  Failed. Aether is retried first when enabled; its failure
     *  still falls back to TCP-only. */
    private fun reconnectSameHost(
        pending: PendingConfig.Config,
        host: SingBoxConfig.ResolvedHost,
        auth: String,
        gen: Long,
    ): Triple<String, Boolean, Boolean>? {
        val store = Store(this)
        for (attempt in 1..WatchdogPolicy.MAX_RECONNECT_ATTEMPTS) {
            if (!TunnelBus.isCurrent(gen)) return null
            TunnelBus.transition(ConnectionState.Reconnecting(pending.centerKey, attempt, pending.mode))
            store.appendDiagnostic(
                "watchdog: tunnel dead, reconnect attempt $attempt to pinned ${host.hostname}"
            )
            runCatching { server?.closeService() }
            runCatching { aetherChain?.stop() }
            aetherChain = null
            if (!sleepWhileCurrent(gen, WatchdogPolicy.backoffMs(attempt))) return null
            val probe = probeOne(host, auth)
            val windscribeIp = probe.publicIp ?: continue
            var exitIp = windscribeIp
            var viaAether = false
            var fallback = false
            var chain: AetherChain? = null
            if (pending.mode == TunnelMode.WINDSCRIBE_AETHER) {
                val candidate = AetherChain(this) { store.appendDiagnostic(it) }
                try {
                    val trace = candidate.start(
                        proxyIp = host.ipv4,
                        proxyPort = 443,
                        proxyHostname = host.hostname,
                        proxyTls = true,
                        creds = pending.creds!!,
                        deadlineMs = AetherPolicy.deadlineMs(candidate.hasIdentity()),
                        isCurrent = { TunnelBus.isCurrent(gen) },
                        socketRegistry = probeSockets,
                    )
                    chain = candidate
                    aetherChain = candidate
                    viaAether = true
                    exitIp = trace.ip
                    store.clearAetherFailure()
                } catch (e: AetherCancelled) {
                    return null
                } catch (e: Exception) {
                    fallback = true
                    store.recordAetherFailure(pending.centerKey)
                    store.appendDiagnostic(
                        "watchdog: aether failed on reconnect, TCP-only fallback: " +
                            Redact.text(e.message ?: e.javaClass.simpleName)
                    )
                }
            }
            if (!TunnelBus.isCurrent(gen)) {
                chain?.stop()
                if (aetherChain === chain) aetherChain = null
                return null
            }
            val started = runCatching {
                if (server == null) {
                    server = Libbox.newCommandServer(this, this).also { it.start() }
                }
                val config = SingBoxConfig.build(
                    hosts = listOf(host),
                    creds = pending.creds!!,
                    allowLan = pending.allowLan,
                    logPath = store.engineLogFile().absolutePath,
                    cachePath = store.cacheFile().absolutePath,
                    aetherSocksPort = chain?.socksPort,
                )
                server!!.startOrReloadService(config.toString(), OverrideOptions())
                if (!TunnelBus.isCurrent(gen)) {
                    // Disconnect won during reconnect: engine down.
                    runCatching { server?.closeService() }
                    chain?.stop()
                    if (aetherChain === chain) aetherChain = null
                    error("cancelled")
                }
            }.isSuccess
            if (started) {
                store.appendDiagnostic(
                    "watchdog: reconnected to ${host.hostname} ip=$exitIp " +
                        "viaAether=$viaAether fallback=$fallback attempt=$attempt"
                )
                return Triple(exitIp, viaAether, fallback)
            }
            chain?.stop()
            if (aetherChain === chain) aetherChain = null
        }
        if (TunnelBus.isCurrent(gen)) {
            store.appendDiagnostic("watchdog: reconnect failed after " +
                "${WatchdogPolicy.MAX_RECONNECT_ATTEMPTS} attempts to ${host.hostname}")
            Thread { shutdown(toDisconnected = false) }
                .apply { isDaemon = true }.start()
            TunnelBus.force(
                ConnectionState.Failed(
                    pending.centerKey,
                    if (store.language == "en") {
                        "Connection dropped and reconnecting to the same server failed; connect again"
                    } else {
                        "اتصال قطع شد و اتصال مجدد به همان سرور هم موفق نبود؛ دوباره وصل شو"
                    },
                )
            )
        }
        return null
    }

    /** Clean teardown: engine, TUN and callbacks all go down so no
     *  traffic stays locked in a dead tunnel. Epoch invalidation is
     *  the caller's job (disconnect/revoke/destroy), so a connect
     *  failure can still report Failed for its own epoch after
     *  shutting down. */
    private fun shutdown(toDisconnected: Boolean) {
        closeProbeSockets()
        runCatching { aetherChain?.stop() }
        aetherChain = null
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
            // Never overwrite a Failed state with Disconnected: the
            // failure reason (e.g. VPN permission missing) must stay
            // visible instead of silently looking like a clean stop.
            // onDestroy after a failed connect reaches here too.
            if (current !is ConnectionState.Failed) {
                if (current !is ConnectionState.Disconnecting) {
                    TunnelBus.force(ConnectionState.Disconnecting(null))
                }
                TunnelBus.transition(ConnectionState.Disconnected)
            }
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onRevoke() {
        // Another VPN took over or the user revoked permission.
        TunnelBus.invalidate()
        Thread {
            shutdown(toDisconnected = false)
            TunnelBus.force(ConnectionState.Disconnected)
        }.apply { isDaemon = true }.start()
    }

    override fun onDestroy() {
        TunnelBus.invalidate()
        Thread { shutdown(toDisconnected = true) }
            .apply { isDaemon = true }.start()
        super.onDestroy()
    }

    /** Sleep that wakes promptly when the epoch is invalidated
     *  (disconnect), instead of sleeping through the whole delay. */
    private fun sleepWhileCurrent(gen: Long, totalMs: Long): Boolean {
        var remaining = totalMs
        while (remaining > 0) {
            if (!TunnelBus.isCurrent(gen)) return false
            val slice = minOf(remaining, 250L)
            Thread.sleep(slice)
            remaining -= slice
        }
        return TunnelBus.isCurrent(gen)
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
        android.util.Log.i("BadbanTunnel", "TUN established fd=${tun!!.fd}")
        return tun!!.fd
    }

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        check(protect(fd)) { "protect failed" }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        // Exactly like the original client: this app is excluded from
        // its own VPN (addDisallowedApplication), so the *default*
        // network for this process is the real underlying network,
        // never the TUN. registerDefaultNetworkCallback therefore
        // reports the correct interface, including the initial one.
        // (beta.4-beta.9 instead registered a NOT_VPN request callback
        // that could report a non-default network and reported "no
        // interface" when any one of several matching networks was
        // lost; restored to the original in beta.10.) The TUN/VPN
        // guards below are belt-and-braces only.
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
                listener.updateDefaultInterface("", -1, false, false)
            }
        }
        cm.registerDefaultNetworkCallback(cb)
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
        TunnelBus.invalidate()
        Thread { shutdown(toDisconnected = true) }
            .apply { isDaemon = true }.start()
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
        val creds: ProxyCreds?,
        val allowLan: Boolean,
        val mode: TunnelMode = TunnelMode.WINDSCRIBE_TCP,
        // Emulator tunnel-test only (debug builds, set by the debug
        // source set's receiver; no production caller sets these and
        // TunnelService ignores them unless BuildConfig.DEBUG):
        // point the single pinned host at a local mock proxy instead
        // of resolving/probing a real Windscribe host.
        val testProxyIp: String? = null,
        val testProxyPort: Int = 0,
        val testAetherDeadlineMs: Long = 0,
        // beta.14 Aether-tab snapshot: exact protocol + pinned
        // scanned endpoint, frozen at connect time so the watchdog
        // reconnects the same way even if the user changes the
        // selection while connected.
        val aetherProtocol: AetherProtocol = AetherProtocol.MASQUE_H2,
        val aetherEndpoint: String? = null,
    )

    @Volatile private var pending: Config? = null

    fun put(config: Config) { pending = config }
    fun take(): Config? = pending.also { pending = null }
    fun clear() { pending = null }
}

class RealTunnelController(private val context: Context) : TunnelController {
    override fun connectAether(allowLan: Boolean) {
        val store = Store(context)
        val protocol = store.aetherProtocol
        PendingConfig.put(
            PendingConfig.Config(
                centerKey = AETHER_CENTER_KEY,
                centerTitle = "Aether · WARP",
                hostnames = emptyList(),
                creds = null,
                allowLan = allowLan,
                mode = TunnelMode.AETHER_ONLY,
                aetherProtocol = protocol,
                aetherEndpoint = store.endpointFor(protocol),
            )
        )
        startService()
    }

    override fun connectWindscribe(
        center: DataCenter, creds: ProxyCreds, allowLan: Boolean, combined: Boolean,
    ) {
        PendingConfig.put(
            PendingConfig.Config(
                centerKey = center.key,
                centerTitle = "${center.countryName} · ${center.title}",
                hostnames = center.hosts.map { it.hostname },
                creds = creds,
                allowLan = allowLan,
                mode = if (combined) TunnelMode.WINDSCRIBE_AETHER
                else TunnelMode.WINDSCRIBE_TCP,
            )
        )
        startService()
    }

    private fun startService() {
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

/** Human label for a protocol, used in failure messages. */
fun protocolLabel(protocol: AetherProtocol, lang: String): String =
    when (protocol) {
        AetherProtocol.MASQUE_H2 -> "MASQUE HTTP/2"
        AetherProtocol.MASQUE_H3 -> "MASQUE HTTP/3"
        AetherProtocol.WIREGUARD -> "WireGuard"
        AetherProtocol.GOOL -> if (lang == "en") "gool (WireGuard in MASQUE)" else "gool (وایرگارد در MASQUE)"
        AetherProtocol.MIM -> if (lang == "en") "mim (MASQUE in MASQUE)" else "mim (MASQUE در MASQUE)"
    }
