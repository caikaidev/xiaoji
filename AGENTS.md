# Repository Guidelines

- `app/`：小集 App（`com.fuji.xiaoji`），业务代码放这里。
- `foundation/`：通用基础能力库（`com.fuji.foundation`），**不能依赖 app 或任何业务代码**；
  资源名统一加 `foundation_` 前缀，避免与宿主冲突。
- 新的可复用能力优先放进 `foundation`，按能力分包（`service/`、`permission/`、`update/`、`log/`）。
- 纯逻辑（如 `UpdateDecider`）与 Android 依赖分离，便于写 JVM 单测（`foundation/src/test`）。
- 本地调试：`./gradlew assembleDebug`；测试：`./gradlew test`。
- 代码注释与界面文案使用中文。

## 提交与 CI

- 所有仓库改动（包括版本号、工作流和文档）都在分支上提交，通过 PR 合入 `main`。同一任务已有开放的 PR 时继续更新该 PR，提交后留待用户审核。
- Android 仅在 PR 合入 `main` 后自动构建正式签名的 Prod 包。开发分支和 PR 可以正常提交，其他 CI 检查按各自的触发条件运行。
- 用户说“打个包”时，使用 `android-prod.yml` 为当前分支的最新提交构建 Prod APK。如果该提交已有对应构建在运行，直接跟进这次构建，避免重复触发。
