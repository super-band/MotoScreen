package com.jiche.carwith.screen

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Owns the motorcycle SoftAP association and keeps trying to restore it while the
 * foreground service is alive. WifiNetworkSpecifier requests are terminal after a loss,
 * so re-requesting the same network is required when the dash sleeps or reboots.
 */
private const val GUESS_OBSERVE_MS = 20_000L
private const val UNKNOWN_SSID = "<unknown ssid>"

object MotoWifi {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile private var callback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var desired: MotoVehicle? = null
    @Volatile private var readyCallback: (() -> Unit)? = null
    @Volatile private var errorCallback: ((String) -> Unit)? = null
    @Volatile private var shouldMaintain = false
    @Volatile private var reconnectAttempts = 0
    @Volatile private var reconnectScheduled = false
    @Volatile private var connecting = false
    @Volatile private var bikeSeenAt = 0L
    @Volatile private var skipGuessOnce = false
    /** The current Wi-Fi was adopted before we could prove it is the bike. */
    @Volatile private var guessedNetwork = false

    @Volatile var network: Network? = null
        private set

    fun connect(
        context: Context,
        vehicle: MotoVehicle,
        onReady: () -> Unit,
        onError: (String) -> Unit,
    ) {
        MiniState.attach(context)
        synchronized(lock) {
            desired = vehicle
            readyCallback = onReady
            errorCallback = onError
            shouldMaintain = true
        }
        MiniState.setVehicle(vehicle.displayName)
        bikeSeenAt = 0L
        skipGuessOnce = false
        if (network != null && !connecting) {
            if (guessedNetwork) {
                MiniState.setWifi("正在确认车机 Wi-Fi", Stage.WAIT)
            } else {
                MiniState.setWifi("已连接 ${vehicle.ssid}", Stage.OK)
            }
            main.post(onReady)
            return
        }
        if (connecting) return
        requestJoin(context.applicationContext)
    }

    private fun requestJoin(context: Context) {
        val vehicle = desired ?: return
        if (!shouldMaintain) return
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val wifi = app.getSystemService(WifiManager::class.java)

        if (wifi.isWifiEnabled) {
            @Suppress("DEPRECATION")
            val connectedSsid = wifi.connectionInfo?.ssid?.trim('"')
            val ssidUnknown = connectedSsid.isNullOrBlank() ||
                connectedSsid.equals(UNKNOWN_SSID, ignoreCase = true)
            // A ROM that hides the SSID must not force a fresh WifiNetworkSpecifier request:
            // adopt the current Wi-Fi for a short observation window first. If no dashboard
            // connects, fall back to the explicit request so we never stay on the wrong net.
            if (!skipGuessOnce && (ssidUnknown || connectedSsid.equals(vehicle.ssid, ignoreCase = true))) {
                val candidates = listOfNotNull(cm.activeNetwork) + cm.allNetworks
                val existing = candidates
                    .distinct()
                    .firstOrNull { candidate ->
                        val caps = cm.getNetworkCapabilities(candidate)
                        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                            cm.getLinkProperties(candidate)?.linkAddresses?.any { address ->
                                address.address is java.net.Inet4Address &&
                                    !address.address.isLoopbackAddress
                            } == true
                    }
                if (existing != null) {
                    adoptExisting(
                        app, cm, existing, vehicle.ssid, guess = ssidUnknown,
                    )
                    main.post { readyCallback?.invoke() }
                    return
                }
            }
        }

        unregister(cm, preserveState = true)
        skipGuessOnce = false
        connecting = true
        MiniState.setWifi(
            if (reconnectAttempts == 0) {
                "正在连接 ${vehicle.ssid}"
            } else {
                "正在重连 ${vehicle.ssid} · 第 ${reconnectAttempts + 1} 次"
            },
            Stage.WAIT,
        )

        val specifier = WifiNetworkSpecifier.Builder().apply {
            setSsid(vehicle.ssid)
            if (vehicle.password.isNotBlank()) setWpa2Passphrase(vehicle.password)
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(net: Network) {
                if (desired?.ssid != vehicle.ssid) return
                network = net
                connecting = false
                guessedNetwork = false
                reconnectAttempts = 0
                reconnectScheduled = false
                ProcessNetworkBinding.set(cm, net)
                MiniState.setWifi("已连接 ${vehicle.ssid}", Stage.OK)
                MiniState.log("[WIFI] joined ${vehicle.ssid}")
                main.post { readyCallback?.invoke() }
            }

            override fun onUnavailable() {
                if (!shouldMaintain || desired?.ssid != vehicle.ssid) return
                connecting = false
                network = null
                MiniState.setWifi("Wi-Fi 连接失败，自动重试", Stage.ERROR)
                MiniState.log("[WIFI] ${vehicle.ssid} unavailable")
                errorCallback?.invoke("无法加入 ${vehicle.ssid}，请确认仪表 MotoPlay 页面仍打开")
                scheduleReconnect(app, "unavailable")
            }

            override fun onLost(net: Network) {
                if (network != net) return
                network = null
                connecting = false
                guessedNetwork = false
                ProcessNetworkBinding.set(cm, null)
                MiniState.setWifi("车机 Wi-Fi 已断开", Stage.ERROR)
                MiniState.log("[WIFI] ${vehicle.ssid} lost")
                scheduleReconnect(app, "lost")
            }
        }

        callback = cb
        try {
            cm.requestNetwork(request, cb, 60_000)
        } catch (error: Exception) {
            connecting = false
            MiniState.setWifi("无法请求车机 Wi-Fi", Stage.ERROR)
            if (error is SecurityException) {
                MiniState.log("[WIFI] 权限缺失（需 CHANGE_NETWORK_STATE 或 WRITE_SETTINGS）: ${error.message}")
            }
            errorCallback?.invoke(error.message ?: error.javaClass.simpleName)
            scheduleReconnect(app, "request-failed")
        }
    }

