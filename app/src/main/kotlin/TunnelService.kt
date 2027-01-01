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
        // Emulator stability test only: simulate the Aether
        // process dying mid-session; the watchdog must reconnect
        // the same chain by itself. Never in release builds.
        if (BuildConfig.DEBUG && intent?.action == ACTION_TEST_KILL_AETHER) {
            Store(this).appendDiagnostic("test: killing aether process (simulated death)")
            runCatching { aetherChain?.stop() }
            return START_STICKY
        }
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
            if (pending.mode == TunnelMode.AETHER_WINDSCRIBE) {
                connectAetherWindscribe(pending, gen, store)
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
            // No watchdog in the emulator tunnel test (except the
            // beta.19 stability test, which opts in explicitly):
            // it probes the real proxy path, which the mock
            // deliberately is not.
            if (!testMode || pending.testWatchdog) {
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
        val strongWg = protocol == AetherProtocol.WIREGUARD && pending.wgStrong
        val candidate: AetherChain
        val trace: WarpTrace
        try {
            val startedChain = startAetherChain(pending, gen, store)
            candidate = startedChain.first
            trace = startedChain.second
        } catch (e: AetherCancelled) {
            return
        } catch (e: Exception) {
            store.appendDiagnostic(
                "aether protocol=${protocol.key} endpoint=${endpoint ?: "scan"} " +
                    "strongWg=$strongWg failed: " +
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
                        when {
                            strongWg && store.language == "en" ->
                                "Strong WireGuard could not connect after all " +
                                    "attempts (gfw/aggressive obfuscation, endpoint " +
                                    "rotation and alternative ports). This network " +
                                    "probably blocks WireGuard UDP; try MASQUE " +
                                    "HTTP/2 instead, or scan again in Settings."
                            strongWg ->
                                "وایرگارد قوی با همه تلاش‌ها وصل نشد (مبهم‌سازی " +
                                    "gfw و aggressive، چرخش اندپوینت‌های اسکن‌شده و " +
                                    "پورت‌های جایگزین). احتمالاً این شبکه UDP " +
                                    "وایرگارد را می‌بندد؛ MASQUE HTTP/2 را امتحان کن " +
                                    "یا در تنظیمات دوباره اسکن کن."
                            store.language == "en" ->
                                "Aether could not connect with " +
                                    "${protocolLabel(protocol, "en")} within the " +
                                    "time budget, even after the smart engine " +
                                    "tested its obfuscation combinations on the " +
                                    "scanned endpoints. This network is likely " +
                                    "blocking or cutting this transport. Next step: " +
                                    when (protocol) {
                                        AetherProtocol.MASQUE_H2 ->
                                            "try MASQUE HTTP/3, run the internet " +
                                                "quality check in Settings, or use " +
                                                "the Windscribe tab / reverse combination."
                                        AetherProtocol.MASQUE_H3 ->
                                            "try MASQUE HTTP/2, or run the internet " +
                                                "quality check in Settings."
                                        else ->
                                            "try MASQUE HTTP/3 or HTTP/2, or run the " +
                                                "internet quality check in Settings."
                                    }
                            else ->
                                "Aether با پروتکل ${protocolLabel(protocol, "fa")} " +
                                    "در مهلت مشخص وصل نشد؛ موتور هوشمند ترکیب‌های " +
                                    "مبهم‌سازی را روی اندپوینت‌های اسکن‌شده تست کرد " +
                                    "ولی جواب نگرفت. به‌احتمال زیاد این شبکه این " +
                                    "ترنسپورت را می‌بندد یا قطع می‌کند. قدم بعدی: " +
                                    when (protocol) {
                                        AetherProtocol.MASQUE_H2 ->
                                            "MASQUE HTTP/3 را امتحان کن، یا در تنظیمات " +
                                                "«بررسی کیفیت اینترنت» را بزن، یا از تب " +
                                                "Windscribe / ترکیب معکوس استفاده کن."
                                        AetherProtocol.MASQUE_H3 ->
                                            "MASQUE HTTP/2 را امتحان کن، یا در تنظیمات " +
                                                "«بررسی کیفیت اینترنت» را بزن."
                                        else ->
                                            "MASQUE HTTP/3 یا HTTP/2 را امتحان کن، یا در " +
                                                "تنظیمات «بررسی کیفیت اینترنت» را بزن."
                                    }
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
        if (!testMode || pending.testWatchdog) {
            startWatchdogAetherOnly(pending, trace.ip, sinceMs, gen)
        }
    }


    /**
     * Reverse combination (beta.17, Aether tab, only with a
     * signed-in Windscribe account): Aether connects FIRST with
     * the exact selected protocol (auto-scan / smart engine /
     * strong WireGuard exactly like Aether-only), THEN the
     * Windscribe HTTPS proxy is probed THROUGH the Aether SOCKS5
     * and sing-box detours its http outbound through that SOCKS5,
     * so traffic goes TUN -> Aether/WARP -> Windscribe -> internet
     * and the final exit IP is Windscribe's. Mirror image of the
     * Windscribe-tab combined mode. No silent fallback: if either
     * leg fails, the failure names the leg honestly.
     */
    private fun connectAetherWindscribe(
        pending: PendingConfig.Config, gen: Long, store: Store,
    ) {
        TunnelBus.transition(
            ConnectionState.Probing(pending.centerKey, TunnelMode.AETHER_WINDSCRIBE)
        )
        val fa = store.language != "en"
        val testMode = BuildConfig.DEBUG && pending.testProxyIp != null &&
            pending.testProxyPort > 0
        // Leg 1: Aether, exactly like the Aether-only connect.
        val startedChain = try {
            startAetherChain(pending, gen, store)
        } catch (e: AetherCancelled) {
            return
        } catch (e: Exception) {
            store.appendDiagnostic(
                "reverse aether leg failed protocol=${pending.aetherProtocol.key}: " +
                    Redact.text(e.message ?: e.javaClass.simpleName)
            )
            if (!TunnelBus.isCurrent(gen)) return
            shutdown(toDisconnected = false)
            if (TunnelBus.isCurrent(gen)) {
                TunnelBus.force(
                    ConnectionState.Failed(
                        pending.centerKey,
                        if (fa) {
                            "ترکیب معکوس وصل نشد: اول Aether با پروتکل " +
                                "${protocolLabel(pending.aetherProtocol, "fa")} " +
                                "وصل نشد، پس Windscribe هم سوار نشد. " +
                                "پروتکل دیگری را امتحان کن یا سوییچ ترکیب با " +
                                "Windscribe را خاموش کن."
                        } else {
                            "Reverse combination failed: Aether " +
                                "(${protocolLabel(pending.aetherProtocol, "en")}) " +
                                "did not connect first, so Windscribe was " +
                                "never layered on top. Try another protocol " +
                                "or turn the Combine with Windscribe switch off."
                        },
                        TunnelMode.AETHER_WINDSCRIBE,
                    )
                )
            }
            return
        }
        val chain = startedChain.first
        val warpTrace = startedChain.second
        aetherChain = chain
        if (!TunnelBus.isCurrent(gen)) {
            chain.stop()
            if (aetherChain === chain) aetherChain = null
            return
        }
        store.appendDiagnostic(
            "reverse aether leg up protocol=${pending.aetherProtocol.key} " +
                "warp=${warpTrace.ip} loc=${warpTrace.loc ?: "?"}; " +
                "now Windscribe on top"
        )
        updateProbingDetail(
            pending, gen,
            if (fa) {
                "Aether وصل شد؛ حالا Windscribe…"
            } else {
                "Aether is up; now connecting Windscribe on top…"
            },
        )
        // Leg 2: Windscribe, probed THROUGH the Aether SOCKS5.
        // beta.18: credentials are fetched only NOW, through the
        // Aether SOCKS5 (direct fetch is a fallback after Aether
        // is already up). beta.17 fetched them on the raw network
        // before leg 1, so a filtered API meant Aether itself
        // never started.
        val creds = pending.creds
            ?: fetchReverseCredentials(pending, chain, store, gen)
        if (!TunnelBus.isCurrent(gen)) {
            chain.stop()
            if (aetherChain === chain) aetherChain = null
            return
        }
        if (creds == null) {
            store.appendDiagnostic(
                "reverse windscribe leg failed: credentials unavailable " +
                    "through aether and direct"
            )
            shutdown(toDisconnected = false)
            if (TunnelBus.isCurrent(gen)) {
                TunnelBus.force(
                    ConnectionState.Failed(
                        pending.centerKey,
                        if (fa) {
                            "ترکیب معکوس وصل نشد: Aether وصل شد ولی " +
                                "اعتبار Windscribe گرفته نشد (نه از داخل " +
                                "Aether، نه مستقیم). دوباره تلاش کن یا " +
                                "سوییچ ترکیب را خاموش کن."
                        } else {
                            "Reverse combination failed: Aether connected " +
                                "but the Windscribe credentials could not " +
                                "be fetched (neither through Aether nor " +
                                "directly). Try again or turn the " +
                                "combination switch off."
                        },
                        TunnelMode.AETHER_WINDSCRIBE,
                    )
                )
            }
            return
        }
        updateProbingDetail(
            pending, gen,
            if (fa) {
                "تست سرورهای Windscribe از داخل Aether…"
            } else {
                "Aether is up; testing Windscribe servers through it…"
            },
        )
        // beta.18: candidates are hostnames, probed by name
        // through the SOCKS5 so DNS resolves remotely inside
        // WARP. beta.17 resolved them with the local resolver
        // first -- a filtered/poisoned local DNS handed the
        // chain a dead IP even though Aether itself was fine.
        val candidates = if (testMode) {
            listOf(
                SingBoxConfig.ResolvedHost(
                    pending.hostnames.first(), pending.testProxyIp!!
                )
            )
        } else pending.hostnames
            .mapNotNull { Validation.validateProxyHostname(it) }
            .distinct()
            .map { SingBoxConfig.ResolvedHost(it, "") }
        val auth = android.util.Base64.encodeToString(
            "${creds.username}:${creds.password}".toByteArray(Charsets.UTF_8),
            android.util.Base64.NO_WRAP,
        )
        // beta.18: probe in parallel, exactly like the Windscribe
        // tab. beta.17 probed every host of the center one by
        // one (up to ~25s each), so a center with many hosts
        // looked like it never connects.
        val probeStartedMs = System.currentTimeMillis()
        val probes = probeReverseParallel(
            candidates, auth, chain.socksPort, pending, testMode,
        )
        store.appendDiagnostic(
            "reverse probe hosts=${candidates.size} parallel " +
                "answered=${probes.count { it.publicIp != null }} " +
                "elapsedMs=${System.currentTimeMillis() - probeStartedMs} " +
                "errors=${probes.mapNotNull { it.error }.take(3)}"
        )
        if (!TunnelBus.isCurrent(gen)) {
            chain.stop()
            if (aetherChain === chain) aetherChain = null
            return
        }
        val best = chooseFastest(probes)
        if (best == null || best.publicIp == null) {
            val reason = probes.firstOrNull { it.error != null }?.error
                ?: "no Windscribe host answered through Aether"
            store.appendDiagnostic(
                "reverse windscribe leg failed through aether: $reason"
            )
            shutdown(toDisconnected = false)
            if (TunnelBus.isCurrent(gen)) {
                TunnelBus.force(
                    ConnectionState.Failed(
                        pending.centerKey,
                        if (fa) {
                            "ترکیب معکوس وصل نشد: Aether وصل شد ولی " +
                                "Windscribe از داخل آن جواب نداد " +
                                "(${Redact.text(reason).take(140)}). سرور " +
                                "دیگری در تب Windscribe انتخاب کن یا " +
                                "سوییچ ترکیب را خاموش کن."
                        } else {
                            "Reverse combination failed: Aether connected " +
                                "but Windscribe did not answer through it " +
                                "(${Redact.text(reason).take(140)}). Pick " +
                                "another server on the Windscribe tab or " +
                                "turn the combination switch off."
                        },
                        TunnelMode.AETHER_WINDSCRIBE,
                    )
                )
            }
            return
        }
        // sing-box pins one IPv4 for the whole session (stable
        // exit IP). Resolve the winning hostname through Aether
        // (DoH inside WARP); the local resolver is only a
        // fallback, never the first source (beta.18).
        val chosenIp = if (testMode) {
            best.host.ipv4
        } else {
            runCatching {
                SocksHttp.dohResolveIpv4(
                    chain.socksPort, best.host.hostname, probeSockets,
                )
            }.onFailure {
                store.appendDiagnostic(
                    "reverse doh resolve failed host=${best.host.hostname}: " +
                        "${it.javaClass.simpleName} ${Redact.text(it.message ?: "")}"
                )
            }.getOrNull() ?: runCatching {
                InetAddress.getAllByName(best.host.hostname)
                    .first { it is Inet4Address }.hostAddress
            }.getOrNull()
        }
        if (!TunnelBus.isCurrent(gen)) {
            chain.stop()
            if (aetherChain === chain) aetherChain = null
            return
        }
        if (chosenIp.isNullOrBlank()) {
            store.appendDiagnostic(
                "reverse windscribe leg failed: could not resolve " +
                    "${best.host.hostname} through aether (DoH) or locally"
            )
            shutdown(toDisconnected = false)
            if (TunnelBus.isCurrent(gen)) {
                TunnelBus.force(
                    ConnectionState.Failed(
                        pending.centerKey,
                        if (fa) {
                            "ترکیب معکوس وصل نشد: Aether وصل شد و " +
                                "Windscribe جواب داد، ولی آدرس سرورش " +
                                "حل نشد. سرور دیگری انتخاب کن یا " +
                                "دوباره تلاش کن."
                        } else {
                            "Reverse combination failed: Aether connected " +
                                "and Windscribe answered, but its server " +
                                "address could not be resolved. Pick " +
                                "another server or try again."
                        },
                        TunnelMode.AETHER_WINDSCRIBE,
                    )
                )
            }
            return
        }
        store.appendDiagnostic(
            "reverse chosen host=${best.host.hostname} ip=$chosenIp " +
                "probeMs=${best.elapsedMs}"
        )
        val chosen = SingBoxConfig.ResolvedHost(best.host.hostname, chosenIp)
        val exitIp = best.publicIp
        val started = runCatching {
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
                aetherSocksPort = chain.socksPort,
                reverseCombined = true,
            )
            server!!.startOrReloadService(config.toString(), OverrideOptions())
        }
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
                    TunnelMode.AETHER_WINDSCRIBE,
                )
            )
            return
        }
        store.appendDiagnostic(
            "connected reverse aether->windscribe protocol=" +
                "${pending.aetherProtocol.key} warp=${warpTrace.ip} " +
                "host=${chosen.hostname} exit=$exitIp"
        )
        android.util.Log.i(
            "BadbanTunnel",
            "engine started reverse aether->windscribe host=${chosen.hostname} exit=$exitIp",
        )
        val sinceMs = System.currentTimeMillis()
        TunnelBus.transition(
            ConnectionState.Connected(
                pending.centerKey, exitIp, sinceMs,
                viaAether = true, fallback = false,
                mode = TunnelMode.AETHER_WINDSCRIBE,
            )
        )
        startForegroundWithNotification(pending.centerTitle)
        if (!testMode || pending.testWatchdog) {
            startWatchdogReverse(pending, chosen, creds, auth, exitIp, sinceMs, gen)
        }
    }

    /** beta.18 reverse leg 2 credential fetch: THROUGH the
     *  already-connected Aether SOCKS5 first (remote DNS, the
     *  raw network is never needed), direct only as a fallback
     *  now that Aether is up. Null when both fail or the attempt
     *  was cancelled; the caller names the leg honestly. */
    private fun fetchReverseCredentials(
        pending: PendingConfig.Config,
        chain: AetherChain,
        store: Store,
        gen: Long,
    ): ProxyCreds? {
        val authHash = pending.authHash ?: return null
        val fa = store.language != "en"
        updateProbingDetail(
            pending, gen,
            if (fa) {
                "گرفتن اعتبار Windscribe از داخل Aether…"
            } else {
                "Aether is up; fetching Windscribe credentials through it…"
            },
        )
        val api = WindscribeApi()
        runCatching {
            api.getCredentialsViaSocks(authHash, chain.socksPort, probeSockets)
        }.onSuccess { creds ->
            store.appendDiagnostic("reverse credentials fetched through aether")
            return creds
        }.onFailure {
            store.appendDiagnostic(
                "reverse credentials through aether failed: " +
                    "${it.javaClass.simpleName} " +
                    Redact.text(it.message ?: "").take(140) +
                    "; trying direct (aether already up)"
            )
        }
        if (!TunnelBus.isCurrent(gen)) return null
        return runCatching { api.getCredentialsBlocking(authHash) }
            .onSuccess {
                store.appendDiagnostic("reverse credentials fetched direct (fallback)")
            }
            .onFailure {
                store.appendDiagnostic(
                    "reverse credentials direct failed: " +
                        "${it.javaClass.simpleName} " +
                        Redact.text(it.message ?: "").take(140)
                )
            }
            .getOrNull()
    }

    /** beta.18: reverse-leg host probe in parallel (bounded),
     *  like [selectFastestHost] on the Windscribe tab. The pool
     *  is registered as [probePool] so a disconnect stops it. */
    private fun probeReverseParallel(
        candidates: List<SingBoxConfig.ResolvedHost>,
        auth: String,
        socksPort: Int,
        pending: PendingConfig.Config,
        testMode: Boolean,
    ): List<HostProbe> {
        if (candidates.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(
            candidates.size.coerceIn(1, 12)
        )
        probePool = pool
        try {
            val futures = candidates.map { host ->
                pool.submit<HostProbe> {
                    probeReverseOne(host, auth, socksPort, pending, testMode)
                }
            }
            return futures.mapNotNull { future ->
                runCatching {
                    future.get(35, java.util.concurrent.TimeUnit.SECONDS)
                }.getOrNull()
            }
        } finally {
            pool.shutdownNow()
            if (probePool === pool) probePool = null
        }
    }

    /** SOCKS5 CONNECT through the local Aether process to
     *  [destHost]:[destPort]; returns the connected socket.
     *  Destination is sent as a domain name (remote DNS). */
    private fun socksConnect(
        socksPort: Int, destHost: String, destPort: Int, timeoutMs: Int,
        opened: MutableList<java.net.Socket>? = null,
    ): java.net.Socket = SocksHttp.socksConnect(
        socksPort, destHost, destPort, timeoutMs, probeSockets, opened,
    )

    /** Reverse-leg probe: through Aether SOCKS5 to the Windscribe
     *  proxy, TLS to it, CONNECT api.ipify.org with auth, TLS to
     *  ipify, read the exit IP. That IP is the Windscribe exit --
     *  the exact path sing-box will use with detour=aether. */
    private fun probeReverseOne(
        host: SingBoxConfig.ResolvedHost,
        auth: String,
        socksPort: Int,
        pending: PendingConfig.Config,
        testMode: Boolean,
        targetHost: String = "api.ipify.org",
        targetPath: String = "/",
    ): HostProbe {
        val startedNs = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - startedNs) / 1_000_000
        val opened = mutableListOf<java.net.Socket>()
        // Hard overall deadline: per-read soTimeout alone can be
        // defeated by a peer trickling bytes (seen in CI when the
        // mock was unreachable inside WARP and something answered
        // slowly). Closing the sockets unblocks every read.
        val deadline = Thread {
            try {
                Thread.sleep(25_000)
                opened.forEach { runCatching { it.close() } }
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }
        return try {
            val factory = javax.net.ssl.SSLSocketFactory.getDefault()
                as javax.net.ssl.SSLSocketFactory
            // beta.18: production probes the Windscribe HOSTNAME
            // through the SOCKS5, so DNS resolves remotely inside
            // WARP (never the local resolver). Test mode keeps
            // the public CI mock IP:port, reached through WARP,
            // never the emulator loopback.
            val raw = socksConnect(
                socksPort,
                if (testMode) host.ipv4 else host.hostname,
                if (testMode) pending.testProxyPort else 443,
                8_000,
                opened,
            )
            val proxySocket: java.net.Socket = if (testMode) {
                raw
            } else {
                val ssl = factory.createSocket(raw, host.hostname, 443, true)
                    as javax.net.ssl.SSLSocket
                opened += ssl; probeSockets += ssl
                ssl.soTimeout = 8_000
                ssl.sslParameters = ssl.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                }
                ssl.startHandshake()
                ssl
            }
            val out = proxySocket.getOutputStream()
            out.write(
                ("CONNECT $targetHost:443 HTTP/1.1\r\n" +
                    "Host: $targetHost:443\r\n" +
                    "Proxy-Authorization: Basic $auth\r\n" +
                    "Proxy-Connection: keep-alive\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            out.flush()
            val input = proxySocket.getInputStream()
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
                return HostProbe(
                    host, null, elapsedMs(),
                    "${host.hostname} CONNECT through aether $statusLine",
                )
            }
            val inner = factory.createSocket(proxySocket, targetHost, 443, true)
                as javax.net.ssl.SSLSocket
            opened += inner; probeSockets += inner
            inner.soTimeout = 8_000
            inner.sslParameters = inner.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
            }
            inner.startHandshake()
            inner.outputStream.write(
                ("GET $targetPath HTTP/1.1\r\nHost: $targetHost\r\n" +
                    "User-Agent: Badban/2.0\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            inner.outputStream.flush()
            val body = inner.inputStream.bufferedReader().use { it.readText() }
                .take(4096)
            val ip = parseProbeIp(body.substringAfter("\r\n\r\n", body))
            HostProbe(
                host, ip, elapsedMs(),
                if (ip == null) "${host.hostname} bad reverse probe body" else null,
            )
        } catch (e: Exception) {
            HostProbe(
                host, null, elapsedMs(),
                "${host.hostname} through aether ${e.javaClass.simpleName}: " +
                    Redact.text(e.message ?: "").take(120),
            )
        } finally {
            deadline.interrupt()
            opened.forEach { socket ->
                probeSockets -= socket
                runCatching { socket.close() }
            }
        }
    }
    /** Watchdog for the reverse chain (beta.19 stability-first):
     *  probe the Windscribe exit THROUGH the live Aether SOCKS5 to
     *  the same pinned host, trying two independent targets.
     *  Transient failures ride out on the same tunnel (no
     *  reconnect, no IP change); only a dead Aether process or
     *  ~3 minutes of consecutive probe failures rebuild the SAME
     *  chain (same endpoint/combo, same Windscribe host). */
    private fun startWatchdogReverse(
        pending: PendingConfig.Config,
        host: SingBoxConfig.ResolvedHost,
        creds: ProxyCreds,
        auth: String,
        initialIp: String,
        sinceMs: Long,
        gen: Long,
    ) {
        val testMode = BuildConfig.DEBUG && pending.testProxyIp != null &&
            pending.testProxyPort > 0
        Thread {
            val store = Store(this)
            val sessionIp = initialIp
            var failures = 0
            while (TunnelBus.isCurrent(gen)) {
                try {
                    if (!sleepWhileCurrent(gen, WatchdogPolicy.PROBE_INTERVAL_MS)) break
                    if (!TunnelBus.isCurrent(gen)) break
                    if (TunnelBus.state.value !is ConnectionState.Connected) break
                    val chain = aetherChain
                    val processDead = chain == null || !chain.isAlive()
                    var probe = if (!processDead) {
                        probeReverseTwoTargets(host, auth, chain!!.socksPort, pending, testMode)
                    } else {
                        HostProbe(host, null, 0, "aether process dead")
                    }
                    if (probe.publicIp == null && !processDead) {
                        failures++
                        store.appendDiagnostic(
                            "watchdog reverse: probe failed $failures/" +
                                "${WatchdogPolicy.FAILURES_BEFORE_RECONNECT} " +
                                "host=${host.hostname} error=${probe.error}"
                        )
                        if (failures < WatchdogPolicy.FAILURES_BEFORE_RECONNECT) {
                            if (!sleepWhileCurrent(gen, WatchdogPolicy.CONFIRM_DELAY_MS)) break
                            if (!TunnelBus.isCurrent(gen)) break
                            val live = aetherChain
                            if (live != null && live.isAlive()) {
                                probe = probeReverseTwoTargets(
                                    host, auth, live.socksPort, pending, testMode,
                                )
                                if (probe.publicIp == null) {
                                    failures++
                                    store.appendDiagnostic(
                                        "watchdog reverse: confirm probe failed " +
                                            "$failures/${WatchdogPolicy.FAILURES_BEFORE_RECONNECT} " +
                                            "error=${probe.error}"
                                    )
                                }
                            }
                        }
                    }
                    if (probe.publicIp != null) {
                        if (failures > 0) {
                            store.appendDiagnostic(
                                "watchdog reverse: recovered after $failures failed " +
                                    "probes on the SAME tunnel host=${host.hostname} " +
                                    "ip=${probe.publicIp} (no reconnect, no IP change)"
                            )
                        }
                        failures = 0
                    }
                    val action = if (processDead) {
                        WatchdogPolicy.Action.RECONNECT
                    } else {
                        WatchdogPolicy.decide(probe.publicIp, sessionIp, failures)
                    }
                    when (action) {
                        WatchdogPolicy.Action.HEALTHY,
                        WatchdogPolicy.Action.CONFIRM_FAILURE -> Unit
                        WatchdogPolicy.Action.PROVIDER_ROTATED_IP -> {
                            // Provider-side rotation for new connections:
                            // log it honestly, keep the pinned session
                            // IP on screen, never reconnect for it.
                            store.appendDiagnostic(
                                "watchdog reverse: provider rotated exit for new " +
                                    "connections sessionIp=$sessionIp probeIp=${probe.publicIp} " +
                                    "host=${host.hostname}; tunnel kept, no reconnect"
                            )
                        }
                        WatchdogPolicy.Action.RECONNECT -> {
                            store.appendDiagnostic(
                                "watchdog reverse: reconnecting SAME chain " +
                                    "host=${host.hostname} reason=" +
                                    if (processDead) "aether process dead"
                                    else "$failures consecutive probe failures"
                            )
                            var recovered: String? = null
                            for (attempt in 1..WatchdogPolicy.MAX_RECONNECT_ATTEMPTS) {
                                if (!TunnelBus.isCurrent(gen)) break
                                TunnelBus.transition(
                                    ConnectionState.Reconnecting(
                                        pending.centerKey, attempt,
                                        TunnelMode.AETHER_WINDSCRIBE,
                                    )
                                )
                                store.appendDiagnostic(
                                    "watchdog reverse: reconnect attempt $attempt " +
                                        "(aether first, then windscribe, same host)"
                                )
                                runCatching { server?.closeService() }
                                runCatching { aetherChain?.stop() }
                                aetherChain = null
                                if (!sleepWhileCurrent(
                                        gen, WatchdogPolicy.backoffMs(attempt),
                                    )
                                ) break
                                val restarted = try {
                                    startAetherChain(
                                        pending, gen, store,
                                        maxAttempts = 1, allowAutoScan = false,
                                        sessionOnly = true,
                                    )
                                } catch (e: AetherCancelled) {
                                    break
                                } catch (e: Exception) {
                                    store.appendDiagnostic(
                                        "watchdog reverse: aether leg failed " +
                                            "attempt=$attempt: " +
                                            Redact.text(e.message ?: "")
                                    )
                                    null
                                } ?: continue
                                val newChain = restarted.first
                                if (!TunnelBus.isCurrent(gen)) {
                                    newChain.stop()
                                    break
                                }
                                val legProbe = probeReverseTwoTargets(
                                    host, auth, newChain.socksPort, pending, testMode,
                                )
                                val ip = legProbe.publicIp
                                if (ip == null) {
                                    store.appendDiagnostic(
                                        "watchdog reverse: windscribe leg failed " +
                                            "attempt=$attempt: ${legProbe.error}"
                                    )
                                    newChain.stop()
                                    continue
                                }
                                val started = runCatching {
                                    if (server == null) {
                                        server = Libbox.newCommandServer(this, this)
                                            .also { it.start() }
                                    }
                                    val config = SingBoxConfig.build(
                                        hosts = listOf(host),
                                        creds = creds,
                                        allowLan = pending.allowLan,
                                        logPath = store.engineLogFile().absolutePath,
                                        cachePath = store.cacheFile().absolutePath,
                                        proxyPort = if (testMode) pending.testProxyPort else 443,
                                        proxyTls = !testMode,
                                        aetherSocksPort = newChain.socksPort,
                                        reverseCombined = true,
                                    )
                                    server!!.startOrReloadService(
                                        config.toString(), OverrideOptions(),
                                    )
                                    if (!TunnelBus.isCurrent(gen)) {
                                        runCatching { server?.closeService() }
                                        error("cancelled")
                                    }
                                }.isSuccess
                                if (started) {
                                    aetherChain = newChain
                                    recovered = ip
                                    store.appendDiagnostic(
                                        "watchdog reverse: reconnected same host=" +
                                            "${host.hostname} exit=$ip attempt=$attempt"
                                    )
                                    break
                                }
                                newChain.stop()
                            }
                            if (!TunnelBus.isCurrent(gen)) break
                            if (recovered == null) {
                                Thread { shutdown(toDisconnected = false) }
                                    .apply { isDaemon = true }.start()
                                TunnelBus.force(
                                    ConnectionState.Failed(
                                        pending.centerKey,
                                        if (store.language == "en") {
                                            "Reverse combination dropped and " +
                                                "reconnecting to the same server failed; connect again"
                                        } else {
                                            "ترکیب معکوس قطع شد و اتصال مجدد به همان " +
                                                "سرور هم موفق نبود؛ دوباره وصل شو"
                                        },
                                        TunnelMode.AETHER_WINDSCRIBE,
                                    )
                                )
                                break
                            }
                            failures = 0
                            TunnelBus.transition(
                                ConnectionState.Connected(
                                    pending.centerKey, recovered, sinceMs,
                                    viaAether = true,
                                    mode = TunnelMode.AETHER_WINDSCRIBE,
                                )
                            )
                        }
                    }
                } catch (e: Exception) {
                    // The watchdog must never die silently and leave a
                    // false Connected on screen (beta.18 risk).
                    if (!TunnelBus.isCurrent(gen)) break
                    store.appendDiagnostic(
                        "watchdog reverse: loop error " +
                            "${e.javaClass.simpleName}: ${Redact.text(e.message ?: "")}; continuing"
                    )
                    if (!sleepWhileCurrent(gen, WatchdogPolicy.CONFIRM_DELAY_MS)) break
                }
            }
        }.apply { isDaemon = true; name = "badban-watchdog-reverse" }.start()
    }

    /** Two independent exit-IP targets through the same pinned
     *  host; either answering proves the chain is alive. */
    private fun probeReverseTwoTargets(
        host: SingBoxConfig.ResolvedHost,
        auth: String,
        socksPort: Int,
        pending: PendingConfig.Config,
        testMode: Boolean,
    ): HostProbe {
        val first = probeReverseOne(host, auth, socksPort, pending, testMode)
        if (first.publicIp != null) return first
        val second = probeReverseOne(
            host, auth, socksPort, pending, testMode,
            targetHost = "www.cloudflare.com", targetPath = "/cdn-cgi/trace",
        )
        return if (second.publicIp != null) second else first
    }

    /**
     * beta.15 auto-scan: when the user has NOT saved a manual
     * endpoint for this protocol, connecting first scans the
     * network (turbo, real handshakes) and connects to the best
     * endpoint found. A manual endpoint always has priority and
     * no auto-scan runs; clearing it returns to automatic. The
     * auto-found endpoint is used for this connect only -- it is
     * never saved as "manual", so the next connect scans again.
     * Scan failure/empty is not fatal: the connect proceeds and
     * the core picks/scans by itself. Disconnect always wins.
     */
    private fun autoScanIfNeeded(
        pending: PendingConfig.Config,
        gen: Long,
        store: Store,
    ) {
        val protocol = pending.aetherProtocol
        val fa = store.language != "en"
        if (pending.testWgAttempts != null) return
        if (!AetherPolicy.shouldAutoScan(pending.aetherEndpoint)) {
            val label = if (fa) {
                "اندپوینت دستی ${pending.aetherEndpoint} اولویت دارد؛ اسکن خودکار انجام نمی‌شود"
            } else {
                "manual endpoint ${pending.aetherEndpoint} has priority; no auto-scan"
            }
            store.appendDiagnostic("auto-scan skipped: $label")
            android.util.Log.i("BadbanTunnel", "auto-scan skipped: $label")
            return
        }
        val startLabel = if (fa) {
            "اسکن خودکار بهترین اندپوینت…"
        } else {
            "Auto-scanning best endpoint…"
        }
        store.appendDiagnostic("auto-scan start protocol=${protocol.key} $startLabel")
        android.util.Log.i("BadbanTunnel", "auto-scan start protocol=${protocol.key}")
        updateProbingDetail(pending, gen, startLabel)
        val scanner = EndpointScanner(
            context = this,
            onLog = { store.appendDiagnostic("auto-scan $it") },
            onResult = { result ->
                if (result.best) {
                    val label = if (fa) {
                        "بهترین تا حالا: ${result.endpoint}"
                    } else {
                        "Best so far: ${result.endpoint}"
                    }
                    updateProbingDetail(pending, gen, label)
                }
            },
        )
        // Disconnect during the scan cancels the scanner process.
        val canceller = Thread {
            try {
                while (TunnelBus.isCurrent(gen)) {
                    Thread.sleep(200)
                }
                scanner.cancel()
            } catch (e: InterruptedException) {
                // Scan finished first; nothing to cancel. (An
                // uncaught interrupt here crashed the app process
                // in CI and aborted the whole test run.)
                return@Thread
            }
        }.apply { isDaemon = true; name = "badban-autoscan-cancel" }
        canceller.start()
        val results = try {
            scanner.scan(
                protocol, AetherScanMode.TURBO,
                timeoutMs = AetherPolicy.AUTO_SCAN_TIMEOUT_MS,
            )
        } catch (e: AetherCancelled) {
            throw e
        } catch (e: Exception) {
            store.appendDiagnostic(
                "auto-scan failed protocol=${protocol.key}: " +
                    Redact.text(e.message ?: e.javaClass.simpleName) +
                    "; connecting without a pinned endpoint"
            )
            emptyList()
        } finally {
            canceller.interrupt()
        }
        if (!TunnelBus.isCurrent(gen)) throw AetherCancelled()
        val best = results.firstOrNull { it.best } ?: results.firstOrNull()
        if (best == null) {
            val label = if (fa) {
                "اسکن نتیجه نداد؛ اتصال با انتخاب هسته…"
            } else {
                "Scan empty; connecting with core pick…"
            }
            store.appendDiagnostic("auto-scan empty protocol=${protocol.key} $label")
            android.util.Log.w("BadbanTunnel", "auto-scan empty protocol=${protocol.key}")
            updateProbingDetail(pending, gen, label)
            return
        }
        pending.aetherEndpoint = best.endpoint
        pending.wgEndpoints = results.map { it.endpoint }
        if (pending.testProxyIp == null) {
            store.saveScanEndpoints(protocol, pending.wgEndpoints)
        }
        val label = if (fa) {
            "بهترین اندپوینت: ${best.endpoint} · ${best.rttMs.toInt()}ms"
        } else {
            "Best endpoint: ${best.endpoint} · ${best.rttMs.toInt()}ms"
        }
        store.appendDiagnostic("auto-scan done protocol=${protocol.key} $label")
        android.util.Log.i("BadbanTunnel", "auto-scan done protocol=${protocol.key} $label")
        updateProbingDetail(pending, gen, label)
    }

    private fun updateProbingDetail(
        pending: PendingConfig.Config, gen: Long, label: String,
    ) {
        if (!TunnelBus.isCurrent(gen)) return
        if (TunnelBus.state.value is ConnectionState.Probing) {
            TunnelBus.transition(
                ConnectionState.Probing(
                    pending.centerKey, pending.mode, label,
                )
            )
        }
    }

    /** Smart-engine winner slot for this network + protocol.
     *  Transport + DNS servers identify the network without any
     *  SSID/location permission; a different network gets its own
     *  winner, the same network reconnects fast. */
    private fun smartWinnerKey(protocol: AetherProtocol): String {
        val cm = getSystemService(ConnectivityManager::class.java)
        val network = cm?.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        val transport = when {
            caps == null -> "none"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
            else -> "other"
        }
        val dns = network?.let { cm.getLinkProperties(it) }
            ?.dnsServers?.joinToString(",") { it.hostAddress ?: "" }
            ?: ""
        return "${protocol.key}|$transport|${dns.hashCode()}"
    }

    /**
     * Starts the Aether chain for the selected protocol with the
     * beta.15 smart engine: it tests obfuscation combinations
     * itself (noize profiles x fragment size/delay on HTTP/2
     * carriers, opener kinds on HTTP/3, strong-WireGuard endpoint
     * rotation + alternative ports), in intelligent order, and
     * connects with the first combination that really works --
     * verified by a real WARP trace through the SOCKS5. The
     * winning combo is saved for this network+protocol and tried
     * first next time; if it fails, the ladder re-searches and
     * the new winner replaces it. The user configures nothing.
     * Manual disconnect always wins; no silent protocol switch.
     */
    private fun startAetherChain(
        pending: PendingConfig.Config,
        gen: Long,
        store: Store,
        maxAttempts: Int = Int.MAX_VALUE,
        allowAutoScan: Boolean = true,
        sessionOnly: Boolean = false,
    ): Pair<AetherChain, WarpTrace> {
        val protocol = pending.aetherProtocol
        val strongWg = protocol == AetherProtocol.WIREGUARD && pending.wgStrong
        val manualEndpoint = pending.aetherEndpoint
        if (allowAutoScan) autoScanIfNeeded(pending, gen, store)
        val ladder = when {
            // beta.19 watchdog reconnect: exactly the attempt that
            // connected this session, nothing else.
            sessionOnly && pending.sessionAttempt != null ->
                listOf(pending.sessionAttempt!!)
            pending.testWgAttempts != null -> pending.testWgAttempts!!
            strongWg -> AetherPolicy.buildWgStrongAttempts(
                pending.wgEndpoints.ifEmpty {
                    listOfNotNull(pending.aetherEndpoint)
                }
            )
            else -> AetherPolicy.buildSmartAttempts(
                protocol, pending.aetherEndpoint,
                // beta.18: rotate auto-scanned endpoints across
                // the ladder (manual pin = no rotation, the
                // user's endpoint always has priority).
                scanEndpoints = if (manualEndpoint == null) {
                    (listOfNotNull(pending.aetherEndpoint) +
                        pending.wgEndpoints).distinct()
                } else {
                    emptyList()
                },
            )
        }
        val winnerKey = smartWinnerKey(protocol)
        val winner = if (pending.testWgAttempts != null || sessionOnly) {
            null
        } else {
            store.smartWinner(winnerKey)
        }
        val attempts = AetherPolicy.orderAttemptsWithWinner(
            ladder = ladder,
            winner = winner,
            currentEndpoint = pending.aetherEndpoint,
            manualEndpoint = manualEndpoint,
            protocol = protocol,
        ).take(maxAttempts.coerceAtLeast(1))
        val fa = store.language != "en"
        val engineName = when {
            strongWg && fa -> "وایرگارد قوی"
            strongWg -> "Strong WireGuard"
            fa -> "مبهم‌سازی هوشمند"
            else -> "Smart obfuscation"
        }
        store.appendDiagnostic(
            "smart-engine start protocol=${protocol.key} strongWg=$strongWg " +
                "attempts=${attempts.size} winner=${winner?.comboLabel() ?: "none"} " +
                "manual=${manualEndpoint ?: "none"} " +
                "endpoint=${pending.aetherEndpoint ?: "scan"} " +
                "ladder=${attempts.joinToString { it.comboLabel() }}"
        )
        android.util.Log.i(
            "BadbanTunnel",
            "smart-engine protocol=${protocol.key} attempts=${attempts.size} " +
                "winner=${winner?.comboLabel() ?: "none"}",
        )
        var lastError: Exception? = null
        // beta.19: hard overall connect budget. MASQUE HTTP/2 on
        // Emad's network waited minutes with no error because the
        // ladder had no total bound (scan 75s + up to 7 attempts).
        val budgetMs = AetherPolicy.connectBudgetMs(protocol)
        val ladderStartedMs = System.currentTimeMillis()
        attempts.forEachIndexed { index, attempt ->
            if (!TunnelBus.isCurrent(gen)) throw AetherCancelled()
            val elapsedMs = System.currentTimeMillis() - ladderStartedMs
            if (index > 0 && budgetMs - elapsedMs < 12_000L) {
                store.appendDiagnostic(
                    "smart-engine budget spent protocol=${protocol.key} " +
                        "elapsedMs=$elapsedMs budgetMs=$budgetMs; stopping ladder"
                )
                return@forEachIndexed
            }
            val isWinnerAttempt = winner != null && index == 0
            val label = if (fa) {
                "تلاش ${index + 1}/${attempts.size} · " +
                    "${attempt.endpoint ?: "اسکن خودکار"} · " +
                    attempt.comboLabel() +
                    if (isWinnerAttempt) " · برنده قبلی" else "" +
                    " · ${elapsedMs / 1000}/${budgetMs / 1000}ث"
            } else {
                "Attempt ${index + 1}/${attempts.size} · " +
                    "${attempt.endpoint ?: "auto-scan"} · " +
                    attempt.comboLabel() +
                    if (isWinnerAttempt) " · saved winner" else "" +
                    " · ${elapsedMs / 1000}/${budgetMs / 1000}s"
            }
            store.appendDiagnostic("smart-engine $label")
            android.util.Log.i("BadbanTunnel", "smart-engine $label")
            updateProbingDetail(pending, gen, label)
            val candidate = AetherChain(this) { store.appendDiagnostic(it) }
            try {
                val deadlineMs = when {
                    pending.testAetherDeadlineMs > 0 ->
                        pending.testAetherDeadlineMs
                    strongWg ->
                        AetherPolicy.wgStrongAttemptDeadlineMs(
                            candidate.hasIdentity()
                        )
                    attempts.size == 1 ->
                        AetherPolicy.protocolDeadlineMs(
                            candidate.hasIdentity(), protocol,
                        )
                    else ->
                        AetherPolicy.smartAttemptDeadlineMs(
                            protocol, candidate.hasIdentity(),
                            firstAttempt = index == 0,
                        )
                }.coerceAtMost(
                    (budgetMs - (System.currentTimeMillis() - ladderStartedMs))
                        .coerceAtLeast(12_000L)
                )
                val trace = candidate.startProtocol(
                    protocol = protocol,
                    endpoint = attempt.endpoint,
                    deadlineMs = deadlineMs,
                    isCurrent = { TunnelBus.isCurrent(gen) },
                    socketRegistry = probeSockets,
                    noize = attempt.noize,
                    extraEnv = if (strongWg) {
                        AetherPolicy.WG_STRONG_ENV
                    } else {
                        emptyMap()
                    },
                    fragment = attempt.fragment,
                    opener = attempt.opener,
                    fragmentSize = attempt.fragmentSize,
                    fragmentDelay = attempt.fragmentDelay,
                )
                val okLabel = if (fa) {
                    "$engineName وصل شد: تلاش ${index + 1}، " +
                        "اندپوینت ${attempt.endpoint ?: "اسکن خودکار"}، " +
                        "ترکیب ${attempt.comboLabel()}، خروجی ${trace.ip}"
                } else {
                    "$engineName connected: attempt ${index + 1}, " +
                        "endpoint ${attempt.endpoint ?: "auto-scan"}, " +
                        "combo ${attempt.comboLabel()}, exit ${trace.ip}"
                }
                store.appendDiagnostic("smart-engine $okLabel")
                android.util.Log.i("BadbanTunnel", "smart-engine $okLabel")
                // Save the winning combo for this network+protocol
                // so the next connect is fast. Never in the
                // emulator test harness, and never as a "manual"
                // endpoint (auto-scan must keep running).
                if (pending.testProxyIp == null) {
                    store.saveSmartWinner(winnerKey, attempt)
                    store.appendDiagnostic(
                        "smart-engine winner saved key=$winnerKey " +
                            "combo=${attempt.comboLabel()} " +
                            "endpoint=${attempt.endpoint ?: "scan"}"
                    )
                }
                if (attempt.endpoint != null) {
                    pending.aetherEndpoint = attempt.endpoint
                }
                // Freeze the winning attempt for watchdog reconnects.
                pending.sessionAttempt = attempt
                return candidate to trace
            } catch (e: AetherCancelled) {
                candidate.stop()
                throw e
            } catch (e: Exception) {
                candidate.stop()
                lastError = e
                val failLabel = if (fa) {
                    "تلاش ${index + 1} ناموفق بود " +
                        "(${attempt.endpoint ?: "اسکن خودکار"}، " +
                        "${attempt.comboLabel()})" +
                        if (index + 1 < attempts.size) {
                            "؛ ترکیب بعدی را تست می‌کنم…"
                        } else ""
                } else {
                    "attempt ${index + 1} failed " +
                        "(${attempt.endpoint ?: "auto-scan"}, " +
                        "${attempt.comboLabel()})" +
                        if (index + 1 < attempts.size) {
                            "; testing next combo…"
                        } else ""
                }
                store.appendDiagnostic(
                    "smart-engine $failLabel: " +
                        Redact.text(e.message ?: e.javaClass.simpleName)
                )
                android.util.Log.w("BadbanTunnel", "smart-engine $failLabel")
                if (!TunnelBus.isCurrent(gen)) throw AetherCancelled()
            }
        }
        // Every combo failed on this network: forget the stale
        // winner so the next connect searches from scratch.
        if (pending.testProxyIp == null) store.clearSmartWinner(winnerKey)
        throw AetherException(
            "smart engine failed protocol=${protocol.key} after " +
                "${attempts.size} attempts in " +
                "${(System.currentTimeMillis() - ladderStartedMs) / 1000}s " +
                "(budget ${budgetMs / 1000}s): " +
                Redact.text(lastError?.message ?: "no attempt")
        )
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
    /** Watchdog for Aether-only (beta.19 stability-first): probe
     *  the WARP exit through the SOCKS5 (domain trace, then
     *  IP-literal trace with no in-tunnel DNS). Transient failures
     *  ride out on the same tunnel; only a dead Aether process or
     *  ~3 minutes of consecutive failures restart the SAME
     *  protocol/endpoint/combo. Session IP stays pinned. */
    private fun startWatchdogAetherOnly(
        pending: PendingConfig.Config, initialIp: String, sinceMs: Long, gen: Long,
    ) {
        Thread {
            val store = Store(this)
            val sessionIp = initialIp
            var failures = 0
            while (TunnelBus.isCurrent(gen)) {
                try {
                    if (!sleepWhileCurrent(gen, WatchdogPolicy.PROBE_INTERVAL_MS)) break
                    if (!TunnelBus.isCurrent(gen)) break
                    if (TunnelBus.state.value !is ConnectionState.Connected) break
                    val chain = aetherChain
                    val processDead = chain == null || !chain.isAlive()
                    val probe = if (!processDead) probeAetherOutcome() else null
                    val probeIp = probe?.first
                    if (probeIp == null && !processDead) {
                        failures++
                        store.appendDiagnostic(
                            "watchdog aether-only: probe failed $failures/" +
                                "${WatchdogPolicy.FAILURES_BEFORE_RECONNECT} " +
                                "error=${probe?.second}"
                        )
                        if (failures < WatchdogPolicy.FAILURES_BEFORE_RECONNECT) {
                            if (!sleepWhileCurrent(gen, WatchdogPolicy.CONFIRM_DELAY_MS)) break
                            if (!TunnelBus.isCurrent(gen)) break
                            val confirm = probeAetherOutcome()
                            if (confirm.first == null) {
                                failures++
                                store.appendDiagnostic(
                                    "watchdog aether-only: confirm probe failed " +
                                        "$failures/${WatchdogPolicy.FAILURES_BEFORE_RECONNECT} " +
                                        "error=${confirm.second}"
                                )
                            } else {
                                store.appendDiagnostic(
                                    "watchdog aether-only: recovered after $failures " +
                                        "failed probes on the SAME tunnel ip=${confirm.first} " +
                                        "(no reconnect, no IP change)"
                                )
                                failures = 0
                                continue
                            }
                        }
                    } else if (probeIp != null) {
                        if (failures > 0) {
                            store.appendDiagnostic(
                                "watchdog aether-only: recovered after $failures " +
                                    "failed probes on the SAME tunnel ip=$probeIp " +
                                    "(no reconnect, no IP change)"
                            )
                        }
                        failures = 0
                    }
                    val action = if (processDead) {
                        WatchdogPolicy.Action.RECONNECT
                    } else {
                        WatchdogPolicy.decide(probeIp, sessionIp, failures)
                    }
                    when (action) {
                        WatchdogPolicy.Action.HEALTHY,
                        WatchdogPolicy.Action.CONFIRM_FAILURE -> Unit
                        WatchdogPolicy.Action.PROVIDER_ROTATED_IP -> {
                            store.appendDiagnostic(
                                "watchdog aether-only: provider rotated exit for new " +
                                    "connections sessionIp=$sessionIp probeIp=$probeIp; " +
                                    "tunnel kept, no reconnect"
                            )
                        }
                        WatchdogPolicy.Action.RECONNECT -> {
                            store.appendDiagnostic(
                                "watchdog aether-only: reconnecting SAME " +
                                    "protocol=${pending.aetherProtocol.key} " +
                                    "endpoint=${pending.sessionAttempt?.endpoint ?: pending.aetherEndpoint ?: "scan"} " +
                                    "reason=" + if (processDead) "aether process dead"
                                    else "$failures consecutive probe failures"
                            )
                            val recovered = reconnectAetherOnly(pending, store, gen)
                            if (!TunnelBus.isCurrent(gen)) break
                            if (recovered == null) break // Failed already reported
                            failures = 0
                            TunnelBus.transition(
                                ConnectionState.Connected(
                                    pending.centerKey, recovered, sinceMs,
                                    viaAether = true, mode = TunnelMode.AETHER_ONLY,
                                )
                            )
                        }
                    }
                } catch (e: Exception) {
                    if (!TunnelBus.isCurrent(gen)) break
                    store.appendDiagnostic(
                        "watchdog aether-only: loop error " +
                            "${e.javaClass.simpleName}: ${Redact.text(e.message ?: "")}; continuing"
                    )
                    if (!sleepWhileCurrent(gen, WatchdogPolicy.CONFIRM_DELAY_MS)) break
                }
            }
        }.apply { isDaemon = true; name = "badban-watchdog-aether" }.start()
    }

    /** (exitIp, error) through the live Aether SOCKS5. */
    private fun probeAetherOutcome(): Pair<String?, String?> {
        val chain = aetherChain ?: return null to "aether chain missing"
        if (!chain.isAlive()) return null to "aether process dead"
        return runCatching {
            val trace = SocksProbe.warpTraceStable(chain.socksPort, 10_000, probeSockets)
            if (trace.warpOn) trace.ip to null else null to "warp=off ip=${trace.ip}"
        }.getOrElse { null to "${it.javaClass.simpleName}: ${Redact.text(it.message ?: "")}" }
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
                // beta.19: reconnect repeats exactly the session
                // attempt (same endpoint/combo), never a ladder.
                val startedChain = try {
                    startAetherChain(
                        pending, gen, store,
                        maxAttempts = 1, allowAutoScan = false,
                        sessionOnly = true,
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
                val candidate = startedChain.first
                val trace = startedChain.second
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

    private fun probeOne(
        host: SingBoxConfig.ResolvedHost,
        auth: String,
        targetHost: String = "api.ipify.org",
        targetPath: String = "/",
    ): HostProbe {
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
                ("CONNECT $targetHost:443 HTTP/1.1\r\n" +
                    "Host: $targetHost:443\r\n" +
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
            val inner = factory.createSocket(ssl, targetHost, 443, true)
                as javax.net.ssl.SSLSocket
            opened += inner; probeSockets += inner
            inner.soTimeout = 4_000
            inner.sslParameters = inner.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
            }
            inner.startHandshake()
            inner.outputStream.write(
                ("GET $targetPath HTTP/1.1\r\nHost: $targetHost\r\n" +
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
     * Connection watchdog (beta.19 stability-first): probe the
     * SAME pinned host every 30s with two independent targets.
     * - Any answer: healthy; the session IP stays pinned even if
     *   the provider rotated the exit for new connections (logged
     *   honestly, never a reconnect for it).
     * - Failures ride out on the same tunnel for ~3 minutes of
     *   consecutive failures (transient loss, network switch,
     *   Doze, probe-target outage) -- no periodic reconnect, no
     *   reselection, no mid-session fallback that would change
     *   the exit IP (beta.18's live Aether->TCP fallback did).
     * - A dead Aether process, or persistent failure, reconnects
     *   to the SAME host/endpoint/combo/chain with patient
     *   backoff, showing Reconnecting; only then Failed honestly.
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
        val testMode = BuildConfig.DEBUG && pending.testProxyIp != null &&
            pending.testProxyPort > 0
        Thread {
            val store = Store(this)
            val sessionIp = initialIp
            val viaAether = initialViaAether
            val fallback = initialFallback
            var failures = 0
            while (TunnelBus.isCurrent(gen)) {
                try {
                    if (!sleepWhileCurrent(gen, WatchdogPolicy.PROBE_INTERVAL_MS)) break
                    if (!TunnelBus.isCurrent(gen)) break
                    if (TunnelBus.state.value !is ConnectionState.Connected) break
                    val processDead = viaAether &&
                        (aetherChain == null || aetherChain?.isAlive() != true)
                    var probe = if (!processDead) {
                        probeCurrentOutcome(pending, viaAether, host, auth, testMode)
                    } else {
                        null to "aether process dead"
                    }
                    if (probe.first == null && !processDead) {
                        failures++
                        store.appendDiagnostic(
                            "watchdog: probe failed $failures/" +
                                "${WatchdogPolicy.FAILURES_BEFORE_RECONNECT} " +
                                "host=${host.hostname} viaAether=$viaAether error=${probe.second}"
                        )
                        if (failures < WatchdogPolicy.FAILURES_BEFORE_RECONNECT) {
                            if (!sleepWhileCurrent(gen, WatchdogPolicy.CONFIRM_DELAY_MS)) break
                            if (!TunnelBus.isCurrent(gen)) break
                            probe = probeCurrentOutcome(
                                pending, viaAether, host, auth, testMode,
                            )
                            if (probe.first == null) {
                                failures++
                                store.appendDiagnostic(
                                    "watchdog: confirm probe failed $failures/" +
                                        "${WatchdogPolicy.FAILURES_BEFORE_RECONNECT} " +
                                        "error=${probe.second}"
                                )
                            }
                        }
                    }
                    if (probe.first != null) {
                        if (failures > 0) {
                            store.appendDiagnostic(
                                "watchdog: recovered after $failures failed probes " +
                                    "on the SAME tunnel host=${host.hostname} " +
                                    "ip=${probe.first} (no reconnect, no IP change)"
                            )
                        }
                        failures = 0
                    }
                    val action = if (processDead) {
                        WatchdogPolicy.Action.RECONNECT
                    } else {
                        WatchdogPolicy.decide(probe.first, sessionIp, failures)
                    }
                    when (action) {
                        WatchdogPolicy.Action.HEALTHY,
                        WatchdogPolicy.Action.CONFIRM_FAILURE -> Unit
                        WatchdogPolicy.Action.PROVIDER_ROTATED_IP -> {
                            store.appendDiagnostic(
                                "watchdog: provider rotated exit for new connections " +
                                    "sessionIp=$sessionIp probeIp=${probe.first} " +
                                    "host=${host.hostname} viaAether=$viaAether; " +
                                    "tunnel kept, no reconnect"
                            )
                        }
                        WatchdogPolicy.Action.RECONNECT -> {
                            store.appendDiagnostic(
                                "watchdog: reconnecting SAME host=${host.hostname} " +
                                    "viaAether=$viaAether reason=" +
                                    if (processDead) "aether process dead"
                                    else "$failures consecutive probe failures"
                            )
                            val recovered = reconnectSameHost(
                                pending, host, auth, gen, viaAether, testMode,
                            )
                            if (!TunnelBus.isCurrent(gen)) break
                            if (recovered == null) break // Failed already reported
                            failures = 0
                            TunnelBus.transition(
                                ConnectionState.Connected(
                                    pending.centerKey, recovered, sinceMs,
                                    viaAether = viaAether, fallback = fallback,
                                    mode = if (viaAether) {
                                        TunnelMode.WINDSCRIBE_AETHER
                                    } else {
                                        TunnelMode.WINDSCRIBE_TCP
                                    },
                                )
                            )
                        }
                    }
                } catch (e: Exception) {
                    if (!TunnelBus.isCurrent(gen)) break
                    store.appendDiagnostic(
                        "watchdog: loop error ${e.javaClass.simpleName}: " +
                            "${Redact.text(e.message ?: "")}; continuing"
                    )
                    if (!sleepWhileCurrent(gen, WatchdogPolicy.CONFIRM_DELAY_MS)) break
                }
            }
        }.apply { isDaemon = true; name = "badban-watchdog" }.start()
    }

    /** (exitIp, error) for the current mode: WARP trace through
     *  Aether (domain, then IP-literal), else the pinned-host
     *  CONNECT probe against two independent targets. In the
     *  emulator test the mock proxy answers instead. */
    private fun probeCurrentOutcome(
        pending: PendingConfig.Config,
        viaAether: Boolean,
        host: SingBoxConfig.ResolvedHost,
        auth: String,
        testMode: Boolean,
    ): Pair<String?, String?> {
        if (viaAether) return probeAetherOutcome()
        if (testMode) return probeMockProxy(pending.testProxyPort)
        val first = probeOne(host, auth)
        if (first.publicIp != null) return first.publicIp to null
        val second = probeOne(
            host, auth,
            targetHost = "www.cloudflare.com", targetPath = "/cdn-cgi/trace",
        )
        return if (second.publicIp != null) {
            second.publicIp to null
        } else {
            null to "${first.error} | ${second.error}"
        }
    }

    /** Emulator-test probe: plain CONNECT through the local mock
     *  proxy; the session IP in test mode is 127.0.0.1 by design. */
    private fun probeMockProxy(port: Int): Pair<String?, String?> =
        runCatching {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 4_000)
                socket.soTimeout = 4_000
                socket.getOutputStream().write(
                    ("CONNECT example.test:80 HTTP/1.1\r\n" +
                        "Host: example.test:80\r\n\r\n")
                        .toByteArray(Charsets.US_ASCII)
                )
                socket.getOutputStream().flush()
                val header = StringBuilder()
                val input = socket.getInputStream()
                while (header.length < 4096) {
                    val b = input.read()
                    if (b < 0) break
                    header.append(b.toChar())
                    if (header.endsWith("\r\n\r\n")) break
                }
                check(header.contains(" 200")) { "mock CONNECT $header" }
                "127.0.0.1" to null
            }
        }.getOrElse {
            null to "${it.javaClass.simpleName}: ${Redact.text(it.message ?: "")}"
        }

    /** Reconnects to the same pinned host and the same chain
     *  shape only. beta.19: NO mid-session fallback to a
     *  different exit (that changed the IP under live sessions);
     *  if the Aether leg cannot come back, attempts continue
     *  with patient backoff and then fail honestly. Returns the
     *  exit IP, or null after reporting Failed. */
    private fun reconnectSameHost(
        pending: PendingConfig.Config,
        host: SingBoxConfig.ResolvedHost,
        auth: String,
        gen: Long,
        viaAether: Boolean,
        testMode: Boolean,
    ): String? {
        val store = Store(this)
        for (attempt in 1..WatchdogPolicy.MAX_RECONNECT_ATTEMPTS) {
            if (!TunnelBus.isCurrent(gen)) return null
            TunnelBus.transition(
                ConnectionState.Reconnecting(pending.centerKey, attempt, pending.mode)
            )
            store.appendDiagnostic(
                "watchdog: reconnect attempt $attempt to pinned ${host.hostname} " +
                    "viaAether=$viaAether (same host, same chain)"
            )
            runCatching { server?.closeService() }
            runCatching { aetherChain?.stop() }
            aetherChain = null
            if (!sleepWhileCurrent(gen, WatchdogPolicy.backoffMs(attempt))) return null
            if (!viaAether && !testMode) {
                val probe = probeOne(host, auth)
                if (probe.publicIp == null) {
                    val second = probeOne(
                        host, auth,
                        targetHost = "www.cloudflare.com",
                        targetPath = "/cdn-cgi/trace",
                    )
                    if (second.publicIp == null) {
                        store.appendDiagnostic(
                            "watchdog: pinned host still unreachable attempt=$attempt " +
                                "error=${probe.error}"
                        )
                        continue
                    }
                }
            }
            var chain: AetherChain? = null
            var exitIp: String? = null
            if (viaAether) {
                val candidate = AetherChain(this) { store.appendDiagnostic(it) }
                try {
                    val trace = candidate.start(
                        proxyIp = host.ipv4,
                        proxyPort = if (testMode) pending.testProxyPort else 443,
                        proxyHostname = host.hostname,
                        proxyTls = !testMode,
                        creds = pending.creds!!,
                        deadlineMs = AetherPolicy.deadlineMs(candidate.hasIdentity()),
                        isCurrent = { TunnelBus.isCurrent(gen) },
                        socketRegistry = probeSockets,
                    )
                    chain = candidate
                    exitIp = trace.ip
                    store.clearAetherFailure()
                } catch (e: AetherCancelled) {
                    return null
                } catch (e: Exception) {
                    candidate.stop()
                    store.appendDiagnostic(
                        "watchdog: aether leg failed attempt=$attempt " +
                            "(no fallback, exit IP must not change): " +
                            Redact.text(e.message ?: e.javaClass.simpleName)
                    )
                    continue
                }
            } else {
                exitIp = probeCurrentOutcome(
                    pending, false, host, auth, testMode,
                ).first ?: continue
            }
            if (!TunnelBus.isCurrent(gen)) {
                chain?.stop()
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
                    proxyPort = if (testMode) pending.testProxyPort else 443,
                    proxyTls = !testMode,
                    aetherSocksPort = chain?.socksPort,
                )
                server!!.startOrReloadService(config.toString(), OverrideOptions())
                if (!TunnelBus.isCurrent(gen)) {
                    runCatching { server?.closeService() }
                    error("cancelled")
                }
            }.isSuccess
            if (started && exitIp != null) {
                aetherChain = chain
                store.appendDiagnostic(
                    "watchdog: reconnected to ${host.hostname} ip=$exitIp " +
                        "viaAether=$viaAether attempt=$attempt"
                )
                return exitIp
            }
            chain?.stop()
        }
        if (TunnelBus.isCurrent(gen)) {
            store.appendDiagnostic(
                "watchdog: reconnect failed after " +
                    "${WatchdogPolicy.MAX_RECONNECT_ATTEMPTS} attempts to ${host.hostname}"
            )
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
                    pending.mode,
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
            override fun onAvailable(network: Network) {
                // beta.19: network switches are a prime suspect in
                // mid-session drops; log them with a timestamp.
                runCatching {
                    Store(this@TunnelService).appendDiagnostic(
                        "network available (underlying network changed/returned)"
                    )
                }
            }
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
                runCatching {
                    Store(this@TunnelService).appendDiagnostic(
                        "network lost (underlying network dropped; tunnel rides out " +
                            "on the same session, watchdog grace applies)"
                    )
                }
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
        runCatching {
            Store(this).appendDiagnostic(
                "sing-box engine stopped (serviceStop callback); tunnel down"
            )
        }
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
        const val ACTION_TEST_KILL_AETHER = "app.windbro.TEST_KILL_AETHER"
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
        var aetherEndpoint: String? = null,
        // beta.15 strong WireGuard snapshot: switch + saved scan
        // list, frozen at connect time like the protocol/endpoint.
        val wgStrong: Boolean = true,
        var wgEndpoints: List<String> = emptyList(),
        // Emulator test only: explicit attempt chain (debug source
        // set receiver; production never sets it).
        val testWgAttempts: List<WgStrongAttempt>? = null,
        // beta.18 reverse chain: session hash only (in memory,
        // never an Intent/disk); the service fetches proxy
        // credentials after Aether is up, through its SOCKS5.
        val authHash: String? = null,
        // beta.19: the exact attempt (endpoint+combo) that
        // connected this session, frozen so a watchdog reconnect
        // repeats THAT attempt only -- never a reselect/rotation
        // that could change gateway or exit IP mid-session.
        var sessionAttempt: WgStrongAttempt? = null,
        // Emulator stability test only (debug): run the real
        // watchdog even in mock test mode.
        val testWatchdog: Boolean = false,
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
                wgStrong = store.wgStrong,
                wgEndpoints = store.endpointsFor(protocol),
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

    override fun connectAetherWindscribe(
        center: DataCenter, authHash: String, allowLan: Boolean,
    ) {
        val store = Store(context)
        val protocol = store.aetherProtocol
        PendingConfig.put(
            PendingConfig.Config(
                centerKey = center.key,
                centerTitle = "Aether → ${center.countryName} · ${center.title}",
                hostnames = center.hosts.map { it.hostname },
                creds = null,
                allowLan = allowLan,
                mode = TunnelMode.AETHER_WINDSCRIBE,
                authHash = authHash,
                aetherProtocol = protocol,
                aetherEndpoint = store.endpointFor(protocol),
                wgStrong = store.wgStrong,
                wgEndpoints = store.endpointsFor(protocol),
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
