# Repository Guidelines

- `app/`：小集 App（`com.fuji.xiaoji`），业务代码放这里。
- `foundation/`：通用基础能力库（`com.fuji.foundation`），**不能依赖 app 或任何业务代码**；
  资源名统一加 `foundation_` 前缀，避免与宿主冲突。
- 新的可复用能力优先放进 `foundation`，按能力分包（`service/`、`permission/`、`update/`、`log/`）。
- 纯逻辑（如 `UpdateDecider`）与 Android 依赖分离，便于写 JVM 单测（`foundation/src/test`）。
- 构建：`./gradlew assembleDebug`；测试：`./gradlew test`。
- 代码注释与界面文案使用中文。

## 提交与 CI

- 明确本轮还要继续修改时，在中间提交的提交信息中加 `[skip ci]`，避免重复打包。
- 本轮最后一次提交省略 `[skip ci]`，让 CI 正常运行。
- 用户说“打个包”时，为当前分支的最新提交构建 APK。如果该提交已有对应构建在运行，直接跟进这次构建，避免重复触发。
