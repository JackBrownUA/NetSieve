package io.github.jackbrownua.netsieve.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import hev.htproxy.TProxyService
import io.github.jackbrownua.netsieve.MainActivity
import io.github.jackbrownua.netsieve.R
import io.github.jackbrownua.netsieve.core.NativeBridge
import io.github.jackbrownua.netsieve.core.StrategyTester
import io.github.jackbrownua.netsieve.data.SplitMode
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class NetSieveVpnService : VpnService() {

    companion object {
        private const val TAG = "NetSieveVpn"
        const val ACTION_START = "io.github.jackbrownua.netsieve.START"
        const val ACTION_PAUSE = "io.github.jackbrownua.netsieve.PAUSE"
        const val ACTION_RESUME = "io.github.jackbrownua.netsieve.RESUME"
        const val ACTION_STOP = "io.github.jackbrownua.netsieve.STOP"
        private const val CHANNEL_ID = "netsieve_vpn_channel"
        private const val NOTIFICATION_ID = 1001
        private const val SOCKS_HOST = "127.0.0.1"
        private const val TUN_MTU = 1420
        private const val NOTIF_UPDATE_INTERVAL_MS = 3000L
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val sessionGen = AtomicLong(0L)

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    @Volatile
    private var byeDpiThread: Thread? = null

    private var statsJob: Job? = null
    private var probeJob: Job? = null

    private lateinit var openPendingIntent: PendingIntent
    private lateinit var pausePendingIntent: PendingIntent
    private lateinit var resumePendingIntent: PendingIntent
    private lateinit var stopPendingIntent: PendingIntent

    private var lastNotifTitle: String = ""
    private var lastNotifText: String = ""
    private var lastNotifPaused: Boolean? = null

    override fun onCreate() {
        super.onCreate()
        VpnState.init(applicationContext)
        createNotificationChannel()
        initPendingIntents()
    }

    private fun initPendingIntents() {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            flags
        )
        pausePendingIntent = PendingIntent.getBroadcast(
            this,
            3,
            Intent(this, VpnActionReceiver::class.java).apply { action = ACTION_PAUSE },
            flags
        )
        resumePendingIntent = PendingIntent.getBroadcast(
            this,
            2,
            Intent(this, VpnActionReceiver::class.java).apply { action = ACTION_RESUME },
            flags
        )
        stopPendingIntent = PendingIntent.getBroadcast(
            this,
            1,
            Intent(this, VpnActionReceiver::class.java).apply { action = ACTION_STOP },
            flags
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpn()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                pauseVpn()
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                if (prepare(this) != null) {
                    VpnState.log("Нет VPN-разрешения для возобновления")
                    stopVpn()
                    return START_NOT_STICKY
                }
                val cur = VpnState.state.value
                if ((cur.status == VpnStatus.PAUSED || cur.status == VpnStatus.DISCONNECTED) && !cur.isAutoTesting) {
                    startVpn()
                }
                return START_NOT_STICKY
            }
            ACTION_START, SERVICE_INTERFACE, null -> {
                if (prepare(this) != null) {
                    VpnState.log("VPN-разрешение не выдано, запуск отменён")
                    stopSelf()
                    return START_NOT_STICKY
                }
                val cur = VpnState.state.value
                if ((cur.status == VpnStatus.DISCONNECTED || cur.status == VpnStatus.PAUSED) && !cur.isAutoTesting) {
                    startVpn()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        VpnState.log("VPN-разрешение отозвано системой")
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        sessionGen.incrementAndGet()
        statsJob?.cancel()
        probeJob?.cancel()
        // Non-blocking teardown on main thread (M-9)
        runCatching {
            if (TProxyService.TProxyIsRunning()) TProxyService.TProxyStopService()
        }
        runCatching { tunInterface?.close() }
        tunInterface = null
        runCatching { NativeBridge.stopByeDpi() }
        byeDpiThread = null
        stopForegroundNotification()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startVpn() {
        val gen = sessionGen.incrementAndGet()
        VpnState.setStatus(VpnStatus.CONNECTING)
        NetSieveTileService.requestSync(this)
        VpnState.log("Запуск NetSieve...")

        val notification = buildNotification(
            title = "NetSieve",
            text = "Подключение...",
            paused = false
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        serviceScope.launch {
            lifecycleMutex.withLock {
                if (sessionGen.get() != gen) return@withLock

                try {
                    if (!NativeBridge.ensureLoaded()) {
                        throw IllegalStateException("Не удалось загрузить libnetsieve.so")
                    }

                    // Ensure any leftover instance is fully stopped first
                    if (!stopTunnelCore()) {
                        throw IllegalStateException("Предыдущий экземпляр ByeDPI ещё не завершился")
                    }
                    if (sessionGen.get() != gen) return@withLock

                    val socksPort = StrategyTester.allocateFreePort()
                    val strategyArgs = VpnState.effectiveArgs()
                    val strategyTitle = VpnState.effectiveTitle()
                    val shortStrategy = strategyTitle.substringBefore(" (")
                    val args = (listOf("-i", SOCKS_HOST, "-p", socksPort.toString()) + strategyArgs)
                        .toTypedArray()

                    VpnState.log("Запуск ByeDPI ($strategyTitle) на 127.0.0.1:$socksPort: ${strategyArgs.joinToString(" ")}")

                    val exitCode = AtomicInteger(Int.MIN_VALUE)
                    val bdThread = Thread({
                        val rc = NativeBridge.runByeDpi(args)
                        exitCode.set(rc)
                        VpnState.log("ByeDPI завершил работу (rc=$rc)")
                        if (sessionGen.get() == gen) {
                            stopVpn()
                        }
                    }, "NetSieve-ByeDPI-$socksPort")
                    byeDpiThread = bdThread
                    bdThread.start()

                    if (!waitForSocksReady(SOCKS_HOST, socksPort, gen, exitCode)) {
                        if (sessionGen.get() != gen) {
                            stopTunnelCore()
                            return@withLock
                        }
                        val rc = exitCode.get()
                        val detail = if (rc != Int.MIN_VALUE) {
                            "ByeDPI завершился до старта (rc=$rc)"
                        } else {
                            "Таймаут запуска локального прокси $SOCKS_HOST:$socksPort"
                        }
                        throw IllegalStateException(detail)
                    }
                    if (sessionGen.get() != gen) {
                        stopTunnelCore()
                        return@withLock
                    }
                    VpnState.log("Локальный прокси $SOCKS_HOST:$socksPort готов")

                    val currentSettings = VpnState.state.value
                    val pfd = buildTunInterface(currentSettings)
                        ?: throw IllegalStateException("VpnService.Builder.establish() вернул null")
                    tunInterface = pfd

                    if (sessionGen.get() != gen) {
                        stopTunnelCore()
                        return@withLock
                    }

                    val configFile = writeTProxyConfig(socksPort, currentSettings.enableIpv6)
                    val fd = pfd.fd

                    VpnState.log("Запуск hev-socks5-tunnel (fd=$fd, MTU=$TUN_MTU)")
                    val started = TProxyService.TProxyStartService(configFile.absolutePath, fd)
                    if (!started) {
                        throw IllegalStateException("hev-socks5-tunnel не смог запуститься")
                    }

                    delay(200)
                    if (sessionGen.get() != gen) {
                        stopTunnelCore()
                        return@withLock
                    }

                    VpnState.setActivePort(socksPort)
                    VpnState.setStatus(VpnStatus.CONNECTED)
                    NetSieveTileService.requestSync(this@NetSieveVpnService)
                    val protoLabel = if (currentSettings.enableIpv6) "IPv4 + IPv6" else "IPv4"
                    VpnState.log("Туннель поднят ($protoLabel, порт $socksPort)")
                    updateNotification(
                        title = "NetSieve • ↓ 0 Б/с  ↑ 0 Б/с",
                        text = "$shortStrategy • ↓ 0 Б  ↑ 0 Б",
                        paused = false,
                        force = true
                    )
                    startStatsLoop(shortStrategy, gen)
                    startPostConnectProbe(socksPort, gen)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    VpnState.log("Ошибка запуска: ${t.message ?: t.javaClass.simpleName}")
                    stopTunnelCore()
                    VpnState.setStatus(VpnStatus.DISCONNECTED, t.message ?: "Ошибка запуска VPN")
                    NetSieveTileService.requestSync(this@NetSieveVpnService)
                    stopForegroundNotification()
                    stopSelf()
                }
            }
        }
    }

    private fun startPostConnectProbe(socksPort: Int, gen: Long) {
        probeJob?.cancel()
        probeJob = serviceScope.launch {
            val probeDomain = VpnState.state.value.lastTestedDomain.ifBlank { "google.com" }
            VpnState.setProbeState(TunnelProbeState.Checking)
            val result = StrategyTester.probeThroughSocks(SOCKS_HOST, socksPort, probeDomain)
            if (sessionGen.get() != gen) return@launch
            if (result.success) {
                VpnState.setProbeState(TunnelProbeState.Verified(probeDomain, result.latencyMs))
                VpnState.log("Проверка туннеля ($probeDomain): OK (${result.httpCode}, ${result.latencyMs} мс)")
            } else {
                val reason = result.error ?: "Нет ответа"
                VpnState.setProbeState(TunnelProbeState.Failed(probeDomain, reason))
                VpnState.log("Проверка туннеля ($probeDomain): не пройдена ($reason) — попробуйте Автоподбор")
            }
        }
    }

    private fun pauseVpn() {
        // Disallow pause during CONNECTING to prevent mid-start races (H-1)
        if (VpnState.state.value.status != VpnStatus.CONNECTED) return
        val gen = sessionGen.incrementAndGet()
        VpnState.log("Пауза NetSieve...")

        serviceScope.launch {
            lifecycleMutex.withLock {
                if (sessionGen.get() != gen) return@withLock
                stopTunnelCore()
                if (sessionGen.get() != gen) return@withLock
                VpnState.setStatus(VpnStatus.PAUSED)
                NetSieveTileService.requestSync(this@NetSieveVpnService)
                updateNotification(
                    title = "NetSieve • На паузе",
                    text = "Туннель приостановлен",
                    paused = true,
                    force = true
                )
                VpnState.log("На паузе (уведомление в шторке активно)")
            }
        }
    }

    private fun buildTunInterface(current: VpnUiState): ParcelFileDescriptor? {
        val selected = current.selectedApps.filter { it != packageName }
        if (current.splitMode == SplitMode.INCLUDE_SELECTED && selected.isEmpty()) {
            throw IllegalStateException("Режим «Только выбранные»: выберите хотя бы одно приложение")
        }

        val builder = Builder()
            .setSession("NetSieve")
            .setMtu(TUN_MTU)
            .addAddress("10.10.10.1", 24)
            .addRoute("0.0.0.0", 0)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        if (current.enableIpv6) {
            runCatching {
                builder.addAddress("fd00::1", 128)
                builder.addRoute("::", 0)
            }.onFailure {
                VpnState.log("IPv6 маршрут не добавлен: ${it.message}")
            }
        }

        val primaryDns = current.dnsPrimary.trim().ifEmpty { "1.1.1.1" }
        runCatching { builder.addDnsServer(primaryDns) }.onFailure {
            VpnState.log("Некорректный первичный DNS ($primaryDns), использую 1.1.1.1")
            builder.addDnsServer("1.1.1.1")
        }

        val secondaryDns = current.dnsSecondary.trim()
        if (secondaryDns.isNotEmpty()) {
            runCatching { builder.addDnsServer(secondaryDns) }.onFailure {
                VpnState.log("Некорректный вторичный DNS ($secondaryDns), пропущен")
            }
        }

        if (current.splitMode == SplitMode.INCLUDE_SELECTED) {
            var added = 0
            selected.forEach { pkg ->
                runCatching {
                    builder.addAllowedApplication(pkg)
                    added++
                }
            }
            if (added == 0) {
                throw IllegalStateException("Ни одно из выбранных приложений не найдено на устройстве")
            }
            VpnState.log("Split Tunneling: только выбранные ($added прил.)")
        } else {
            runCatching { builder.addDisallowedApplication(packageName) }
            var excluded = 0
            selected.forEach { pkg ->
                runCatching {
                    builder.addDisallowedApplication(pkg)
                    excluded++
                }
            }
            if (excluded > 0) {
                VpnState.log("Split Tunneling: исключено $excluded прил.")
            }
        }

        return builder.establish()
    }

    private fun writeTProxyConfig(socksPort: Int, enableIpv6: Boolean): File {
        val confFile = File(cacheDir, "tproxy.conf")
        val content = buildString {
            appendLine("tunnel:")
            appendLine("  mtu: $TUN_MTU")
            appendLine("  ipv4: 10.10.10.1")
            if (enableIpv6) {
                appendLine("  ipv6: 'fd00::1'")
            }
            appendLine("socks5:")
            appendLine("  port: $socksPort")
            appendLine("  address: $SOCKS_HOST")
            appendLine("  udp: 'udp'")
            appendLine("misc:")
            appendLine("  task-stack-size: 81920")
            appendLine("  log-level: warn")
        }
        confFile.writeText(content)
        return confFile
    }

    private suspend fun waitForSocksReady(
        host: String,
        port: Int,
        gen: Long,
        exitCode: AtomicInteger
    ): Boolean {
        repeat(25) {
            if (sessionGen.get() != gen || exitCode.get() != Int.MIN_VALUE) return false
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), 100)
                }
                return sessionGen.get() == gen && exitCode.get() == Int.MIN_VALUE
            } catch (t: Throwable) {
                Log.d(TAG, "Waiting for SOCKS on $port: ${t.message}")
                delay(100)
            }
        }
        return false
    }

    private fun startStatsLoop(shortStrategy: String, gen: Long) {
        statsJob?.cancel()
        statsJob = serviceScope.launch {
            var prevTx = 0L
            var prevRx = 0L
            var prevMs = System.currentTimeMillis()
            var lastNotifMs = 0L
            var lastWasActive = false

            while (isActive && sessionGen.get() == gen) {
                try {
                    if (!TProxyService.TProxyIsRunning()) {
                        VpnState.log("hev-socks5-tunnel остановился")
                        if (sessionGen.get() == gen) stopVpn()
                        break
                    }
                    val stats = TProxyService.TProxyGetStats()
                    if (stats.size >= 4) {
                        val tx = stats[1]
                        val rx = stats[3]
                        val now = System.currentTimeMillis()
                        val dt = (now - prevMs).coerceAtLeast(250L)
                        val txSpeed = ((tx - prevTx).coerceAtLeast(0L) * 1000L) / dt
                        val rxSpeed = ((rx - prevRx).coerceAtLeast(0L) * 1000L) / dt
                        val hasTraffic = txSpeed > 0L || rxSpeed > 0L

                        prevTx = tx
                        prevRx = rx
                        prevMs = now

                        VpnState.updateStats(
                            txBytes = tx,
                            rxBytes = rx,
                            txSpeed = txSpeed,
                            rxSpeed = rxSpeed
                        )

                        // Throttle notification updates to every 3 seconds (M-6)
                        if ((hasTraffic || lastWasActive) && (now - lastNotifMs >= NOTIF_UPDATE_INTERVAL_MS)) {
                            updateNotification(
                                title = "NetSieve • ↓ ${formatSpeed(rxSpeed)}  ↑ ${formatSpeed(txSpeed)}",
                                text = "$shortStrategy • ↓ ${formatCompactBytes(rx)}  ↑ ${formatCompactBytes(tx)}",
                                paused = false
                            )
                            lastNotifMs = now
                            lastWasActive = hasTraffic
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Stats loop error: ${t.message}")
                }
                delay(1000)
            }
        }
    }

    private fun stopVpn() {
        val currentStatus = VpnState.state.value.status
        if (currentStatus == VpnStatus.DISCONNECTING) return
        val gen = sessionGen.incrementAndGet()
        VpnState.setStatus(VpnStatus.DISCONNECTING)
        NetSieveTileService.requestSync(this)
        VpnState.log("Остановка NetSieve...")

        // Remove notification immediately on Stop tap for snappy UX
        stopForegroundNotification()

        serviceScope.launch {
            lifecycleMutex.withLock {
                if (sessionGen.get() != gen) return@withLock
                stopTunnelCore()
                stopForegroundNotification()
                VpnState.setStatus(VpnStatus.DISCONNECTED)
                NetSieveTileService.requestSync(this@NetSieveVpnService)
                VpnState.log("Отключено")
                stopSelf()
            }
        }
    }

    @Synchronized
    private fun stopTunnelCore(): Boolean {
        statsJob?.cancel()
        statsJob = null
        probeJob?.cancel()
        probeJob = null

        runCatching {
            if (TProxyService.TProxyIsRunning()) {
                TProxyService.TProxyStopService()
            }
        }
        runCatching { tunInterface?.close() }
        tunInterface = null

        runCatching { NativeBridge.stopByeDpi() }

        val thread = byeDpiThread
        if (thread != null) {
            runCatching { thread.join(2500) }
            if (thread.isAlive) {
                VpnState.log("Предупреждение: поток ByeDPI не завершился за 2.5 с")
                return false
            }
            byeDpiThread = null
        }
        return true
    }

    private fun stopForegroundNotification() {
        lastNotifTitle = ""
        lastNotifText = ""
        lastNotifPaused = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "NetSieve VPN",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Статус локального обхода DPI"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, text: String, paused: Boolean): Notification {
        val toggleIntent = if (paused) resumePendingIntent else pausePendingIntent

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_netsieve)
            .setColor(if (paused) 0xFFF59E0B.toInt() else 0xFF0284C7.toInt())
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPendingIntent)
            .addAction(
                if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (paused) "Возобновить" else "Пауза",
                toggleIntent
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Остановить",
                stopPendingIntent
            )
            .build()
    }

    private fun updateNotification(
        title: String,
        text: String,
        paused: Boolean,
        force: Boolean = false
    ) {
        if (!force && title == lastNotifTitle && text == lastNotifText && paused == lastNotifPaused) {
            return
        }
        lastNotifTitle = title
        lastNotifText = text
        lastNotifPaused = paused
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(title, text, paused))
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec < 1024L) return "$bytesPerSec Б/с"
        val kb = bytesPerSec / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.0f КБ/с", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.1f МБ/с", mb)
    }

    private fun formatCompactBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes Б"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f КБ", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f МБ", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f ГБ", gb)
    }
}
