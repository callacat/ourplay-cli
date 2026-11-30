package com.callacat.ourplay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import hev.htproxy.TProxyService
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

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

    /** 仅端口模式的内核看门狗：定期探测本机 SOCKS5，连续无响应则重启内核。 */
    @Volatile
    private var watchdogRunning = false
    private var watchdogThread: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "onStartCommand enter action=${intent?.action}")
        if (intent?.action == ACTION_STOP) {
            // 停止必须自包含：不依赖 onDestroy（实测可能不执行 → tun0 残留）
            stopCoreWatchdog()
            releaseWakeLock()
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
        return START_STICKY
    }

    /** 仅端口模式：只起 Go 内核监听 0.0.0.0:<端口>，不建 TUN、不接管流量。 */
    private fun startPortMode(intent: Intent?): Int {
        val port = ConnMode.port(this)
        acquireWakeLock()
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
            releaseWakeLock()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }
        // 屏幕熄灭/省电策略可能冻结进程或让内核假死：看门狗连续 3 次探测失败就重启内核。
        startCoreWatchdog(port)
        Log.i(TAG, "port mode listening 0.0.0.0:$port region=$region node=${node.ifEmpty { "auto" }}")
        return START_STICKY
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ourplay:port").apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i(TAG, "wake lock acquired")
        }.onFailure { Log.w(TAG, "wake lock acquire failed: $it") }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    private fun startCoreWatchdog(port: Int) {
        stopCoreWatchdog()
        watchdogRunning = true
        watchdogThread = Thread({
            var fails = 0
            try {
                while (watchdogRunning) {
                    Thread.sleep(15_000)
                    if (!watchdogRunning) break
                    if (probeCore(port)) {
                        fails = 0
                        continue
                    }
                    fails++
                    Log.w(TAG, "core watchdog: 无响应 $fails/3")
                    if (fails < 3) continue
                    fails = 0
                    val region = prefs().getString(PREF_REGION, "hk") ?: "hk"
                    val node = prefs().getString(PREF_NODE, "").orEmpty()
                    Log.w(TAG, "core watchdog: 连续无响应，重启内核")
                    OurplayRuntime.stop()
                    val ok = OurplayRuntime.start(
                        this,
                        region,
                        node,
                        listen = ConnMode.listenAddr(this),
                        auth = ConnMode.auth(this),
                    )
                    Log.w(TAG, "core watchdog: 重启${if (ok) "成功" else "失败"}")
                }
            } catch (_: InterruptedException) {
                // 正常停止
            }
        }, "ourplay-core-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopCoreWatchdog() {
        watchdogRunning = false
        watchdogThread?.interrupt()
        watchdogThread = null
    }

    /** 只做 SOCKS5 打招呼（不建连目标），能读回 0x05 即说明内核在 accept/响应。 */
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

    /** 用户在系统状态栏/设置里断开 VPN 时回调，必须自包含收尾。 */
    override fun onRevoke() {
        Log.i(TAG, "onRevoke: vpn revoked by system/user")
        stopCoreWatchdog()
        releaseWakeLock()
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
        releaseWakeLock()
        stopForeground(true)
        teardown()
        OurplayRuntime.stop()
        super.onDestroy()
    }

    private fun establishTunAndForward() {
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
            sendBroadcast(Intent(ACTION_VPN_CONFLICT))
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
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
            sendBroadcast(Intent(ACTION_CORE_FAILED))
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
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

        /** 仅端口模式的 CPU 唤醒锁：防止息屏/省电策略冻结内核导致「端口在听但不响应」。 */
        private var wakeLock: PowerManager.WakeLock? = null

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