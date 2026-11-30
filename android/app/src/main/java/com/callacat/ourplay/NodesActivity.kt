package com.callacat.ourplay

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 节点列表页：顶部「自动选择（默认）」+ 该地区节点（ISP / ip:port / 实测延迟）。
 * 数据来自 `<libourplay.so> -list-nodes -json -region <code>`，与 CLI 同一套真实探活结果。
 * 选中即持久化到 SharedPreferences("ourplay").node；返回 RESULT_OK，首页据此决定是否重建隧道。
 */
class NodesActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_REGION = "region"
    }

    private lateinit var title: TextView
    private lateinit var hint: TextView
    private lateinit var progress: ProgressBar
    private lateinit var list: LinearLayout

    private var region: Region = Regions.ALL.first()
    private var selectedAddr: String = ""
    /** 上次固定节点失效回退留下的地址：列表里标红一次后清掉。 */
    private var failedAddr: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_nodes)
        region = Regions.byCode(intent.getStringExtra(EXTRA_REGION))
        selectedAddr = prefs().getString(OurplayVpnService.PREF_NODE, "").orEmpty()
        failedAddr = prefs().getString(OurplayVpnService.PREF_NODE_FAILED, "").orEmpty()

        title = findViewById(R.id.nodesTitle)
        hint = findViewById(R.id.nodesHint)
        progress = findViewById(R.id.nodesProgress)
        list = findViewById(R.id.nodesList)
        title.text = getString(R.string.nodes_title, region.name)
        findViewById<View>(R.id.nodesBack).setOnClickListener { finish() }
        load()
    }

    private fun prefs() = getSharedPreferences("ourplay", MODE_PRIVATE)

    private fun load() {
        hint.text = getString(R.string.nodes_probing)
        progress.visibility = View.VISIBLE
        list.removeAllViews()
        // 自动项先出，探测结果回来再补节点行（避免整页空白等待）
        addAutoRow()
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { OurplayRuntime.listNodes(this@NodesActivity, region.code) }
            }
            progress.visibility = View.GONE
            res.onSuccess { nodes ->
                hint.text = if (nodes.isEmpty()) {
                    getString(R.string.nodes_empty)
                } else {
                    getString(R.string.nodes_hint, nodes.count { it.alive }, nodes.size)
                }
                renderNodes(nodes)
            }.onFailure { e ->
                hint.text = getString(R.string.nodes_load_failed, e.message ?: e.javaClass.simpleName)
            }
            failedAddr = ""
            prefs().edit().remove(OurplayVpnService.PREF_NODE_FAILED).apply()
        }
    }

    private fun addAutoRow() {
        addRow(
            isp = getString(R.string.nodes_auto),
            addr = getString(R.string.nodes_auto_desc),
            latency = null,
            selected = selectedAddr.isEmpty(),
            unavailable = false,
            badge = null,
        ) { pick("") }
    }

    private fun renderNodes(nodes: List<NodeInfo>) {
        // 可用节点按延迟升序在前，不可用置底
        val ordered = nodes.sortedWith(
            compareByDescending<NodeInfo> { it.alive }.thenBy { if (it.alive) it.latencyMs else Long.MAX_VALUE },
        )
        for (n in ordered) {
            val isFailed = n.addr == failedAddr
            addRow(
                isp = n.isp.ifBlank { getString(R.string.nodes_unknown_isp) },
                addr = n.addr,
                latency = n.latencyMs,
                selected = !isFailed && n.addr == selectedAddr,
                unavailable = !n.alive && !isFailed,
                badge = if (isFailed) getString(R.string.nodes_fallback_badge) else null,
            ) {
                if (n.alive && !isFailed) pick(n.addr)
            }
        }
    }

    private fun addRow(
        isp: String,
        addr: String,
        latency: Long?,
        selected: Boolean,
        unavailable: Boolean,
        badge: String?,
        onClick: () -> Unit,
    ) {
        val v = LayoutInflater.from(this).inflate(R.layout.item_node, list, false)
        val ispText = v.findViewById<TextView>(R.id.nodeIsp)
        val addrText = v.findViewById<TextView>(R.id.nodeAddr)
        val latText = v.findViewById<TextView>(R.id.nodeLatency)
        ispText.text = isp
        addrText.text = addr
        when {
            badge != null -> {
                // 固定节点运行中失效、已回退自动：标红并止点
                latText.text = badge
                latText.setTextColor(color(R.color.state_error))
                v.alpha = 0.7f
                v.isClickable = false
                v.isFocusable = false
            }
            unavailable -> {
                latText.text = getString(R.string.nodes_unavailable)
                latText.setTextColor(color(R.color.text_tertiary))
                v.alpha = 0.5f
                v.isClickable = false
                v.isFocusable = false
            }
            latency != null -> {
                latText.text = getString(R.string.latency_ms, latency)
                latText.setTextColor(
                    color(
                        when {
                            latency < 80 -> R.color.state_connected
                            latency < 150 -> R.color.state_connecting
                            else -> R.color.state_error
                        },
                    ),
                )
                v.setOnClickListener { onClick() }
            }
            else -> {
                latText.text = ""
                v.setOnClickListener { onClick() }
            }
        }
        v.setBackgroundResource(if (selected) R.drawable.bg_card_selected else R.drawable.bg_card)
        list.addView(v)
        (v.layoutParams as? LinearLayout.LayoutParams)?.let { it.bottomMargin = dp(8) }
    }

    private fun pick(addr: String) {
        prefs().edit().putString(OurplayVpnService.PREF_NODE, addr).apply()
        setResult(RESULT_OK, Intent().putExtra(EXTRA_REGION, region.code))
        finish()
    }

    private fun color(id: Int) = ContextCompat.getColor(this, id)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
