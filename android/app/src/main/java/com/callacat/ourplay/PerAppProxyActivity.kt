package com.callacat.ourplay

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 分应用代理选择页（移植自 ccspeed）。
 * ListView + CheckBox 全部用系统控件，零新依赖。
 */
class PerAppProxyActivity : AppCompatActivity() {
    private data class AppEntry(val pkg: String, val label: String)

    companion object {
        /** 进程内缓存：慢盘设备首次 loadLaunchableApps 可达数秒（逐个应用打开 ApkAssets），二次进入直接命中。 */
        @Volatile
        private var cachedEntries: List<AppEntry>? = null
    }

    private lateinit var list: ListView
    private lateinit var hint: TextView
    private lateinit var search: EditText
    private var allEntries: List<AppEntry> = emptyList()
    /** 当前过滤后展示的条目；点击按下标回查必须用它，不能再用全量。 */
    private var shown: List<AppEntry> = emptyList()
    /** 初次载入时抑制回调，避免把 UI 初始化当成用户改动去重启 VPN */
    private var loading = true
    /** 连续勾选合并成一次重启，避免每点一下都断流 */
    private val handler = Handler(Looper.getMainLooper())
    private val restartTask = Runnable { restartVpnIfRunning() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 48, 36, 24)
        }
        val switch = SwitchCompat(this).apply {
            text = "仅选中应用走 VPN"
            isChecked = PerAppConfig.mode(this@PerAppProxyActivity) == PerAppConfig.MODE_WHITELIST
            setOnCheckedChangeListener { _, checked ->
                if (loading) return@setOnCheckedChangeListener
                PerAppConfig.setMode(
                    this@PerAppProxyActivity,
                    if (checked) PerAppConfig.MODE_WHITELIST else PerAppConfig.MODE_FULL,
                )
                updateHint()
                scheduleRestart()
            }
        }
        hint = TextView(this).apply {
            textSize = 14f
            setPadding(0, 8, 0, 16)
        }
        search = EditText(this).apply {
            hint = "搜索应用（名称或包名）"
            setSingleLine()
            setPadding(0, 12, 0, 12)
        }
        list = ListView(this).apply {
            choiceMode = ListView.CHOICE_MODE_MULTIPLE
        }
        root.addView(switch)
        root.addView(hint)
        root.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                applyFilter(s?.toString().orEmpty())
            }
        })
        list.setOnItemClickListener { _, _, position, _ ->
            val entry = shown.getOrNull(position) ?: return@setOnItemClickListener
            val current = PerAppConfig.selected(this).toMutableSet()
            if (list.isItemChecked(position)) current.add(entry.pkg)
            else current.remove(entry.pkg)
            PerAppConfig.setSelected(this, current)
            updateHint()
            scheduleRestart()
        }
        // queryIntentActivities + 逐应用 loadLabel（加载 ApkAssets）在慢盘多应用设备上可超 5s，
        // 主线程同步做会 ANR（CMP-491），必须放后台；加载完成前 hint 显示加载态。
        val cached = cachedEntries
        if (cached != null) {
            allEntries = cached
            applyFilter("")
            updateHint()
        } else {
            hint.text = "正在加载应用列表…"
            lifecycleScope.launch {
                val entries = withContext(Dispatchers.IO) {
                    cachedEntries ?: loadLaunchableApps().also { cachedEntries = it }
                }
                allEntries = entries
                applyFilter(search.text.toString())
                updateHint()
            }
        }
        loading = false
    }

    /**
     * 按名称/包名过滤重建列表。重建会清空 ListView 勾选态，
     * 必须从 PerAppConfig 读回选中集合重新打勾，否则过滤后勾选全丢。
     */
    private fun applyFilter(queryRaw: String) {
        val query = queryRaw.trim().lowercase()
        shown = if (query.isEmpty()) {
            allEntries
        } else {
            allEntries.filter {
                it.label.lowercase().contains(query) || it.pkg.lowercase().contains(query)
            }
        }
        val selected = PerAppConfig.selected(this)
        list.clearChoices()
        // 同名单应用（如"抖音"国内版/国际版）靠包名分辨：名称一行 + 包名小字一行
        val secondary = getColor(R.color.text_secondary)
        list.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_multiple_choice,
            shown.map { e ->
                val start = e.label.length + 1
                SpannableString("${e.label}\n${e.pkg}").apply {
                    setSpan(RelativeSizeSpan(0.78f), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(secondary), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            },
        )
        shown.forEachIndexed { i, e -> list.setItemChecked(i, e.pkg in selected) }
    }

    override fun onDestroy() {
        // 只取消待触发的「合并重启」；已排队的 VPN 重建要放行，否则关页后 VPN 停在停止态
        handler.removeCallbacks(restartTask)
        super.onDestroy()
    }

    /** 只列可启动应用：ACTION_MAIN + CATEGORY_LAUNCHER，按包名去重、按名称排序。 */
    private fun loadLaunchableApps(): List<AppEntry> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { packageManager.queryIntentActivities(intent, 0) }
            .getOrDefault(emptyList())
        val seen = HashSet<String>()
        return resolved.mapNotNull { ri ->
            val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == packageName || !seen.add(pkg)) return@mapNotNull null
            val label = runCatching { ri.loadLabel(packageManager).toString() }.getOrDefault(pkg)
            AppEntry(pkg, label)
        }.sortedBy { it.label.lowercase() }
    }

    private fun updateHint() {
        hint.text = PerAppConfig.summary(this)
    }

    private fun scheduleRestart() {
        handler.removeCallbacks(restartTask)
        handler.postDelayed(restartTask, 400)
    }

    /** 改选择时 VPN 正在跑 → 先 teardown 再重建，让新路由立即生效。 */
    private fun restartVpnIfRunning() {
        if (!OurplayVpnService.isRunning) return
        val prefs = getSharedPreferences("ourplay", MODE_PRIVATE)
        val region = prefs.getString(OurplayVpnService.PREF_REGION, null) ?: "hk"
        val node = prefs.getString(OurplayVpnService.PREF_NODE, "").orEmpty()
        OurplayVpnService.stop(this)
        OurplayRuntime.stop()
        // stopService → onDestroy 是异步的，留出 tun 释放的时间再重建
        handler.postDelayed({ OurplayVpnService.start(this, region, node) }, 600)
        Toast.makeText(this, "已重启 VPN 生效", Toast.LENGTH_SHORT).show()
    }
}