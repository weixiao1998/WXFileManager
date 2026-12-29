# WXFileManager - AI Agent 参考

Android 文件管理器，支持本地文件浏览与 SMB 局域网共享。

## 项目信息

- **包名**: `dev.weixiao.wxfilemanager`
- **minSdk**: 24 (Android 7.0)
- **targetSdk**: 36 (Android 16)
- **compileSdk**: 37.2 (Android 17)
- **语言**: Kotlin (JVM 17)
- **构建**: Gradle + Kotlin DSL (`./gradlew`)

## 技术栈

| 模块 | 依赖 |
|------|------|
| UI | Android View + Material Design + ViewBinding |
| 导航 | Navigation Component |
| 图片加载 | Glide |
| 视频播放 | libVLC |
| 视频缩略图 | FFmpegMediaMetadataRetriever |
| SMB 协议 | smbj + dcerpc |
| 文本处理 | juniversalchardet + Prism4j |
| 加密存储 | AndroidX Security Crypto |
| 异步 | Kotlin Coroutines + Lifecycle |

## AI Agent 工作原则

**不要假设。不要隐藏困惑。呈现权衡。**

- 明确说明假设 — 不确定时询问
- 呈现多种解释 — 存在歧义时列出选项
- 适时提出异议 — 有更简单的方法时说出来
- 困惑时停下来 — 指出不清楚的地方

**简洁优先。** 用最少的代码解决问题。不要过度推测。

## 代码规范

- **类名**: PascalCase
- **方法/变量**: camelCase
- **常量**: UPPER_SNAKE_CASE
- **资源文件**: 小写下划线分隔

## 文件组织

```
app/src/main/java/dev/weixiao/wxfilemanager/
├── adapter/          # RecyclerView 适配器
├── model/            # 数据模型
├── ui/               # Activity / Fragment
│   ├── local/        # 本地文件模块
│   ├── smb/          # SMB 网络共享模块
│   ├── settings/     # 设置（缓存管理）
│   └── viewer/       # 文件查看器（图片/视频/文本）与搜索
├── utils/            # 工具类
└── viewmodel/        # ViewModel
```

## 模块索引

- **本地文件**: `ui/local/LocalFragment.kt`、`viewmodel/LocalViewModel.kt`
- **SMB 网络共享**: `ui/smb/SmbFragment.kt`、`viewmodel/SmbViewModel.kt`、`utils/SmbManager.kt`；连接管理详见 [docs/SMB_CONNECTION.md](docs/SMB_CONNECTION.md)
- **设置与缓存**: `ui/settings/SettingsActivity.kt`、`utils/CacheManager.kt`、`utils/AppPreferences.kt`、`utils/StoragePermission.kt`
- **文件查看器**: `ui/viewer/`（图片 `ImageViewerActivity`、视频 `VlcVideoPlayerActivity`、文本 `TextViewerActivity`）
- **搜索**: `ui/viewer/SearchActivity.kt`
- **版本与发布**: `version.txt`、`release-please-config.json`、`.github/workflows/release.yml`、`docs/RELEASING.md`

## 版本与发布约束

- 应用版本以 `version.txt` 为唯一来源（SemVer）；`versionCode` 在 `app/build.gradle.kts` 中自动推导，不要手动写版本号
- `release-please` 根据 Conventional Commits 生成 Release PR、`CHANGELOG.md` 和 `vX.Y.Z` tag；提交信息必须使用英文 Conventional Commits（`feat` / `fix` / `perf` / `refactor` / `docs` / `build` / `ci` / `chore` 等），破坏性变更使用 `!` 或 `BREAKING CHANGE:` footer
- 不要手动编辑 Release PR 中的 `version.txt`、`.release-please-manifest.json` 和 `CHANGELOG.md` 发布条目（首次引导配置除外）
- 发布密钥只能通过 GitHub Secrets（`RELEASE_KEYSTORE_*` / `RELEASE_KEY_*`）提供；本地使用 `keystore.properties`（已忽略）。禁止提交密钥库、密码及 Base64 编码
- 完整发布流程和故障恢复见 [docs/RELEASING.md](docs/RELEASING.md)

## 参考资源索引

### 项目文档

- [README.md](README.md): 功能特性、构建与使用说明
- [docs/SMB_CONNECTION.md](docs/SMB_CONNECTION.md): SMB 连接管理、重连、目录缓存与并发边界
- [docs/RELEASING.md](docs/RELEASING.md): 版本规则、提交规范、Release 签名配置、发布与恢复
- [CHANGELOG.md](CHANGELOG.md): 由 release-please 自动维护的版本变更记录

### 外部文档

- [SMBJ](https://github.com/hierynomus/smbj): SMB 协议库
- [libVLC](https://wiki.videolan.org/LibVLC/): 视频播放
- [Glide](https://github.com/bumptech/glide): 图片加载与磁盘缓存
- [Kotlin Coroutines](https://kotlinlang.org/docs/coroutines-overview.html): 协程与异步处理
- [Material Components for Android](https://github.com/material-components/material-components-android): Material 3 组件与底部弹窗
- [AndroidX Navigation](https://developer.android.com/guide/navigation): 页面导航

## 构建命令

```bash
./gradlew assembleDebug      # Debug 构建
./gradlew assembleRelease    # Release 构建
./gradlew test               # 单元测试
./gradlew lint               # Lint 检查
```
