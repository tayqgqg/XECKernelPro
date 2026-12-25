package me.weishu.kernelsu.ui.screen.remote

import me.weishu.kernelsu.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL

/**
 * 凭据/令牌端点的统一安全策略：只接受显式配置的 HTTPS 基址。
 *
 * 账号登录/注册、Bearer 会话、短码生成/兑换与模块上传都会携带长期凭据，
 * 绝不允许走明文 HTTP。基址来自构建时注入的 `BuildConfig`（默认空串 = 未配置）；
 * 空、明文、畸形地址一律在建立任何连接之前抛 [IOException]（fail closed），
 * 错误 message 可以直接展示给用户。离线加密码与直链下载不依赖这里。
 */
object RemoteEndpointPolicy {
    private const val HTTPS_SCHEME = "https"

    /**
     * 校验并规范化 [raw] 作为 HTTPS 基址：必须是非空、带主机名的 `https://`
     * 绝对地址；不允许在 URL 里内嵌用户名/密码、查询串或片段。
     * 返回去掉尾部 `/` 的基址；校验失败抛 [IOException]。
     */
    fun requireHttpsBase(raw: String, what: String, configName: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw IOException("$what is not configured (inject $configName at build time; only https:// URLs are accepted)")
        }
        val uri = try {
            URI(trimmed)
        } catch (e: URISyntaxException) {
            throw IOException("Invalid $what URL ($configName is not a valid https:// URL)")
        }
        if (uri.scheme == null) {
            throw IOException("Invalid $what URL ($configName must be an absolute URL starting with https://)")
        }
        if (!HTTPS_SCHEME.equals(uri.scheme, ignoreCase = true)) {
            throw IOException("$what requires HTTPS ($configName must start with https://; cleartext connection refused)")
        }
        if (uri.host.isNullOrBlank()) {
            throw IOException("Invalid $what URL ($configName has no host name)")
        }
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
            throw IOException("Invalid $what URL ($configName must not contain user info, a query or a fragment)")
        }
        val authority = uri.rawAuthority
        if (authority.isNullOrBlank() || authority.endsWith(":")) {
            throw IOException("Invalid $what URL (incomplete host/port in $configName)")
        }
        if (uri.port != -1 && uri.port !in 1..65535) {
            throw IOException("Invalid $what URL (port in $configName is out of range)")
        }
        val path = (uri.rawPath ?: "").trimEnd('/')
        return "$HTTPS_SCHEME://$authority$path"
    }

    /** 与 [requireHttpsBase] 同口径的布尔判断，用于状态展示，不抛异常。 */
    fun isHttpsBase(raw: String, what: String, configName: String): Boolean =
        try {
            requireHttpsBase(raw, what, configName)
            true
        } catch (e: IOException) {
            false
        }
}

/**
 * XEC Hub 后端客户端（账号 + 短码 + 流水账）。
 * 服务端统一返回 {ok, ...}；业务失败 ok=false 且带 error（人话，可直接展示）。
 * 登录态用 Bearer token（服务端 30 天有效），401/未登录类错误由调用方引导去登录页。
 *
 * 端点只从 `BuildConfig.XEC_HUB_BASE` 读取（默认空串），且必须通过
 * [RemoteEndpointPolicy.requireHttpsBase]：未配置、明文或畸形时在建立连接前 fail closed，
 * 不会把用户名/密码或 Bearer token 发到明文 HTTP。
 */
object RemoteApi {
    private const val HUB_WHAT = "XEC Hub remote service"
    private const val HUB_CONFIG = "XEC_HUB_BASE"
    private const val TIMEOUT_MS = 20000

    data class Session(val token: String, val username: String, val isAdmin: Boolean)
    data class Redeem(val links: List<String>, val remaining: Int, val expiresAt: Long?, val creator: String)

    /** 当前构建是否配置了合法的 HTTPS Hub 基址；未配置时所有在线接口 fail closed。 */
    internal fun isConfigured(): Boolean =
        RemoteEndpointPolicy.isHttpsBase(BuildConfig.XEC_HUB_BASE, HUB_WHAT, HUB_CONFIG)

