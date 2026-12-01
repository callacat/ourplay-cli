package com.callacat.ourplay

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import hev.htproxy.TProxyService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.Locale

/**
 * 单页主界面：顶部状态灯 / 中部地区卡片 / 底部大圆连接按钮 + 时长流量。
 * 连接 = VpnService 全流量接管 → hev 转发 → ourplay-cli SOCKS5。
 */
class MainActivity : AppCompatActivity() {
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var regionRow: LinearLayout
    private lateinit var regionScroll: HorizontalScrollView
    private lateinit var regionFadeStart: View
    private lateinit var regionFadeEnd: View
    private lateinit var regionDots: LinearLayout
    private lateinit var connectButton: FrameLayout
    private lateinit var connectGlow: FrameLayout
    private lateinit var connectLabel: TextView
    private lateinit var connectIcon: ImageView
    private lateinit var sessionText: TextView
    private lateinit var durationText: TextView
    private lateinit var trafficText: TextView
    private lateinit var perAppText: TextView
    private lateinit var appearanceText: TextView
    private lateinit var nodeEntry: TextView
    private lateinit var modeText: TextView
    private lateinit var portInfoText: TextView
    private lateinit var versionText: TextView

    private var selectedRegion: Region = Regions.ALL.first()
    /** 固定的节点 ip:port；空 = 自动选择（默认）。 */
    private var selectedNode: String = ""
    /** 当前连接模式：VPN（默认）/ 仅端口。 */
    private var mode: String = ConnMode.MODE_VPN
    private var wantVpn = false
    private var latencyMs: Int? = null
    private var latencyJob: Job? = null
    private var pulse: ObjectAnimator? = null
    private var glowAnim: ObjectAnimator? = null
    private val dotViews = mutableListOf<View>()

    /** 每次进入前台只查一次更新，避免来回切页反复请求。 */
    private var updateChecked = false
    private var updateJob: Job? = null
    private var updateInfo: UpdateChecker.Info? = null

    private class RegionCard(val region: Region, val root: View, val latency: TextView)
    private val cards = linkedMapOf<String, RegionCard>()

