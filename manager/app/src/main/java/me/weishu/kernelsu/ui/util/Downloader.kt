package me.weishu.kernelsu.ui.util

import android.content.Context
import android.net.Uri
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import me.weishu.kernelsu.ksuApp
import me.weishu.kernelsu.ui.util.module.LatestVersionInfo
import okhttp3.OkHttpClient
import okhttp3.Request

/** 64 位小写十六进制 SHA-256 的语法校验；不合法返回 null。 */
internal fun normalizeSha256(raw: String?): String? {
    val value = raw?.trim()?.lowercase() ?: return null
    return value.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
}

/**
 * M-4：下载完成的 APK 在安装前按发布方给出的 sha256 校验。
 * 返回 true 仅当 expected 合法且文件摘要一致；expected 为空/非法一律失败关闭。
 */
fun verifyDownloadedApkSha256(context: Context?, uri: Uri, expectedSha256: String): Boolean {
    val expected = normalizeSha256(expectedSha256) ?: return false
    val ctx = context ?: return false
    val actual = sha256Of(ctx, uri) ?: return false
    return MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())
}

/**
 * 计算一个（已经下载到本地的）文件的 sha256，小写十六进制。
 *
 * 模块仓库的索引里带 zip 的 sha256；下载完成后校验一次，中转/CDN 被替换或传输被截断都能当场发现，
 * 而不是把一个来路不明的 zip 交给安装器。读不到文件返回 null（调用方按"无法判定"处理）。
 */
fun sha256Of(context: Context, uri: Uri): String? = runCatching {
    val digest = MessageDigest.getInstance("SHA-256")
    context.contentResolver.openInputStream(uri)?.use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    } ?: return@runCatching null
    digest.digest().joinToString("") { "%02x".format(it) }
}.getOrNull()

/** 同上，但直接对一个本地文件算（主题包、下载到私有目录的产物）。 */
fun sha256Of(file: File): String? = runCatching {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
    }
    digest.digest().joinToString("") { "%02x".format(it) }
}.getOrNull()

/**
 * @author weishu
 * @date 2023/6/22.
 */
suspend fun download(
    url: String,
    fileName: String,
    onDownloaded: (Uri) -> Unit = {},
    onDownloading: () -> Unit = {},
    onProgress: (Int) -> Unit = {}
) {
    onDownloading()

    val downloadId = DownloadManager.enqueue(
        context = ksuApp,
        url = url,
        fileName = fileName,
        onCompleted = onDownloaded,
    )

    DownloadManager.downloads
        .onEach { map -> map[downloadId]?.let { onProgress(it.progress) } }
        .first { map ->
            val status = map[downloadId]?.status
            status == DownloadManager.Status.COMPLETED ||
                status == DownloadManager.Status.FAILED
        }
}

/**
 * 我们自己的更新源：官网 OpenList 上的 `version.json`，由 `publish_site.py` 在镜像 APK
 * 时一起写入（`/apk/version.json`）。
 *
 * 之前只有 GitHub 一条路。`api.github.com` 对国内用户经常直接不可达，而失败会被
 * `runCatching` 吞成"没有新版本"，于是首页永远不提示更新——2026-11-05 反馈的
 * "正式版没收到通知"就是这个形态：不是没推送，是检查根本没拿到数据。
 */

/** APK 资产名末尾的版本号；改名的旧包（`.apk.bak`）因此不会被当成可下载版本。 */
private val APK_VERSION = Regex("_(\\d+)(?:-release|-debug)?\\.apk$")

/**
 * 版本检查的进程内 TTL 缓存：首页每次刷新（进入/恢复/root 就绪/下拉）都会调用
 * [checkNewVersion]，以前每次都同步打站点 + GitHub 两路网络，网络慢时首页一直转圈。
 * 现在首页把版本检查放后台，普通刷新命中缓存，手动刷新用 `force = true` 绕过。
 */
private const val VERSION_CACHE_TTL_MS = 5 * 60 * 1000L
private const val VERSION_FAILURE_TTL_MS = 60 * 1000L
private const val VERSION_CONNECT_TIMEOUT_SECONDS = 3L
private const val VERSION_READ_TIMEOUT_SECONDS = 4L
private const val VERSION_CALL_TIMEOUT_SECONDS = 6L

private val versionCheckLock = Any()

@Volatile
private var cachedVersion: LatestVersionInfo? = null

@Volatile
private var cachedVersionAt = 0L

/**
 * 更新检查专用客户端：继承全局缓存/拦截器，但带硬超时。
 * 不能改全局 `okhttpClient` 的超时——文件下载、模块仓库等长任务共用它。
 */
