# App 升级接口接入计划

**目标：** 首页每次恢复前台时，通过 `/app-api/app/version` 检测 App 更新，APK 下载中不重复弹窗或下载。

**方案：** 复用 foundation 的版本决策、弹窗和系统下载安装；app 提供 POST JSON 的版本信息获取器。相较把业务协议放入 foundation 或重写整条升级链路，注入获取器能保持模块依赖方向并保留原有静态 JSON 能力。

**技术：** Kotlin、OkHttp、JSONObject、协程、Android DownloadManager、JUnit、MockWebServer。

1. 为业务客户端补测试：POST 路径、type=app、设备号、毫秒时间戳、version/versionCode；成功信封、空 data、异常响应和拆分的 deviceList。
2. 在 app 实现接口客户端，并由 XiaojiApp 注入 UpdateConfig；默认使用 HTTP_URL + 新接口路径，更新地址覆盖仍可用。
3. 首页 onResume 检查，移除基类仅首次启动的检查；保留开机自动恢复不弹升级确认的约定。
4. foundation 增加获取器扩展点；在检查前和显示前拦截正在下载、重复检查和已有弹窗，后台结果丢弃并释放检查，下次前台重新检测。
5. 下载 ID 持久化并查询系统任务状态，覆盖排队、下载、暂停、失败/完成及进程恢复；启动下载前再次防重。
6. 执行定向测试、`./gradlew test` 和 `./gradlew assembleDebug`，更新使用说明。

人工验收：首次进入首页、从设置返回、后台返回都检测；已有弹窗不叠加；下载时反复切前台不重复提示；暂停/等待网络仍视为下载中；失败后下次前台可重试；普通/强制升级和白名单保持原行为。

审查补充：开机恢复标志只消费一次，后续恢复前台正常检查；后台响应不占用全局待展示任务；下载监听先注册再查询以补偿进程恢复时已完成的任务，终态查询保留 ID 到完成处理后再清除。
