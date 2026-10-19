package com.fuji.xiaoji.voice

/**
 * 语音指令目录：生成讯飞命令词语法（FSA），并把识别结果匹配回指令。纯逻辑，便于 JVM 单测。
 *
 * 离线命令词只能识别语法里列出的句子，所以这里把每条指令的全部说法展开成完整句子，
 * 用讯飞示例里的单槽位写法（`<esr>:句子1|句子2;`），避免多槽位拼接的格式风险。
 * 指令清单见 docs/voice-commands.md。
 */
object VoiceCommands {

    /** 预设可拉起的应用（名称），后续由服务端下发或配置替换。 */
    val DEFAULT_APPS = listOf("微信", "高德地图", "百度地图", "抖音", "QQ音乐")

    private val FIXED: Map<String, List<String>> = linkedMapOf(
        "redial" to listOf("回拨电话", "回拨刚才的电话"),
        "dialer" to listOf("打开拨号盘"),
        "nav_home" to listOf("导航回家", "我要回家"),
        "nav_work" to listOf("导航去公司", "我要去公司"),
        "open_map" to listOf("打开地图"),
        "home" to listOf("回到小集", "返回首页"),
        "video_open" to listOf("打开视频", "查看监控"),
        "video_close" to listOf("关闭视频", "关闭监控"),
        "time" to listOf("现在几点", "几点了"),
        "date" to listOf("今天几号", "今天星期几"),
        "volume_up" to listOf("声音大一点"),
        "volume_down" to listOf("声音小一点"),
        "cancel" to listOf("取消", "算了", "没事了"),
    )

    private val OPEN_APP_PREFIXES = listOf("打开", "启动")
    private val CALL_TEMPLATES = listOf("打电话给%s", "给%s打电话", "呼叫%s")

    /** 根据当前可变部分展开出所有可识别的句子，顺序稳定、去重。 */
    fun phrases(apps: List<String> = DEFAULT_APPS, contacts: List<String> = emptyList()): List<String> {
        val result = LinkedHashSet<String>()
        FIXED.values.forEach { result.addAll(it) }
        apps.map(::sanitize).filter { it.isNotEmpty() }.forEach { app ->
            OPEN_APP_PREFIXES.forEach { result.add(it + app) }
        }
        contacts.map(::sanitize).filter { it.isNotEmpty() }.forEach { name ->
            CALL_TEMPLATES.forEach { result.add(it.format(name)) }
        }
        return result.toList()
    }

    /** 生成讯飞 FSA 语法文本（调用方负责按 GBK 写入文件），换行与讯飞示例一致使用 CRLF。 */
    fun buildFsa(phrases: List<String>): String {
        require(phrases.isNotEmpty()) { "phrases must not be empty" }
        return "#FSA 1.0;\r\n0\t1\t<esr>\r\n;\r\n<esr>:" + phrases.joinToString("|") + ";\r\n"
    }

    /** 把识别出的文字匹配为指令；匹配不上返回 null。 */
    /**
     * 唤醒词文件（UTF-8）：`唤醒词;nCM:门限;`。讯飞要求文件中不能出现阿拉伯数字（门限值除外），
     * 门限同时也通过会话参数设置，以参数为准。
     */
    fun buildKeywordFile(keyword: String, threshold: Int): String {
        val word = sanitize(keyword)
        require(word.isNotEmpty()) { "唤醒词为空" }
        require(threshold > 0) { "唤醒门限必须大于 0" }
        return "$word;nCM:$threshold;\n"
    }

    fun match(
        text: String,
        apps: List<String> = DEFAULT_APPS,
        contacts: List<String> = emptyList(),
    ): VoiceCommand? {
        val t = normalize(text)
        if (t.isEmpty()) return null
        FIXED.forEach { (id, list) ->
            if (list.any { normalize(it) == t }) return VoiceCommand.Fixed(id, t)
        }
        apps.forEach { app ->
            if (OPEN_APP_PREFIXES.any { normalize(it + app) == t }) return VoiceCommand.OpenApp(app, t)
        }
        contacts.forEach { name ->
            if (CALL_TEMPLATES.any { normalize(it.format(name)) == t }) return VoiceCommand.Call(name, t)
        }
        return null
    }

    /** 去掉标点和空白，便于和识别结果比较。 */
    internal fun normalize(text: String): String =
        text.filterNot { it.isWhitespace() || it in PUNCTUATION }

    /** 语法里的句子不能含语法保留字符和阿拉伯数字（讯飞要求），这里直接剔除。 */
    private fun sanitize(text: String): String =
        normalize(text).filterNot { it == '|' || it == ';' || it == '<' || it == '>' || it.isDigit() }

    private const val PUNCTUATION = "，。！？、,.!?;；:：\"'“”‘’"
}

sealed class VoiceCommand {
    /** 识别到的原句（已去标点）。 */
    abstract val text: String

    data class Fixed(val id: String, override val text: String) : VoiceCommand()
    data class OpenApp(val app: String, override val text: String) : VoiceCommand()
    data class Call(val contact: String, override val text: String) : VoiceCommand()
}
