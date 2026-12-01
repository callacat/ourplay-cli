package com.callacat.ourplay

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.io.File
import java.util.concurrent.TimeUnit

/** Go 核心状态。ready = SOCKS5 已监听，可以承载流量。 */
data class CoreStatus(
    val ready: Boolean = false,
    val node: String = "",
    val region: String = "",
    val isp: String = "",
    /** ready 时刻（epoch ms），0 = 未就绪 */
    val since: Long = 0L,
)

/** `-list-nodes -json` 的一条记录；alive/latencyMs 是 CLI 真实隧道探活值，不是目录字段。 */
data class NodeInfo(
    val server: String,
    val port: Int,
    val isp: String,
    val region: String,
    val alive: Boolean,
    val latencyMs: Long,
) {
    val addr: String get() = "$server:$port"
}

/**
 * ourplay-cli native 进程管理。
 *
 * 二进制走 jniLibs/<abi>/libourplay.so：APK installer 把它解压到 nativeLibraryDir
 * （/data/app/.../lib/<abi>/），该目录允许 untrusted_app exec；assets → filesDir
 * 的路径在 Android 10+ 会被 SELinux execute_no_trans 拒绝（ccspeed 踩过）。
 */
object OurplayRuntime {
    private const val TAG = "ourplay-runtime"

    /** VPN 模式固定回环：TUN 流量由 hev 转发到本机，不对外开端口。 */
    const val VPN_PORT = 1080
    const val LISTEN = "127.0.0.1:$VPN_PORT"

    @Volatile
    private var process: Process? = null

    private val _running = MutableStateFlow(false)
    val runningFlow = _running.asStateFlow()

    private val _core = MutableStateFlow(CoreStatus())
    val coreFlow = _core.asStateFlow()

    /**
     * 数据面健康态：由看门狗端到端探测维护，ready 只说明 SOCKS5 在听，
     * healthy 才说明经隧道能真正取到数据（CMP-513：内核活着但数据面死了要能区分）。
     */
    private val _healthy = MutableStateFlow(false)
    val healthyFlow = _healthy.asStateFlow()

    val healthy: Boolean
        get() = _healthy.value

    /** 看门狗探测成功时置真，让 UI 从「重连中」切回「已连接」。 */
    fun markHealthy() {
        if (!_healthy.value) {
            _healthy.value = true
            Log.i(TAG, "data plane healthy")
        }
    }

    /** 探测失败时置假；UI 据此显示「重连中（自动恢复）」而非假绿。 */
    fun markUnhealthy(reason: String) {
        if (_healthy.value) Log.w(TAG, "data plane unhealthy: $reason")
        _healthy.value = false
    }

    /** 最近一次看门狗重建原因，真机复现时结合 logcat 的 [watchdog] rebuild 行定位。 */
    @Volatile
    var lastRebuild: String = ""
        private set

    fun noteRebuild(reason: String) {
        lastRebuild = reason
    }

    @Volatile
    var lastLog: String = ""
        private set

    /** 固定节点失效、核心自动回退自动选择时发一条事件（携带失效节点 ip:port）。 */
    private val _pinFallback = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val pinFallback = _pinFallback.asSharedFlow()

    @Volatile
    private var appContext: Context? = null

    val crashLogFile: File
        get() = File(filesDir(), "crash.log")

    private fun filesDir(): File =
        appContext?.filesDir ?: throw IllegalStateException("appContext not initialized")

    private fun nativeBinary(ctx: Context): File =
        File(ctx.applicationInfo.nativeLibraryDir, "libourplay.so")

    private fun verifyBinary(bin: File): Boolean {
        if (!bin.exists()) {
            Log.e(TAG, "native binary not found: ${bin.absolutePath}")
            return false
        }
        if (!bin.canExecute()) {
            Log.e(TAG, "native binary not executable: ${bin.absolutePath}")
            return false
        }
        return true
    }

    @Synchronized
    fun start(
        ctx: Context,
        region: String,
        node: String,
        listen: String = LISTEN,
        auth: String = "",
        parentWatch: Boolean = true,
    ): Boolean {
        if (process?.alive() == true) return true
        appContext = ctx.applicationContext
        killStale()
        val bin = nativeBinary(ctx)
        if (!verifyBinary(bin)) return false

        val args = mutableListOf(bin.absolutePath, "-listen", listen, "-region", region)
        if (auth.isNotBlank()) {
            args += listOf("-auth", auth)
        }
        if (node.isNotBlank()) {
            args += listOf("-node", node)
        }
        val pb = ProcessBuilder(args).apply {
            directory(ctx.filesDir)
            redirectErrorStream(true)
            environment()["HOME"] = ctx.filesDir.absolutePath
            // Android 无 /etc/resolv.conf：纯 Go 解析器会退到 [::1]:53 被拒。
            // 注入可达 DNS（核心 resolver.go 读取），进程已 addDisallowedApplication，可直连。
            environment()["OURPLAY_DNS"] = "223.5.5.5:53"
            // 父进程（本 App）被杀后内核不得留成孤儿占着端口不响应：核心检测到被收养即自退。
            // 闹钟兜底路径可能没有前台服务陪着壳进程，这种「故意脱离监护」由调用方显式关闭。
            if (parentWatch) environment()["OURPLAY_PARENT_WATCH"] = "1"
        }
        val started = runCatching { pb.start() }
            .onFailure { Log.e(TAG, "ProcessBuilder.start failed: $it", it) }
            .getOrNull() ?: return false
        process = started
        _core.value = CoreStatus()
        _healthy.value = false
        _running.value = true
        Thread({ drainLog(started) }, "ourplay-log").apply { isDaemon = true }.start()
        lastLog = if (node.isBlank()) "started region=$region" else "started region=$region node=$node"
        Log.i(TAG, lastLog)
        return true
    }

