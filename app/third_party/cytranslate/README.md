# libcytranslate（离线翻译引擎）

`arm64-v8a/libcytranslate.so` 是离线翻译用的 native 库（slimt + `tools/offline_translate/cytranslate.cc`），
由 `app/build-logic/tasks-offline-translate.gradle.kts` 拷进 `jniLibs`。翻译模型本身不在这里，
是在「扩展 → 离线翻译」里按需下载的。

## 为什么要提交进仓库

这个任务原本从 Release `models` 或魔搭下载 `libcytranslate-<hash 前 8 位>-<abi>.so`，
但 **2026-11-29 起两边都是 404**（发布产物里已经没有 libcytranslate 了），
任何干净的 clone（包括 CI）都会在 `:app:prepareOfflineTranslateLibraries` 卡住。
所以这里自带一份，任务会先找本地副本、SHA-256 对上就直接用。

## 来源

从官方发布包 `CyIME-1.15.108-arm64-v8a.apk` 的 `lib/arm64-v8a/libcytranslate.so` 取出，
打包时已 strip（1,167,144 字节），与 `tasks-offline-translate.gradle.kts` 里
`arm64-v8a` 对应的期望值一致：

```
a95f931495a5e87e5af29b04b7fbee09ce7fce2231c5c1e86c2363b3a99eb252
```

## 许可证

CyIME 整体是 GPL-3.0，这个库由同一份源码构建而来，随仓库一起以 GPL-3.0 分发。
上游重新发布这个产物后，可以删掉这里、改回让 gradle 任务下载。

## 升级方式

上游更新翻译引擎时（`cytranslate.cc` 或 slimt 变更），用新 APK 里的同名文件替换，
并把 `tasks-offline-translate.gradle.kts` 里 `arm64-v8a` 的哈希改成新文件的 SHA-256，
否则任务会因为哈希对不上而回退去下载（然后 404 失败）。
