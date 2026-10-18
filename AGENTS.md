# Repository Guidelines

- `app/`：小集 App（`com.fuji.xiaoji`），业务代码放这里。
- `foundation/`：通用基础能力库（`com.fuji.foundation`），**不能依赖 app 或任何业务代码**；
  资源名统一加 `foundation_` 前缀，避免与宿主冲突。
- 新的可复用能力优先放进 `foundation`，按能力分包（`service/`、`permission/`、`update/`、`log/`）。
- 纯逻辑（如 `UpdateDecider`）与 Android 依赖分离，便于写 JVM 单测（`foundation/src/test`）。
- 构建：`./gradlew assembleDebug`；测试：`./gradlew test`。
- 代码注释与界面文案使用中文。
