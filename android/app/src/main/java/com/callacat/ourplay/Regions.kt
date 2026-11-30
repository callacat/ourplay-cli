package com.callacat.ourplay

/** 加速地区（与服务端 region 代码一致，见 `ourplay-cli -list-regions`）。 */
data class Region(val code: String, val flag: String, val name: String)

object Regions {
    val ALL = listOf(
        Region("hk", "🇭🇰", "香港"),
        Region("jp", "🇯🇵", "日本"),
        Region("tw", "🇹🇼", "台湾"),
        Region("us", "🇺🇸", "美国"),
        Region("kr", "🇰🇷", "韩国"),
        // 服务端 -list-regions 实测已提供 sea/eu；出口实测 sea=SG、eu=DE
        Region("sea", "🌏", "东南亚"),
        Region("eu", "🇪🇺", "欧洲"),
    )

    fun byCode(code: String?): Region = ALL.firstOrNull { it.code == code } ?: ALL.first()
}