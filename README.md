# WXFileManager

一个功能强大的 Android 文件管理器应用，支持本地文件管理和 SMB 局域网共享文件浏览。

## 📱 功能特性

- **本地文件管理** - 浏览设备文件，新建文件夹、重命名/删除文件，支持列表/网格视图与多种排序
- **SMB 网络共享** - 保存、编辑并连接多个 SMB 服务器，浏览共享目录与文件，支持图片/视频/文本预览
- **文件搜索** - 在本地或 SMB 的当前目录及子目录中按文件名搜索
- **图片查看器** - 全屏浏览、左右切换、双指/双击缩放、放大后拖动与旋转屏幕
- **视频播放器** - 基于 libVLC 播放，支持 Hi10P、RMVB 等格式，支持选集、字幕/音轨、倍速、画面比例与截图等
- **文本查看器** - 语法高亮、编码检测与切换、文内搜索、字号调整
- **设置** - 主题切换（跟随系统/浅色/深色）、存储权限入口、缓存清理与自动清理、版本与开源许可

## 🛠️ 技术栈

| 组件 | 技术 |
|------|------|
| **开发语言** | Kotlin |
| **最低 SDK** | Android 7.0 (API 24) |
| **目标 SDK** | Android 16 (API 36) |
| **UI 框架** | Android View + Material Design 3 |
| **导航** | Navigation Component |
| **图片加载** | Glide |
| **视频播放** | libVLC |
| **视频缩略图** | FFmpegMediaMetadataRetriever |
| **SMB 协议** | smbj + dcerpc |
| **文本编码检测** | juniversalchardet |
| **语法高亮** | Prism4j |
| **异步处理** | Kotlin Coroutines |
| **加密存储** | AndroidX Security Crypto |

## 📦 项目结构

```
app/src/main/java/dev/weixiao/wxfilemanager/
├── adapter/          # RecyclerView 适配器
├── model/            # 数据模型
├── ui/               # UI 层（Fragment、Activity）
│   ├── local/        # 本地文件模块
│   ├── smb/          # SMB 网络共享模块
│   ├── settings/     # 设置（缓存管理）
│   └── viewer/       # 文件查看器
├── utils/            # 工具类
└── viewmodel/        # ViewModel 层
```

## 🚀 快速开始

### 环境要求

- 支持 AGP 9.5 / Gradle 9.9 的 Android Studio 版本
- JDK 21
- Android SDK Platform 36

### 构建项目

在项目根目录执行：

```bash
# 运行单元测试
./gradlew test

# 构建 Debug 版本
./gradlew assembleDebug

# 构建 Release 版本
./gradlew assembleRelease
```

Debug APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。
Release APK 输出到 `app/build/outputs/apk/release/`；本地未配置签名时只会生成未签名 APK，正式发布由 GitHub Actions 签名并上传。

## 🏷️ 版本与发布

- 应用版本统一由根目录的 [`version.txt`](version.txt) 管理（SemVer），`versionCode` 根据版本号自动计算，不再手动维护
- 提交遵循 [Conventional Commits](https://www.conventionalcommits.org/)，由 [release-please](https://github.com/googleapis/release-please) 自动生成 Release PR、[CHANGELOG](CHANGELOG.md) 和 `vX.Y.Z` tag
- 合并 Release PR 后，GitHub Actions 自动完成测试、Lint、Release 签名构建，并创建带签名 APK 与 SHA-256 校验文件的 [GitHub Release](https://github.com/weixiao1998/WXFileManager/releases)

签名密钥配置、首次发布、日常发版与故障恢复详见 [docs/RELEASING.md](docs/RELEASING.md)。

## 📖 使用说明

### 本地文件管理

1. 首次启动按提示授予存储权限（Android 11 及以上为「所有文件访问权限」）；其他应用的数据目录受系统限制，无法浏览
2. 点击文件夹进入，点击文件打开：图片、视频、文本使用内置查看器，其他类型交给系统应用处理
3. 长按文件或文件夹可重命名或删除；右下角按钮可新建文件夹
4. 顶栏「排列」可切换列表/网格、图标大小和排序方式

### SMB 网络共享

1. 切换到「局域网」标签页，点击「+ 添加新服务器」，填写主机地址（IP）、用户名和密码
2. 连接成功后选择共享目录进行浏览；已保存的服务器下次可直接点击连接
3. 已保存的服务器可通过条目上的「⋮」按钮或长按打开菜单，编辑主机地址、用户名和密码，或删除该配置；编辑/删除当前已连接的服务器会先断开连接，不影响服务器上的文件
4. SMB 密码使用加密存储；若设备不支持加密存储，则不会保存密码，下次连接时需重新输入，编辑时也只能修改地址和用户名
5. 支持图片、视频和文本的在线预览；其他类型可下载到本地后交给系统应用打开
6. 返回应用时会自动检测 SMB 连接并尝试重连

### 文件搜索

1. 点击顶栏搜索按钮，在当前目录及其子目录中按文件名搜索（本地和 SMB 均支持）
2. 最多显示 500 条结果，结果过多时可细化关键词

### 图片查看器

- 左右滑动切换当前图片列表中的图片
- 双指缩放、双击放大或还原，放大后可单指拖动
- 点击画面显示或隐藏标题与信息栏
- 点击旋转按钮切换横竖屏

### 视频播放器

- 基于 libVLC，兼容 Hi10P、RMVB、MKV 等常见及特殊格式
- 支持同目录视频选集、内置/外挂字幕与音轨选择，可调整字幕/音轨延迟
- 支持倍速播放、画面比例、循环模式、截图、锁定控制与旋转屏幕
- 支持 SMB 视频在线播放，并在返回应用时检测/尝试恢复 SMB 连接

### 文本查看器

- 支持 10 MB 以内的文本/代码文件预览，常见语言提供语法高亮
- 自动检测编码，也可手动切换 UTF-8、GBK、GB18030、UTF-16、ISO-8859-1、Big5
- 支持文内搜索和字号调整

### 设置

1. 点击顶栏右侧的齿轮按钮进入「设置」
2. 外观：主题可选择跟随系统、浅色或深色
3. 存储：查看存储权限状态并前往系统设置；查看并清除缩略图缓存与临时文件，或使用「清除全部缓存」；清理缓存不会删除个人文件
4. 自动清理缓存默认开启：缓存超过 500 MB 时，启动时最多每 7 天自动清理一次
5. 关于：查看版本号、GitHub 仓库与开源许可

## 📝 开发计划

- [ ] 支持更多网络协议（FTP、WebDAV）
- [ ] 支持复制、移动等文件操作
- [ ] 支持文件压缩/解压
- [ ] 支持云存储服务（Google Drive、OneDrive）

## 👨‍💻 贡献

欢迎提交 Issue 和 Pull Request！
