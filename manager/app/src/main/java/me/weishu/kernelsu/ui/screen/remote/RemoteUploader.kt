package me.weishu.kernelsu.ui.screen.remote

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import me.weishu.kernelsu.BuildConfig
import me.weishu.kernelsu.R
import me.weishu.kernelsu.ksuApp
import me.weishu.kernelsu.ui.util.UploadCredentials
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

private fun sanitizeName(name: String): String =
    name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "module.zip" }

/**
 * XEC 模块仓库上传通道：服务器 OpenList（仅 HTTPS）+ 用户运行时配置的上传账号。
 *
 * 上传账号/口令不再经 `BuildConfig` 或 CI secret 编进 APK（R8 会把常量折进 DEX
 * 字符串池，发布包等于公开口令）：用户在管理器「设置 → 上传账号」里填写，由
 * [UploadCredentials] 用 Android Keystore AES-GCM 加密后存本机。上传基址
 * `XEC_UPLOAD_BASE` 默认空串，只接受 `https://`（由 [RemoteEndpointPolicy]
 * 校验）；未配置、明文或畸形时 [isConfigured] 为 false，登录/上传会在建立任何
 * 连接之前抛明确 IOException（fail closed），不会退回明文 HTTP。
 *
 * 服务端仍应把该账号权限限制为仅写入 `/uploads`（不能读其余部分/删除），
 * 并在凭据轮换后撤销旧会话；客户端持有的口令只能作为用户级授权，不能当保密边界。
 */
object RemoteUploader {
    private const val UPLOAD_WHAT = "XEC module repository upload"
    private const val UPLOAD_CONFIG = "XEC_UPLOAD_BASE"
    private const val PUBLIC_DIR = "/d/uploads"

    /** 上传基址是否已配置为合法 HTTPS（不含账号检查；不触碰 Keystore）。 */
    internal fun uploadBaseConfigured(): Boolean =
        RemoteEndpointPolicy.isHttpsBase(BuildConfig.XEC_UPLOAD_BASE, UPLOAD_WHAT, UPLOAD_CONFIG)

    /**
     * 纯策略判断（可单测）：只有 HTTPS 基址合法且账号/口令都非空才算已配置；
     * 任一缺失都失败关闭（false）。
     */
    internal fun uploadConfigured(base: String, user: String, pass: String): Boolean =
        user.isNotBlank() && pass.isNotBlank() &&
            RemoteEndpointPolicy.isHttpsBase(base, UPLOAD_WHAT, UPLOAD_CONFIG)

    /**
     * 纯策略校验（可单测）：返回规范化后的 HTTPS 基址（无尾部 `/`）；
     * 基址缺失/明文/畸形、或账号口令缺失时抛明确 IOException，调用方不会触网。
     */
    internal fun requireUploadConfig(base: String, user: String, pass: String): String {
        val normalized = RemoteEndpointPolicy.requireHttpsBase(base, UPLOAD_WHAT, UPLOAD_CONFIG)
        if (user.isBlank() || pass.isBlank()) {
            throw UploadAccountMissingException()
        }
        return normalized
    }

    /**
     * 上传账号缺失（区别于 HTTPS 基址缺失/非法）；消息带设置入口指引，UI 直接展示
     * 即可。纯策略函数在单测里（无 Application/资源）回落到中文文案，不影响失败关闭。
     */
    internal class UploadAccountMissingException : IOException(
        runCatching { ksuApp.getString(R.string.remote_upload_account_missing) }
            .getOrDefault("Upload account is not configured; fill it in under Settings → Upload account")
    )

    /**
     * 当前运行时配置是否完整：HTTPS 基址合法 + 本机已保存可解密的账号口令。
     * 基址未配置时直接短路返回 false（不触碰 Keystore）。
     */
    internal fun isConfigured(): Boolean {
        if (!uploadBaseConfigured()) return false
        val account = UploadCredentials.load(ksuApp) ?: return false
        return uploadConfigured(BuildConfig.XEC_UPLOAD_BASE, account.user, account.pass)
    }