    private val vpnStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                OurplayVpnService.ACTION_VPN_CONFLICT -> runOnUiThread {
                    wantVpn = false
                    render()
                    Toast.makeText(this@MainActivity, R.string.status_conflict, Toast.LENGTH_LONG).show()
                }
                OurplayVpnService.ACTION_VPN_REVOKED -> runOnUiThread {
                    wantVpn = false
                    render()
                    Toast.makeText(this@MainActivity, R.string.status_revoked, Toast.LENGTH_SHORT).show()
                }
                OurplayVpnService.ACTION_CORE_FAILED -> runOnUiThread {
                    wantVpn = false
                    render()
                    Toast.makeText(this@MainActivity, R.string.status_error, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusDot = findViewById(R.id.statusDot)
        statusText = findViewById(R.id.statusText)
        regionRow = findViewById(R.id.regionRow)
        regionScroll = findViewById(R.id.regionScroll)
        regionFadeStart = findViewById(R.id.regionFadeStart)
        regionFadeEnd = findViewById(R.id.regionFadeEnd)
        regionDots = findViewById(R.id.regionDots)
        connectButton = findViewById(R.id.connectButton)
        connectGlow = findViewById(R.id.connectGlow)
        connectLabel = findViewById(R.id.connectLabel)
        connectIcon = findViewById(R.id.connectIcon)
        sessionText = findViewById(R.id.sessionText)
        durationText = findViewById(R.id.durationText)
        trafficText = findViewById(R.id.trafficText)
        perAppText = findViewById(R.id.perAppText)
        appearanceText = findViewById(R.id.appearanceText)
        nodeEntry = findViewById(R.id.nodeEntry)
        modeText = findViewById(R.id.modeText)
        portInfoText = findViewById(R.id.portInfoText)
        versionText = findViewById(R.id.versionText)

        versionText.text = getString(R.string.version, BuildConfig.VERSION_NAME.trimStart('v'))
        selectedRegion = Regions.byCode(prefs().getString(OurplayVpnService.PREF_REGION, null))
        selectedNode = prefs().getString(OurplayVpnService.PREF_NODE, "").orEmpty()
        mode = ConnMode.mode(this)

        buildRegionCards()
        buildRegionDots()
        regionScroll.setOnScrollChangeListener { _, _, _, _, _ -> updateScrollHint() }
        nodeEntry.setOnClickListener { openNodeList(selectedRegion) }
        renderNodeEntry()
        perAppText.text = PerAppConfig.detail(this)
        findViewById<View>(R.id.perAppRow).setOnClickListener {
            startActivity(Intent(this, PerAppProxyActivity::class.java))
        }
        renderAppearance()
        findViewById<View>(R.id.appearanceRow).setOnClickListener { showAppearanceDialog() }
        renderModeEntry()
        findViewById<View>(R.id.modeRow).setOnClickListener { showModeDialog() }
        if (BuildConfig.UPDATE_FEED_URL.isNotBlank()) {
            versionText.setOnClickListener { onVersionClicked() }
        }
        connectButton.setOnClickListener {
            if (wantVpn || OurplayRuntime.running) onStopClicked() else onStartClicked()
        }
        connectGlow.alpha = if (isNight) 0.22f else 0f

        registerReceiver(
            vpnStateReceiver,
            IntentFilter().apply {
                addAction(OurplayVpnService.ACTION_VPN_CONFLICT)
                addAction(OurplayVpnService.ACTION_VPN_REVOKED)
                addAction(OurplayVpnService.ACTION_CORE_FAILED)
            },
            Context.RECEIVER_NOT_EXPORTED,
        )

        lifecycleScope.launch { OurplayRuntime.runningFlow.collect { render() } }
        lifecycleScope.launch {
            OurplayRuntime.coreFlow.collect { core ->
                if (core.ready) restartLatencyPolling() else latencyJob?.cancel()
                render()
            }
        }
        lifecycleScope.launch {
            OurplayRuntime.healthyFlow.collect { render() }
        }
        lifecycleScope.launch {
            OurplayRuntime.pinFallback.collect { addr ->
                if (selectedNode.isNotEmpty()) {
                    selectedNode = ""
                    renderNodeEntry()
                    render()
                }
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.node_fallback, addr),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
        startTicker()
        requestNotificationPermissionIfNeeded()
        if (OurplayRuntime.running || OurplayVpnService.isRunning) {
            wantVpn = true
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        if (OurplayRuntime.running || OurplayVpnService.isRunning) {
            wantVpn = true
        }
        if (::perAppText.isInitialized) perAppText.text = PerAppConfig.detail(this)
        if (::appearanceText.isInitialized) renderAppearance()
        if (::modeText.isInitialized) {
            mode = ConnMode.mode(this)
            renderModeEntry()
        }
        if (::nodeEntry.isInitialized) {
            selectedNode = prefs().getString(OurplayVpnService.PREF_NODE, "").orEmpty()
            renderNodeEntry()
        }
        render()
        // force-stop 会清掉挂起的闹钟：回前台补挂。只在「已连接」时挂，避免用户主动断开后
        // 下次回前台又被闹钟偷偷把内核拉起来。
        if (mode == ConnMode.MODE_PORT && isOn()) OurplayPortKeepalive.arm(this)
        if (!updateChecked) {
            updateChecked = true
            checkUpdate(force = false, announce = false)
        }
    }

    override fun onPause() {
        super.onPause()
        updateChecked = false
        updateJob?.cancel()
        updateJob = null
    }

    override fun onDestroy() {
        super.onDestroy()
        latencyJob?.cancel()
        updateJob?.cancel()
        stopPulse()
        try { unregisterReceiver(vpnStateReceiver) } catch (_: Throwable) {}
    }

    private fun prefs() = getSharedPreferences("ourplay", MODE_PRIVATE)

    // ---------------------------------------------------------------- 地区卡片

    private fun buildRegionCards() {
        regionRow.removeAllViews()
        cards.clear()
        val inflater = LayoutInflater.from(this)
        for (region in Regions.ALL) {
            val v = inflater.inflate(R.layout.item_region, regionRow, false)
            v.findViewById<TextView>(R.id.regionFlag).text = region.flag
            v.findViewById<TextView>(R.id.regionName).text = region.name
            val latency = v.findViewById<TextView>(R.id.regionLatency)
            v.setOnClickListener { onRegionClicked(region) }
            // 长按地区卡片 = 直接看该地区的节点列表
            v.setOnLongClickListener {
                openNodeList(region)
                true
            }
            regionRow.addView(v)
            cards[region.code] = RegionCard(region, v, latency)
        }
        renderCards()
    }

    private fun onRegionClicked(region: Region) {
        if (selectedRegion.code == region.code) return
        selectedRegion = region
        // 固定节点属于旧地区，切地区即回到「自动选择」
        selectedNode = ""
        prefs().edit()
            .putString(OurplayVpnService.PREF_REGION, region.code)
            .putString(OurplayVpnService.PREF_NODE, "")
            .apply()
        latencyMs = null
        renderNodeEntry()
        render()
        if (wantVpn) {
            // 切换地区 = 重建隧道（Go 进程重启带新 -region）
            Log.i(TAG, "region switch -> restart tunnel: ${region.code}")
            restartTunnel()
        }
    }

    /** 地区/节点变化后重建隧道：停旧进程 → 500ms → 以新参数重启。 */
    private fun restartTunnel() {
        onStopClicked()
        lifecycleScope.launch {
            delay(500)
            onStartClicked()
        }
    }

    // ---------------------------------------------------------------- 节点列表

    private fun openNodeList(region: Region) {
        startActivityForResult(
            Intent(this, NodesActivity::class.java).putExtra(NodesActivity.EXTRA_REGION, region.code),
            REQ_NODES,
        )
    }

    private fun renderNodeEntry() {
        if (!::nodeEntry.isInitialized) return
        nodeEntry.text = if (selectedNode.isEmpty()) {
            getString(R.string.node_entry_auto)
        } else {
            getString(R.string.node_entry_selected, selectedNode)
        }
    }

    private fun renderCards() {
        val core = OurplayRuntime.coreFlow.value
        for ((code, card) in cards) {
            val selected = code == selectedRegion.code
            card.root.setBackgroundResource(
                if (selected) R.drawable.bg_card_selected else R.drawable.bg_card,
            )
            card.root.alpha = if (selected) 1f else 0.72f
            // 数据面不健康时延迟数字一并置「—」，不再展示旧值营造假活
            val ms = if (selected && core.ready && OurplayRuntime.healthy) latencyMs else null
            card.latency.text = if (ms != null) {
                getString(R.string.latency_ms, ms)
            } else {
                getString(R.string.latency_na)
            }
            card.latency.setTextColor(
                ContextCompat.getColor(
                    this,
                    when {
                        ms == null -> R.color.text_tertiary
                        ms <= 80 -> R.color.state_connected
                        ms <= 180 -> R.color.state_connecting
                        else -> R.color.state_error
                    },
                ),
            )
        }
    }

    // ---------------------------------------------------------------- 滚动暗示

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun cardStep(): Int {
        val first = regionRow.getChildAt(0) ?: return 0
        val lp = first.layoutParams as? LinearLayout.LayoutParams ?: return 0
        return first.width + lp.marginEnd
    }

    private fun buildRegionDots() {
        regionDots.removeAllViews()
        dotViews.clear()
        if (Regions.ALL.size <= 1) {
            regionDots.visibility = View.GONE
            return
        }
        for (i in Regions.ALL.indices) {
            val dot = View(this)
            dot.layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
            dot.setOnClickListener { regionScroll.smoothScrollTo(i * cardStep(), 0) }
            regionDots.addView(dot)
            dotViews.add(dot)
        }
        regionScroll.post { updateScrollHint() }
    }

    private fun dotBackground(active: Boolean): Drawable {
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (active) R.color.brand_end else R.color.dot_inactive,
                ),
            )
        }
        return InsetDrawable(circle, dp(6))
    }