private val versionCheckClient: OkHttpClient by lazy {
    ksuApp.okhttpClient.newBuilder()
        .connectTimeout(VERSION_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(VERSION_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(VERSION_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()
}

/**
 * 解析官网 `/apk/version.json`。纯函数便于单测。
 * 光有版本号不够：apkUrl 空串时会提示"有更新"、点下载却必然失败（审计 P3）；
 * 两者都在才算一条可用的更新信息。sha256 缺失/非法时留空（UI 会提示未提供摘要）。
 */
internal fun parseSiteVersionJson(body: String): LatestVersionInfo {
    val json = org.json.JSONObject(body)
    val versionCode = json.optInt("versionCode")
    val apkUrl = json.optString("apkUrl").trim()
    if (versionCode <= 0 || apkUrl.isEmpty()) return LatestVersionInfo()
    val xunlei = json.optJSONObject("xunlei")
    return LatestVersionInfo(
        versionCode = versionCode,
        downloadUrl = apkUrl,
        changelog = json.optString("changelog"),
        sha256 = normalizeSha256(json.optString("sha256")).orEmpty(),
        xunleiUrl = xunlei?.optString("url")?.trim().orEmpty(),
        xunleiCode = xunlei?.optString("code")?.trim().orEmpty(),
    )
}

/**
 * 两条路都试一次，**按版本号取大者**：谁新用谁，下载量永远取 GitHub 的累计值。
 *
 * 旧实现是"站点拿到版本号就用站点"，无论 GitHub 是否更新。于是站点 `version.json`
 * 一旦落后（发版后没跑 `publish_site.py`），用户的首页就会一直停在旧版本号上 ——
 * 明明 GitHub Release 已经发了新包，"检查更新"却说已是最新。2026-11-09 审计把这条
 * 定为 P1：更新提示不能依赖"两个源恰好同步"，只能按数值裁决。
 */
fun checkNewVersion(force: Boolean = false): LatestVersionInfo {
    if (!force) {
        val cached = cachedVersion
        if (cached != null) {
            val ttl = if (cached.versionCode > 0) VERSION_CACHE_TTL_MS else VERSION_FAILURE_TTL_MS
            val age = System.currentTimeMillis() - cachedVersionAt
            if (age in 0 until ttl) return cached
        }
    }
    return synchronized(versionCheckLock) {
        if (!force) {
            val cached = cachedVersion
            if (cached != null) {
                val ttl = if (cached.versionCode > 0) VERSION_CACHE_TTL_MS else VERSION_FAILURE_TTL_MS
                val age = System.currentTimeMillis() - cachedVersionAt
                if (age in 0 until ttl) return cached
            }
        }
        fetchLatestVersion().also {
            cachedVersion = it
            cachedVersionAt = System.currentTimeMillis()
        }
    }
}

private fun fetchLatestVersion(): LatestVersionInfo {
    if (!isNetworkAvailable(ksuApp)) return LatestVersionInfo()
    // Only this fork's releases: upstream APKs are signed with a key this kernel does not trust.
    return runCatching { checkNewVersionFromGithub() }.getOrDefault(LatestVersionInfo())
}

private fun checkNewVersionFromGithub(): LatestVersionInfo {
    // 拉取全部 release，用于累计下载量与最新版本信息。
    //
    // 列表顺序**不能**当作"最新在前"：2026-12-06 发 v31460 时它落在第 18 位，
    // 前面仍是 v31459；v31457→v31458 也踩过同一次坑。所以顺序只用来累计下载量，
    // 版本判定改成"所有非草稿 release 里取 versionCode 最大的那份"。
    val url = "https://api.github.com/repos/tayqgqg/XECKernelPro/releases?per_page=100"
    // default null value if failed
    val defaultValue = LatestVersionInfo()
    runCatching {
        versionCheckClient.newCall(Request.Builder().url(url).build()).execute()
            .use { response ->
                if (!response.isSuccessful) {
                    return defaultValue
                }
                return pickLatestApk(org.json.JSONArray(response.body.string()))
            }
    }
    return defaultValue
}

/**
 * 纯函数：从 GitHub `/releases` 的原始 JSON 里挑出**版本号最大**的非草稿、非预发布包。
 *
 * 抽出来是为了能单测。列表顺序在这里完全没有语义——2026-12-06 发 v31460 时它落在
 * 第 18 位、前面还是 v31459；v31457→v31458 也踩过同一次坑——所以顺序只用来累计
 * 下载量，版本判定只比 APK 文件名末尾的 versionCode。
 */
internal fun pickLatestApk(releases: org.json.JSONArray): LatestVersionInfo {
    var totalDownloads = 0L
    var versionCode = 0
    var downloadUrl = ""
    var changelog = ""
    var sha256 = ""

    for (i in 0 until releases.length()) {
        val release = releases.getJSONObject(i)
        // 草稿不是"新版本"：草稿的 asset 对普通用户是 404。2026-11-09 实测本仓库前五条
        // 正是 11-05 留下的草稿（v31355…v31350），旧逻辑会取第一条，于是站点源一旦不可用，
        // 管理器就会提示一个点开必然 404 的版本。下载量照旧统计，只跳过版本判定。
        val isDraft = release.optBoolean("draft")
        // 预发布（prerelease）不是正式更新：即使 versionCode 更大也不能推给普通用户。
        val isPrerelease = release.optBoolean("prerelease")
        val assets = release.optJSONArray("assets") ?: continue

        for (j in 0 until assets.length()) {
            totalDownloads += assets.getJSONObject(j).optLong("download_count")
        }
        if (isDraft || isPrerelease) continue

        // 兼容 XECKernel Ultra_<versionName>_<versionCode>-release.apk 以及上游
        // KernelSU_v<ver>_<versionCode>-release.apk 等命名，只取文件名末尾的版本号。
        for (j in 0 until assets.length()) {
            val asset = assets.getJSONObject(j)
            val matchResult = APK_VERSION.find(asset.getString("name")) ?: continue
            val code = matchResult.groupValues[1].toIntOrNull() ?: continue
            if (code <= versionCode) continue
            versionCode = code
            downloadUrl = asset.getString("browser_download_url")
            changelog = release.optString("body")
            sha256 = normalizeSha256(asset.optString("digest")?.removePrefix("sha256:")).orEmpty()
        }
    }

    return LatestVersionInfo(
        versionCode,
        downloadUrl,
        changelog,
        totalDownloads,
        sha256,
    )
}
