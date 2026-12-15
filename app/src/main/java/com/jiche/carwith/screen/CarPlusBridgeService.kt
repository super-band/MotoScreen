package com.jiche.carwith.screen

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager
import com.jiche.carwith.screen.carplus.CarPlusVideoReceiver
import com.jiche.carwith.screen.sender.CarLifeHostProfile
import com.jiche.carwith.screen.sender.SenderRouter

class CarPlusBridgeService : Service() {
    private var pipeline: MiniVideoPipeline? = null
    private var receiver: CarPlusVideoReceiver? = null
    @Volatile private var receiverHostProfile: CarLifeHostProfile = CarLifeHostProfile.LEGACY
    private var motoLink: MotoLink? = null
    private var audioPlayer: MotoAudioPlayer? = null
    private var bluetoothKeeper: BluetoothA2dpKeeper? = null
    private var handlebar: HandlebarController? = null
    private var videoLive = false
    private var displayListener: DisplayManager.DisplayListener? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val main = Handler(Looper.getMainLooper())
    private val wakeLockRenewal = object : Runnable {
        override fun run() {
            if (MiniState.serviceActive) {
                acquireWakeLock()
                main.postDelayed(this, WAKE_LOCK_RENEW_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        MiniState.attach(applicationContext)
        createChannel()
        // Drop the pre-v2 foreground notification so SystemUI re-reads the small icon.
        getSystemService(NotificationManager::class.java).cancel(LEGACY_NOTIFICATION_ID)
        logDeviceDiagnostics()
    }

    /**
     * Diagnostic context for support logs: the phone's physical display (size/rotation/density)
     * and rotation changes during the session — tells us whether the sender's video orientation
     * follows the phone's held orientation without a screenshot round.
     */
    private fun logDeviceDiagnostics() {
        val dm = getSystemService(DisplayManager::class.java)
        val d = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val wm = getSystemService(WindowManager::class.java)
        @Suppress("DEPRECATION")
        val rotation = d?.rotation ?: wm?.defaultDisplay?.rotation ?: -1
        MiniState.log(
            "[PHONE] display=${d?.width}x${d?.height} rotation=$rotation " +
                "(${rotation * 90}°) density=${resources.displayMetrics.densityDpi} " +
                "orientation=${resources.configuration.orientation} " +
                "sdk=${android.os.Build.VERSION.SDK_INT} " +
                "model=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
        )
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != android.view.Display.DEFAULT_DISPLAY) return
                @Suppress("DEPRECATION")
                val r = dm?.getDisplay(displayId)?.rotation ?: return
                MiniState.log("[PHONE] rotation → $r (${r * 90}°)")
            }
        }
        runCatching { dm?.registerDisplayListener(listener, null) }
        displayListener = listener
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_APPLY_CARLIFE_SOURCE) {
            if (MiniState.serviceActive) {
                val source = CarlifeSourceResolutions.normalize(
                    intent.getIntExtra(EXTRA_SOURCE_WIDTH, 0),
                    intent.getIntExtra(EXTRA_SOURCE_HEIGHT, 0),
                )
                restartReceiverForSource(source, "manual selection")
            }
            return START_STICKY
        }
        startForeground(NOTIFICATION_ID, notification("${Brand.CHINESE_NAME}正在等待画面"))
        MiniState.serviceActive = true
        acquireLocks()
        sourceOnly = intent?.getBooleanExtra(EXTRA_SOURCE_ONLY, false) == true
        localCarLife = sourceOnly && intent?.getBooleanExtra(EXTRA_LOCAL_CARLIFE, false) == true
        MiniState.localOnly = sourceOnly
        MiniState.localCarLife = localCarLife
        if (!sourceOnly) {
            // Start the A2DP/AVRCP link as soon as the user connects a saved vehicle
            // or finishes QR pairing, not after the video pipeline is ready.
            ensureBluetoothKeeperStarted()
        }
        if (sourceOnly) {
            val localScreen = LocalCarLifeDisplay.sourceForScreen(
                resources.displayMetrics.widthPixels,
                resources.displayMetrics.heightPixels,
            )
            MiniState.setLocalScreenSize(localScreen.width, localScreen.height)
            MiniState.setVehicle(if (localCarLife) "本地 CarLife" else "本地诊断")
            MiniState.setWifi("无需连接车机", Stage.OK)
            MiniState.update(if (localCarLife) "正在启动本地 CarLife · ${localScreen.label}" else "正在启动车机输出预览")
            startBridge()
        } else {
            connectVehicle()
        }
        return START_STICKY
    }

    private var sourceOnly = false
    private var localCarLife = false

    private fun connectVehicle() {
        val vehicle = MotoVehiclePrefs.load(this)
        if (vehicle == null) {
            MiniState.setWifi("尚未选择车辆", Stage.ERROR)
            MiniState.setCar("请先在${Brand.CHINESE_NAME}扫码", Stage.OFF)
            MiniState.update("尚未选择车辆，请先扫码")
            stopSelf()
            return
        }
        MiniState.setVehicle(vehicle.displayName)
        MotoWifi.connect(
            context = applicationContext,
            vehicle = vehicle,
            onReady = {
                if (!MiniState.running) startBridge()
                else logAndRepublish("车机 Wi-Fi 已恢复")
            },
            onError = { error ->
                MiniState.setWifi(error, Stage.ERROR)
                MiniState.update(error)
            },
        )
    }

    private fun ensureBluetoothKeeperStarted() {
        if (sourceOnly || bluetoothKeeper != null) return
        bluetoothKeeper = BluetoothA2dpKeeper(
            applicationContext,
            MiniState::log,
            allowHandlebarLink = true,
        ).also { it.start() }
        MiniState.log("[BT] keeper started at vehicle connection request")
    }

    private fun startBridge() {
        if (MiniState.running) return
        MiniState.running = true
        MiniState.serviceActive = true
        MiniState.update("正在启动 CarLife 接收")
        // 发送端检测与拉起统一走 SenderRouter（小米 CarWith 优先，百度 CarLife+ / OPPO Car+ 兜底）。
        val sender = SenderRouter.detect(applicationContext)
        receiverHostProfile = sender?.hostProfile ?: CarLifeHostProfile.LEGACY
        MiniState.log(
            "[SENDER] protocol profile=${receiverHostProfile.id} " +
                "version=${receiverHostProfile.versionLabel} " +
                "deferredChannels=${receiverHostProfile.defersChannels}",
        )
        val senderLaunched = SenderRouter.launch(applicationContext, MiniState::log, force = false)
        if (!senderLaunched) {
            // 发送端未安装/拉起失败时不要启动接收循环，否则只会无限探测端口
            MiniState.update("未安装发送端或启动失败，请安装小米 CarWith 或百度 CarLife+ 后重新启动")
            MiniState.setCar("请安装小米 CarWith 或百度 CarLife+", Stage.ERROR)
            MiniState.running = false
            MiniState.serviceActive = false
            stopSelf()
            return
        }
        val pipe = MiniVideoPipeline(MiniState::log)
        pipe.start()
        pipeline = pipe
        MiniRuntime.pipeline = pipe
        audioPlayer = MotoAudioPlayer(applicationContext, MiniState::log)
        ensureBluetoothKeeperStarted()
        val input = pipe.decoderInputSurface
        if (input == null) {
            MiniState.update("视频合成器启动失败")
            MiniState.setCar("视频合成器启动失败", Stage.ERROR)
            stopSelf()
            return
        }

        val displayProfile = VehicleDisplayProfileStore.load(applicationContext)
        val sourceRequest = displayProfile.sourceRequest

        receiver = createReceiver(input, sourceRequest).also {
            MiniRuntime.receiver = it
            it.start()
        }
    }

    private fun createReceiver(
        input: android.view.Surface,
        source: CarlifeSourceResolution,
    ): CarPlusVideoReceiver {
        return CarPlusVideoReceiver(
            context = applicationContext,
            surface = input,
            log = {
                MiniState.log(it)
                if (it.contains("decode fps=")) {
                    val fps = it.substringAfter("decode fps=").takeWhile(Char::isDigit).toIntOrNull()
                    if (fps != null) {
                        MiniState.update(fps = fps)
                        if (fps > 0) MiniState.setCar("CarLife 正在解码 · $fps fps", Stage.OK)
                    }
                }
            },
            requestedWidth = source.width,
            requestedHeight = source.height,
            requestedFps = 30,
            hostProfile = receiverHostProfile,
            onVideoSize = { w, h ->
                MiniState.log("[MINI] CarLife stream ${w}x$h")
                pipeline?.updateSourceSize(w, h)
            },
            onVideoPacket = { frame ->
                pipeline?.feedStream(frame, frame.size)
            },
            onReady = {
                if (!videoLive) {
                    videoLive = true
                    val reported = VehicleDisplayProfileStore.loadReportedFullCanvas(applicationContext)
                    val canvasW = reported?.first ?: 800
                    val canvasH = reported?.second ?: 384
                    val bottomInset = 0
                    val forceDirect = !sourceOnly && VideoModeStore.isForceDirect(applicationContext)
                    pipeline?.configureBikeCanvas(
                        canvasW,
                        canvasH,
                        ScreenFit.STRETCH,
                        CanvasInsets(bottom = bottomInset),
                        forceTranscode = sourceOnly || !forceDirect,
                        forceDirect = forceDirect,
                    )
                    if (motoLink?.isRunning != true) {
                        runCatching { motoLink?.stop() }
                        val activePipeline = pipeline
                        if (activePipeline != null) {
                            motoLink = MotoLink(
                                applicationContext,
                                activePipeline,
                                MiniState::log,
                                onCarLifeSourceChanged = {
                                    restartReceiverForSource(it, "bike reported canvas")
                                },
                                onBikeReady = {
                                    handlebar?.onBikeLinkReady()
                                },
                            ).also { it.start() }
                        }
                    }
                    MiniState.update("CarLife 画面已接收 · 正在连接 MotoPlay")
                    MiniState.setCar(
                        "CarLife 画面已接收 · ${canvasW}×${canvasH} · 下安全区$bottomInset",
                        Stage.OK,
                    )
                    updateNotification("CarLife 画面已接收 · 正在投送")
                    startHandlebar()
                }
            },
            onSessionEnded = {
                videoLive = false
                audioPlayer?.endPrompt(true)
                stopHandlebar()
                MiniState.update("CarLife 画面中断，正在重连")
                MiniState.setCar("CarLife 画面中断，自动重连", Stage.ERROR)
                updateNotification("CarLife 画面中断，正在重连")
            },
            onAudioPacket = { isTts, pcm, rate, channels ->
                audioPlayer?.write(isTts, pcm, rate, channels)
            },
            onAudioStopped = { isTts, pause ->
                if (isTts && !pause) audioPlayer?.endPrompt(true)
                else if (pause) audioPlayer?.pause()
            },
        )
    }

    /** 画面就绪后开启车把按键捕获（蓝牙 AVRCP → CarLife 硬键/语音）。 */
    private fun startHandlebar() {
        if (sourceOnly) {
            MiniState.log("[BTN] source-only mode — handlebar capture disabled")
            return
        }
        if (!HbMap.isEnabled(this)) {
            MiniState.log("[BTN] handlebar capture disabled in settings")
            return
        }
        stopHandlebar()
        handlebar = HandlebarController(
            applicationContext,
            MiniState::log,
        ) { action -> dispatchHandlebar(action) }.also { it.start() }
    }

    private fun stopHandlebar() {
        runCatching { handlebar?.stop() }
        handlebar = null
    }

    /** 把语义动作翻译成 CarLife 命令；硬键优先，语音走 0x10066。 */
    private fun dispatchHandlebar(action: HbAction) {
        val command = HandlebarDispatch.commandOf(action)
        if (command == null) {
            MiniState.log("[BTN] dispatch: action=${action.id} maps to NONE — dropped")
            return
        }
        val active = receiver
        if (active == null) {
            MiniState.log("[BTN] no active receiver — action ${action.id} dropped")
            return
        }
        MiniState.log(
            "[BTN] dispatch: action=${action.id} kind=${command.kind} " +
                "code=0x${command.code.toString(16)} → receiver",
        )
        when (command.kind) {
            HandlebarDispatch.Command.Kind.HARD_KEY ->
                active.sendHardKey(command.code)

            HandlebarDispatch.Command.Kind.VOICE ->
                active.sendVoiceControl(command.code, HandlebarDispatch.VOICE_START_OPT)
        }
        MiniState.setCar("车把按键 · ${action.id}", Stage.OK)
    }

    /**
     * 车机上报分辨率同步后重建 CarLife 接收会话，让源分辨率按车机真实画布重新协商。
     * 只在视频已就绪且目标分辨率与当前流不一致时执行，避免与首次连接互相打断。
     */
    private fun restartReceiverForSource(source: CarlifeSourceResolution, reason: String) {
        main.post {
            val pipe = pipeline
            val input = pipe?.decoderInputSurface
            if (!MiniState.serviceActive || pipe == null || input == null) return@post
            if (!videoLive ||
                (MiniState.sourceWidth == source.width && MiniState.sourceHeight == source.height)
            ) {
                MiniState.log(
                    "[CAR+] source ${source.label} saved; current stream already matches ($reason)",
                )
                return@post
            }
            MiniState.log("[CAR+] applying CarLife source ${source.label} ($reason)")
            MiniState.update("正在按车机分辨率 ${source.label} 重新协商画面")
            updateNotification("正在适配车机分辨率 ${source.label}")
            videoLive = false
            stopHandlebar()
            runCatching { receiver?.stop() }
            receiver = createReceiver(input, source).also {
                MiniRuntime.receiver = it
                it.start()
            }
        }
    }

    override fun onDestroy() {
        MiniState.log("[SERVICE] stopping")
        runCatching {
            displayListener?.let {
                getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(it)
            }
        }
        displayListener = null
        MiniState.running = false
        MiniState.serviceActive = false
        MiniState.localOnly = false
        MiniState.localCarLife = false
        MiniState.update("已停止", 0)
        stopHandlebar()
        try {
            receiver?.stop()
        } catch (_: Exception) {
        }
        receiver = null
        MiniRuntime.receiver = null
        try {
            motoLink?.stop()
        } catch (_: Exception) {
        }
        motoLink = null
        try {
            audioPlayer?.stop()
        } catch (_: Exception) {
        }
        audioPlayer = null
        try {
            bluetoothKeeper?.stop()
        } catch (_: Exception) {
        }
        bluetoothKeeper = null
        runCatching {
            MotoWifi.release(getSystemService(android.net.ConnectivityManager::class.java))
        }
        try {
            pipeline?.stop()
        } catch (_: Exception) {
        }
        pipeline = null
        MiniRuntime.pipeline = null
        releaseLocks()
        MiniState.resetLinkStates()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL,
                Brand.CHINESE_NAME,
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            notification(text),
        )
    }

    private fun notification(text: String): Notification =
        Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification_symbol)
            .setColor(0xFFFF6A00.toInt())
            .setLargeIcon(Icon.createWithResource(this, R.drawable.ic_notification_large))
            .setContentTitle(Brand.CHINESE_NAME)
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    1,
                    Intent(this, MiniActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "停止",
                    PendingIntent.getService(
                        this,
                        2,
                        Intent(this, CarPlusBridgeService::class.java).setAction(ACTION_STOP),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                ).build(),
            )
            .build()

    private fun acquireLocks() {
        acquireWakeLock()
        main.removeCallbacks(wakeLockRenewal)
        main.postDelayed(wakeLockRenewal, WAKE_LOCK_RENEW_MS)
        if (wifiLock?.isHeld != true) {
            val wifi = getSystemService(WifiManager::class.java)
            wifiLock = wifi.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "MotoScreen:low-latency-wifi",
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
            MiniState.log("[WIFI] high-performance Wi-Fi lock acquired")
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotoScreen:stream")
            .apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        MiniState.log("[POWER] partial wake lock renewed for screen-off streaming")
    }

    private fun releaseLocks() {
        main.removeCallbacks(wakeLockRenewal)
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
        wifiLock = null
    }

    private fun logAndRepublish(message: String) {
        MiniState.log("[SERVICE] $message")
        MiniState.update(message)
    }

    companion object {
        const val ACTION_START = "com.jiche.carwith.screen.START"
        const val ACTION_STOP = "com.jiche.carwith.screen.STOP"
        const val ACTION_APPLY_CARLIFE_SOURCE = "com.jiche.carwith.screen.APPLY_CARLIFE_SOURCE"
        const val EXTRA_SOURCE_ONLY = "source_only"
        const val EXTRA_LOCAL_CARLIFE = "local_carlife"
        const val EXTRA_SOURCE_WIDTH = "source_width"
        const val EXTRA_SOURCE_HEIGHT = "source_height"
        private const val CHANNEL = "moto_screen_v2"
        private const val NOTIFICATION_ID = 42
        private const val LEGACY_NOTIFICATION_ID = 41
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_MS = 8 * 60 * 1000L

        fun start(
            context: android.content.Context,
            sourceOnly: Boolean = false,
            localCarLife: Boolean = false,
        ) {
            val intent = Intent(context, CarPlusBridgeService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_SOURCE_ONLY, sourceOnly)
                .putExtra(EXTRA_LOCAL_CARLIFE, localCarLife)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }

        fun applyCarLifeSource(
            context: android.content.Context,
            source: CarlifeSourceResolution,
        ) {
            context.startService(
                Intent(context, CarPlusBridgeService::class.java)
                    .setAction(ACTION_APPLY_CARLIFE_SOURCE)
                    .putExtra(EXTRA_SOURCE_WIDTH, source.width)
                    .putExtra(EXTRA_SOURCE_HEIGHT, source.height),
            )
        }

        fun stop(context: android.content.Context) {
            context.stopService(Intent(context, CarPlusBridgeService::class.java))
        }
    }
}
