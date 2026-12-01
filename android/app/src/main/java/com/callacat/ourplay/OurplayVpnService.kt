package com.callacat.ourplay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import hev.htproxy.TProxyService
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 薄壳 VpnService：建 TUN → 写 hev yml → libhev-socks5-tunnel 把 TUN 流量
 * 转发到本机 ourplay-cli 的 SOCKS5（127.0.0.1:1080）。
 *
 * DNS 策略：ourplay 隧道仅 TCP，UDP 不上隧道。因此不把 DNS 放进 TUN，
 * 而是显式指定公共 DNS 并用 excludeRoute 让 53 流量走底层网络直连；
 * LAN / CGNAT 网段同样排除，保证 adb / 内网管理面不失联。
 */
class OurplayVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null

    /** 内核看门狗（两种模式共用）：定期探测，连续无响应则重建。 */
    @Volatile
    private var watchdogRunning = false
    private var watchdogThread: Thread? = null

    /** VPN 模式网络变化唤醒：onAvailable/onLost 时 release 让看门狗立即探测，不等 15s 轮询。 */
    private val watchdogWake = Semaphore(0)
    /** 网络变化只影响 VPN 模式；端口模式不注册回调。 */
    @Volatile
    private var vpnWatchdog = false
    private var netCallbackDefault: ConnectivityManager.NetworkCallback? = null
    private var netCallbackAll: ConnectivityManager.NetworkCallback? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand enter action=${intent?.action}")
        if (intent?.action == ACTION_STOP) {
            // 停止必须自包含：不依赖 onDestroy（实测可能不执行 → tun0 残留）
            stopCoreWatchdog()
            unregisterNetworkCallback()
            // 用户主动停止：看门狗一并停表，否则 30 分钟后会把内核拉回来
            OurplayPortKeepalive.cancel(this)
            stopForeground(STOP_FOREGROUND_REMOVE)
            teardown()
            OurplayRuntime.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        // 仅端口模式：意图显式指定 ACTION_START_PORT；系统重启（intent=null）时按持久化模式恢复。
        val portMode = intent?.action == ACTION_START_PORT ||
            (intent?.action == null && ConnMode.mode(this) == ConnMode.MODE_PORT)
        if (portMode) {
            return startPortMode(intent)
        }
        // 切回 VPN 模式：绝不与 VpnService 抢端口，看门狗停表
        OurplayPortKeepalive.cancel(this)
        unregisterNetworkCallback()
        startForegroundNotify()
        establishTunAndForward()
        if (tun == null) {
            // establish 失败已自行收尾
            return START_NOT_STICKY
        }
        val region = intent?.getStringExtra(EXTRA_REGION)
            ?: prefs().getString(PREF_REGION, "hk")
            ?: "hk"
        val node = intent?.getStringExtra(EXTRA_NODE)
            ?: prefs().getString(PREF_NODE, "").orEmpty()
        if (!OurplayRuntime.start(this, region, node)) {
            Log.e(TAG, "core start failed, cleaning up")
            sendBroadcast(Intent(ACTION_CORE_FAILED))
            teardown()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }
        Log.i(TAG, "core started region=$region node=${node.ifEmpty { "auto" }}")
        // CMP-513：VPN 模式也要数据面看门狗——内核活着不代表经隧道能取到数据；
        // 前台长跑/后台冻结/换网三种场景都可能让旧隧道半死而内核进程仍在。
        startCoreWatchdog(OurplayRuntime.VPN_PORT, vpn = true)
        registerNetworkCallback()
        return START_STICKY
    }

    /** 仅端口模式：只起 Go 内核监听 0.0.0.0:<端口>，不建 TUN、不接管流量。 */
    private fun startPortMode(intent: Intent?): Int {
        val port = ConnMode.port(this)
        // 端口模式不建 TUN，不需要网络变化回调（VPN 模式专属）
        unregisterNetworkCallback()
        startForegroundNotify(port)
        val region = intent?.getStringExtra(EXTRA_REGION)
            ?: prefs().getString(PREF_REGION, "hk")
            ?: "hk"
        val node = intent?.getStringExtra(EXTRA_NODE)
            ?: prefs().getString(PREF_NODE, "").orEmpty()
        val started = OurplayRuntime.start(
            this,
            region,
            node,
            listen = ConnMode.listenAddr(this),
            auth = ConnMode.auth(this),
        )
        if (!started) {
            Log.e(TAG, "core start failed (port mode)")
            sendBroadcast(Intent(ACTION_CORE_FAILED))
            stopCoreWatchdog()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }
        // 屏幕熄灭/省电策略可能冻结进程或让内核假死：看门狗连续 3 次探测失败就重启内核。
        startCoreWatchdog(port, vpn = false)
        // 进程级兜底：ColorOS 收掉整个 App 时上面的线程一起死，靠 AlarmManager 30 分钟检查拉起内核。
        OurplayPortKeepalive.arm(this)
        Log.i(TAG, "port mode listening 0.0.0.0:$port region=$region node=${node.ifEmpty { "auto" }}")
        return START_STICKY
    }

    /**
     * 数据面看门狗（VPN / 端口共用）：探测失败连续 3 次即重建。
     * VPN 模式探测换成端到端（经 SOCKS5 CONNECT 真正建连目标并读回数据），
     * 因为「内核 accept 正常」不等于「经隧道能出网」；网络变化唤醒的那一拍失败立即重建。
     */
    private fun startCoreWatchdog(port: Int, vpn: Boolean) {
        stopCoreWatchdog()
        watchdogRunning = true
        vpnWatchdog = vpn
        watchdogThread = Thread({
            var fails = 0
            var woken = false
            var startedAt = System.currentTimeMillis()
            var lastProbeEnd = 0L
            try {
                while (watchdogRunning) {
                    // 内核启动宽限期：ready 之前不计数，避免把「正在启动」误判成故障
                    if (!OurplayRuntime.coreFlow.value.ready &&
                        System.currentTimeMillis() - startedAt < START_GRACE_MS
                    ) {
                        Thread.sleep(500)
                        continue
                    }
                    // 探测节流：网络回调可能连发，最少隔 2s 再探，避免惊群把失败次数瞬间叠满
                    val gap = System.currentTimeMillis() - lastProbeEnd
                    if (gap < PROBE_MIN_GAP_MS) Thread.sleep(PROBE_MIN_GAP_MS - gap)

                    val wasHealthy = OurplayRuntime.healthy
                    val settled = System.currentTimeMillis() - startedAt > START_GRACE_MS
                    val ok = if (vpn) probeDataPlane(port) else probeCore(port)
                    lastProbeEnd = System.currentTimeMillis()
                    if (ok) {
                        fails = 0
                        OurplayRuntime.markHealthy()
                    } else {
                        Log.w(TAG, "core watchdog: 无响应 mode=${if (vpn) "vpn" else "port"} woken=$woken fails=${fails + 1}/3")
                        // 本来健康、被网络变化唤醒后探测失败 → 立即重建（换网/底层隧道已坏）。
                        // 定时轮询（非唤醒）失败才累计计数，连续 3 次重建；
                        // 唤醒但本来就不健康（启动/重建中）不计数，靠定时轮询稳步判定，避免抖动惊群。
                        if (woken && wasHealthy && settled) {
                            fails = 0
                            OurplayRuntime.markUnhealthy("network-change probe failed")
                            val rebuilt = if (vpn) rebuildVpn("network-change") else restartPortCore()
                            Log.i(TAG, "[watchdog] rebuild reason=network-change ok=$rebuilt")
                            if (rebuilt) {
                                startedAt = System.currentTimeMillis()
                                woken = false
                                continue
                            }
                        } else if (!woken) {
                            fails++
                            // 连续 2 次失败（≈30s）就先把 UI 拉到「重连中」，别再假绿；
                            // 第 3 次才真正重建，避免单次抖动误重建。
                            if (fails >= FAIL_THRESHOLD - 1) {
                                OurplayRuntime.markUnhealthy("probe-fail")
                            }
                            if (fails >= FAIL_THRESHOLD) {
                                fails = 0
                                OurplayRuntime.markUnhealthy("probe-fail")
                                val rebuilt = if (vpn) rebuildVpn("probe-fail") else restartPortCore()
                                Log.i(TAG, "[watchdog] rebuild reason=probe-fail ok=$rebuilt")
                                if (rebuilt) {
                                    startedAt = System.currentTimeMillis()
                                    woken = false
                                    continue
                                }
                            }
                        }
                    }
                    woken = waitNext(vpn)
                }
            } catch (_: InterruptedException) {
                // 正常停止
            }
        }, "ourplay-core-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    /** 等下一轮探测：VPN 模式可被网络变化唤醒，端口模式固定轮询。返回 true=被唤醒。 */
    private fun waitNext(vpn: Boolean): Boolean = if (vpn) {
        val woken = watchdogWake.tryAcquire(PROBE_INTERVAL_MS, TimeUnit.MILLISECONDS)
        if (woken) watchdogWake.drainPermits()
        woken
    } else {
        Thread.sleep(PROBE_INTERVAL_MS)
        false
    }

    private fun stopCoreWatchdog() {
        watchdogRunning = false
        vpnWatchdog = false
        watchdogThread?.interrupt()
        watchdogThread = null
        watchdogWake.drainPermits()
    }

    /** 端口模式：只做 SOCKS5 打招呼（不建连目标），能读回 0x05 即说明内核在 accept/响应。 */
    private fun probeCore(port: Int): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 3000)
            s.soTimeout = 3000
            s.getOutputStream().apply {
                write(byteArrayOf(5, 2, 0, 2))
                flush()
            }
            val b = ByteArray(2)
            var got = 0
            while (got < 2) {
                val r = s.getInputStream().read(b, got, 2 - got)
                if (r < 0) return false
                got += r
            }
            b[0].toInt() == 5
        }
    } catch (_: Throwable) {
        false
    }

    /**
     * VPN 模式端到端探针：SOCKS5 CONNECT www.gstatic.com:443 → 在其上做一次真实 TLS 握手。
     * 拿到 ServerHello/证书即证明「内核在听 + 隧道能真正出网 + 数据面能回包」，
     * 避免「CONNECT 成功但数据黑洞」的假活。总预算 8s。
     */
    private fun probeDataPlane(port: Int): Boolean = try {
        Socket().use { s ->
            // 必须在 connect 之后取流：Android 的 Socket.getInputStream/OutputStream 在未连接时抛
            // SocketException（会被下面的 catch 吞成假失败，redroid 实锤）。
            s.connect(InetSocketAddress("127.0.0.1", port), 3000)
            val deadline = System.nanoTime() + PROBE_BUDGET_NS
            val out = s.getOutputStream()
            val inp = s.getInputStream()
            fun remain(): Int =
                ((deadline - System.nanoTime()) / 1_000_000L).toInt().coerceIn(1, PROBE_BUDGET_MS)
            fun readN(n: Int): ByteArray? {
                val buf = ByteArray(n)
                var got = 0
                while (got < n) {
                    s.soTimeout = remain()
                    val r = inp.read(buf, got, n - got)
                    if (r < 0) return null
                    got += r
                }
                return buf
            }
            // 无认证握手（VPN 模式内核只听回环）
            out.write(byteArrayOf(5, 1, 0))
            out.flush()
            val hello = readN(2) ?: return false
            if (hello[0].toInt() != 5 || hello[1].toInt() != 0) return false
            // CONNECT 域名:443（443 = 0x01BB）
            out.write(byteArrayOf(5, 1, 0, 3, PROBE_HOST.length.toByte()))
            out.write(PROBE_HOST.toByteArray(Charsets.US_ASCII))
            out.write(byteArrayOf(0x01, 0xBB.toByte()))
            out.flush()
            val resp = readN(4) ?: return false
            if (resp[0].toInt() != 5 || resp[1].toInt() != 0) return false
            val addrLen = when (resp[3].toInt() and 0xFF) {
                1 -> 4
                4 -> 16
                3 -> {
                    val l = readN(1) ?: return false
                    l[0].toInt() and 0xFF
                }
                else -> return false
            }
            if (readN(addrLen + 2) == null) return false
            // TLS 握手（默认信任库校验 gstatic 证书）——真正读回数据才算活
            s.soTimeout = remain()
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(s, PROBE_HOST, PROBE_PORT, true) as SSLSocket
            try {
                tls.soTimeout = remain()
                tls.startHandshake()
            } finally {
                runCatching { tls.close() }
            }
            true
        }
    } catch (e: Throwable) {
        Log.d(TAG, "probeDataPlane failed: $e")
        false
    }

    /** VPN 模式完全重建：停 hev + 关旧 TUN + 停内核 → 重新建 TUN + 起内核（region/node 读 prefs）。 */
    private fun rebuildVpn(reason: String): Boolean {
        if (!watchdogRunning) return false
        Log.w(TAG, "[watchdog] rebuild start reason=$reason")
        OurplayRuntime.noteRebuild(reason)
        teardown()
        OurplayRuntime.stop()
        if (!watchdogRunning) return false
        establishTunAndForward(announce = false)
        if (tun == null) {
            Log.e(TAG, "[watchdog] rebuild: tun 重建失败")
            return false
        }
        val region = prefs().getString(PREF_REGION, "hk") ?: "hk"
        val node = prefs().getString(PREF_NODE, "").orEmpty()
        return OurplayRuntime.start(this, region, node)
    }

    private fun restartPortCore(): Boolean {
        if (!watchdogRunning) return false
        val region = prefs().getString(PREF_REGION, "hk") ?: "hk"
        val node = prefs().getString(PREF_NODE, "").orEmpty()
        OurplayRuntime.stop()
        return OurplayRuntime.start(
            this,
            region,
            node,
            listen = ConnMode.listenAddr(this),
            auth = ConnMode.auth(this),
        )
    }

    /**
     * 网络变化回调：VPN 生效时默认网络恒为 VPN 自身，底层 WiFi↔蜂窝切换不一定触发
     * registerDefaultNetworkCallback，所以再注册一条全量 INTERNET 网络回调兜底。
     */
    private fun registerNetworkCallback() {
        if (netCallbackDefault != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = wakeWatchdog("available")
            override fun onLost(network: Network) = wakeWatchdog("lost")
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }
            .onSuccess {
                netCallbackDefault = cb
                Log.i(TAG, "network callback(default) registered")
            }
            .onFailure { Log.w(TAG, "registerDefaultNetworkCallback failed: $it") }
        runCatching {
            cm.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                cb,
            )
        }.onSuccess {
            netCallbackAll = cb
            Log.i(TAG, "network callback(all) registered")
        }.onFailure { Log.w(TAG, "registerNetworkCallback failed: $it") }
    }

    private fun unregisterNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        netCallbackDefault?.let { cb ->
            netCallbackDefault = null
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
        netCallbackAll?.let { cb ->
            netCallbackAll = null
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
    }

    private fun wakeWatchdog(why: String) {
        if (!watchdogRunning || !vpnWatchdog) return
        Log.i(TAG, "[watchdog] network $why -> prompt probe")
        watchdogWake.release()
    }

    /** 用户在系统状态栏/设置里断开 VPN 时回调，必须自包含收尾。 */
    override fun onRevoke() {
        Log.i(TAG, "onRevoke: vpn revoked by system/user")
        stopCoreWatchdog()
        unregisterNetworkCallback()
        teardown()
        OurplayRuntime.stop()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        sendBroadcast(Intent(ACTION_VPN_REVOKED))
        stopSelf()
    }

    /** 划掉 App 不销毁 VPN，否则一划就断网。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "onTaskRemoved: keep service alive, vpn stays up")
    }

    override fun onDestroy() {
        stopCoreWatchdog()
        unregisterNetworkCallback()
        stopForeground(true)
        teardown()
        OurplayRuntime.stop()
        super.onDestroy()
    }

    /** @param announce 失败时是否广播并停止服务；看门狗重建内部重试时传 false，避免误关服务。 */
    private fun establishTunAndForward(announce: Boolean = true) {
        if (tun != null) return
        val builder = Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(1500)
            .addAddress("10.200.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer(DNS_PRIMARY)
            .addDnsServer(DNS_FALLBACK)
            .setBlocking(false)
            .setMetered(false)

        // 分应用代理（移植 ccspeed）：白名单且有效选中集非空 → 只有选中应用进 VPN；
        // 否则全量。全量模式必须把本 App（含同 UID 的 ourplay-cli 子进程）排除出 TUN，
        // 否则 dial 节点会被自身回环捕获；白名单模式不能与 addAllowedApplication 混用，
        // 而自身不在 allowed 列表里本就不进 VPN，天然满足直连条件。
        val mode = PerAppConfig.mode(this)
        val allowed = if (PerAppConfig.whitelistActive(this)) PerAppConfig.effectiveSelected(this) else emptySet()
        Log.i(TAG, "route mode=$mode allowed=${allowed.size} [${allowed.joinToString(",")}]")
        if (mode == PerAppConfig.MODE_WHITELIST && allowed.isEmpty()) {
            Log.i(TAG, "whitelist selected but effective empty (0 apps) -> fallback to full")
        }
        allowed.forEach { pkg ->
            runCatching { builder.addAllowedApplication(pkg) }
                .onFailure { Log.w(TAG, "addAllowedApplication($pkg) failed: $it") }
        }
        if (allowed.isEmpty()) {
            runCatching { builder.addDisallowedApplication(packageName) }
                .onFailure { Log.w(TAG, "addDisallowedApplication failed: $it") }
        }

        // 管理面 / 直连 DNS 不进 TUN：LAN、CGNAT(Tailscale)、两个 DNS 地址。
        val exclude = listOf(
            "192.168.0.0/16", "172.16.0.0/12", "100.64.0.0/10",
            "$DNS_PRIMARY/32", "$DNS_FALLBACK/32",
        )
        for (cidr in exclude) {
            runCatching {
                val (addr, len) = cidr.split("/")
                builder.excludeRoute(IpPrefix(InetAddress.getByName(addr), len.toInt()))
            }.onFailure { Log.w(TAG, "excludeRoute $cidr failed: $it") }
        }

        val fd = runCatching { builder.establish() }.getOrNull()
        if (fd == null) {
            Log.e(TAG, "establish() null —— 授权被拒或接口冲突（如其他 VPN 占用）")
            if (announce) {
                sendBroadcast(Intent(ACTION_VPN_CONFLICT))
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
            }
            return
        }
        tun = fd
        isRunning = true
        Log.i(TAG, "tun up fd=${fd.fd}")

        val yml = writeHevConfig()
        val ok = runCatching { TProxyService.TProxyStartService(yml, fd.fd) }
            .onFailure { Log.e(TAG, "hev start failed: $it", it) }
            .getOrDefault(false)
        if (!ok) {
            Log.e(TAG, "hev TProxyStartService 返回 false")
            runCatching { fd.close() }
            tun = null
            isRunning = false
            if (announce) {
                sendBroadcast(Intent(ACTION_CORE_FAILED))
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                stopSelf()
            }
            return
        }
        Log.i(TAG, "hev started config=$yml")
    }

    /**
     * hev yml：SOCKS5 指向 ourplay-cli。
     * 不启用 udp 键 = UDP 丢弃（ourplay 隧道 TCP-only，DNS 已通过 excludeRoute 直连）。
     * mtu 与 VpnService.Builder 对齐 1500。
     */
    private fun writeHevConfig(): String {
        val f = File(filesDir, "hev.yml").apply { parentFile?.mkdirs() }
        f.writeText(
            """
            tunnel:
              mtu: 1500
              multi-queue: false
              ipv4: 10.200.0.2
              ipv6: 'fc00::2'

            socks5:
              port: 1080
              address: 127.0.0.1
              pipeline: false

            misc:
              log-level: info
              log-file: ${File(filesDir, "hev.log").absolutePath}
              connect-timeout: 10000
              read-write-timeout: 60000
            """.trimIndent(),
        )
        return f.absolutePath
    }

    private fun teardown() {
        runCatching { TProxyService.TProxyStopService() }
        runCatching { tun?.close() }
        tun = null
        isRunning = false
    }

    private fun prefs() = getSharedPreferences("ourplay", MODE_PRIVATE)

    private fun startForegroundNotify(port: Int? = null) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.vpn_notification_channel),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OurplayVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n: Notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_power)
            .setContentTitle(
                getString(
                    if (port == null) R.string.vpn_notification_title
                    else R.string.port_notification_title,
                ),
            )
            .setContentText(
                if (port == null) getString(R.string.vpn_notification_text)
                else getString(R.string.port_notification_text, port),
            )
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(null, getString(R.string.btn_disconnect), stopIntent).build(),
            )
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    companion object {
        private const val TAG = "ourplay-vpn"

        /** 看门狗：探测间隔 / 连续失败阈值 / 内核启动宽限（ready 前不计数）。 */
        private const val PROBE_INTERVAL_MS = 15_000L
        private const val FAIL_THRESHOLD = 3
        private const val START_GRACE_MS = 30_000L
        /**
         * 端到端探针：CONNECT www.gstatic.com:443 后做一次真实 TLS 握手，总预算 8s。
         * 不用 80 端口：实测加速节点对 80 支持不一致（同一节点 443 通、80 不通），
         * 拿 80 当判据会假失败并触发重建风暴（redroid 2026-12-01 实锤）。
         */
        private const val PROBE_HOST = "www.gstatic.com"
        private const val PROBE_PORT = 443
        private const val PROBE_BUDGET_MS = 8000
        private const val PROBE_BUDGET_NS = 8_000_000_000L
        /** 两次探测之间的最小间隔（网络回调可能连发）。 */
        private const val PROBE_MIN_GAP_MS = 2000L

        private const val CHANNEL_ID = "ourplay_vpn"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "com.callacat.ourplay.action.STOP"
        /** 仅端口模式启动（只开 SOCKS5 端口，不建 TUN）。 */
        const val ACTION_START_PORT = "com.callacat.ourplay.action.START_PORT"
        private const val EXTRA_REGION = "region"
        private const val EXTRA_NODE = "node"
        const val PREF_REGION = "region"
        const val PREF_NODE = "node"
        /** 固定节点失效回退自动后留痕：节点列表页据此把该节点标红一次。 */
        const val PREF_NODE_FAILED = "node_failed"

        private const val DNS_PRIMARY = "223.5.5.5"
        private const val DNS_FALLBACK = "1.1.1.1"

        const val ACTION_VPN_CONFLICT = "com.callacat.ourplay.action.VPN_CONFLICT"
        const val ACTION_VPN_REVOKED = "com.callacat.ourplay.action.VPN_REVOKED"
        const val ACTION_CORE_FAILED = "com.callacat.ourplay.action.CORE_FAILED"

        /** TUN 是否已建立 */
        @Volatile
        var isRunning = false
            private set

        fun start(context: Context, region: String, node: String) {
            context.getSharedPreferences("ourplay", Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_REGION, region)
                .putString(PREF_NODE, node)
                .apply()
            val i = Intent(context, OurplayVpnService::class.java)
                .putExtra(EXTRA_REGION, region)
                .putExtra(EXTRA_NODE, node)
            context.startForegroundService(i)
        }

        /** 仅端口模式：只起 Go 内核开 SOCKS5 端口（0.0.0.0:<端口>，带认证），不建 TUN。 */
        fun startPort(context: Context, region: String, node: String) {
            context.getSharedPreferences("ourplay", Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_REGION, region)
                .putString(PREF_NODE, node)
                .apply()
            val i = Intent(context, OurplayVpnService::class.java)
                .setAction(ACTION_START_PORT)
                .putExtra(EXTRA_REGION, region)
                .putExtra(EXTRA_NODE, node)
            context.startForegroundService(i)
        }

        fun stop(context: Context) {
            val i = Intent(context, OurplayVpnService::class.java)
            // 双路停止：ACTION_STOP 让 service 自包含 teardown；stopService 兜底
            runCatching { context.startService(i.setAction(ACTION_STOP)) }
                .onFailure { Log.w(TAG, "stop via ACTION_STOP failed: $it") }
            runCatching { context.stopService(Intent(context, OurplayVpnService::class.java)) }
                .onFailure { Log.w(TAG, "stopService failed: $it") }
        }
    }
}