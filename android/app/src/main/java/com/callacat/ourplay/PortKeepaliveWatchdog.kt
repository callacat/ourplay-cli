package com.callacat.ourplay

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log

private const val TAG = "ourplay-keepalive"

/**
 * 仅端口模式保活看门狗（CMP-499，移植 ccspeed CMP-495）。
 *
 * 内核是 App 主进程的 ProcessBuilder 子进程，前台服务被 ColorOS 收掉时内核跟着掉。
 * AlarmManager 每 30 分钟检查一次内核进程是否存活：掉了且模式仍是「仅端口」才重新拉起，
 * 不依赖 App 主进程存活；切回 VPN 模式则取消闹钟，绝不与 VpnService 抢端口。
 *
 * force-stop 会清掉挂起的闹钟（系统行为，无解），MainActivity.onResume 补挂；
 * 开机自启走 BOOT_COMPLETED。
 */
class PortKeepaliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                Log.i(TAG, "boot completed: mode=${ConnMode.mode(app)}")
                if (ConnMode.mode(app) != ConnMode.MODE_PORT) return
                checkAndRestart(app)
                OurplayPortKeepalive.arm(app)
            }
            OurplayPortKeepalive.ACTION_CHECK -> {
                // 已切回 VPN 模式：彻底停表，绝不与 VpnService 抢端口
                if (ConnMode.mode(app) != ConnMode.MODE_PORT) {
                    OurplayPortKeepalive.cancel(app)
                    return
                }
                checkAndRestart(app)
                OurplayPortKeepalive.arm(app)
            }
        }
    }

    /** 仅端口模式下内核不在跑了就重新拉起。 */
    private fun checkAndRestart(app: Context) {
        // 判定用「内核进程是否存活」，不做端口探测：冻结的内核照样 accept 连接（0dfdead 的坑）。
        // 本进程可能是闹钟新拉起的，OurplayRuntime 内存状态不可信，再按进程名兜一层。
        if (OurplayRuntime.running || kernelProcessAlive()) return
        Log.w(TAG, "watchdog: kernel not running, restarting port-only")
        val prefs = app.getSharedPreferences(ConnMode.PREFS, Context.MODE_PRIVATE)
        val region = prefs.getString(OurplayVpnService.PREF_REGION, "hk") ?: "hk"
        val node = prefs.getString(OurplayVpnService.PREF_NODE, "").orEmpty()
        // 精确闹钟广播里允许起前台服务（用户开启仅端口模式的延续动作）；
        // 被 ROM 拒了（ForegroundServiceStartNotAllowed）也别崩，退回只拉内核：
        // 此时没有前台服务陪着，必须关闭父进程监护，否则壳进程被回收时内核跟着自退。
        runCatching { OurplayVpnService.startPort(app, region, node) }
            .onFailure {
                Log.w(TAG, "restart service failed: $it, kernel-only fallback")
                runCatching {
                    OurplayRuntime.start(
                        app,
                        region,
                        node,
                        listen = ConnMode.listenAddr(app),
                        auth = ConnMode.auth(app),
                        parentWatch = false,
                    )
                }.onSuccess {
                    // 这条兜底路径没有前台服务/看门狗陪着，healthy 永远不会被探测置真；
                    // 内核刚拉起视作可用，否则用户打开 App 会一直停在「重连中」。
                    OurplayRuntime.markHealthy()
                }.onFailure { e -> Log.w(TAG, "kernel-only restart failed: $e") }
            }
    }

    /** 按进程名判断内核是否还活着（本 App 进程被回收后内存里的 Process 对象就没了）。 */
    private fun kernelProcessAlive(): Boolean = runCatching {
        val p = ProcessBuilder("sh", "-c", "pidof libourplay.so")
            .redirectErrorStream(true)
            .start()
        val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
        p.waitFor()
        out.isNotEmpty()
    }.getOrDefault(false)
}

object OurplayPortKeepalive {
    const val ACTION_CHECK = "com.callacat.ourplay.action.PORT_KEEPALIVE_CHECK"
    private const val INTERVAL_MS = 30 * 60 * 1000L

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, PortKeepaliveReceiver::class.java).setAction(ACTION_CHECK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** 幂等：重复调用只替换同一个挂起闹钟。 */
    fun arm(context: Context) {
        val app = context.applicationContext
        runCatching {
            val am = app.getSystemService(AlarmManager::class.java)
            val at = SystemClock.elapsedRealtime() + INTERVAL_MS
            // 不用 _WAKEUP：「检查内核是否还活着」不需要立刻执行，非唤醒闹钟不打断 Doze，
            // 系统能进深度睡眠（ccspeed 东哥实测 WAKEUP + 10min 组合很耗电，这是主因）。
            // 选 ELAPSED_REALTIME 而非 RTC：不受用户改系统时钟影响；elapsedRealtime 重启归零
            // 只会让那次检查自然延后，不会造成集中唤醒。
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME, at, pendingIntent(app))
                Log.i(TAG, "armed(exact, no-wakeup) +${INTERVAL_MS}ms")
            } catch (se: SecurityException) {
                // Android 13+ 精确闹钟要用户单独授权（SCHEDULE_EXACT_ALARM 默认拒）：
                // 退 setAndAllowWhileIdle 不需任何权限，Doze 期间还会合并到维护窗口执行。
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME, at, pendingIntent(app))
                Log.w(TAG, "armed(inexact, no-wakeup, exact-alarm denied) +${INTERVAL_MS}ms")
            }
        }.onFailure { Log.w(TAG, "arm failed: $it") }
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        runCatching {
            app.getSystemService(AlarmManager::class.java).cancel(pendingIntent(app))
            Log.i(TAG, "cancelled")
        }
    }
}
