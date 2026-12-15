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

## 并发说明

当前只有重连路径使用 `Mutex` 串行化；`connect()`、`connectShare()`、`listFiles()` 等操作仍可能与其他线程上的重连并发。后续计划将它们收敛到单一连接状态机中。
