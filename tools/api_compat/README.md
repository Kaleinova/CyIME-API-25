# API 兼容性检查（minSdk 25）

这个目录放的是「让 CyIME 能真正跑在 Android 7.1（API 25）上」的兼容性闸门：
`scan.py` 扫 release APK 的 dex，把**本项目代码**调用到的、高于 minSdk 的平台 API 全列出来，
和 `baseline.txt` 比对，新增条目就让 CI 失败。

## 为什么不用 lint

`./gradlew :app:lintRelease` 在本仓库跑不起来：`lintAnalyzeRelease` 阶段 Kotlin 插件会抛

```
findFirCompiledSymbol only works on compiled declarations, but the given declaration is not compiled
    at LLResolutionFacade.findCompiledFirSymbol(LLResolutionFacade.kt:279)
    ... LintDriver.checkBuildScripts ...
```

（AGP 9 的 lint 用 K2 分析 `build.gradle.kts` 时的已知毛病，跑十几分钟后整条任务失败，
连 NewApi 的结果都拿不到。）直接扫 dex 一分钟出结果，还能按基线做 diff，更适合当 CI 闸门。

## 为什么需要它

minSdk 从 28 降到 25 之后，任何 API 26/27/28… 的平台成员调用在 Android 7.1 上都是
`NoSuchMethodError` / `NoSuchFieldError`。这类异常是 `Error` 而不是 `Exception`，
`catch (e: Exception)`、`runCatching` 之外的兜底都拦不住，表现就是「一开键盘就闪退」。
已经踩过的坑：`WindowInsets.getDisplayCutout()`（28）、`InputDevice.isEnabled()`（27）、
`Application.getProcessName()`（28）、`ClipDescription.getTimestamp()`（26）、
`InputMethodService.requestShowSelf()`（28）、`PackageInfo.longVersionCode`（28）。

## 本地跑

```bash
# 1. 先出 release 包（R8 会生成 mapping.txt，扫描要用它反查混淆后的类名）
./gradlew :app:assembleRelease \
  -I scripts/phone-release-abi.gradle -PcyimeReleaseAbi=arm64-v8a

# 2. 扫
DEXDUMP=$(ls "$ANDROID_HOME"/build-tools/*/dexdump | tail -1)
python3 tools/api_compat/scan.py \
  --apk app/build/outputs/apk/release/CyIME-*-arm64-v8a.apk \
  --mapping app/build/outputs/mapping/release/mapping.txt \
  --api-xml "$ANDROID_HOME/platforms/android-36/data/api-versions.xml" \
  --dexdump "$DEXDUMP" \
  --baseline tools/api_compat/baseline.txt \
  --report /tmp/api-compat-report.txt
```

退出码 1 = 有基线里没有的新条目，stdout 会列出「API 级别 + 成员 + 调用方类」。
`--report` 里的清单每行是 `APIxx<TAB>类<TAB>成员<TAB>次数<TAB>调用方`。

Windows PowerShell 里中文输出会变成乱码（控制台是 GBK），先 `chcp 65001` 或
`$env:PYTHONIOENCODING='utf-8'`；报告文件本身一直是 UTF-8。

## 新增条目怎么处理

1. **优先改代码**：调用处加 `AndroidPlatform.xxx` 守卫（见
   `app/src/main/java/com/kingzcheung/xime/platform/AndroidPlatform.kt` 里
   `notificationChannels` / `displayCutout` / `clipTimestamps` 这些现成的例子），
   或者换成低版本就有的 API。
2. 确实只能越级调用（比如本来就是 `AndroidPlatform` 判过版本、或包在
   `runCatching` 里当兜底）时，确认后更新基线：

   ```bash
   python3 tools/api_compat/scan.py ... --write-baseline
   ```

   基线文件会带上注释，改动会进 code review。

## CI

