package com.callacat.ourplay

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** Go 核心状态。ready = SOCKS5 已监听，可以承载流量。 */
data class CoreStatus(
    val ready: Boolean = false,
    val node: String = "",
    val region: String = "",
    val isp: String = "",
    /** ready 时刻（epoch ms），0 = 未就绪 */
    val since: Long = 0L,
)

/**
 * ourplay-cli native 进程管理。
 *
 * 二进制走 jniLibs/<abi>/libourplay.so：APK installer 把它解压到 nativeLibraryDir
 * （/data/app/.../lib/<abi>/），该目录允许 untrusted_app exec；assets → filesDir
 * 的路径在 Android 10+ 会被 SELinux execute_no_trans 拒绝（ccspeed 踩过）。
 */
object OurplayRuntime {
    private const val TAG = "ourplay-runtime"

    const val LISTEN = "127.0.0.1:1080"

    @Volatile
    private var process: Process? = null

    private val _running = MutableStateFlow(false)
    val runningFlow = _running.asStateFlow()

    private val _core = MutableStateFlow(CoreStatus())
    val coreFlow = _core.asStateFlow()

    @Volatile
    var lastLog: String = ""
        private set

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
    fun start(ctx: Context, region: String): Boolean {
        if (process?.alive() == true) return true
        appContext = ctx.applicationContext
        killStale()
        val bin = nativeBinary(ctx)
        if (!verifyBinary(bin)) return false

        val pb = ProcessBuilder(
            bin.absolutePath,
            "-listen", LISTEN,
            "-region", region,
        ).apply {
            directory(ctx.filesDir)
            redirectErrorStream(true)
            environment()["HOME"] = ctx.filesDir.absolutePath
            // Android 无 /etc/resolv.conf：纯 Go 解析器会退到 [::1]:53 被拒。
            // 注入可达 DNS（核心 resolver.go 读取），进程已 addDisallowedApplication，可直连。
            environment()["OURPLAY_DNS"] = "223.5.5.5:53"
        }
        val started = runCatching { pb.start() }
            .onFailure { Log.e(TAG, "ProcessBuilder.start failed: $it", it) }
            .getOrNull() ?: return false
        process = started
        _core.value = CoreStatus()
        _running.value = true
        Thread({ drainLog(started) }, "ourplay-log").apply { isDaemon = true }.start()
        lastLog = "started region=$region"
        Log.i(TAG, lastLog)
        return true
    }

    @Synchronized
    fun stop() {
        val p = process
        process = null
        _running.value = false
        _core.value = CoreStatus()
        runCatching { p?.destroy() }
        killStale()
        lastLog = "stopped"
        Log.i(TAG, lastLog)
    }

    val running: Boolean
        get() = process?.alive() == true

    private fun killStale() {
        runCatching {
            ProcessBuilder("sh", "-c", "pkill -f libourplay.so")
                .redirectErrorStream(true).start().waitFor()
        }
    }

    private fun Process.alive(): Boolean =
        try { isAlive } catch (_: Throwable) { false }

    private val nodeRe = Regex("""节点 (\S+) region=(\S*) isp=(\S*)""")
    private val readyRe = Regex("""SOCKS5 监听""")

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
                }
            }
        } catch (_: Throwable) {
            // 进程被杀时 read 抛异常，走 finally 统一收尾
        } finally {
            if (process === p) {
                process = null
                _running.value = false
                _core.value = CoreStatus()
            }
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