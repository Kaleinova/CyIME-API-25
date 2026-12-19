import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

// libcytranslate.so (offline translation engine: slimt + tools/offline_translate/cytranslate.cc), built by
// tools/offline_translate/build-android.sh and bundled prebuilt like libCyAzooKey.so. Only arm64-v8a and x86_64:
// on other CPUs the library is absent and the translate plugin reports offline translation as unsupported.
// The models themselves are not bundled; they are downloaded from the market (translate-zh-en, translate-en-zh).
//
// A local copy is used first when its SHA-256 matches: <dir>/<abi>/libcytranslate.so or
// <dir>/libcytranslate-<hash8>-<abi>.so, with <dir> from -Pcyime.translateLibDir, CYIME_TRANSLATE_LIB_DIR or
// .codex-artifacts/offline-translate/libs. Otherwise it is downloaded from Release `models` / ModelScope.
// Empty map = no library yet: the APK builds without it (offline translation unsupported everywhere).
//
// 2026-11-29：以前从这里下载的 libcytranslate-fbc91728-arm64-v8a.so / 78f1b569…-x86_64.so 在 Release `models`
// 和魔搭上都已 404（两边都没有任何 libcytranslate 产物），所以现在只能由本机提供：
//   .codex-artifacts/offline-translate/libs/arm64-v8a/libcytranslate.so（已 gitignore，clean 后仍在），
//   内容取自官方 CyIME 1.15.108 APK 的 lib/arm64-v8a/libcytranslate.so（打包时已 strip，下面是它的 SHA-256）。
// x86_64 没有任何已发布的副本，暂时留空：x86_64 包照常出，只是那里离线翻译报告为不支持
// （与 armeabi-v7a/x86 一样）。要恢复 64 位桌面支持，用 tools/offline_translate/build-android.sh
// 重新构建后把哈希和产物补回来。
val offlineTranslateLibraryHashes = mapOf<String, String>(
    "arm64-v8a" to "a95f931495a5e87e5af29b04b7fbee09ce7fce2231c5c1e86c2363b3a99eb252",
)
val offlineTranslateLibraryRoot = layout.buildDirectory.dir("generated/translate-jniLibs")
fun offlineTranslateSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
fun offlineTranslateDownload(url: String, target: File, what: String) {
    check(!gradle.startParameter.isOffline) { "Missing $what; run the build once online." }
    logger.lifecycle("Downloading $what: $url")
    val connection = URI(url).toURL().openConnection() as HttpURLConnection
    connection.connectTimeout = 30_000
    connection.readTimeout = 600_000
    try {
        check(connection.responseCode == 200) { "$what HTTP ${connection.responseCode}: $url" }
        connection.inputStream.use { input -> target.outputStream().use { input.copyTo(it) } }
    } finally {
        connection.disconnect()
    }
}
val prepareOfflineTranslateLibraries by tasks.registering {
    group = "build setup"
    description = "Fetch and verify the prebuilt offline translation libraries"
    inputs.property("checksums", offlineTranslateLibraryHashes)
    val targetRoot = offlineTranslateLibraryRoot.get().asFile
    val libraries = offlineTranslateLibraryHashes.mapValues { (abi, _) -> File(targetRoot, "$abi/libcytranslate.so") }
    val localDirs = listOfNotNull(providers.gradleProperty("cyime.translateLibDir").orNull,
        providers.environmentVariable("CYIME_TRANSLATE_LIB_DIR").orNull).map { File(it) } +
        // 仓库里自带的一份（见 app/third_party/cytranslate/README.md）：上游 Release 的 models
        // 已经没有这个产物，干净 clone 和 CI 都只能靠它。
        layout.projectDirectory.dir("third_party/cytranslate").asFile +
        rootProject.file(".codex-artifacts/offline-translate/libs")
    outputs.dir(targetRoot)
    outputs.upToDateWhen {
        offlineTranslateLibraryHashes.all { (abi, hash) -> libraries.getValue(abi).let { it.isFile && offlineTranslateSha256(it) == hash } }
    }
    doLast {
        // A library no longer listed (ABI dropped, map emptied) must not stay in the APK.
        targetRoot.listFiles()?.filter { it.isDirectory && it.name !in offlineTranslateLibraryHashes }?.forEach { it.deleteRecursively() }
        offlineTranslateLibraryHashes.forEach { (abi, hash) ->
            val target = libraries.getValue(abi)
            if (target.isFile && offlineTranslateSha256(target) == hash) return@forEach
            target.parentFile.mkdirs()
            val name = "libcytranslate-${hash.take(8)}-$abi.so"
            val local = localDirs.flatMap { listOf(File(it, "$abi/libcytranslate.so"), File(it, name)) }
                .firstOrNull { it.isFile && offlineTranslateSha256(it) == hash }
            if (local != null) {
                logger.lifecycle("Using local offline translation library $abi: $local")
                local.copyTo(target, overwrite = true)
                return@forEach
            }
            val pending = File(target.parentFile, "$name.download")
            try {
                val urls = listOf("https://github.com/Cyletix/CyIME/releases/download/models/$name",
                    "https://www.modelscope.cn/models/Cyletix/cyime-model/resolve/master/models/translate/$name")
                val fetched = urls.any { url ->
                    runCatching { offlineTranslateDownload(url, pending, "offline translation library $abi") }.isSuccess &&
                        offlineTranslateSha256(pending) == hash
                }
                if (!fetched) {
                    // Building from source without the prebuilt library: the APK is still usable, only offline
                    // translation reports itself unsupported on this ABI (GitHub #377). Release builds still need it.
                    // Only the throwaway package of the emulator check (scripts/p0_gate.py --emulator-substitute) goes without.
                    val release = gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) } &&
                        providers.gradleProperty("cyime.emulatorCheck").orNull != "true"
                    check(!release) { "offline translation library $abi unavailable or SHA-256 mismatch: $name" }
                    logger.warn("offline translation library $abi unavailable ($name); building without offline translation for $abi")
                    return@forEach
                }
                java.nio.file.Files.move(pending.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally {
                pending.delete()
            }
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(prepareOfflineTranslateLibraries) }
