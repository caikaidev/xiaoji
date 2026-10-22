# 语音指令（大模型解析）

识别出的一句话 → 大模型解析成固定格式的指令 → App 按白名单执行。先直连 Gemini 跑通流程，提示词写在客户端；
以后换成服务端 WebSocket 时，只需新增一个 `CommandInterpreter` 实现，指令格式和执行不变。

## 指令格式

大模型每次只输出一个 JSON（用 Gemini 的 `responseSchema` 约束）：

| action | 字段 | 例子 |
| --- | --- | --- |
| `call` | `target` 联系人名字 或 `number` 号码 | `{"action":"call","target":"张三","say":"正在呼叫张三"}` |
| `open_web` | `target` 网页名（白名单） | `{"action":"open_web","target":"百度","say":"正在打开百度"}` |
| `launch_app` | `target` 应用名（白名单） | `{"action":"launch_app","target":"高德地图","say":"正在打开高德地图"}` |
| `reply` | — | `{"action":"reply","say":"暂不支持，我可以帮你打电话、打开应用和网页"}` |

`say` 是显示在浮层上的一句话。格式错误、动作未知、名字不在白名单里一律降级为 `reply`，不会执行。

## 白名单

`assistant/CommandCatalog.kt` 的 `DEFAULT`：App 写名字、别名和包名（可写多个，装了哪个开哪个），网页写名字、别名和网址。
提示词（`CommandPrompt`）由白名单自动生成，改清单不用改提示词。**目前是示例清单，等正式清单替换。**

## 执行（`CommandRouter`）

| 指令 | 执行 | 降级 |
| --- | --- | --- |
| 打电话 | 本机通讯录按名字查号码（通讯录不上传），浮层显示"正在呼叫xx，关闭浮层可取消"，2 秒后直接拨出 | 没有电话权限：打开拨号盘；没有通讯录权限或查不到：提示 |
| 打开网页 | 内嵌 WebView（`web/WebActivity`）：进度条、返回键后退、加载失败页可重试；`tel:` 等外部链接交给系统 | — |
| 拉起 App | 按包名取启动页打开 | 没安装时提示 |
| 回复 | 浮层显示 | — |

动作执行前用户关掉浮层就取消；执行后浮层自动收起，不挡住打开的页面。从后台打开页面依赖"后台弹出页面 / 悬浮窗"权限（启动时的权限引导已覆盖）。

## 配置

`local.properties`（不提交）或 CI 的 Secrets / Variables：

| 配置 key | 环境变量 | 默认 |
| --- | --- | --- |
| `xiaoji.gemini.apiKey` | `XIAOJI_GEMINI_APIKEY` | （空，空时浮层提示"未配置大模型密钥"） |
| `xiaoji.gemini.model` | `XIAOJI_GEMINI_MODEL` | `gemini-3.8-flash`（下线返回 404 时自动换成接口列表里最新的 Flash） |
| `xiaoji.gemini.baseUrl` | `XIAOJI_GEMINI_BASEURL` | `https://generativelanguage.googleapis.com` |

国内网络访问不了 Google，测试机需要能科学上网，或把 `baseUrl` 换成路径格式相同的中转地址。

## 调试

首页进入“诊断与调试”后，“指令调试”可以不说话、直接输入文字发给大模型，结果和执行跟语音一样；"测试内嵌网页"直接打开白名单里第一个网页。
日志搜 `Gemini`（耗时、原始输出）、`Execute`（执行的指令）。

语音分阶段事件与导出入口见 [diagnostics.md](diagnostics.md)。
