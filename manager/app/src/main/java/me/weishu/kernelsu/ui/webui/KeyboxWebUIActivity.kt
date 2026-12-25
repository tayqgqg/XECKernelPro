package me.weishu.kernelsu.ui.webui

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import com.topjohnwu.superuser.ShellUtils
import me.weishu.kernelsu.R
import me.weishu.kernelsu.ui.screen.tools.KeyboxAutoUpdater
import me.weishu.kernelsu.ui.screen.tools.KeyboxPoolRepository
import me.weishu.kernelsu.ui.util.KeyboxCloudIssue
import me.weishu.kernelsu.ui.util.KeyboxGate
import me.weishu.kernelsu.ui.util.awaitRootShell
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Keybox 云端签发 WebUI。
 *
 * 和 yuri 那套模块面板同构：一个**本地 HTML 面板**负责展示与交互，原生侧只暴露
 * 固定的四个动作（status / fetch / setAuto / logs）。页面没有网络权限，下载和
 * 写入全部由原生侧走 `KeyboxPoolRepository` 的完整校验、真实 boot gate（`KeyboxGate`）
 * 与 HTTPS 源策略（`KeyboxFeedPolicy`）；手动签发同样不绕过 boot 锁。
 *
 * 为什么不用模块 webroot：我们的引擎是 xudc 内置树（`/data/adb/ksu/builtin`），
 * 不在 `/data/adb/modules`，管理器不会给它挂 WebUI 入口；把面板放在管理器里
 * 既保持了「引擎零残留」，也让入口固定在设置 → Keybox 签发。
 */