`.github/workflows/api25-compat.yml`：JDK 21 → 装 NDK 29 / CMake 3.22.1 / build-tools 35 →
单元测试（含 `PlatformApiGuardTest`、`AndroidPlatformTest`）→ 只打 arm64-v8a →
扫 dex 过闸门 → 上传 APK 与报告。

**失败时怎么读**：job 日志的 REST 接口要 admin 权限（公开仓库也返回 403），所以
`scan.py --annotations`（CI 里设了 `GITHUB_ACTIONS=true` 会自动开）会把每条新增条目写成
GitHub Actions annotation，公开可读：

```
https://api.github.com/repos/<owner>/<repo>/check-runs/<check_run_id>/annotations
```

annotation 里带着「API 级别 + 类.成员 + 调用方类」，够直接定位，不用下载 artifact；
artifact `api-compat-report` 只是留全量清单（115 条 + 数量）。

## 两个必须自带的本地文件（CI 上同样需要）

上游有两条下载链已经断了，fork 里构建必须自带这些内容，否则 `assembleRelease` 会失败：

### 1. 离线翻译引擎 `libcytranslate.so`

`app/build-logic/tasks-offline-translate.gradle.kts` 会先找本地副本，找不到才从
Release `models` / 魔搭下载 —— 但两边现在都是 404。所以要在仓库里放一份：

```
app/third_party/cytranslate/arm64-v8a/libcytranslate.so
```

内容取自官方发布的 `CyIME-1.15.108-arm64-v8a.apk` 里 `lib/arm64-v8a/libcytranslate.so`
（打包时已 strip）。任务期望的 SHA-256 写在同一份 gradle 脚本里（`arm64-v8a` →
`a95f9314…`），对上才会用。工作流里已经用 `-Pcyime.translateLibDir=app/third_party/cytranslate`
指过去。

想保持仓库干净的话，也可以把它作为 Release asset 上传，文件名必须是
`libcytranslate-<hash 前 8 位>-arm64-v8a.so`，放进 tag 为 `models` 的 Release。

### 2. 笔画词库

`prepareStrokeDictionary` 从 `raw.githubusercontent.com` 下载
`1e8fff9b9494ddec23b0cbc526bcfd8171a6fd48.stroke.dict.yaml`。CI 一般能下，
工作流已经把它缓存到 `.gradle/stroke-data`；如果哪天网络又断，可以预先提交到仓库
并用 `-Pcyime.strokeDictDir` 指过去。

## 已知需要人工确认的历史条目

`baseline.txt` 里这些都是已经逐条核对过的（调用处有守卫或包在 `runCatching` 里），
不是漏网的：

| 条目 | 调用处 | 守卫 |
| --- | --- | --- |
| `ClipDescription.getTimestamp()` (26) | `clipboard/ClipboardManager.kt` | `AndroidPlatform.clipTimestamps` → `clipTimestamp()` 返回 0 |
| `InputDevice.isEnabled()` (27) | `service/PhysicalKeyboardConnection.kt` | `AndroidPlatform.inputDeviceEnabled` |
| `Application.getProcessName()` (28) | `util/ProcessNames.kt` | `AndroidPlatform.applicationProcessName`，否则读 `/proc/self/cmdline` |
| `requestShowSelf()` (28) | `service/XimeInputMethodService.kt` | `AndroidPlatform.requestShowSelf` |
| `PackageInfo.longVersionCode` / `signingInfo` (28) | `update/AppUpdater.kt` | `AndroidPlatform.packageSigningInfo`，旧系统退回 `versionCode` |
| `Vibrator/VibrationEffect` (26/29/30) | `service/FeedbackManager.kt` | `AndroidPlatform.vibrationEffects` / `hapticQuery` |
| `NotificationChannel` (26) | `rime/PreparationService.kt` | `AndroidPlatform.notificationChannels` |
| `AudioFocusRequest` (26) | `speech/VoiceAudioFocus.kt` | `AndroidPlatform.audioFocusRequest` |
| `Transliterator` (29) | `clipboard/ClipboardSearch.kt` | `runCatching`（catch Throwable） |