    /**
     * 解析并校验当前构建的 Hub 基址；空 / 明文 / 畸形直接抛 IOException。
     * 每个对外接口都必须先调用它，再做 JSON 组装等任何其它工作（fail closed）。
     */
    private fun requireBase(): String =
        RemoteEndpointPolicy.requireHttpsBase(BuildConfig.XEC_HUB_BASE, HUB_WHAT, HUB_CONFIG)

    private fun post(base: String, path: String, body: JSONObject, token: String? = null): JSONObject {
        // 再校验一次传入的 base：即使内部调用方传错，也不会向非 HTTPS 地址发请求。
        val endpoint = RemoteEndpointPolicy.requireHttpsBase(base, HUB_WHAT, HUB_CONFIG)
        val conn = URL("$endpoint$path").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            return readBody(conn)
        } finally {
            conn.disconnect()
        }
    }

    private fun readBody(conn: HttpURLConnection): JSONObject {
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() } ?: ""
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            null
        } ?: throw IOException("HTTP $code")
        if (code !in 200..299 && !json.has("ok")) throw IOException("HTTP $code")
        return json
    }

    fun register(username: String, password: String) {
        val base = requireBase()
        val r = post(base, "/api/register", JSONObject().put("username", username).put("password", password))
        if (!r.optBoolean("ok")) throw IOException(r.optString("error", "register failed"))
    }

    fun login(username: String, password: String): Session {
        val base = requireBase()
        val r = post(base, "/api/login", JSONObject().put("username", username).put("password", password))
        if (!r.optBoolean("ok")) throw IOException(r.optString("error", "login failed"))
        return Session(r.getString("token"), r.getString("username"), r.optBoolean("is_admin"))
    }

    /**
     * 校验本地缓存的 token 是否仍有效；服务端明确判定失效（ok=false 或 HTTP 401/403）返回 null。
     *
     * 配置错误（未配置 HTTPS 基址）与网络异常会抛 IOException，由调用方决定如何提示/保留会话；
     * 这里不吞掉，避免把“Hub 未配置/网络不可达”误报成“登录已过期”并清掉本地 token。
     * 服务端只把 /api/me 注册在 POST 上（GET 一律 404），所以这里带空 JSON 体 POST。
     */
    fun me(token: String): Session? {
        // 配置错误必须在 try 之外抛出，不能被当成“会话失效”。
        val base = requireBase()
        return try {
            val r = post(base, "/api/me", JSONObject(), token)
            if (r.optBoolean("ok")) Session(token, r.getString("username"), r.optBoolean("is_admin")) else null
        } catch (e: IOException) {
            // 服务端用 401/403 明确拒绝 token 时视为已失效；其余网络/配置异常继续上抛。
            if (e.message == "HTTP 401" || e.message == "HTTP 403") null else throw e
        }
    }

    /** 生成短码；服务端登记链接、次数、有效期并记流水。 */
    fun share(token: String, links: List<String>, maxUses: Int, expiresHours: Int): String {
        val base = requireBase()
        val arr = JSONArray()
        links.forEach { arr.put(it) }
        val r = post(
            base,
            "/api/share",
            JSONObject().put("links", arr).put("max_uses", maxUses).put("expires_hours", expiresHours),
            token,
        )
        if (!r.optBoolean("ok")) throw IOException(r.optString("error", "share failed"))
        return r.getString("code")
    }

    /** 兑换短码：服务端扣一次次数并记录「谁下载了谁分享的文件」。 */
    fun redeem(token: String, code: String): Redeem {
        val base = requireBase()
        val r = post(base, "/api/redeem", JSONObject().put("code", code), token)
        if (!r.optBoolean("ok")) throw IOException(r.optString("error", "redeem failed"))
        val links = mutableListOf<String>()
        val arr = r.optJSONArray("links") ?: JSONArray()
        for (i in 0 until arr.length()) links.add(arr.getString(i))
        return Redeem(
            links,
            r.optInt("remaining", 0),
            if (r.isNull("expires_at")) null else r.optLong("expires_at"),
            r.optString("creator"),
        )
    }
}