    /**
     * 校验当前运行时配置（HTTPS 基址 + 已保存账号）并返回 HTTPS 基址；
     * 任何一项不满足都在触网前抛 IOException（账号缺失抛
     * [UploadAccountMissingException]）。
     */
    internal fun requireConfigured(): String {
        val base = RemoteEndpointPolicy.requireHttpsBase(
            BuildConfig.XEC_UPLOAD_BASE, UPLOAD_WHAT, UPLOAD_CONFIG,
        )
        val account = UploadCredentials.load(ksuApp)
        return requireUploadConfig(base, account?.user.orEmpty(), account?.pass.orEmpty())
    }

    /** 文件或字节流的 SHA-256（hex，小写）；分享码用它绑定下载内容。 */
    fun sha256Hex(context: Context, uri: Uri): String {
        val digest = MessageDigest.getInstance("SHA-256")
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        } ?: throw IOException("cannot open selected file")
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun displayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getString(0)
                    if (!n.isNullOrBlank()) return n
                }
            }
        return uri.lastPathSegment ?: "module.zip"
    }

    /** 上传单个文件到仓库，成功返回 HTTPS 公网直链；失败抛 IOException。 */
    fun upload(context: Context, uri: Uri, rawName: String, onProgress: (Long, Long) -> Unit): String =
        upload(context, uri, rawName, onProgress, dir = "")

    /**
     * 上传到 `/uploads` 下的子目录（[dir] 为空 = 直接放 `/uploads`）。
     *
     * 主题包走 `pending`：主题仓库有一个定时任务扫这个目录自动收录，
     * **用户不用去 GitHub 开 issue**（国内手机上 github.com 常常打不开，
     * 那是"上传了但商城一直不出现"的主因）。同一个直链照样能贴进 issue 表单，
     * 两条路都通。
     */
    fun upload(
        context: Context,
        uri: Uri,
        rawName: String,
        onProgress: (Long, Long) -> Unit,
        dir: String,
    ): String {
        val base = requireConfigured()
        val token = login()
        val clean = dir.trim('/').replace(Regex("[^A-Za-z0-9._-]"), "")
        if (clean.isNotEmpty()) ensureDir(base, token, clean)
        val name = "${System.currentTimeMillis()}_${sanitizeName(rawName)}"
        val remote = if (clean.isEmpty()) "/$name" else "/$clean/$name"
        val encodedPath = URLEncoder.encode(remote, "UTF-8").replace("+", "%20")
        val conn = URL("$base/api/fs/put").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "PUT"
            conn.doOutput = true
            conn.connectTimeout = 15000
            conn.readTimeout = 120000
            conn.setRequestProperty("Authorization", token)
            conn.setRequestProperty("File-Path", encodedPath)
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            val total = querySize(context, uri)
            // 先声明 body 长度：HttpURLConnection 不再把整个 zip 缓存在内存里，
            // 进度也不会等到写完全部才跳到 100%；大小拿不到时退回分块传输。
            if (total > 0) conn.setFixedLengthStreamingMode(total) else conn.setChunkedStreamingMode(64 * 1024)
            context.contentResolver.openInputStream(uri)?.use { input ->
                conn.outputStream.use { output ->
                    val buf = ByteArray(64 * 1024)
                    var read = 0L
                    var lastMark = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        read += n
                        if (read - lastMark >= 256 * 1024) {
                            lastMark = read
                            onProgress(read, total)
                        }
                    }
                    onProgress(read, total)
                }
            } ?: throw IOException("cannot open selected file")
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            val json = try {
                JSONObject(body)
            } catch (e: Exception) {
                null
            }
            if (code !in 200..299 || json?.optInt("code", -1) != 200) {
                throw IOException(json?.optString("message") ?: "HTTP $code")
            }
        } finally {
            conn.disconnect()
        }
        val publicDir = if (clean.isEmpty()) PUBLIC_DIR else "$PUBLIC_DIR/$clean"
        return "$base$publicDir/" + URLEncoder.encode(name, "UTF-8").replace("+", "%20")
    }

    /**
     * 直接上传一段内存字节（2026-11-18：用户自定义背景也要能传到自己服务器）。
     *
     * 与 [upload] 共用同一个仅写账号与同一个 `/uploads` 限制；区别只是不经过
     * `contentResolver`——背景图已经在应用私有目录里，没必要再绕一次 Uri。
     */
    fun uploadBytes(rawName: String, bytes: ByteArray, dir: String, onProgress: (Long, Long) -> Unit): String {
        val base = requireConfigured()
        val token = login()
        val clean = dir.trim('/').replace(Regex("[^A-Za-z0-9._-]"), "")
        if (clean.isNotEmpty()) ensureDir(base, token, clean)
        val name = "${System.currentTimeMillis()}_${sanitizeName(rawName)}"
        val remote = if (clean.isEmpty()) "/$name" else "/$clean/$name"
        val encodedPath = URLEncoder.encode(remote, "UTF-8").replace("+", "%20")
        val conn = URL("$base/api/fs/put").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "PUT"
            conn.doOutput = true
            conn.connectTimeout = 15000
            conn.readTimeout = 120000
            conn.setRequestProperty("Authorization", token)
            conn.setRequestProperty("File-Path", encodedPath)
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { output -> output.write(bytes) }
            onProgress(bytes.size.toLong(), bytes.size.toLong())
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            val json = try {
                JSONObject(body)
            } catch (e: Exception) {
                null
            }
            if (code !in 200..299 || json?.optInt("code", -1) != 200) {
                throw IOException(json?.optString("message") ?: "HTTP $code")
            }
        } finally {
            conn.disconnect()
        }
        val publicDir = if (clean.isEmpty()) PUBLIC_DIR else "$PUBLIC_DIR/$clean"
        return "$base$publicDir/" + URLEncoder.encode(name, "UTF-8").replace("+", "%20")
    }

    /** 建子目录（已存在时 OpenList 也返回成功）；失败不致命，put 会再报一次。 */
    private fun ensureDir(base: String, token: String, dir: String) {
        // 调用方已校验过 base；这里再走一次策略，保证该函数自身也不会向非 HTTPS 地址发请求。
        val endpoint = RemoteEndpointPolicy.requireHttpsBase(base, UPLOAD_WHAT, UPLOAD_CONFIG)
        val conn = URL("$endpoint/api/fs/mkdir").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.setRequestProperty("Authorization", token)
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use {
                it.write(JSONObject().put("path", "/$dir").toString().toByteArray())
            }
            conn.responseCode
            runCatching { (conn.inputStream ?: conn.errorStream)?.close() }
        } catch (e: Exception) {
            // 目录已经存在 / 服务器不支持：都不影响后面的 PUT，让它自己去报错。
        } finally {
            conn.disconnect()
        }
    }

    /** 选中文件的大小（拿不到返回 -1）；上传前用它做 500MB 上限判断。 */
    fun querySize(context: Context, uri: Uri): Long =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getLong(0) else -1L } ?: -1L

    private fun login(): String {
        // 上传账号口令与 token 绝不走明文：先校验 HTTPS 基址 + 凭据，再建立连接。
        val base = requireConfigured()
        val account = UploadCredentials.load(ksuApp)
            ?: throw UploadAccountMissingException()
        val conn = URL("$base/api/auth/login").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use {
                it.write(
                    JSONObject()
                        .put("username", account.user)
                        .put("password", account.pass)
                        .toString()
                        .toByteArray()
                )
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            val json = try {
                JSONObject(body)
            } catch (e: Exception) {
                null
            }
            if (code !in 200..299 || json?.optInt("code", -1) != 200) {
                throw IOException(json?.optString("message") ?: "HTTP $code")
            }
            return json.getJSONObject("data").getString("token")
        } finally {
            conn.disconnect()
        }
    }
}
