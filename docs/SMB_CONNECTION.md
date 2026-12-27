# SMB 连接管理

由 `SmbManager` 单例管理，位于 `utils/SmbManager.kt`。

## 特性

- **自动重连**: 断开时自动重连，最多 3 次；重连路径由 `Mutex` 串行化
- **超时探测**: `checkAndReconnect()` 在距上次连接超过 60 秒时主动探测共享是否可读；`isConnected()` 只做轻量状态检查，不发起网络请求
- **目录缓存**: LRU 最多缓存 64 个目录，30 秒内有效；文件增删改只失效受影响父目录及目录子树
- **资源释放**: `getInputStream()` 返回的流在 `close()` 时会同时关闭 smbj `File`
- **非阻塞断开**: `disconnect()` 是挂起函数；ViewModel 清理时在应用级 IO scope 调度，并通过连接代次避免误断新连接
- **共享枚举**: 使用 SHARE_INFO_1 的类型字段直接过滤非磁盘共享，选中共享时才验证根目录可读

## 关键方法

| 方法 | 作用 |
|------|------|
| `connect(host, user, pass, share)` | 建立 SMB 连接 |
| `isConnected()` | 轻量检查当前连接状态（不做网络探测） |
| `checkAndReconnect()` | 连接断开或超过 60 秒时探测并在必要时自动重连 |
| `listFiles(path)` | 列出目录内容（带缓存） |
| `openFile(path)` | 打开文件用于读取 |
| `findSubtitles(videoPath)` | 查找同名字幕文件 |
| `disconnect()` | 挂起函数，断开连接并清理资源 |

## 后台恢复处理

`VlcVideoPlayerActivity.onResume()` / `SmbFragment.onResume()` → `checkAndReconnect()` → VLC 内置 SMB 协议直接播放

## 并发与串行化

`SmbManager` 使用同一个 `connectionMutex` 保护连接状态和共享访问：

- `connect()`、`checkAndReconnect()`、`connectShare()`、`listShares()`、`listFiles()`、`disconnect()`
- 搜索时每个未命中缓存的目录 `list`
- `findSubtitles()`、`findAudioTracks()`、`getFileMetadata()`
- `getInputStream()`、`openFile()` 中打开文件句柄的阶段
- `createDirectory()`、`rename()`、`delete()` 等写操作（`delete` 对目录使用递归删除）

`SmbViewModel` 的加载、连接、共享选择和跨页面打开目录共用同一个操作代次：
新操作会取消旧 Job 并使旧代次的结果失效，避免晚到的连接结果覆盖新页面状态。
目录缓存失效按操作范围处理：新建失效父目录，重命名失效新旧父目录（目录还会失效旧/新子树），
删除失效父目录（目录还会失效自身子树）。

共享列表不再逐个执行 `connectShare → list → close`；`connectShareLocked()` 在用户选中共享后
才执行一次根目录 `list` 验证，失败会关闭新共享并返回失败。

公共入口负责在 IO 线程上获取连接锁，内部 `*Locked` 方法在已持有锁的前提下完成同一件事，
避免 `ensureConnected()` → `connect()` → `connectShare()` 这类嵌套调用重复加锁或与重连互相打断。
重连仍采用最多 3 次、带退避的协作式 `delay`，现在它和连接、切换共享及目录列举处于同一临界区。
目录缓存本身仍由 `cacheLock` 保护，不依赖连接锁。

## 缩略图与读取并发

连接锁只覆盖连接/共享的状态迁移和**打开文件句柄**这类元数据操作，不覆盖文件字节的读取：

- `getInputStream()` / `openFile()` 在锁内打开句柄后立即释放锁
- 之后 Glide、FFmpeg、文本预览、文件下载等进行的读取不会经过该 `Mutex`，多张缩略图仍可并发拉取和解码
- 因此串行化不会把所有缩略图读取排成单队列；只有同时列举目录、切共享或重连时才会在短临界区上排队

边界：已经返回的输入流和文件句柄不会在重连时被等待；如果此时重连关闭了旧共享，正在进行的读取仍可能中断。
这一点与旧实现一致，本次串行化的范围是连接状态与其他受锁的共享操作。

ViewModel 清理时不阻塞主线程：记录当前连接代次后在 `WXApplication.applicationScope`
上调用 `disconnectIfUnchanged(epoch)`。若之间已有新的 `connect()` 发起，旧断开请求会直接跳过。

## 已保存服务器的编辑与删除

「局域网」页的已保存服务器可通过条目上的「⋮」按钮或长按菜单编辑、删除：

- **编辑**：修改主机地址、用户名和密码，校验主机必填后仅更新本地保存的配置；不会自动发起连接。
- **删除**：二次确认后只移除本地保存的配置，不会删除服务器上的任何文件。
- **重复校验**：地址和用户名均按不区分大小写比较，避免编辑后与另一条已保存记录重复；规则集中在 `SavedServers`。
- **当前连接**：若修改或删除的正是当前（或最近一次）连接的服务器，先回到服务器列表并取消进行中的连接/加载，
  再调用 `disconnectIfUnchanged(epoch)` 断开旧连接；若期间已经发起新连接，则跳过这次延迟断开。
- **密码不可持久化时**：SecurePrefs 降级为明文存储的会话中不保存密码，编辑对话框会禁用密码框并提示只能修改地址和用户名；
  下次连接仍需重新输入密码。
