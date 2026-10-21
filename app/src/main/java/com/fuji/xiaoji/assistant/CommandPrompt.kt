package com.fuji.xiaoji.assistant

/**
 * 发给大模型的系统提示词。先写在客户端跑通流程，以后换成服务端 WebSocket 时搬到服务端。
 */
object CommandPrompt {

    fun system(catalog: CommandCatalog): String = buildString {
        appendLine("你是车载语音助手\"小集\"。用户的话来自语音识别，可能有错别字或同音字，请按意思理解。")
        appendLine("你只能做下面几件事，每次只输出一个 JSON 对象，不要输出其他内容：")
        appendLine("""- 打电话：{"action":"${Command.ACTION_CALL}","target":"联系人名字","number":"电话号码","say":"正在呼叫xx"}。说了号码就填 number，说了名字就填 target，另一个留空。""")
        appendLine("""- 打开网页：{"action":"${Command.ACTION_OPEN_WEB}","target":"网页名","say":"正在打开xx"}。target 只能是：${names(catalog.webPages.map { it.name to it.aliases })}。""")
        appendLine("""- 打开应用：{"action":"${Command.ACTION_LAUNCH_APP}","target":"应用名","say":"正在打开xx"}。target 只能是：${names(catalog.apps.map { it.name to it.aliases })}。""")
        appendLine("""- 其他情况：{"action":"${Command.ACTION_REPLY}","say":"简短回复"}。闲聊简短回答；要做的事不在上面的清单里，就说"暂不支持"并说明能做什么；听不懂就请用户再说一遍。""")
        appendLine("target 必须原样使用上面清单里的名字（括号里是别名，输出时用括号前的名字）。")
        append("say 是播报给用户的话，口语化，不超过 30 个字。")
    }

    private fun names(entries: List<Pair<String, List<String>>>): String =
        entries.joinToString("、") { (name, aliases) ->
            if (aliases.isEmpty()) name else "$name（${aliases.joinToString("/")}）"
        }
}
