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
artifact `api-compat-report` 只是留全量清单（当前 196 条 + 数量）。
GitHub 每个步骤只保留前 10 条 `::error`，所以 `scan.py` 把全部新增条目按长度分块、最多发 9 条
error（标题带「i/n」），同时写一份到 job summary（run 页面底部）；1.16.13 那批 77 条新增就是
这么完整看到的。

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

## 1.16.13 同步新增的基线条目

1.16.13 的代码里又出现了一批 API 26–28 的调用，已按同样的规则处理并登记进基线：

| 条目 | 调用处 | 守卫 |
| --- | --- | --- |
| `java.util.Base64` (26) | 网盘中转、设备配对、讯飞翻译接口 | 换成 `util/Base64Compat.kt` |
| `NotificationChannel` / `getNotificationChannel` / `createNotificationChannel` (26) | 录音转文字、悬浮字幕 | `AndroidPlatform.notificationChannels` |
| `ImageDecoder` / `AnimatedImageDrawable` (28) | GIF 背景、OCR 相册 | `AndroidPlatform.imageDecoder`，旧系统退回静态背景 / `BitmapFactory` |
| `ApplicationInfo.category` (26) | 游戏直通 | `AndroidPlatform.applicationCategory` |
| `PackageInfo.signingInfo` / `GET_SIGNING_CERTIFICATES` (28) | 安装包自检 | `AndroidPlatform.packageSigningInfo`，旧系统退回 `GET_SIGNATURES` |
| `Handler.createAsync` (28) | 九键结果回主线程 | `AndroidPlatform.handlerCreateAsync` |
| `Process.waitFor(timeout, unit)` (26) | 反馈日志读 logcat | `AndroidPlatform.processTimeoutWait`，旧系统一直等到结束 |
| `InputMethodService.requestShowSelf` / `switchToNextInputMethod` / `shouldOfferSwitchingToNextInputMethod` (28) | 输入法服务 | `AndroidPlatform.requestShowSelf` / `runCatching` |
| `WindowInsets.getDisplayCutout` / `DisplayCutout.getSafeInsetBottom` (28) | 键盘底部 inset | `AndroidPlatform.displayCutout` |
| `java.lang.String.join` (26) | OCR 表格 | 手写拼接，不用这个 API |

另外，1.16.13 新出现的 API 29+ 调用（反馈里的进程退出原因、音频回放抓取、整屏录屏确认框、
Android 14 手写手势、`WindowMetrics`、`InlineContentView` 的布局属性等）都在既有的
`AndroidPlatform` 能力位或 `@RequiresApi` + `runCatching` 守卫下；其中 `ScrollFeedbackProvider`
三处是 AndroidX/Compose 库代码被 R8 内联到本项目类里的，库内按 SDK 版本守卫。

## 1.16.14 同步新增的基线条目

1.16.14 的 API 兼容性闸门新报了 10 条越级调用，已逐一核对并登记（基线 186 → 196 条）：

| 条目 | 调用处 | 守卫 |
| --- | --- | --- |
| `WallpaperManager.getWallpaperColors` / `WallpaperColors.get{Primary,Secondary,Tertiary}Color` (27) | 莫奈取色从壁纸提色 | 只在 `AndroidPlatform.dynamicColor`（31）为真时走到 |
| `android.graphics.Color.toArgb()` (26) | 同上、主题日志 | 调用点都在 `dynamicColor` 守卫内 |
| `InputDevice.isEnabled()` (27) | 实体键盘检测 | `AndroidPlatform.inputDeviceEnabled`（之前 README 已记录，1.16.14 起才被闸门扫到，补进基线） |
| `AutofillManager.notifyViewVisibilityChanged` (27) | Compose/AndroidX 内联 | 库内按 SDK 守卫 |
| `AudioRecord$Builder.setPrivacySensitive` (30) | 独占麦克风重开 | `AndroidPlatform.exclusiveRecording` |
| `WindowInsets$Type.captionBar()` (30) | 键盘底部 inset | `AndroidPlatform.windowInsetTypes` |
| `Window.setNavigationBarDividerColor` (28) | `ImeWindowInsets.configureImeWindowEdges` | 新增 `AndroidPlatform.navigationBarDivider` |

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
