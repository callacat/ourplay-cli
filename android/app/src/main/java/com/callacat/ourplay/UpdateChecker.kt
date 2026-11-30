package com.callacat.ourplay

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 检查更新（移植 ccspeed/update.go 的语义）：
 * 版本源地址由构建期注入（BuildConfig.UPDATE_FEED_URL，见 app/build.gradle），支持两种 JSON：
 *  - GitHub Release API：`{tag_name, html_url, assets[]}`（与 update.go 同款，公开仓匿名可读）；
 *    本仓滚动预览用 `releases/tags/ci-latest`，tag 本身不含版本号，版本从资产名
 *    `ourplay-<version>-debug.apk` 里取最高者
 *  - 自定义清单：`{"version":"0.1.0-round11","url":"https://…"}`
 * 注：Android 手机网络直连 github.com 的 release 下载经常超时，所以默认走 api.github.com。
 *
 * - 3s 超时；任何失败静默返回「无更新」，不打扰用户
 * - 只缓存成功结果 6h（失败不缓存，网络恢复后下次点击能真正重拉）
 * - 版本号去前导 v 后按数字段比较；调试构建是 0.1.0-roundN，
 *   所以用「数字串提取」而不是 update.go 的 x.y.z 分段，让 round 号参与比较
 */
object UpdateChecker {
    private const val TAG = "ourplay-update"
    private const val PREFS = "update"
    private const val KEY_AT = "fetched_at"
    private const val KEY_LATEST = "latest"
    private const val KEY_URL = "url"
    private const val CACHE_TTL_MS = 6 * 60 * 60 * 1000L
    private const val TIMEOUT_MS = 3000
    private const val HTTP_OK = 200

    data class Info(
        val current: String,
        val latest: String,
        val hasUpdate: Boolean,
        val url: String,
    )

    fun check(ctx: Context, force: Boolean = false): Info {
        val current = BuildConfig.VERSION_NAME.trimStart('v', 'V')
        val feed = BuildConfig.UPDATE_FEED_URL
        if (feed.isBlank()) return Info(current, "", false, "")
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = prefs.getLong(KEY_AT, 0L)
        if (!force && at > 0L && System.currentTimeMillis() - at < CACHE_TTL_MS) {
            return build(
                current,
                prefs.getString(KEY_LATEST, "").orEmpty(),
                prefs.getString(KEY_URL, "").orEmpty(),
            )
        }
        val fetched = fetch(feed) ?: return Info(current, "", false, "")
        prefs.edit()
            .putLong(KEY_AT, System.currentTimeMillis())
            .putString(KEY_LATEST, fetched.first)
            .putString(KEY_URL, fetched.second)
            .apply()
        return build(current, fetched.first, fetched.second)
    }

    private fun build(current: String, latest: String, url: String) = Info(
        current = current,
        latest = latest,
        hasUpdate = latest.isNotBlank() && cmpVersion(latest, current) > 0,
        url = url,
    )

    /** a>b → 1，相等 → 0，a<b → -1；缺段按 0。 */
    fun cmpVersion(a: String, b: String): Int {
        val pa = versionParts(a)
        val pb = versionParts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }

    /** 提取全部数字串："v0.1.0-round10" -> [0,1,0,10]，"1.2.3" -> [1,2,3]。 */
    fun versionParts(v: String): List<Int> =
        Regex("""\d+""").findAll(v.trim().trimStart('v', 'V'))
            .mapNotNull { it.value.toIntOrNull() }
            .toList()

    /**
     * ci-latest 这类滚动预览的 tag 不含版本号（tag_name=ci-latest），版本在资产名里：
     * `ourplay-<version>-debug.apk`。取其中最高版本，找不到返回空串。
     */
    fun pickVersionFromNames(names: List<String>): String {
        val re = Regex("""^ourplay-(.+)-debug\.apk$""")
        var best = ""
        for (name in names) {
            val v = re.find(name.trim())?.groupValues?.get(1)?.trim().orEmpty()
            if (v.isNotEmpty() && (best.isEmpty() || cmpVersion(v, best) > 0)) best = v
        }
        return best
    }

    private fun fetch(feed: String): Pair<String, String>? {
        var conn: HttpURLConnection? = null
        return try {
            val c = URL(feed).openConnection() as HttpURLConnection
            conn = c
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.setRequestProperty("User-Agent", "ourplay-update-check")
            c.setRequestProperty("Accept", "application/json")
            if (c.responseCode != HTTP_OK) return null
            val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            // 兼容两种版本源 JSON：
            // 1) GitHub Release API（tag_name/html_url，同 ccspeed update.go）——正式 tag 直接用 tag 号；
            //    ci-latest 这类 tag 不含版本号时，从 assets[].name 里取最高版本。
            // 2) 自定义清单 {"version","url"}。
            val tag = json.optString("tag_name").trim()
            val latest: String
            val url: String
            if (tag.isNotEmpty()) {
                val tagVersion = tag.trimStart('v', 'V')
                latest = if (tagVersion.any { it.isDigit() }) {
                    tagVersion
                } else {
                    val assets = json.optJSONArray("assets")
                    val names = (0 until (assets?.length() ?: 0)).map {
                        assets?.optJSONObject(it)?.optString("name").orEmpty()
                    }
                    pickVersionFromNames(names)
                }
                url = json.optString("html_url").trim()
            } else {
                latest = json.optString("version").trim().trimStart('v', 'V')
                url = json.optString("url").trim()
            }
            if (latest.isBlank()) null else latest to url
        } catch (t: Throwable) {
            Log.i(TAG, "update check failed: $t")
            null
        } finally {
            conn?.disconnect()
        }
    }
}