@SuppressLint("SetJavaScriptEnabled")
class KeyboxWebUIActivity : Activity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(me.weishu.kernelsu.ui.util.AppLocale.wrap(newBase))
    }

    private lateinit var webView: WebView
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var closed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.settings_keybox_issue)
        val dark = intent.getBooleanExtra(EXTRA_DARK, false)
        val bar = if (dark) 0xFF111318.toInt() else 0xFFF6F7FA.toInt()
        window.statusBarColor = bar
        window.navigationBarColor = bar
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(bar))
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.domStorageEnabled = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.blockNetworkLoads = true
            isSaveEnabled = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = true
                @Deprecated("Legacy WebView callback")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?) = true
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest): WebResourceResponse {
                    return if (request.url.toString() == PAGE && request.method == "GET") {
                        loader.shouldInterceptRequest(request.url) ?: denied()
                    } else denied()
                }
            }
            addJavascriptInterface(Bridge(), "XecKeybox")
        }
        setContentView(webView)
        webView.loadUrl(PAGE)
    }

    override fun onDestroy() {
        closed = true
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun denied() = WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))

    private inner class Bridge {
        @JavascriptInterface
        fun request(id: Int, action: String, payload: String) {
            if (closed || id < 0 || action !in ACTIONS || payload.length > MAX_PAYLOAD) return
            synchronized(worker) {
                if (closed || !busy.compareAndSet(false, true)) return
                worker.execute {
                    val reply = runCatching {
                        when (action) {
                            "load", "logs" -> JSONObject().put("ok", true)
                            "fetch" -> fetch()
                            "setAuto" -> setAuto(payload)
                            else -> JSONObject().put("ok", false)
                        }
                    }.getOrElse {
                        JSONObject().put("ok", false)
                            .put("message", getString(R.string.keybox_web_failed))
                    }
                    runCatching {
                        reply.put("status", status())
                        reply.put("logs", logs())
                        reply.put("labels", labels())
                    }
                    busy.set(false)
                    if (!closed) runOnUiThread {
                        if (!closed) webView.evaluateJavascript("window.keyboxReply($id,${JSONObject.quote(reply.toString())})", null)
                    }
                }
            }
        }
    }

    private fun fetch(): JSONObject {
        return when (val result = kotlinx.coroutines.runBlocking { KeyboxCloudIssue.issueLatest(this@KeyboxWebUIActivity, manual = true) }) {
            is KeyboxCloudIssue.Result.Installed -> JSONObject().put("ok", true)
                .put("message", getString(R.string.keybox_web_updated, formatDate(result.expiresAt), result.keyCount))
            KeyboxCloudIssue.Result.Latest -> JSONObject().put("ok", true)
                .put("message", getString(R.string.keybox_web_latest))
            is KeyboxCloudIssue.Result.Skipped -> JSONObject().put("ok", false)
                .put("message", getString(result.skip.label))
            is KeyboxCloudIssue.Result.FeedBlocked -> JSONObject().put("ok", false)
                .put("message", getString(result.reason.label))
            is KeyboxCloudIssue.Result.Failed -> JSONObject().put("ok", false)
                .put("message", failureMessage(result.reason))
                .also { android.util.Log.e("KeyboxWebUI", "issue failed: ${result.reason}") }
        }
    }

    /**
     * 把 [KeyboxCloudIssue.Result.Failed] 的固定失败码映射成页面文案。
     * 原因码只含阶段名（`carrier:set-custom`、`omk:chown` 等），不含密钥材料。
     */
    private fun failureMessage(reason: String): String {
        val stage = reason.substringAfter(':', missingDelimiterValue = reason)
        return when {
            reason == "no-candidate" -> getString(R.string.keybox_web_no_candidate)
            stage == "no-root" -> getString(R.string.keybox_web_gate_no_root)
            stage == "stale-candidate" -> getString(R.string.keybox_web_failed_stale)
            stage == "ta-missing" -> getString(R.string.keybox_web_failed_ta)
            stage == "set-custom" -> getString(R.string.keybox_web_failed_verify)
            reason.startsWith("omk:") -> getString(R.string.keybox_web_failed_omk)
            stage.startsWith("config-") -> getString(R.string.keybox_web_failed_config)
            else -> getString(R.string.keybox_web_failed)
        }
    }

    private fun setAuto(payload: String): JSONObject {
        val json = runCatching { JSONObject(payload) }.getOrElse { JSONObject() }
        val enabled = json.optBoolean("enabled", true)
        val hours = json.optInt("hours", 6).coerceIn(1, 168)
        KeyboxAutoUpdater.setAutoEnabled(this, enabled)
        KeyboxAutoUpdater.setIntervalHours(this, hours)
        return JSONObject().put("ok", true).put("message", getString(R.string.keybox_web_saved))
    }

    private fun status(): JSONObject {
        val status = JSONObject()
        val shell = runCatching { kotlinx.coroutines.runBlocking { awaitRootShell() } }.getOrNull() ?: return status
        fun run(script: String): String =
            runCatching { ShellUtils.fastCmd(shell, script) }.getOrDefault("").trim()

        val engine = run("pidof keymint 2>/dev/null | wc -w")
        val fallback = run("grep -o 'fallback=[a-z]*' /data/misc/keystore/omk/logs/keymint.log 2>/dev/null | tail -1")
        // 用户要求：箱子读 OMK 的那份（引擎真正读的文件），不是 carrier 副本。
        val sha = run("sha256sum /data/misc/keystore/omk/keybox.xml 2>/dev/null | cut -c1-12")
            .ifEmpty { run("sha256sum /data/adb/tricky_store/keybox.xml 2>/dev/null | cut -c1-12") }
        val feed = run("sed -n '1p' /data/adb/tricky_store/.keybox-feed.status 2>/dev/null")
        val last = run("cat /data/adb/tricky_store/.keybox-feed.last-install 2>/dev/null")
        val omk = run("[ -f /data/misc/keystore/omk/keybox.xml ] && echo 1 || echo 0")
        val tee = run("[ -d /data/adb/tricky_store/engine ] && echo 1 || echo 0")
        // 与 engineconf.sh、写入路径共用同一套候选；只认前两条会在 TA 装在模块
        // 目录或尚未 stage 时把健康度显示成“—”。
        val ta = run(KeyboxPoolRepository.taResolveCommand())
        val health = if (ta.isNotEmpty()) run("\"$ta\" keybox health 2>/dev/null | head -n1") else ""
        val healthFields = health.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val days = healthFields.getOrNull(1) ?: "—"
        status.put("engine", if (engine.isNotEmpty() && engine != "0") "running" else "stopped")
        status.put("fallback", fallback.removePrefix("fallback="))
        status.put("sha", sha)
        status.put("days", days)
        status.put("omk", omk == "1")
        status.put("tee", tee == "1")
        status.put("feedText", feedText(feed))
        status.put("last", formatEpoch(last.ifEmpty { feed.substringBefore(' ').trim() }))
        status.put("autoEnabled", KeyboxAutoUpdater.isAutoEnabled(this))
        status.put("autoHours", KeyboxAutoUpdater.intervalHours(this))
        status.put("autoOutcome", KeyboxAutoUpdater.lastOutcome(this) ?: "—")
        runCatching { kotlinx.coroutines.runBlocking { KeyboxGate.evaluate() } }.getOrNull()?.let { gate ->
            status.put("gate", gate.verdict.name)
        }
        return status
    }

    private fun logs(): String {
        // R-07：自动更新被真实 boot gate / HTTPS 源策略拦下时，结果落在 lastOutcome；
        // WebUI 的日志框必须能看到，不能只留在 logcat。
        val auto = KeyboxAutoUpdater.lastOutcome(this)?.let { "auto: $it" }
        val shell = runCatching { kotlinx.coroutines.runBlocking { awaitRootShell() } }.getOrNull()
        val shellLogs = if (shell == null) "" else runCatching {
            ShellUtils.fastCmd(
                shell,
                "tail -n 120 /data/adb/tricky_store/.engine.log 2>/dev/null | " +
                    "grep -E 'keybox|feed|gate' | tail -n 25",
            )
        }.getOrDefault("")
        return listOfNotNull(auto, shellLogs.takeIf { it.isNotBlank() }).joinToString("\n")
    }

    private fun feedText(raw: String): String {
        val status = raw.trim().split(Regex("\\s+")).drop(1).joinToString(" ")
        return when {
            status.isEmpty() -> "—"
            status.startsWith("installed") -> getString(R.string.keybox_web_feed_installed)
            status == "no-better-candidate" -> getString(R.string.keybox_web_feed_latest)
            status == "custom-preserved" -> getString(R.string.keybox_web_feed_custom)
            status == "no-usable-candidate" -> getString(R.string.keybox_web_feed_none)
            status == "candidate-unusable" || status == "candidate-too-short" ->
                getString(R.string.keybox_web_feed_rejected)
            status.startsWith("blocked") -> getString(R.string.keybox_web_feed_blocked)
            else -> status
        }
    }

    private fun formatDate(epochMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(epochMs))

    private fun formatEpoch(raw: String): String {
        val epoch = raw.trim().toLongOrNull() ?: return "—"
        if (epoch <= 0) return "—"
        val unit = if (epoch < 10_000_000_000L) 1000L else 1L
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epoch * unit))
    }

    private fun labels(): JSONObject = JSONObject().apply {
        put("title", getString(R.string.settings_keybox_issue))
        put("statusTitle", getString(R.string.keybox_web_status_title))
        put("engine", getString(R.string.keybox_web_engine))
        put("keybox", getString(R.string.keybox_web_keybox))
        put("targets", getString(R.string.keybox_web_targets))
        put("lastFetch", getString(R.string.keybox_web_last_fetch))
        put("fetch", getString(R.string.keybox_web_fetch))
        put("fetching", getString(R.string.keybox_web_fetching))
        put("autoTitle", getString(R.string.keybox_web_auto_title))
        put("autoDesc", getString(R.string.keybox_web_auto_desc))
        put("interval", getString(R.string.keybox_web_interval))
        put("save", getString(R.string.keybox_web_save))
        put("logs", getString(R.string.keybox_web_logs))
        put("refresh", getString(R.string.keybox_web_refresh))
        put("failed", getString(R.string.keybox_web_failed))
    }

    companion object {
        const val EXTRA_DARK = "dark"
        private const val PAGE = "https://appassets.androidplatform.net/assets/keybox/index.html"
        private const val MAX_PAYLOAD = 64 * 1024
        private val ACTIONS = setOf("load", "fetch", "setAuto", "logs")
    }
}