    @Synchronized
    fun stop() {
        val p = process
        process = null
        _running.value = false
        _healthy.value = false
        _core.value = CoreStatus()
        if (p != null) {
            runCatching { p.destroy() }
            val exited = runCatching { p.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!exited) {
                Log.w(TAG, "core 未响应 SIGTERM，强制结束")
                runCatching { p.destroyForcibly() }
            }
        }
        // SIGSTOP/卡死的内核不响应 SIGTERM，会一直占着 1080 让新内核 bind 失败；
        // pkill -9 兜底按名字清理本 App 的内核进程。
        killStale()
        lastLog = "stopped"
        Log.i(TAG, lastLog)
    }

    val running: Boolean
        get() = process?.alive() == true

    private fun killStale() {
        runCatching {
            ProcessBuilder("sh", "-c", "pkill -9 -f libourplay.so")
                .redirectErrorStream(true).start().waitFor()
        }
    }

    private fun Process.alive(): Boolean =
        try { isAlive } catch (_: Throwable) { false }

    private val nodeRe = Regex("""节点 (\S+) region=(\S*) isp=(\S*)""")
    private val readyRe = Regex("""SOCKS5 监听""")
    private val pinFallbackRe = Regex("""\[node\] 固定节点 (\S+) .*回退自动""")

    private fun drainLog(p: Process) {
        try {
            p.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    lastLog = line
                    Log.i(TAG, line)
                    if (readyRe.containsMatchIn(line)) {
                        val cur = _core.value
                        if (!cur.ready) _core.value = cur.copy(ready = true, since = System.currentTimeMillis())
                    }
                    nodeRe.find(line)?.let { m ->
                        _core.value = _core.value.copy(
                            node = m.groupValues[1],
                            region = m.groupValues[2],
                            isp = m.groupValues[3],
                        )
                    }
                    pinFallbackRe.find(line)?.let { m ->
                        val addr = m.groupValues[1]
                        // 回退事实先落盘：UI 不在前台/已销毁时也不能留着失效的固定节点
                        appContext?.getSharedPreferences("ourplay", Context.MODE_PRIVATE)?.edit()
                            ?.putString(OurplayVpnService.PREF_NODE, "")
                            ?.putString(OurplayVpnService.PREF_NODE_FAILED, addr)
                            ?.apply()
                        _pinFallback.tryEmit(addr)
                    }
                }
            }
        } catch (_: Throwable) {
            // 进程被杀时 read 抛异常，走 finally 统一收尾
        } finally {
            if (process === p) {
                process = null
                _running.value = false
                _healthy.value = false
                _core.value = CoreStatus()
            }
        }
    }

    /**
     * 调 `<bin> -list-nodes -json -region <code>` 取实测节点列表（含 alive/latency）。
     * 阻塞调用，必须在 IO 线程。CLI 同时把节点快照写到 `$HOME/.ourplay/nodes.json`
     * （HOME=filesDir，与应用私有目录同源），随后 `-node` 起进程时靠快照解析租约凭据。
     */
    fun listNodes(ctx: Context, region: String, timeoutSec: Long = 150): List<NodeInfo> {
        val bin = nativeBinary(ctx)
        if (!verifyBinary(bin)) throw IllegalStateException("native binary 不可用")
        val pb = ProcessBuilder(bin.absolutePath, "-list-nodes", "-json", "-region", region).apply {
            directory(ctx.filesDir)
            environment()["HOME"] = ctx.filesDir.absolutePath
            environment()["OURPLAY_DNS"] = "223.5.5.5:53"
        }
        val p = pb.start()
        val errBuf = StringBuilder()
        Thread({
            runCatching { p.errorStream.bufferedReader().forEachLine { errBuf.appendLine(it) } }
        }, "ourplay-list-err").apply { isDaemon = true }.start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            p.destroy()
            throw IllegalStateException("节点探测超时（${timeoutSec}s）")
        }
        if (p.exitValue() != 0) {
            val last = errBuf.lineSequence().lastOrNull { it.isNotBlank() } ?: "exit ${p.exitValue()}"
            throw IllegalStateException("节点探测失败：$last")
        }
        val arr = JSONArray(out)
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            NodeInfo(
                server = o.getString("server"),
                port = o.getInt("port"),
                isp = o.optString("isp"),
                region = o.optString("region"),
                alive = o.optBoolean("alive"),
                latencyMs = o.optLong("latency_ms"),
            )
        }
    }

    /**
     * 读核心版本：临时进程跑 `<bin> -version` 取首行，仅用于 UI 展示。
     */
    @Synchronized
    fun coreVersion(ctx: Context): String {
        val bin = nativeBinary(ctx)
        if (!verifyBinary(bin)) return "unknown"
        return try {
            val pb = ProcessBuilder(bin.absolutePath, "-version")
                .redirectErrorStream(true)
                .start()
            pb.inputStream.bufferedReader().use { it.readLine() ?: "unknown" }
                .also { pb.waitFor() }
        } catch (_: Throwable) {
            "unknown"
        }
    }
}