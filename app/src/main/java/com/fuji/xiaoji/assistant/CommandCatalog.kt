package com.fuji.xiaoji.assistant

/**
 * 指令白名单：能拉起的 App 和能打开的网页。大模型只能从这里选名字，提示词也由它生成。
 *
 * 目前是示例清单，正式清单确认后改这里即可（不需要改提示词）。
 */
class CommandCatalog(
    val apps: List<App>,
    val webPages: List<WebPage>,
) {
    /** [packages] 按顺序尝试，装了哪个就打开哪个（同一款 App 的不同版本包名）。 */
    data class App(val name: String, val packages: List<String>, val aliases: List<String> = emptyList())

    data class WebPage(val name: String, val url: String, val aliases: List<String> = emptyList())

    fun findApp(name: String): App? = apps.firstOrNull { matches(name, it.name, it.aliases) }

    fun findWeb(name: String): WebPage? = webPages.firstOrNull { matches(name, it.name, it.aliases) }

    private fun matches(input: String, name: String, aliases: List<String>): Boolean {
        val key = input.trim()
        if (key.isEmpty()) return false
        return key.equals(name, ignoreCase = true) || aliases.any { key.equals(it, ignoreCase = true) }
    }

    companion object {
        val DEFAULT = CommandCatalog(
            apps = listOf(
                App("高德地图", listOf("com.autonavi.minimap", "com.autonavi.amapauto"), listOf("高德", "导航")),
                App("百度地图", listOf("com.baidu.BaiduMap"), listOf("百度导航")),
                App("微信", listOf("com.tencent.mm")),
                App("QQ音乐", listOf("com.tencent.qqmusic"), listOf("音乐")),
                App("设置", listOf("com.android.settings"), listOf("系统设置")),
            ),
            webPages = listOf(
                WebPage("百度", "https://m.baidu.com", listOf("百度一下", "搜索")),
                WebPage("天气", "https://m.weather.com.cn", listOf("天气预报")),
            ),
        )
    }
}
