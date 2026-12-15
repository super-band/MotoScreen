// SPDX-License-Identifier: AGPL-3.0-or-later
// CarLife HU-side receiver adapted from CarPToCarL (MIT, Copyright (c) 2026 lizhihua).
package com.jiche.carwith.screen.carplus

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import android.view.Surface
import com.jiche.carwith.screen.MiniState
import com.jiche.carwith.screen.ProcessNetworkBinding
import com.jiche.carwith.screen.Stage
import com.jiche.carwith.screen.aa.AaLog
import com.jiche.carwith.screen.aa.VideoDecoder
import com.jiche.carwith.screen.sender.CarLifeHostProfile
import com.jiche.carwith.screen.sender.SenderRouter
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import java.util.concurrent.TimeUnit
import kotlin.concurrent.withLock

/**
 * Connects to an installed phone-side CarLife host's local sender and feeds its
 * H.264 stream into the same decoder-to-compositor path previously used by Android Auto.
 */
class CarPlusVideoReceiver(
    private val context: Context,
    private val surface: Surface,
    private val log: (String) -> Unit,
    private val requestedWidth: Int = 1280,
    private val requestedHeight: Int = 720,
    private val requestedFps: Int = 30,
    private val hostProfile: CarLifeHostProfile = CarLifeHostProfile.LEGACY,
    private val onVideoSize: (width: Int, height: Int) -> Unit = { _, _ -> },
    private val onVideoPacket: (ByteArray) -> Unit = {},
    private val onReady: () -> Unit = {},
    private val onSessionEnded: () -> Unit = {},
    private val onAudioPacket: (isTts: Boolean, pcm: ByteArray, sampleRate: Int, channels: Int) -> Unit =
        { _, _, _, _ -> },
    private val onAudioStopped: (isTts: Boolean, pause: Boolean) -> Unit = { _, _ -> },
) {
    companion object {
        private const val CONNECT_TIMEOUT_MS = 1_500
        private const val DISCOVERY_TIMEOUT_MS = 30_000L
        private const val VERSION_TIMEOUT_MS = 15_000L
        private const val MAX_FRAME_BYTES = 8 * 1024 * 1024
        private const val MAX_AUDIO_BYTES = 2 * 1024 * 1024
        private const val STARTUP_TIMEOUT_MS = 75_000L
        private const val DEFERRED_CHANNEL_WAIT_MS = 2_000L
        private const val DEFERRED_CHANNEL_RETRY_MS = 300L
    }

    private val running = AtomicBoolean(false)
    private val sessionDown = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    @Volatile private var activeProfile: CarLifeHostProfile = hostProfile
    private var deferredFailures = 0
    private val sockets = ConcurrentHashMap<Int, Socket>()
    private val writeLock = Any()
    private val touchLock = ReentrantLock()
    private val touchReady = touchLock.newCondition()
    private val touchQueue = ArrayDeque<TouchEvent>()
    @Volatile private var cmdOut: OutputStream? = null
    @Volatile private var touchOut: OutputStream? = null
    @Volatile private var touchWorker: Thread? = null
    @Volatile private var videoDead = false
    @Volatile private var versionMatched = false
    @Volatile private var versionSent = false
    @Volatile private var cmdLoopStartedForGeneration = -1
    @Volatile private var featureConfigAcked = false
    @Volatile private var starterScheduled = false
    @Volatile private var readyFired = false
    @Volatile private var everConnected = false
    @Volatile private var senderAddr: String? = null
    @Volatile private var lastFrameAt = 0L
    @Volatile private var lastFrameNudgeAt = 0L
    @Volatile private var lastTouchProbeAt = 0L
    @Volatile private var lastSenderLaunchAt = 0L
    @Volatile private var senderRelaunchAttempts = 0
    @Volatile private var touchMissLogged = false
    @Volatile private var startupWarned = false
    @Volatile private var swapRetryDone = false
    @Volatile private var confirmedWidth = 0
    @Volatile private var confirmedHeight = 0
    @Volatile private var lastTouchLogMs = 0L
    private val unknownCommands = java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    private val decoder = VideoDecoder().apply {
        fallbackWidth = requestedWidth
        fallbackHeight = requestedHeight
        dimensionsListener = object : com.jiche.carwith.screen.aa.VideoDimensionsListener {
            override fun onVideoDimensionsChanged(width: Int, height: Int) {
                log("[CAR+] stream ${width}x$height")
                log(
                    "[CAR+] STREAM vs REQUEST: sps=${width}x$height request=${requestedWidth}x$requestedHeight " +
                        "confirmed=${confirmedWidth}x$confirmedHeight " +
                        "swappedVsRequest=${width == requestedHeight && height == requestedWidth} " +
                        "portrait=${height > width}",
                )
                if (requestedWidth > requestedHeight && width == requestedHeight && height == requestedWidth) {
                    log(
                        "[CAR+] ⚠ stream is exactly swapped vs the ${requestedWidth}x$requestedHeight request " +
                            "(vendor encoder override?) — re-requesting 98311 with swapped dims",
                    )
                    retrySwappedEncoderInit()
                }
                MiniState.setCar("CarLife 画面 ${width}×$height", Stage.WAIT)
                onVideoSize(width, height)
            }
        }
        onFpsChanged = { fps ->
            if (fps > 0) log("[CAR+] decode fps=$fps")
            if (fps >= 5 && !readyFired) {
                readyFired = true
                log("[CAR+] steady video reached (fps=$fps) — starting bike hand-off")
                MiniState.setCar("CarLife 画面稳定 · $fps fps", Stage.OK)
                onReady()
            }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        AaLog.sink = log
        lastSenderLaunchAt = SystemClock.elapsedRealtime()
        decoder.setSurface(surface)
        MiniState.update(fps = 0)
        MiniState.setCar("正在等待 CarLife 画面", Stage.WAIT)
        MiniState.setAudio("等待 9240/9241 音频", Stage.WAIT)
        startTouchWorker()
        thread(name = "carplus-session", isDaemon = true) {
            val startedAt = SystemClock.elapsedRealtime()
            var failures = 0
            while (running.get()) {
                var senderMissing = false
                try {
                    if (connectSession()) {
                        startupWarned = false
                        failures = 0
                        deferredFailures = 0
                        waitForSession()
                    } else {
                        failures++
                        if (activeProfile.defersChannels) {
                            deferredFailures++
                            if (deferredFailures >= 2) {
                                activeProfile = CarLifeHostProfile.LEGACY
                                deferredFailures = 0
                                log("[CAR+] CarWith 4.1 failed twice — falling back to 3.0 for this process")
                            }
                        }
                        val now = SystemClock.elapsedRealtime()
                        if (SenderRouter.detect(context) != null &&
                            now - lastSenderLaunchAt >= 12_000L &&
                            senderRelaunchAttempts < 3
                        ) {
                            lastSenderLaunchAt = now
                            senderRelaunchAttempts++
                            val relaunched = SenderRouter.launch(context, log, force = false)
                            log(
                                "[CAR+] sender auto-relaunch requested " +
                                    "($senderRelaunchAttempts/3): $relaunched",
                            )
                            if (relaunched) {
                                MiniState.setCar(
                                    "CarWith 画面中断，正在自动打开连接页",
                                    Stage.WAIT,
                                )
                            }
                        }
                        if (SenderRouter.detect(context) == null) {
                            // 发送端根本没装：别再空转探测端口，提示安装后退出
                            log("[CAR+] 发送端未安装，停止重连")
                            senderMissing = true
                            running.set(false)
                        } else if (!startupWarned &&
                            SystemClock.elapsedRealtime() - startedAt > STARTUP_TIMEOUT_MS
                        ) {
                            startupWarned = true
                            log("[CAR+] local CarLife ports did not appear — start 无线连接 in the sender app")
                            MiniState.setCar(
                                "未找到 CarLife 端口，${SenderRouter.wirelessHint(context)}",
                                Stage.ERROR,
                            )
                        }
                    }
                } catch (error: Exception) {
                    if (running.get()) log("[CAR+] bridge retry: ${error.message}")
                } finally {
                    closeSession()
                    MiniState.update(fps = 0)
                    when {
                        senderMissing -> MiniState.setCar(
                            "请安装小米 CarWith（com.miui.carlink）或百度 CarLife+",
                            Stage.ERROR,
                        )
                        running.get() && !everConnected -> MiniState.setCar(
                            "未发现 CarLife 端口，${SenderRouter.wirelessHint(context)}",
                            Stage.ERROR,
                        )
                        running.get() -> MiniState.setCar("CarLife 连接中断，正在重连", Stage.ERROR)
                        else -> MiniState.setCar("已停止", Stage.OFF)
                    }
                }
                if (running.get()) Thread.sleep(if (failures < 3) 1_500L else 5_000L)
            }
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        closeSession()
        try { decoder.stop("CarPlusVideoReceiver.stop") } catch (_: Exception) {}
    }

    fun sendTouch(action: Int, x: Int, y: Int) {
        if (!running.get()) return
        val type = when (action) {
            0 -> CarPlusProtocol.TOUCH_DOWN
            1 -> CarPlusProtocol.TOUCH_UP
            else -> CarPlusProtocol.TOUCH_MOVE
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (action != 2 || now - lastTouchLogMs >= 2_000L) {
            lastTouchLogMs = now
            log("[CAR+] touch action=$action src=($x,$y) → sender")
        }
        enqueueTouch(TouchEvent(type, action, x, y))
    }

    /** Composite CarLife action carrying an Android pointer id in the high byte. */
    fun sendTouchComposite(actionCode: Int, x: Int, y: Int) {
        if (!running.get()) return
        enqueueTouch(TouchEvent(CarPlusProtocol.TOUCH_ACTION, actionCode, x, y))
    }

    /**
     * 车机硬键（0x68008），与触控共用 :9340 通道。用于车把按键 / 语音等物理按键
     * 转发给手机 CarLife+ 引擎。键值见 [CarPlusProtocol.HardKey]。
     */
    fun sendHardKey(keycode: Int) {
        if (!running.get()) {
            log("[CAR+] hardkey 0x${keycode.toString(16)} DROPPED: receiver not running")
            return
        }
        val keyName = when (keycode) {
            CarPlusProtocol.HardKey.SEEK_SUB -> "SEEK_SUB/prev"
            CarPlusProtocol.HardKey.SEEK_ADD -> "SEEK_ADD/next"
            CarPlusProtocol.HardKey.OK -> "OK/select"
            CarPlusProtocol.HardKey.BACK -> "BACK"
            CarPlusProtocol.HardKey.HOME -> "HOME"
            CarPlusProtocol.HardKey.MOVE_UP -> "DPAD_UP"
            CarPlusProtocol.HardKey.MOVE_DOWN -> "DPAD_DOWN"
            CarPlusProtocol.HardKey.MOVE_LEFT -> "DPAD_LEFT"
            CarPlusProtocol.HardKey.MOVE_RIGHT -> "DPAD_RIGHT"
            CarPlusProtocol.HardKey.MEDIA_START -> "MEDIA_START"
            CarPlusProtocol.HardKey.MEDIA_STOP -> "MEDIA_STOP"
            else -> "code"
        }
        log(
            "[CAR+] hardkey 0x${keycode.toString(16)} ($keyName) → :9340 " +
                "touchChannel=${if (touchOut != null) "OPEN" else "CLOSED(will queue)"}",
        )
        enqueueTouch(
            TouchEvent(
                CarPlusProtocol.TOUCH_CAR_HARD_KEY_CODE,
                0,
                0,
                0,
                rawPayload = CarPlusProtocol.carHardKeyCode(keycode),
            ),
        )
    }

    /**
     * 车机语音控制（0x10066），走 :7240 cmd 通道。研究结论：0x68008 的 VR_START
     * 在 CarLife+ 8.8.5 上无响应，语音改走该消息；command/opt 需实车校准。
     */
    fun sendVoiceControl(command: Int, opt: Int): Boolean {
        log("[CAR+] voice control command=$command opt=$opt → sender :7240")
        return send(CarPlusProtocol.HU_VOICE_CONTROL, CarPlusProtocol.voiceControlRequest(command, opt))
    }

    private fun enqueueTouch(event: TouchEvent) {
        touchLock.withLock {
            if (isMove(event)) {
                val tail = touchQueue.lastOrNull()
                if (tail != null && isMove(tail)) {
                    tail.x = event.x
                    tail.y = event.y
                    return
                }
            }
            if (touchQueue.size >= 12) {
                val move = touchQueue.firstOrNull(::isMove)
                if (move != null) touchQueue.remove(move) else if (touchQueue.isNotEmpty()) {
                    touchQueue.removeFirst()
                }
            }
            touchQueue.addLast(event)
            touchReady.signalAll()
        }
    }

    private fun isMove(event: TouchEvent): Boolean =
        event.serviceType == CarPlusProtocol.TOUCH_MOVE ||
            (event.serviceType == CarPlusProtocol.TOUCH_ACTION &&
                (event.actionCode and 0xff) == 2)

    private fun connectSession(): Boolean {
        abandonAttempt()
        sessionDown.set(false)
        val gen = generation.get()
        val addrs = senderAddresses()
        log(
            "[CAR+] probing CarLife sender ports on ${addrs.joinToString("/")} " +
                "profile=${activeProfile.id}/${activeProfile.versionLabel} " +
                "deferred=${activeProfile.defersChannels} …",
        )
        MiniState.setCar("正在寻找 CarLife 发送端", Stage.WAIT)

        if (activeProfile.defersChannels) {
            return connectDeferred(addrs, gen)
        }

        val probeBudget = CarLifeProbeBudget(DISCOVERY_TIMEOUT_MS) {
            SystemClock.elapsedRealtime()
        }
        connectLoop@ for (port in CarPlusProtocol.PORTS) {
            for (addr in addrs) {
                val timeoutMs = try {
                    probeBudget.timeoutMs(CONNECT_TIMEOUT_MS)
                } catch (_: SocketTimeoutException) {
                    log("[CAR+] CarLife discovery deadline reached")
                    break@connectLoop
                }
                try {
                    val socket = connectSender(addr, port, timeoutMs)
                    sockets[port] = socket
                    if (port == CarPlusProtocol.PORT_CMD) {
                        senderAddr = addr
                        log("[CAR+] CarLife sender reachable at ${addr}:${port}")
                    }
                    break
                } catch (error: Exception) {
                    if (port == CarPlusProtocol.PORT_CMD) {
                        log("[CAR+] CarLife ${addr}:${port} not ready (${error.javaClass.simpleName})")
                    }
                }
            }
        }

        val cmd = sockets[CarPlusProtocol.PORT_CMD] ?: return false
        cmdOut = cmd.getOutputStream()
        touchOut = sockets[CarPlusProtocol.PORT_TOUCH]?.getOutputStream()
        everConnected = true
        senderRelaunchAttempts = 0
        log("[CAR+] connected to CarLife sender engine")
        MiniState.setCar("CarLife 发送端已连接，正在握手", Stage.WAIT)
        startChannelThreads(gen)

        val deadline = SystemClock.elapsedRealtime() + VERSION_TIMEOUT_MS
        while (isCurrent(gen) && !versionMatched && SystemClock.elapsedRealtime() < deadline) {
            send(CarPlusProtocol.HU_PROTOCOL_VERSION, CarPlusProtocol.version(activeProfile))
            Thread.sleep(1_200)
        }
        if (!versionMatched) {
            log("[CAR+] version negotiation timed out (${activeProfile.versionLabel})")
            return false
        }
        log("[CAR+] CarLife protocol ${activeProfile.versionLabel} matched")
        MiniState.setCar("CarLife 协议已匹配", Stage.WAIT)
        return true
    }

    /**
     * CarWith 4.1 only exposes CMD until it has received the HU version. Open CMD,
     * negotiate once, then open VIDEO..DATA with a bounded wait per channel.
     */
    private fun connectDeferred(addrs: List<String>, gen: Int): Boolean {
        val deadline = SystemClock.elapsedRealtime() + DISCOVERY_TIMEOUT_MS
        val cmd = connectPort(addrs, CarPlusProtocol.PORT_CMD, deadline, CONNECT_TIMEOUT_MS)
        if (cmd == null) {
            log("[CAR+] deferred CMD not found")
            return false
        }
        sockets[CarPlusProtocol.PORT_CMD] = cmd.first
        senderAddr = cmd.second
        cmdOut = cmd.first.getOutputStream()
        everConnected = true
        senderRelaunchAttempts = 0
        log("[CAR+] CMD connected at ${cmd.second}:${CarPlusProtocol.PORT_CMD}")
        MiniState.setCar("CarLife CMD 已连接，发送版本协商", Stage.WAIT)
        startCmdReader(gen)
        sendVersionOnce(gen)
        if (!openRemainingDeferred(addrs, deadline, gen)) {
            abandonAttempt()
            return false
        }
        startChannelThreads(gen)
        return waitForVersionMatch(gen, deadline)
    }

    private fun startCmdReader(gen: Int) {
        if (cmdLoopStartedForGeneration == gen) return
        val cmd = sockets[CarPlusProtocol.PORT_CMD] ?: return
        cmdLoopStartedForGeneration = gen
        thread(name = "carplus-cmd", isDaemon = true) {
            readCommands(cmd.getInputStream(), gen)
        }
    }

    private fun startChannelThreads(gen: Int) {
        startCmdReader(gen)
        sockets[CarPlusProtocol.PORT_VIDEO]?.let { video ->
            thread(name = "carplus-video", isDaemon = true) { readVideo(video, gen) }
        }
        videoDead = sockets[CarPlusProtocol.PORT_VIDEO] == null
        sockets[CarPlusProtocol.PORT_MEDIA]?.let { media ->
            thread(name = "carplus-audio-media", isDaemon = true) { drainAudio(media, "media", gen) }
        }
        sockets[CarPlusProtocol.PORT_TTS]?.let { tts ->
            thread(name = "carplus-audio-tts", isDaemon = true) { drainAudio(tts, "tts", gen) }
        }
        thread(name = "carplus-heartbeat", isDaemon = true) { heartbeatLoop(gen) }
        thread(name = "carplus-video-watch", isDaemon = true) { videoWatchdog(gen) }
        thread(name = "carplus-touch-watch", isDaemon = true) { touchWatchdog(gen) }
        thread(name = "carplus-audio-watch", isDaemon = true) { audioWatchdog(gen) }
    }

    private fun sendVersionOnce(gen: Int) {
        if (versionSent || !isCurrent(gen)) return
        versionSent = true
        log("[CAR+] sending CarLife protocol ${activeProfile.versionLabel} (once)")
        send(CarPlusProtocol.HU_PROTOCOL_VERSION, CarPlusProtocol.version(activeProfile))
    }

    private fun openRemainingDeferred(addrs: List<String>, deadline: Long, gen: Int): Boolean {
        val ports = listOf(
            CarPlusProtocol.PORT_VIDEO,
            CarPlusProtocol.PORT_MEDIA,
            CarPlusProtocol.PORT_TTS,
            CarPlusProtocol.PORT_VR,
            CarPlusProtocol.PORT_TOUCH,
            CarPlusProtocol.PORT_DATA,
        )
        for (port in ports) {
            val channelDeadline = minOf(deadline, SystemClock.elapsedRealtime() + DEFERRED_CHANNEL_WAIT_MS)
            var socket: Socket? = null
            while (isCurrent(gen) && SystemClock.elapsedRealtime() < channelDeadline) {
                val remaining = (channelDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
                val timeout = minOf(CONNECT_TIMEOUT_MS.toLong(), remaining).toInt()
                socket = try {
                    connectPort(addrs, port, channelDeadline, timeout)?.first
                } catch (_: Exception) {
                    null
                }
                if (socket != null) break
                Thread.sleep(DEFERRED_CHANNEL_RETRY_MS)
            }
            if (!isCurrent(gen)) return false
            if (socket == null) {
                log("[CAR+] deferred channel :$port not open after ${DEFERRED_CHANNEL_WAIT_MS}ms")
                MiniState.setCar("等待手机开放 CarLife 通道 :$port 超时", Stage.WAIT)
                return false
            }
            sockets[port] = socket
            if (port == CarPlusProtocol.PORT_TOUCH) touchOut = socket.getOutputStream()
            log("[CAR+] deferred channel :$port open")
        }
        return true
    }

    private fun waitForVersionMatch(gen: Int, deadline: Long): Boolean {
        while (isCurrent(gen) && !versionMatched && SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(100)
        }
        if (!versionMatched) {
            log("[CAR+] version negotiation timed out (${activeProfile.versionLabel})")
            return false
        }
        log("[CAR+] CarLife protocol ${activeProfile.versionLabel} matched")
        MiniState.setCar("CarLife 协议已匹配", Stage.WAIT)
        return true
    }

    private fun connectPort(
        addrs: List<String>,
        port: Int,
        deadline: Long,
        perTryMs: Int,
    ): Pair<Socket, String>? {
        for (addr in addrs) {
            val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (remaining <= 0L) return null
            val timeout = minOf(perTryMs.toLong(), remaining).toInt()
            try {
                return connectSender(addr, port, timeout) to addr
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun waitForSession() {
        while (running.get() && !sessionDown.get()) {
            Thread.sleep(500)
        }
        log("[CAR+] CarLife session ended")
        onSessionEnded()
    }

    private fun readCommands(input: InputStream, gen: Int) {
        val data = DataInputStream(input)
        try {
            while (isCurrent(gen)) {
                val header = ByteArray(8)
                data.readFully(header)
                val length = ((header[0].toInt() and 0xff) shl 8) or (header[1].toInt() and 0xff)
                val type = readU32(header, 4)
                if (length < 0 || length > MAX_FRAME_BYTES) throw IllegalStateException("bad command length $length")
                val payload = ByteArray(length)
                if (length > 0) data.readFully(payload)
                handleCommand(type, payload, gen)
            }
        } catch (error: Exception) {
            if (isCurrent(gen)) log("[CAR+] control channel closed: ${error.message}")
        } finally {
            if (isCurrent(gen)) sessionDown.set(true)
        }
    }

    private fun handleCommand(type: Int, payload: ByteArray, gen: Int) {
        if (!isCurrent(gen)) return
        when (type) {
            CarPlusProtocol.MD_VERSION_MATCH -> {
                val matched = CarPlusProtocol.readVarints(payload)[1]
                if (matched != null && matched != 1L) {
                    log("[CAR+] version response rejected: ${matched} (${activeProfile.versionLabel})")
                    abandonAttempt()
                    return
                }
                versionMatched = true
                send(CarPlusProtocol.HU_STATISTICS, CarPlusProtocol.statistics())
            }
            CarPlusProtocol.MD_INFO -> {
                val texts = CarPlusProtocol.readTextFields(payload)
                log(
                    "[CAR+] phone CarLife sender identified (${payload.size} bytes) " +
                        "os=${texts[1]} board=${texts[2]} brand=${texts[4]} device=${texts[7]} " +
                        "display=${texts[8]} model=${texts[14]} release=${texts[19]} sdk=${texts[20]}",
                )
                log(
                    "[CAR+] MD_INFO raw=${payload.take(96).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }}",
                )
                send(
                    CarPlusProtocol.HU_INFO,
                    CarPlusProtocol.headUnitInfo(
                        "${requestedWidth}x$requestedHeight",
                        activeProfile,
                    ),
                )
                log("[CAR+] HU_INFO reply display=\"${requestedWidth}x$requestedHeight\" (field 8)")
                scheduleFeatureAndEncoder()
            }
            CarPlusProtocol.MD_AUTHEN_RESPONSE -> {
                log("[CAR+] HU authentication challenge answered (${payload.size} bytes)")
                send(CarPlusProtocol.HU_AUTHEN_RESULT, CarPlusProtocol.authenResult(true))
            }
            CarPlusProtocol.MD_AUTHEN_RESULT -> {
                log("[CAR+] HU authentication accepted (${payload.size} bytes)")
                send(CarPlusProtocol.HU_AUTHEN_ACK, ByteArray(0))
            }
            CarPlusProtocol.MD_MODULE_STATUS -> {
                val modules = CarPlusProtocol.parseModuleStatus(payload)
                if (modules.isNotEmpty() && modules.any { it.second == 0 }) {
                    send(CarPlusProtocol.HU_MODULE_CONTROL, CarPlusProtocol.moduleControl(modules.map { it.first }))
                }
            }
            CarPlusProtocol.MD_FEATURE_CONFIG -> {
                log("[CAR+] CarLife host requested feature configuration")
                send(CarPlusProtocol.HU_FEATURE_CONFIG, CarPlusProtocol.featureConfig())
            }
            CarPlusProtocol.MD_FEATURE_CONFIG_DONE -> {
                featureConfigAcked = true
                log("[CAR+] sender accepted feature configuration")
            }
            CarPlusProtocol.MD_VIDEO_ENC_INIT -> {
                val fields = CarPlusProtocol.readVarints(payload)
                val width = fields[1]?.toInt() ?: requestedWidth
                val height = fields[2]?.toInt() ?: requestedHeight
                val fps = fields[3]?.toInt()?.takeIf { it > 0 } ?: requestedFps
                confirmedWidth = width
                confirmedHeight = height
                log(
                    "[CAR+] encoder confirmed ${width}x$height@$fps " +
                        "raw=${payload.take(48).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }}",
                )
                log(
                    "[CAR+] NEGOTIATION request=${requestedWidth}x$requestedHeight " +
                        "wire=${if (swapRetryDone) requestedWidth else requestedHeight}x" +
                        "${if (swapRetryDone) requestedHeight else requestedWidth} " +
                        "confirmed=${width}x$height (field1/2 as reported)",
                )
                send(CarPlusProtocol.VIDEO_ENC_START, ByteArray(0))
            }
            CarPlusProtocol.VIDEO_ENC_DONE -> sendEncoderInit()
            in CarPlusProtocol.MD_IGNORED_IDS -> Unit
            else -> if (unknownCommands.add(type)) {
                log(
                    "[CAR+] unhandled command 0x${type.toString(16)} (${payload.size} bytes) " +
                        "head=${payload.take(16).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }}",
                )
            }
        }
    }

    private fun scheduleFeatureAndEncoder() {
        if (!starterScheduled) {
            starterScheduled = true
            thread(name = "carplus-init", isDaemon = true) {
                Thread.sleep(250)
                if (!running.get() || sessionDown.get()) return@thread
                log(
                    "[CAR+] feature config sent: I_FRAME_INTERVAL=20 CONNECT_TYPE=5 " +
                        "DISABLE_RESOLUTION_OPTION=0 CONTENT_ENCRYPTION=0 MEDIA_LYRIC_SUPPORT=1",
                )
                send(CarPlusProtocol.HU_FEATURE_CONFIG, CarPlusProtocol.featureConfig())
                // The sender accepts the encoder request before it finishes its own
                // feature-config init. Waiting the full 3s added a visible first-frame
                // delay and could let the first connection look dead.
                val deadline = SystemClock.elapsedRealtime() + 350L
                while (running.get() && !featureConfigAcked && SystemClock.elapsedRealtime() < deadline) {
                    Thread.sleep(25)
                }
                if (!featureConfigAcked) {
                    log("[CAR+] feature ack grace expired after 350ms; requesting encoder anyway")
                }
                sendEncoderInit()
            }
        }
    }

    private fun sendEncoderInit() {
        if (!running.get() || sessionDown.get()) return
        log(
            "[CAR+] requesting ${requestedWidth}x$requestedHeight@$requestedFps video " +
                "(98311 wire fields ${requestedHeight}x${requestedWidth} — Xiaomi vendor layer reads W/H reversed)",
        )
        send(CarPlusProtocol.HU_VIDEO_ENC_INIT, buildEncoderInfo(swapped = true))
    }

    /**
     * 构造 98311 载荷。[swapped]=true 时按「field1=height, field2=width」反序写入——
     * 小米 CarWith 实测把 98311 的宽高反读（请求 1280x480 → 实流 480x1280、确认回包
     * 也按高宽报告），反序写入让它的虚拟屏/编码器落回 1280x480 横屏。
     */
    private fun buildEncoderInfo(swapped: Boolean): ByteArray {
        val w = if (swapped) requestedHeight else requestedWidth
        val h = if (swapped) requestedWidth else requestedHeight
        return CarPlusProtocol.videoEncoderInfo(
            w,
            h,
            requestedFps,
            needAdapterScreen = true,
            saveArea = null,
            drawUIOutsideSafeArea = false,
        )
    }

    /**
     * 流尺寸与期望宽高完全互换（如期望 1280x480 却收 480x1280）时，用正序字段
     * 重发一次 98311 + 98313（反序补偿已由首次请求覆盖，这里是反向兜底）。
     * 只重试一次，避免与发送端来回拉锯。
     */
    private fun retrySwappedEncoderInit() {
        if (swapRetryDone) return
        if (!running.get() || sessionDown.get()) return
        swapRetryDone = true
        log("[CAR+] retrying 98311 with normal field order (swapped compensation did not take)")
        send(CarPlusProtocol.HU_VIDEO_ENC_INIT, buildEncoderInfo(swapped = false))
        send(CarPlusProtocol.VIDEO_ENC_START, ByteArray(0))
    }

    private fun readVideo(socket: Socket, gen: Int) {
        val data = DataInputStream(socket.getInputStream())
        try {
            while (isCurrent(gen)) {
                val header = ByteArray(12)
                data.readFully(header)
                val length = readU32(header, 0)
                if (length < 0 || length > MAX_FRAME_BYTES) {
                    log("[CAR+] invalid video frame length=$length")
                    break
                }
                val payload = ByteArray(length)
                if (length > 0) data.readFully(payload)
                if (length > 0) {
                    lastFrameAt = SystemClock.elapsedRealtime()
                    onVideoPacket(payload)
                    decoder.decode(payload, 0, payload.size)
                }
            }
        } catch (error: Exception) {
            if (isCurrent(gen)) log("[CAR+] video channel closed: ${error.message}")
        } finally {
            if (isCurrent(gen) && sockets[CarPlusProtocol.PORT_VIDEO] === socket) videoDead = true
        }
    }

    private fun drainAudio(socket: Socket, label: String, gen: Int) {
        val data = DataInputStream(socket.getInputStream())
        val isTts = label == "tts"
        var sampleRate = if (isTts) 16_000 else 48_000
        var channels = if (isTts) 1 else 2
        try {
            while (isCurrent(gen)) {
                val header = ByteArray(12)
                data.readFully(header)
                val length = readU32(header, 0)
                val type = readU32(header, 8)
                if (length < 0 || length > MAX_AUDIO_BYTES) break
                val payload = ByteArray(length)
                if (length > 0) data.readFully(payload)
                if (type == 0x30001 || type == 0x40001) {
                    parseAudioInit(payload)?.let { (rate, channelConfig, bits) ->
                        if (rate in 8_000..96_000) sampleRate = rate
                        channels = if (channelConfig == 1) 1 else 2
                        log("[CAR+] $label PCM ${sampleRate}Hz ${channels}ch ${bits}bit")
                    }
                } else if (type == 0x30006 || type == 0x40003) {
                    if (payload.isNotEmpty()) onAudioPacket(isTts, payload, sampleRate, channels)
                }
            }
        } catch (error: Exception) {
            if (isCurrent(gen)) {
                log("[CAR+] $label audio channel closed: ${error.message}")
                onAudioStopped(isTts, true)
                MiniState.setAudio("$label 音频中断，正在重连", Stage.ERROR)
            }
        } finally {
            val port = if (isTts) CarPlusProtocol.PORT_TTS else CarPlusProtocol.PORT_MEDIA
            sockets.remove(port, socket)
        }
    }

    private fun parseAudioInit(payload: ByteArray): Triple<Int, Int, Int>? {
        if (payload.isEmpty()) return null
        var sampleRate = 0
        var channelConfig = 0
        var sampleFormat = 16
        var index = 0
        while (index < payload.size) {
            val tag = payload[index++].toInt() and 0xff
            if (tag and 7 != 0) return null
            var value = 0
            var shift = 0
            while (index < payload.size) {
                val byte = payload[index++].toInt() and 0xff
                value = value or ((byte and 0x7f) shl shift)
                shift += 7
                if (byte and 0x80 == 0) break
            }
            when (tag ushr 3) {
                1 -> sampleRate = value
                2 -> channelConfig = value
                3 -> sampleFormat = value
            }
        }
        if (sampleRate !in 8_000..96_000) sampleRate = 48_000
        if (channelConfig <= 0) channelConfig = 2
        if (sampleFormat != 8 && sampleFormat != 16) sampleFormat = 16
        return Triple(sampleRate, channelConfig, sampleFormat)
    }

    private fun videoWatchdog(gen: Int) {
        while (isCurrent(gen)) {
            Thread.sleep(2_000)
            val now = SystemClock.elapsedRealtime()
            if (versionMatched && lastFrameAt > 0 && now - lastFrameAt > 12_000 &&
                now - lastFrameNudgeAt > 8_000
            ) {
                lastFrameNudgeAt = now
                log("[CAR+] video stalled — re-requesting encoder")
                sendEncoderInit()
            }
            if (!videoDead || sessionDown.get()) continue
            videoDead = false
            val old = sockets.remove(CarPlusProtocol.PORT_VIDEO)
            try { old?.close() } catch (_: Exception) {}
            try {
                val socket = connectAny(CarPlusProtocol.PORT_VIDEO)
                sockets[CarPlusProtocol.PORT_VIDEO] = socket
                thread(name = "carplus-video", isDaemon = true) { readVideo(socket, gen) }
                log("[CAR+] video channel reconnected")
                sendEncoderInit()
            } catch (error: Exception) {
                MiniState.setCar("视频端口重连失败，继续重试", Stage.ERROR)
                videoDead = true
            }
        }
    }

    private fun audioWatchdog(gen: Int) {
        while (isCurrent(gen)) {
            ensureAudioChannel(CarPlusProtocol.PORT_MEDIA, "media", gen)
            ensureAudioChannel(CarPlusProtocol.PORT_TTS, "tts", gen)
            Thread.sleep(2_000)
        }
    }

    private fun ensureAudioChannel(port: Int, label: String, gen: Int) {
        val current = sockets[port]
        if (current != null && !current.isClosed) return
        runCatching { current?.close() }
        try {
            val socket = connectAny(port)
            sockets[port] = socket
            thread(name = "carplus-audio-$label", isDaemon = true) {
                drainAudio(socket, label, gen)
            }
            log("[CAR+] $label audio channel connected :$port")
            MiniState.setAudio("$label 音频通道已连接", Stage.WAIT)
        } catch (_: Exception) {
            // 9240/9241 appear with the rest of the receiver; retry without flooding the log.
        }
    }

    /** Car+ may expose 9340 only after its encoder/session becomes ready. */
    private fun touchWatchdog(gen: Int) {
        while (isCurrent(gen)) {
            if (touchOut == null) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastTouchProbeAt >= 1_000L) {
                    lastTouchProbeAt = now
                    try {
                        val socket = connectAny(CarPlusProtocol.PORT_TOUCH)
                        sockets[CarPlusProtocol.PORT_TOUCH] = socket
                        touchOut = socket.getOutputStream()
                        touchMissLogged = false
                        log("[CAR+] touch channel ready :${CarPlusProtocol.PORT_TOUCH}")
                    } catch (_: Exception) {
                    }
                }
            }
            Thread.sleep(500)
        }
    }

    private fun startTouchWorker() {
        if (touchWorker?.isAlive == true) return
        touchWorker = thread(name = "carplus-touch-send", isDaemon = true) {
            while (running.get()) {
                var event: TouchEvent? = null
                touchLock.withLock {
                    if (touchQueue.isEmpty()) touchReady.await(300, TimeUnit.MILLISECONDS)
                    if (touchQueue.isNotEmpty()) event = touchQueue.removeFirst()
                }
                val e = event ?: continue
                sendTouchNow(e)
            }
        }
    }

    private fun sendTouchNow(event: TouchEvent) {
        val out = touchOut
        if (out == null) {
            if (!touchMissLogged) {
                touchMissLogged = true
                log("[CAR+] touch channel not open yet — waiting for sender :9340")
            }
            return
        }
        val payload = event.rawPayload ?: if (event.serviceType == CarPlusProtocol.TOUCH_ACTION) {
            CarPlusProtocol.touch(event.actionCode, event.x, event.y)
        } else {
            CarPlusProtocol.touchPoint(event.x, event.y)
        }
        val isHardKey = event.serviceType == CarPlusProtocol.TOUCH_CAR_HARD_KEY_CODE
        try {
            synchronized(writeLock) {
                out.write(CarPlusProtocol.command(event.serviceType, payload))
                out.flush()
            }
            if (isHardKey) {
                log("[CAR+] hardkey WRITTEN to :9340 (${payload.size}B) — waiting for engine reaction")
            }
        } catch (error: Exception) {
            log(
                "[CAR+] ${if (isHardKey) "hardkey" else "touch"} write failed: ${error.message}" +
                    " — hard keys must go out on :9340; if this port is closed the engine never sees them",
            )
            touchOut = null
            sockets.remove(CarPlusProtocol.PORT_TOUCH)?.let { runCatching { it.close() } }
        }
    }

    private fun heartbeatLoop(gen: Int) {
        try {
            while (isCurrent(gen)) {
                Thread.sleep(1_000)
                send(CarPlusProtocol.HEARTBEAT, ByteArray(0))
            }
        } catch (_: Exception) {
        }
    }

    private fun send(type: Int, payload: ByteArray): Boolean {
        val output = cmdOut ?: return false
        return try {
            synchronized(writeLock) {
                output.write(CarPlusProtocol.command(type, payload))
                output.flush()
            }
            true
        } catch (error: Exception) {
            if (running.get() && !sessionDown.get()) log("[CAR+] send 0x${type.toString(16)} failed: ${error.message}")
            false
        }
    }

    private fun isCurrent(gen: Int): Boolean =
        running.get() && !sessionDown.get() && generation.get() == gen

    /** A failed attempt must not end the whole session; readers exit via generation. */
    private fun abandonAttempt() {
        generation.incrementAndGet()
        closeSockets()
        versionSent = false
        versionMatched = false
        featureConfigAcked = false
        starterScheduled = false
        readyFired = false
        swapRetryDone = false
        cmdLoopStartedForGeneration = -1
        unknownCommands.clear()
        videoDead = false
        touchMissLogged = false
        lastFrameAt = 0L
        lastFrameNudgeAt = 0L
    }

    private fun closeSession() {
        generation.incrementAndGet()
        sessionDown.set(true)
        onAudioStopped(true, false)
        onAudioStopped(false, true)
        closeSockets()
    }

    private fun closeSockets() {
        cmdOut = null
        touchOut = null
        touchLock.withLock {
            touchQueue.clear()
            touchReady.signalAll()
        }
        for ((_, socket) in sockets) {
            try { socket.close() } catch (_: Exception) {}
        }
        sockets.clear()
    }

    /**
     * 发送端探测目标：回环优先，再 Wi-Fi / P2P / 其他本机私网 IPv4。
     * CarWith 等发送端可能只把协议服务绑在 Wi-Fi 网卡地址上，只探 127.0.0.1 会探空。
     * 地址数量和范围都加上限，避免扫描到无关网段或对端设备。
     */
    private fun senderAddresses(): List<String> {
        val wifi = mutableListOf<String>()
        val other = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
                ?: return listOf("127.0.0.1")
            for (ni in java.util.Collections.list(interfaces)) {
                if (!ni.isUp || ni.isLoopback) continue
                val target = if (LocalCarLifeAddresses.isWifiInterface(ni.name)) wifi else other
                for (ia in java.util.Collections.list(ni.inetAddresses)) {
                    if (ia is Inet4Address) target.add(ia.hostAddress)
                }
            }
        } catch (_: Exception) {
            // Keep loopback only when interface enumeration is unavailable.
        }
        return LocalCarLifeAddresses.candidates(wifi, other)
    }

    private fun connectSender(
        address: String,
        port: Int,
        timeoutMs: Int = CONNECT_TIMEOUT_MS,
    ): Socket {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        return ProcessNetworkBinding.withoutBinding(cm) {
            connectLocalCarLifeSocket(address, port, timeoutMs, prepare = {})
        }
    }

    /** 单通道重连：优先用握手成功的那个地址，再退回全量探测。 */
    private fun connectAny(port: Int): Socket {
        val tried = linkedSetOf<String>()
        senderAddr?.let { tried.add(it) }
        tried.addAll(senderAddresses())
        var last: Exception? = null
        for (addr in tried) {
            try {
                return connectSender(addr, port)
            } catch (error: Exception) {
                last = error
            }
        }
        throw last ?: IllegalStateException("no sender address to probe")
    }

    private fun readU32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xff) shl 24) or
            ((data[offset + 1].toInt() and 0xff) shl 16) or
            ((data[offset + 2].toInt() and 0xff) shl 8) or
            (data[offset + 3].toInt() and 0xff)

    private data class TouchEvent(
        val serviceType: Int,
        val actionCode: Int,
        var x: Int,
        var y: Int,
        val rawPayload: ByteArray? = null,
    )
}
