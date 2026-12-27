# Changelog

## 1.0.0 (2026-12-27)


### ✨ 新功能

* add basic file management actions ([45160f9](https://github.com/weixiao1998/WXFileManager/commit/45160f995bf4dd14b6fb918db54db15af570a82c))
* add btn group ([c6b84bd](https://github.com/weixiao1998/WXFileManager/commit/c6b84bdd85db1f8e2323ba8adfd9e253a970cecb))
* add image gestures and unify folder icons ([dffa907](https://github.com/weixiao1998/WXFileManager/commit/dffa907e91b9f13307cf87bdfb2024e064468ffa))
* add settings page with cache management ([0b72922](https://github.com/weixiao1998/WXFileManager/commit/0b7292267c5d21a1866c8a7a1624bb6d87d8a7e8))
* add text file viewer with syntax highlight ([f22a2e6](https://github.com/weixiao1998/WXFileManager/commit/f22a2e650527643f8c3c780dfab33f5f686bc3f2))
* add vlc player ([4a17e86](https://github.com/weixiao1998/WXFileManager/commit/4a17e8668caa027ac202044f216bddc1bf3bdad9))
* add volume/brightness gesture controls ([08ee1b7](https://github.com/weixiao1998/WXFileManager/commit/08ee1b7a0218f3bfc5c6c47480c3188bddeaabe6))
* **download:** check cache space before downloading SMB files ([3ea4494](https://github.com/weixiao1998/WXFileManager/commit/3ea4494fcd32bac4ffa3727c2a3910e223992556))
* expand settings with theme, storage, and cache controls ([b48281c](https://github.com/weixiao1998/WXFileManager/commit/b48281c54738e5074df1277e01bc2022ddac49d3))
* **image-viewer:** add page progress and fix layout shift on toggle ([ec8e9a9](https://github.com/weixiao1998/WXFileManager/commit/ec8e9a9d30913a00ae35252cbac2cfe71f8d7b5e))
* implement subtitle selection for video player ([62c5d51](https://github.com/weixiao1998/WXFileManager/commit/62c5d51a3f977d0f2ba193a5bdd932ff272b6e36))
* manage saved SMB servers and polish settings UI ([5888638](https://github.com/weixiao1998/WXFileManager/commit/5888638a2e961f331c1eda0956b3a1cd59f7aca8))
* open unsupported files with external apps ([031b49e](https://github.com/weixiao1998/WXFileManager/commit/031b49e992c057defa314fd58f103acf83e707ac))
* **player:** add full audio track selection ([17fa321](https://github.com/weixiao1998/WXFileManager/commit/17fa321cdb5323240159bbb91c9dae1b397ea4b5))
* **player:** add landscape playlist panel ([72251f2](https://github.com/weixiao1998/WXFileManager/commit/72251f2689d3979163adcfccb7fbf61cd2ca0843))
* **player:** add scale and info menu ([06caad3](https://github.com/weixiao1998/WXFileManager/commit/06caad387a8386e5f81391ad44cac314432a103c))
* **player:** add screenshot and repeat mode ([0b828b8](https://github.com/weixiao1998/WXFileManager/commit/0b828b8d1d4678a48367822b7fa694ea503edb8d))
* **player:** add seek preview hint ([54090aa](https://github.com/weixiao1998/WXFileManager/commit/54090aa8ad6e667313287a5469187eb6480aa9c3))
* **player:** handle audio focus changes ([c303348](https://github.com/weixiao1998/WXFileManager/commit/c303348206e14158022117b46b0e358fba7f2153))
* **player:** redesign landscape video player controls ([bf7e9a3](https://github.com/weixiao1998/WXFileManager/commit/bf7e9a3e31ec68f68bedd0d6643994226eb8f094))
* redesign app icon ([08aafeb](https://github.com/weixiao1998/WXFileManager/commit/08aafebe3b2e4e84204f691807670bd02e08567c))
* refresh search screen UI ([e154261](https://github.com/weixiao1998/WXFileManager/commit/e154261c5ed5943b14557f0cc6ad129842ad9ce0))
* refresh UI with Material 3 ([7fc1f71](https://github.com/weixiao1998/WXFileManager/commit/7fc1f71d5f850943ca93503f209de7795f2a43d0))
* remember scroll position ([89b5912](https://github.com/weixiao1998/WXFileManager/commit/89b5912ddb853dc6ab2d0711e887cc7bcbb69c12))
* **smb:** encrypt SMB credentials with EncryptedSharedPreferences ([8f31173](https://github.com/weixiao1998/WXFileManager/commit/8f311734c1e91bdbb26e0c738e0400dfe05da3d5))
* support VLC-based thumbnails for AVI/Hi10P over SMB ([f1729e9](https://github.com/weixiao1998/WXFileManager/commit/f1729e90f144b6fde46c8ea77a48140427d2e8a6))
* target Android 16 with edge-to-edge support ([280ea43](https://github.com/weixiao1998/WXFileManager/commit/280ea43330052bdd3851959520b7fc4e38a871ad))
* use FFmpeg for Hi10P video thumbnail fallback ([fbf2c8d](https://github.com/weixiao1998/WXFileManager/commit/fbf2c8d678507a164a1c1e417014588e3161868e))
* **video:** add swipe seek, optimize speed hint and app icon ([4749471](https://github.com/weixiao1998/WXFileManager/commit/4749471a8a34e4f00d2ec1b67ed166a8a3624818))


### 🐛 问题修复

* align track dialog options with dialog headings ([a5ff701](https://github.com/weixiao1998/WXFileManager/commit/a5ff701342cd4aa7b7a906c0062f0530bad789cf))
* bound text preview and search costs ([8522857](https://github.com/weixiao1998/WXFileManager/commit/852285781a55099aa0913845e91111385cfacf88))
* fix vlc player ([2440572](https://github.com/weixiao1998/WXFileManager/commit/244057248fa9c31f1f81e9f30ae8c9b0d77fa1f1))
* **format:** pass Locale to String.format calls ([45f84cd](https://github.com/weixiao1998/WXFileManager/commit/45f84cdf0881eea73e00a81b9aaff089068766ca))
* harden search, permissions, and SMB flows ([9cb54d2](https://github.com/weixiao1998/WXFileManager/commit/9cb54d27fbbe6a5c3f92d772e70ac0482add1892))
* harden SMB connection lifecycle and cache ([73ac26d](https://github.com/weixiao1998/WXFileManager/commit/73ac26d26e681247e311c103b23a2b9407c58298))
* harden SMB security and Glide setup ([54a379d](https://github.com/weixiao1998/WXFileManager/commit/54a379d3d5977b9a3e3f1b1041f29c73bf1d86c7))
* improve 3x speed hint and fix tap after fast-forward ([2db4f30](https://github.com/weixiao1998/WXFileManager/commit/2db4f3093fd63bc9d0b6a7dfa8f6b03c93af5d98))
* improve SMB video thumbnail for AVI/WMV ([17bed10](https://github.com/weixiao1998/WXFileManager/commit/17bed102b8c4d3e895793b1d70417b85cf7833c7))
* improve subtitle and audio selection ([a1a361a](https://github.com/weixiao1998/WXFileManager/commit/a1a361ad8c6a2347eed6e8e8aec1be44e8c8cd76))
* isolate FFmpeg crash in separate process ([122f593](https://github.com/weixiao1998/WXFileManager/commit/122f593060c70a3f2f0d94aca5c587b9950f06aa))
* optimize cache calculation and fix temp file leak ([3629783](https://github.com/weixiao1998/WXFileManager/commit/3629783bd2e5f928cf3906b57e2777a449c9f70e))
* override vulnerable SMB transitive dependencies ([b8444f5](https://github.com/weixiao1998/WXFileManager/commit/b8444f52c2eb41e388f6b156b3d6bc337bdb093c))
* place portrait video below status bar ([6db6570](https://github.com/weixiao1998/WXFileManager/commit/6db6570e22a9f92c88381083854f47a44150d424))
* **player:** block gestures when locked and add lock icons ([a2b7082](https://github.com/weixiao1998/WXFileManager/commit/a2b70822d7d6d745f87f3316e8005fe79376774f))
* polish text viewer menu and center search hint ([e08cdd7](https://github.com/weixiao1998/WXFileManager/commit/e08cdd7e9f877dbc1cc0b9a4943fecd98d2000b7))
* preserve tab state and SMB navigation ([ecd8fac](https://github.com/weixiao1998/WXFileManager/commit/ecd8fac12729baeca22f75f183b9ac9c525c29f0))
* prevent text viewer title from being clipped ([bf7cb49](https://github.com/weixiao1998/WXFileManager/commit/bf7cb4960337d1eebd6070a4fd9bd11511e9cf4e))
* repair episode thumbnails and duration cache ([4bbc4b3](https://github.com/weixiao1998/WXFileManager/commit/4bbc4b31dca8c3e89905adf42c8b94f4d91f4b93))
* resolve VLC player black screen on resume ([32a6d92](https://github.com/weixiao1998/WXFileManager/commit/32a6d920b0c9d58fa6d83a9521d6c82e80ea9455))
* serialize SMB connection operations ([658c866](https://github.com/weixiao1998/WXFileManager/commit/658c866db2f18bf7e7603fba5995de68de92b05d))
* storage access and SMB subtitle/audio ([eca6527](https://github.com/weixiao1998/WXFileManager/commit/eca6527cdb5be913cd41e99ca4cb8fa2845f460f))
* support .ts video seek and progress ([690d34b](https://github.com/weixiao1998/WXFileManager/commit/690d34b8fdb151938e1c6b7b0964b293f7798020))
* surface system storage restrictions and remove ineffective SAF flow ([fb63fe7](https://github.com/weixiao1998/WXFileManager/commit/fb63fe7e992bf75dc2a2ce4ee79b417d12cb41f1))


### ⚡ 性能优化

* **glide:** make SMB data fetcher async and cancelable ([a6fd6b2](https://github.com/weixiao1998/WXFileManager/commit/a6fd6b20a9331687c90ccb658dff4c0de9547508))
* reuse file type set and date formatter ([a6600db](https://github.com/weixiao1998/WXFileManager/commit/a6600dbcae8393f3c7ddad97a72932c3ea1960e1))
* **search:** debounce input and cancel in-flight search jobs ([590a521](https://github.com/weixiao1998/WXFileManager/commit/590a521868746e92fc96bc14b524b3fe9c5cbb36))
* sharpen zoomed images with bounded decoding ([226f436](https://github.com/weixiao1998/WXFileManager/commit/226f436513a34d5f83010dab8aafe316862431cc))
* **smb:** bound directory cache with LruCache and recycle SMBClient ([72662bf](https://github.com/weixiao1998/WXFileManager/commit/72662bfed88332282484c09bfc27f874111c66ed))
* **smb:** optimize directory browsing and video seeking ([e5f4749](https://github.com/weixiao1998/WXFileManager/commit/e5f4749a4606b5964d0089ed425e8dcc45dccfc6))
* **smb:** stream search results with limits and skips ([3ab29c9](https://github.com/weixiao1998/WXFileManager/commit/3ab29c95cd10a21eb3e993bb98cf975ee2db7b0a))
* **video:** throttle and cache video duration extraction ([df10aae](https://github.com/weixiao1998/WXFileManager/commit/df10aae440c33508d0e085690ab8d11d76565f2e))

<!--
  版本变更记录由 release-please 根据 Conventional Commits 自动生成。
  首次 Release PR 会写入 1.0.0 及后续版本的记录。
  发布流程见 docs/RELEASING.md。
-->
