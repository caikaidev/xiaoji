# 启动登录实施计划

目标：启动服务时先以截图账号登录，再用 token 和统一的 ANDROID_ID 建立 WebSocket。
架构：业务登录放在 app，复用 foundation 的连接管理与网络监听。token 仅保存在内存，日志不输出凭据。
技术：Kotlin 协程、OkHttp、JSONObject。

1. 默认 HTTP 地址设为 http://2544109d.r7.cpolar.top，WS 路径设为 /app-api/app/ws。
2. 服务启动或设置变更时取消旧登录并关闭旧连接；异步 POST /app-api/app/login，校验 HTTP 状态、业务 code 与 token。
3. 登录失败间隔五秒重试，停止服务时取消；成功后编码 token 和 equipCode 查询参数并交给现有连接管理器。
4. 运行 assembleDebug 与 test，验证构建和现有回归测试。

已批准使用 ANDROID_ID，无需电话权限。默认地址变更保留用户已保存的 WS 配置。