    /** Take over an already connected Wi-Fi network, but keep watching it for loss. */
    private fun adoptExisting(
        app: Context,
        cm: ConnectivityManager,
        net: Network,
        ssid: String,
        guess: Boolean,
    ) {
        unregister(cm, preserveState = true)
        network = net
        connecting = false
        guessedNetwork = guess
        reconnectAttempts = 0
        reconnectScheduled = false
        ProcessNetworkBinding.set(cm, net)
        // A guessed SSID is not proof that the bike is on this network. Keep the
        // status honest until the PXC listener sees a dashboard connect.
        MiniState.setWifi(
            if (guess) "正在确认车机 Wi-Fi" else "已连接 $ssid",
            if (guess) Stage.WAIT else Stage.OK,
        )
        if (guess) {
            val started = SystemClock.elapsedRealtime()
            MiniState.log("[WIFI] SSID 不可读，先沿用当前网络，观察 ${GUESS_OBSERVE_MS}ms")
            main.postDelayed({
                if (!shouldMaintain || desired?.ssid != ssid) return@postDelayed
                if (network == net && bikeSeenAt <= started) {
                    MiniState.log("[WIFI] 沿用网络内无仪表连入，改走正式连接请求")
                    skipGuessOnce = true
                    invalidate(app, "guess-expired")
                }
            }, GUESS_OBSERVE_MS)
        } else {
        }
        val monitor = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(lost: Network) {
                if (network != lost || desired?.ssid != ssid) return
                invalidate(app, "adopted-network-lost")
            }

            override fun onCapabilitiesChanged(
                net: Network,
                caps: NetworkCapabilities,
            ) {
                if (network == net && !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    invalidate(app, "adopted-transport-lost")
                }
            }
        }
        callback = monitor
        try {
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                monitor,
            )
        } catch (error: Exception) {
            callback = null
            MiniState.log("[WIFI] 复用网络监听失败：${error.javaClass.simpleName}")
        }
    }

    /** Called by the PXC listener when a dashboard actually connects. */
    fun noteBikeConnected() {
        bikeSeenAt = SystemClock.elapsedRealtime()
        guessedNetwork = false
        desired?.let { vehicle ->
            if (network != null) MiniState.setWifi("已连接 ${vehicle.ssid}", Stage.OK)
        }
    }

    /** Drop a stale network object and let the normal backoff drive a fresh request. */
    fun invalidate(context: Context, reason: String) {
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java)
        synchronized(lock) {
            network = null
            connecting = false
            guessedNetwork = false
        }
        ProcessNetworkBinding.set(cm, null)
        unregister(cm, preserveState = true)
        MiniState.setWifi("车机 Wi‑Fi 已失效，重连中", Stage.ERROR)
        MiniState.log("[WIFI] invalidate: $reason")
        scheduleReconnect(app, reason)
    }

    private fun scheduleReconnect(context: Context, reason: String) {
        if (!shouldMaintain) return
        if (reconnectScheduled) return
        reconnectScheduled = true
        reconnectAttempts++
        val delay = when {
            reconnectAttempts <= 1 -> 1_500L
            reconnectAttempts == 2 -> 3_000L
            reconnectAttempts == 3 -> 6_000L
            reconnectAttempts == 4 -> 12_000L
            else -> 30_000L
        }
        MiniState.log("[WIFI] reconnect in ${delay}ms ($reason)")
        main.postDelayed({
            reconnectScheduled = false
            if (shouldMaintain && network == null && !connecting) {
                requestJoin(context)
            }
        }, delay)
    }

    fun release(cm: ConnectivityManager? = null) {
        shouldMaintain = false
        connecting = false
        reconnectScheduled = false
        reconnectAttempts = 0
        bikeSeenAt = 0L
        guessedNetwork = false
        main.removeCallbacksAndMessages(null)
        unregister(cm, preserveState = false)
        readyCallback = null
        errorCallback = null
        desired = null
        network = null
        ProcessNetworkBinding.set(cm, null)
    }

    private fun unregister(cm: ConnectivityManager?, preserveState: Boolean) {
        callback?.let { cb -> cm?.let { runCatching { it.unregisterNetworkCallback(cb) } } }
        callback = null
        if (!preserveState) connecting = false
    }
}
