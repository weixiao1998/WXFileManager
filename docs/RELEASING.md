# 版本与发布

项目使用 **Semantic Versioning（SemVer）** 管理版本，由
[release-please](https://github.com/googleapis/release-please) 根据
[Conventional Commits](https://www.conventionalcommits.org/) 自动维护版本号、CHANGELOG 与 GitHub Release。
发布 APK 由 `.github/workflows/release.yml` 构建、签名并上传，密钥不进入仓库。

## 单一事实来源

| 文件 / 位置 | 作用 | 是否手动编辑 |
|-------------|------|--------------|
| [`version.txt`](../version.txt) | `versionName` 的唯一来源 | 不手动编辑，由 Release PR 更新 |
| [`.release-please-manifest.json`](../.release-please-manifest.json) | release-please 记录的最后发布版本 | 不手动编辑，由 Release PR 更新 |
| [`CHANGELOG.md`](../CHANGELOG.md) | 面向用户的版本变更记录 | 不手动编辑发布条目 |
| [`release-please-config.json`](../release-please-config.json) | 版本策略、tag 格式、CHANGELOG 分组 | 仅在调整发布策略时修改 |
| `app/build.gradle.kts` | 读取 `version.txt` 并计算 `versionCode`、配置签名 | 不手动写版本号 |

`versionName` 必须是稳定的 `MAJOR.MINOR.PATCH`（例如 `1.0.0`），当前版本为 `1.0.0`。
`versionCode` 按以下公式自动计算，不再单独维护：

```text
versionCode = major * 1_000_000 + minor * 1_000 + patch
```

示例：`1.0.0 → 1000000`、`1.0.1 → 1000001`、`1.2.3 → 1002003`、`2.0.0 → 2000000`。
目前要求 `major <= 2000`、`minor <= 999`、`patch <= 999`，保证 `versionCode` 递增且不超过 Android 上限；
旧版本的 `versionCode = 1` 可以正常升级。当前只支持稳定版 SemVer；如需 beta/RC，需要同时扩展
`version.txt` 校验与 `versionCode` 映射。

## 提交与版本规则

提交信息必须使用 Conventional Commits（英文 subject，尽量不超过 50 个字符）。
**`feat`、`fix`、`perf`、`revert`，以及任意带破坏性变更标记的提交会产生新版本**；其他提交只进入仓库，不产生发布。

| 提交示例 | 版本变化 | CHANGELOG |
|----------|----------|-----------|
| `feat(smb): ...` | MINOR（1.0.0 → 1.1.0） | ✨ 新功能 |
| `fix(viewer): ...` | PATCH（1.0.0 → 1.0.1） | 🐛 问题修复 |
| `perf(smb): ...` | PATCH | ⚡ 性能优化 |
| `revert: ...` | PATCH | ⏪ 回滚 |
| `feat!: ...` 或带 `BREAKING CHANGE:` footer | MAJOR（1.0.0 → 2.0.0） | 对应分组 + 破坏性变更说明 |
| `refactor:` / `docs:` / `test:` / `build:` / `ci:` / `chore:` / `style:` | 不升版本（带破坏性标记时仍会升 MAJOR） | 不展示（破坏性说明除外） |

推荐使用 Squash merge；此时 **PR 标题**会作为 main 上的提交信息，必须使用 Conventional Commits 格式。
如果一次发布包含破坏性变更，请在提交正文或 footer 中明确说明迁移方式。
依赖升级由 Dependabot 每周检查 Gradle 依赖与 GitHub Actions；其 `build(deps):` 提交不会触发版本发布。

## 首次启用（仓库维护者一次性操作）

### 1. 允许 Actions 创建 Release PR

在 GitHub 仓库 **Settings → Actions → General → Workflow permissions** 中：

- 选择 **Read and write permissions**；
- 勾选 **Allow GitHub Actions to create and approve pull requests**（组织策略禁止时改用下方 PAT）。

默认的 `GITHUB_TOKEN` 足以创建 Release PR、tag 和草稿 Release，但由它创建的 PR 不会触发 CI。
如果希望 Release PR 也运行 `Android CI`，或组织不允许 Actions 创建 PR，请创建仅限本仓库的
fine-grained PAT，授予 **Contents、Pull requests、Issues** 的 Read and write 权限，并在仓库
**Settings → Secrets and variables → Actions** 中保存为 `RELEASE_PLEASE_TOKEN`。
工作流会自动优先使用它，否则回退到 `GITHUB_TOKEN`。
如果 `main` 启用了必需状态检查，建议配置 PAT，否则 Release PR 不会触发 `Android CI`，可能无法满足合并条件。

### 2. 生成并备份 Release 签名密钥

已有正式签名密钥的话直接复用（**不要重新生成**，否则已安装用户无法覆盖升级）。没有时执行：

```bash
keytool -genkeypair -v -keystore release.keystore \
  -alias wxfilemanager -keyalg RSA -keysize 4096 -validity 10000
```

将 `release.keystore` 和密码保存在仓库外的安全位置（密码管理器 / 离线备份）。
**密钥和密码丢失后无法发布可覆盖安装的更新**；亦不可提交到 Git（`.gitignore` 已排除 `*.keystore`、`*.jks` 和 `keystore.properties`）。

### 3. 配置 GitHub Secrets

在仓库 **Settings → Secrets and variables → Actions → New repository secret** 添加：

| Secret | 内容 |
|--------|------|
| `RELEASE_KEYSTORE_BASE64` | `release.keystore` 的 Base64（单行） |
| `RELEASE_KEYSTORE_PASSWORD` | 密钥库密码（`storePassword`） |
| `RELEASE_KEY_ALIAS` | 密钥别名，例如 `wxfilemanager` |
| `RELEASE_KEY_PASSWORD` | 密钥密码（`keyPassword`；PKCS12 通常与密钥库密码相同） |

获取 Base64 的命令（输出只用于粘贴到 GitHub Secrets，不要写进仓库）：

```powershell
# Windows PowerShell
[Convert]::ToBase64String([IO.File]::ReadAllBytes((Resolve-Path .\release.keystore))) | Set-Clipboard
```

```bash
# Linux
base64 -w0 release.keystore

# macOS
base64 -i release.keystore
```

发布工作流会在缺少任一 Secret 时直接失败并列出缺失项，绝不会上传未签名 APK。

### 4. 首次发布 1.0.0

上述配置完成后，把本套发布配置推送到 `main`：

1. `release-please` 会创建 `chore(main): release 1.0.0` Release PR。由于 manifest 初始为 `0.0.0`，
   首次发布固定从 `1.0.0` 开始，并汇总初始提交（`bootstrap-sha` 指定的首个 `init` 提交除外）生成完整 CHANGELOG。
   `CHANGELOG.md` 目前只有占位说明，首次 Release PR 会自动写入真实条目。
2. 检查 Release PR 中的 `version.txt`、`.release-please-manifest.json` 和 `CHANGELOG.md`，合并 PR。
3. 合并触发的 Release 工作流会：
   - 创建 `v1.0.0` tag 和 **草稿** GitHub Release，发布说明取自 CHANGELOG；
   - 执行单元测试、`lintRelease` 与 `assembleRelease`；
   - 校验签名与 APK 内的 `versionName` / `versionCode`；
   - 将 `WXFileManager-1.0.0.apk` 与 `WXFileManager-1.0.0.apk.sha256` 上传到 Release；
   - 最后才把 Release 从草稿改为正式发布（并标记 Latest）。

首次 Release 成功后，`bootstrap-sha` 不再生效，可保留或后续删除。

## 日常发布流程

1. 将符合 Conventional Commits 的改动合入 `main`（推荐 Squash merge，并保持 PR 标题规范）。
2. `release-please` 自动创建或更新 Release PR（标题形如 `chore(main): release 1.1.0`），其中包含：
   - `version.txt` 的新版本；
   - `.release-please-manifest.json` 的新版本；
   - `CHANGELOG.md` 的新条目。
3. Review 并合并 Release PR。合并后无需手动打 tag、改版本或上传文件。
4. 等待 **Actions → Release** 完成。只有发布任务全部成功，GitHub Release 才会公开可见。

如果提交只包含 `docs`、`refactor`、`chore` 等不产生发布的类型（且没有破坏性变更标记），`release-please` 不会创建 Release PR。
确需发布时，可以加入一个可见类型的提交并用 release-please 的 `Release-As:` footer 指定版本（见下方“指定版本号”）。

GitHub Release 的地址为
<https://github.com/weixiao1998/WXFileManager/releases>，资产命名固定为：

- `WXFileManager-X.Y.Z.apk`（例如 tag `v1.0.0` 对应 `WXFileManager-1.0.0.apk`）
- `WXFileManager-X.Y.Z.apk.sha256`

## 手动入口与故障恢复

在 **Actions → Release → Run workflow**（选择 `main`）可填写 `publish_tag`：

| 输入 | 用途 |
|------|------|
| `publish_tag` | 重新构建并发布已有 tag 对应的 Release 对象（草稿或已发布，例如 `v1.0.0`）。适用于签名、构建或上传步骤失败后的恢复，也用于修复问题后重新上传资产；会将该 Release 标记为 Latest。 |

### 指定版本号（Release-As）

release-please 在 manifest 模式下不接受工作流输入覆盖版本号，因此需要强制指定版本时，请使用它原生的
[`Release-As:` footer](https://github.com/googleapis/release-please#how-do-i-change-the-version-number)，
并确保该提交带有会出现在 CHANGELOG 中的类型（如 `feat:`）：

```text
feat: prepare release

Release-As: 1.2.0
```

把该提交合入 `main` 后，`release-please` 会据此创建/更新 `1.2.0` 的 Release PR；仍然需要合并 PR 才会发布。
仅在确需覆盖常规 SemVer 推导时使用，不要用它长期替代 `feat` / `fix` / `feat!`。

常见情况：

- **Release PR 未出现**：检查 Actions 日志。通常是没有勾选 “Allow GitHub Actions to create and approve pull requests”，
  或提交中没有会产生版本的变更。前者可配置 `RELEASE_PLEASE_TOKEN` 或开启仓库设置；后者可提交带 `Release-As:` footer 的 `feat` 提交。
- **草稿 Release 已创建但 APK 发布失败**：补齐 Secrets 或修复构建问题后，手动运行 Release 工作流并填写对应的
  `publish_tag`。工作流会重新构建、覆盖上传资产、发布并标记 Latest；不要删除 tag 或重建版本号。
  该入口需要对应的 **Release 对象**（草稿或已发布）存在；若只剩 tag（例如草稿被手动删除），
  请先在 GitHub Releases 页面基于该 tag 创建草稿 Release，再运行 `publish_tag`。
- **本地构建签名失败**：确认 `keystore.properties` 四项齐全，或四个 `RELEASE_*` 环境变量齐全；缺少签名配置时
  本地 `assembleRelease` 只会产出未签名 APK，CI 发布任务不允许这种情况。
- **发布内容有误**：不要移动/复用已有 tag。合并新的 `fix:` 提交并发布下一个补丁版本。

## 本地构建与签名

- Debug：`./gradlew assembleDebug`，输出 `app/build/outputs/apk/debug/app-debug.apk`。
- 未配置签名：`./gradlew assembleRelease` 只产出未签名 APK，用于本地检查。
- 本地签名 Release：复制 [`keystore.properties.example`](../keystore.properties.example) 为根目录下的
  `keystore.properties`（已被 Git 忽略），填写 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`；
  之后执行 `./gradlew assembleRelease`，输出 `app/build/outputs/apk/release/app-release.apk`。
  `storeFile` 推荐使用相对仓库根目录的路径；Windows 绝对路径请写成正斜杠（`D:/keys/release.keystore`），
  避免 Java properties 把反斜杠当作转义符。
- CI 签名使用环境变量：`RELEASE_KEYSTORE_FILE`、`RELEASE_KEYSTORE_PASSWORD`、`RELEASE_KEY_ALIAS`、
  `RELEASE_KEY_PASSWORD`。`keystore.properties` 存在时整体优先，两个来源不会混用；只设置部分字段会直接报错。

签名配置完整或完全未配置时不会影响 Debug 构建；但只填写部分配置时，包括 Debug 在内的 Gradle 任务都会在配置阶段
直接失败，以避免静默生成未签名包。也请不要在日志、Issue 或 PR 中粘贴密码、Base64 密钥或密钥库内容。
建议同时为 `main` 启用分支保护（至少要求 CI 通过并经人工 Review 后合并），因为签名 Secrets 只会在 Release 工作流中注入。