    /** 渐变遮罩跟随滚动端点；分页点高亮当前可见的卡片页（布局完成前 step=0，跳过）。 */
    private fun updateScrollHint() {
        if (!::regionScroll.isInitialized || dotViews.isEmpty()) return
        val step = cardStep()
        if (step <= 0) return
        val max = (regionScroll.getChildAt(0)?.width ?: 0) - regionScroll.width
        val x = regionScroll.scrollX
        regionFadeStart.visibility = if (x > 0) View.VISIBLE else View.GONE
        regionFadeEnd.visibility = if (x < max - dp(2)) View.VISIBLE else View.GONE
        val active = ((x + step / 2) / step).coerceIn(0, dotViews.size - 1)
        dotViews.forEachIndexed { i, v -> v.background = dotBackground(i == active) }
    }

    // ---------------------------------------------------------------- 状态渲染

    private fun render() {
        if (!::statusDot.isInitialized) return
        val core = OurplayRuntime.coreFlow.value
        val running = OurplayRuntime.running
        val healthy = OurplayRuntime.healthy
        val ready = running && core.ready
        // 连接 = 内核在听（ready）且看门狗端到端探测确认数据面通（healthy）；
        // 内核活着但数据面死了不再显示「已连接」（CMP-513）。
        val connected = wantVpn && ready && healthy
        val sinceReady = if (core.ready && core.since > 0L) {
            System.currentTimeMillis() - core.since
        } else {
            Long.MAX_VALUE
        }
        // 刚 ready 的几秒内仍属「首次建链」，避免短暂显示「重连中」
        val reconnecting = wantVpn && ready && !healthy && sinceReady > CONNECT_SETTLE_MS
        val connecting = wantVpn && !connected && !reconnecting

        val dotColor = when {
            connected -> R.color.state_connected
            reconnecting || connecting -> R.color.state_connecting
            else -> R.color.state_idle
        }
        statusDot.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, dotColor))
        statusText.setText(
            when {
                connected -> if (mode == ConnMode.MODE_PORT) {
                    R.string.status_connected_port
                } else {
                    R.string.status_connected
                }
                reconnecting -> R.string.status_reconnecting
                connecting -> R.string.status_connecting
                else -> R.string.status_idle
            },
        )
        statusText.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    connected -> R.color.state_connected
                    reconnecting -> R.color.state_connecting
                    else -> R.color.text_secondary
                },
            ),
        )

        when {
            connected || reconnecting -> {
                connectButton.setBackgroundResource(R.drawable.bg_btn_connected)
                connectLabel.setText(R.string.btn_disconnect)
                connectLabel.setTextColor(ContextCompat.getColor(this, R.color.state_connected))
                connectIcon.setColorFilter(ContextCompat.getColor(this, R.color.state_connected))
                stopPulse()
            }
            connecting -> {
                connectButton.setBackgroundResource(R.drawable.bg_btn_gradient)
                connectLabel.setText(R.string.btn_connecting)
                connectLabel.setTextColor(Color.WHITE)
                connectIcon.setColorFilter(Color.WHITE)
                startPulse()
            }
            else -> {
                connectButton.setBackgroundResource(R.drawable.bg_btn_gradient)
                connectLabel.setText(R.string.btn_connect)
                connectLabel.setTextColor(Color.WHITE)
                connectIcon.setColorFilter(Color.WHITE)
                stopPulse()
            }
        }

        sessionText.text = when {
            connected -> {
                val region = if (core.region.isNotBlank()) Regions.byCode(core.region).name else selectedRegion.name
                if (mode == ConnMode.MODE_PORT) {
                    getString(R.string.session_port_listening, ConnMode.port(this))
                } else {
                    getString(R.string.session_connected, region)
                }
            }
            reconnecting -> getString(R.string.status_reconnecting)
            connecting -> getString(R.string.status_connecting)
            else -> getString(R.string.session_idle)
        }
        renderNodeEntry()
        renderModeEntry()
        renderCards()
        renderPortInfo(mode == ConnMode.MODE_PORT && connected)
    }

    /** 仅端口模式：展示当前模式与实际可连地址（同机 / 同网）及认证账号。 */
    private fun renderModeEntry() {
        if (!::modeText.isInitialized) return
        modeText.text = if (mode == ConnMode.MODE_PORT) {
            getString(R.string.mode_port_label, ConnMode.port(this))
        } else {
            getString(R.string.mode_vpn_label)
        }
    }

    private fun renderPortInfo(visible: Boolean) {
        if (!::portInfoText.isInitialized) return
        if (!visible) {
            portInfoText.visibility = View.GONE
            return
        }
        val port = ConnMode.port(this)
        val lan = lanIp()
        portInfoText.text = buildString {
            append(getString(R.string.port_addr_local, port))
            append('\n')
            append(
                if (lan != null) getString(R.string.port_addr_lan, lan, port)
                else getString(R.string.port_no_lan_ip),
            )
            append('\n')
            append(getString(R.string.port_auth_line, ConnMode.auth(this@MainActivity)))
        }
        portInfoText.visibility = View.VISIBLE
    }

    /** 局域网 IPv4（Wi-Fi / 以太网），用于展示同网可连地址。 */
    private fun lanIp(): String? = runCatching {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { Collections.list(it.inetAddresses).asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    // ---------------------------------------------------------------- 连接模式

    private fun showModeDialog() {
        val modes = listOf(ConnMode.MODE_VPN, ConnMode.MODE_PORT)
        val labels = arrayOf(
            getString(R.string.mode_vpn_label),
            getString(R.string.mode_port_label, ConnMode.port(this)),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.mode_title)
            .setSingleChoiceItems(labels, modes.indexOf(mode)) { dialog, which ->
                dialog.dismiss()
                if (modes[which] == ConnMode.MODE_VPN) switchMode(ConnMode.MODE_VPN) else promptPort()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 选「仅端口模式」时配置端口（默认 1080）；取消则不改模式。 */
    private fun promptPort() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(ConnMode.port(this@MainActivity).toString())
            setSelectAllOnFocus(true)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.port_title)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val p = input.text.toString().trim().toIntOrNull()
                if (p == null || p !in 1..65535) {
                    Toast.makeText(this, R.string.port_invalid, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                ConnMode.setPort(this, p)
                if (mode == ConnMode.MODE_PORT) {
                    render()
                    if (isOn()) restartTunnel()
                } else {
                    switchMode(ConnMode.MODE_PORT)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 两模式互斥：切换时先停旧模式；原本已连接则 500ms 后按新模式重启。 */
    private fun switchMode(newMode: String) {
        if (mode == newMode) {
            render()
            return
        }
        val wasOn = isOn()
        mode = newMode
        ConnMode.setMode(this, newMode)
        // 切回 VPN 模式立即停表：即便当前未连接，也不留一个 30 分钟后抢端口的闹钟。
        if (newMode == ConnMode.MODE_VPN) OurplayPortKeepalive.cancel(this)
        render()
        if (wasOn) restartTunnel()
    }

    /** 当前是否有连接在跑（VPN 的 TUN 或仅端口模式的内核进程）。 */
    private fun isOn(): Boolean =
        wantVpn || OurplayRuntime.running || OurplayVpnService.isRunning

    // ---------------------------------------------------------------- 检查更新

    private fun onVersionClicked() {
        val info = updateInfo
        if (info != null && info.hasUpdate && info.url.isNotBlank()) {
            openExternal(info.url)
            return
        }
        Toast.makeText(this, R.string.update_checking, Toast.LENGTH_SHORT).show()
        checkUpdate(force = true, announce = true)
    }

    /** 版本源地址为空 = 功能未配置，静默不查。成功结果由 UpdateChecker 缓存 6h。 */
    private fun checkUpdate(force: Boolean, announce: Boolean) {
        if (BuildConfig.UPDATE_FEED_URL.isBlank()) return
        updateJob?.cancel()
        updateJob = lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) {
                runCatching { UpdateChecker.check(this@MainActivity, force) }.getOrNull()
            }
            if (!isActive || info == null) return@launch
            updateInfo = info
            renderVersion(info)
            if (announce) {
                val msg = when {
                    info.hasUpdate -> null
                    info.latest.isBlank() -> R.string.update_failed
                    else -> R.string.update_latest
                }
                if (msg != null) Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderVersion(info: UpdateChecker.Info) {
        if (info.hasUpdate && info.latest.isNotBlank()) {
            versionText.text = getString(R.string.version_update, info.current, info.latest)
            // 用 brand_end 而非 brand_start：白天白底上紫端对比度更高（#8B5CF6 vs #5B8CFF）
            versionText.setTextColor(ContextCompat.getColor(this, R.color.brand_end))
        } else {
            versionText.text = getString(R.string.version, info.current)
            versionText.setTextColor(ContextCompat.getColor(this, R.color.text_tertiary))
        }
    }

    private fun openExternal(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onFailure { Log.w(TAG, "open $url failed: $it") }
    }

    // ---------------------------------------------------------------- 外观

    private val isNight: Boolean
        get() = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun renderAppearance() {
        appearanceText.text = getString(Appearance.labelRes(Appearance.mode(this)))
    }

    /** 三档切换：setDefaultNightMode 后 AppCompat 自动重建 Activity，无需重启 App；选择持久化在 Appearance。 */
    private fun showAppearanceDialog() {
        val modes = listOf(Appearance.MODE_SYSTEM, Appearance.MODE_DAY, Appearance.MODE_NIGHT)
        val labels = modes.map { getString(Appearance.labelRes(it)) }.toTypedArray()
        val checked = modes.indexOf(Appearance.mode(this)).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.appearance_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                Appearance.setMode(this, modes[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---------------------------------------------------------------- 动效

    private fun startPulse() {
        if (pulse?.isStarted == true) return
        pulse = ObjectAnimator.ofPropertyValuesHolder(
            connectButton,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.05f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.05f),
        ).apply {
            duration = 900
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }
        glowAnim = if (isNight) {
            // 深色下才用发光；白天靠按钮自身 elevation 的柔和阴影
            ObjectAnimator.ofFloat(connectGlow, View.ALPHA, 0.18f, 0.5f).apply {
                duration = 1100
                repeatCount = ObjectAnimator.INFINITE
                repeatMode = ObjectAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
                start()
            }
        } else {
            connectGlow.alpha = 0f
            null
        }
    }

    private fun stopPulse() {
        pulse?.cancel()
        pulse = null
        glowAnim?.cancel()
        glowAnim = null
        connectButton.scaleX = 1f
        connectButton.scaleY = 1f
        connectGlow.alpha = if (isNight) 0.22f else 0f
    }

    // ---------------------------------------------------------------- 计时 / 流量 / 延迟

    private fun startTicker() {
        lifecycleScope.launch {
            while (isActive) {
                val core = OurplayRuntime.coreFlow.value
                if (core.ready && core.since > 0L) {
                    val secs = (System.currentTimeMillis() - core.since) / 1000
                    durationText.text = String.format(
                        Locale.US, "%02d:%02d:%02d", secs / 3600, (secs % 3600) / 60, secs % 60,
                    )
                    val t = readTraffic()
                    trafficText.text = if (t != null) {
                        "↑ ${fmtBytes(t.first)}   ↓ ${fmtBytes(t.second)}"
                    } else {
                        "↑ 0 B   ↓ 0 B"
                    }
                } else {
                    durationText.text = "00:00:00"
                    trafficText.text = "↑ 0 B   ↓ 0 B"
                }
                delay(1000)
            }
        }
    }

    /** hev JNI 统计：[tx_packets, rx_packets, tx_bytes, rx_bytes]（hev 2.20 实现）。 */
    private fun readTraffic(): Pair<Long, Long>? = try {
        val stats = TProxyService.TProxyGetStats()
        if (stats != null && stats.size >= 4) Pair(stats[2], stats[3]) else null
    } catch (_: Throwable) {
        null
    }

    private fun fmtBytes(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", b / 1024.0)
        b < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", b / 1048576.0)
        else -> String.format(Locale.US, "%.2f GB", b / 1073741824.0)
    }

    private fun restartLatencyPolling() {
        latencyJob?.cancel()
        latencyJob = lifecycleScope.launch {
            var fails = 0
            while (isActive) {
                val ms = withContext(Dispatchers.IO) { measureLatency() }
                if (ms != null) {
                    fails = 0
                    latencyMs = ms
                    renderCards()
                } else {
                    fails++
                    // 连续 2 次失败才清为「—」：单次抖动不闪，也不留下旧值装活
                    if (fails >= 2 && latencyMs != null) {
                        latencyMs = null
                        renderCards()
                    }
                }
                delay(8000)
            }
        }
    }

    /** 经本机 SOCKS5 CONNECT 一次 gstatic:443，测端到端建连 RTT（仅端口模式走用户名密码认证）。 */
    private fun measureLatency(): Int? {
        val port = if (mode == ConnMode.MODE_PORT) ConnMode.port(this) else 1080
        val auth = if (mode == ConnMode.MODE_PORT) ConnMode.auth(this) else ""
        val started = System.nanoTime()
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), 3000)
                s.soTimeout = 8000
                val out = s.getOutputStream()
                val inp = s.getInputStream()
                val methods = if (auth.isEmpty()) {
                    byteArrayOf(0x05, 0x01, 0x00)
                } else {
                    byteArrayOf(0x05, 0x02, 0x00, 0x02)
                }
                out.write(methods)
                out.flush()
                val hello = ByteArray(2)
                readFully(inp, hello, 2) ?: return null
                if (hello[0].toInt() != 5) return null
                if (auth.isEmpty()) {
                    if (hello[1].toInt() != 0) return null
                } else {
                    if (hello[1].toInt() != 2) return null
                    val parts = auth.split(':', limit = 2)
                    val user = parts[0]
                    val pass = parts.getOrElse(1) { "" }
                    val ab = ByteArray(3 + user.length + pass.length)
                    ab[0] = 1
                    ab[1] = user.length.toByte()
                    user.toByteArray(Charsets.UTF_8).copyInto(ab, 2)
                    ab[2 + user.length] = pass.length.toByte()
                    pass.toByteArray(Charsets.UTF_8).copyInto(ab, 3 + user.length)
                    out.write(ab)
                    out.flush()
                    val asr = ByteArray(2)
                    readFully(inp, asr, 2) ?: return null
                    if (asr[0].toInt() != 1 || asr[1].toInt() != 0) return null
                }
                val host = "www.gstatic.com"
                val req = byteArrayOf(
                    0x05, 0x01, 0x00, 0x03, host.length.toByte(),
                ) + host.toByteArray(Charsets.US_ASCII) + byteArrayOf(0x01, 0xBB.toByte())
                out.write(req)
                out.flush()
                val resp = ByteArray(4)
                readFully(inp, resp, 4) ?: return null
                if (resp[1].toInt() != 0) return null
                ((System.nanoTime() - started) / 1_000_000).toInt()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readFully(inp: InputStream, buf: ByteArray, len: Int): Unit? {
        var got = 0
        while (got < len) {
            val r = inp.read(buf, got, len - got)
            if (r < 0) return null
            got += r
        }
        return Unit
    }

    // ---------------------------------------------------------------- 连接控制

    private fun onStartClicked() {
        if (mode == ConnMode.MODE_PORT) {
            wantVpn = true
            render()
            startPortMode()
            return
        }
        val intent: Intent? = VpnService.prepare(this)
        wantVpn = true
        render()
        if (intent != null) {
            startActivityForResult(intent, REQ_VPN)
        } else {
            startVpn()
        }
    }

    /** 仅端口模式：不起 VpnService TUN，只要常驻前台服务 + Go 内核监听端口。 */
    private fun startPortMode() {
        OurplayVpnService.startPort(this, selectedRegion.code, selectedNode)
        maybeRequestBattery()
    }

    private fun startVpn() {
        OurplayVpnService.start(this, selectedRegion.code, selectedNode)
        maybeRequestBattery()
    }

    private fun maybeRequestBattery() {
        // 授权弹窗之后才引导电池白名单，避免两层对话框叠加
        if (!isIgnoringBatteryOptimizations()) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }.onFailure { Log.w(TAG, "battery exemption request failed: $it") }
        }
    }

    private fun onStopClicked() {
        wantVpn = false
        OurplayVpnService.stop(this)
        OurplayRuntime.stop()
        latencyMs = null
        render()
        Log.i(TAG, "user stopped")
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                wantVpn = true
                startVpn()
            } else {
                wantVpn = false
                render()
                Toast.makeText(this, R.string.status_auth_denied, Toast.LENGTH_SHORT).show()
            }
        }
        if (requestCode == REQ_NODES && resultCode == RESULT_OK) {
            onNodePicked(data)
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    /** 节点列表返回：地区/节点有变化则更新选择；已连接时重建隧道让新节点生效。 */
    private fun onNodePicked(data: Intent?) {
        val region = Regions.byCode(data?.getStringExtra(NodesActivity.EXTRA_REGION))
        val addr = prefs().getString(OurplayVpnService.PREF_NODE, "").orEmpty()
        val regionChanged = region.code != selectedRegion.code
        if (!regionChanged && addr == selectedNode) return
        if (regionChanged) {
            selectedRegion = region
            prefs().edit().putString(OurplayVpnService.PREF_REGION, region.code).apply()
        }
        selectedNode = addr
        latencyMs = null
        render()
        if (wantVpn) restartTunnel()
    }

    private fun isIgnoringBatteryOptimizations(): Boolean = runCatching {
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    }.getOrDefault(true)

    /** Android 13+ 未授权时前台服务通知不会展示（实测 importance=NONE），首次进入申请。 */
    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    companion object {
        private const val TAG = "ourplay-main"
        /** 刚 ready 后的「首次建链」窗口，期间未探测成功仍按连接中处理，不显示重连中。 */
        private const val CONNECT_SETTLE_MS = 8000L
        private const val REQ_VPN = 1001
        private const val REQ_NODES = 1002
        private const val REQ_NOTIF = 1003
    }
}