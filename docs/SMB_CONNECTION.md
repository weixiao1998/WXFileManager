# SMB 连接管理

由 `SmbManager` 单例管理，位于 `utils/SmbManager.kt`。

## 特性

- **自动重连**: 断开时自动重连，最多 3 次；重连路径由 `Mutex` 串行化
- **超时探测**: `checkAndReconnect()` 在距上次连接超过 60 秒时主动探测共享是否可读；`isConnected()` 只做轻量状态检查，不发起网络请求
- **目录缓存**: LRU 最多缓存 64 个目录，30 秒内有效
- **资源释放**: `getInputStream()` 返回的流在 `close()` 时会同时关闭 smbj `File`

## 关键方法

| 方法 | 作用 |
|------|------|
| `connect(host, user, pass, share)` | 建立 SMB 连接 |
| `isConnected()` | 轻量检查当前连接状态（不做网络探测） |
| `checkAndReconnect()` | 连接断开或超过 60 秒时探测并在必要时自动重连 |
| `listFiles(path)` | 列出目录内容（带缓存） |
| `openFile(path)` | 打开文件用于读取 |
| `findSubtitles(videoPath)` | 查找同名字幕文件 |
| `disconnect()` | 断开连接并清理资源 |

## 后台恢复处理

`VlcVideoPlayerActivity.onResume()` / `SmbFragment.onResume()` → `checkAndReconnect()` → VLC 内置 SMB 协议直接播放

## 并发与串行化

`SmbManager` 使用同一个 `connectionMutex` 保护连接状态和共享访问：

- `connect()`、`checkAndReconnect()`、`connectShare()`、`listShares()`、`listFiles()`、`disconnect()`
- 搜索时每个未命中缓存的目录 `list`
- `findSubtitles()`、`findAudioTracks()`、`getFileMetadata()`
- `getInputStream()`、`openFile()` 中打开文件句柄的阶段
- `createDirectory()`、`rename()`、`delete()` 等写操作（`delete` 对目录使用递归删除）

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
