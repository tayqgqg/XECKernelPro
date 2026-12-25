package me.weishu.kernelsu.ui.screen.tools

import android.content.Context
import android.util.Base64
import android.util.Xml
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.data.cloud.CloudLinks
import me.weishu.kernelsu.data.cloud.KeyboxFeedPolicy
import me.weishu.kernelsu.ksuApp
import me.weishu.kernelsu.ui.util.KeyboxGate
import me.weishu.kernelsu.ui.util.awaitRootShell
import me.weishu.kernelsu.ui.util.shQuote
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringWriter
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.TimeUnit

/** No network response, XML, PEM, or command output is included in diagnostics. */
internal object KeyboxPoolRepository {
    /** 用户从本地文件导入时同样按这个上限截断，避免把任意大文件读进内存。 */
    internal const val MAX_BYTES = 1_048_576
    private const val LIMIT = 10

    /**
     * ta-enhanced 的可执行文件候选，顺序与 `engineconf.sh` 的 `_ta_enhanced_bin()`
     * 保持一致。
     *
     * 管理器原来只认第一条（`.xudc_secure` 的 staging 副本）。只要 TA 模块还没把
     * 二进制 stage 过去、或用户把 TA 装在模块目录，`ta-enhanced` 子命令就会以
     * “文件不存在”失败，密钥签发页只剩一句没有原因的“请求失败”。开机脚本与 WebUI
     * 状态页都承认这些位置，写入路径必须用同一套候选。
     */
    internal val TA_ENHANCED_CANDIDATES = listOf(
        "/data/adb/.xudc_secure/ta-enhanced/bin/ta-enhanced",
        "/data/adb/ksu/builtin/TA_enhanced/bin/arm64-v8a/ta-enhanced",
        "/data/adb/ksu/builtin/TA_enhanced/bin/ta-enhanced",
        "/data/adb/modules/TA_enhanced/bin/arm64-v8a/ta-enhanced",
        "/data/adb/modules/TA_enhanced/bin/ta-enhanced",
        "/data/adb/tricky_store/ta-enhanced/bin/ta-enhanced",
    )

    /**
     * 一段 POSIX sh：把第一个可执行的候选路径存进 `$tool`（找不到时为空串）。
     * 由调用方拼进 root shell 脚本；路径都经过 [shQuote] 转义。
     */
    internal fun taResolveShell(): String = buildString {
        append("tool=\n")
        append("for t in")
        TA_ENHANCED_CANDIDATES.forEach { append(' ').append(shQuote(it)) }
        append("; do\n")
        append("    if [ -x \"\$t\" ]; then tool=\"\$t\"; break; fi\n")
        append("done\n")
    }

    /** root shell 里解析并打印 ta-enhanced 路径；找不到时输出为空。 */
    internal fun taResolveCommand(): String =
        taResolveShell() + "[ -n \"\$tool\" ] && printf '%s\\n' \"\$tool\"\n"

    // 2026-11-18 用户要求：密钥池不再走任何上游 keybox 地址（Yurikey/Tricky 的
    // GitHub 路径全部删掉），只读我们自己的国内镜像。`_scratch/keybox_mirror.py`
    // 把当期 RKP 箱与一份长期有效的旧箱合并后上传到 `/keybox/xec`，客户端不再
    // 接触上游；断网时还有 APK 内置副本和设备上已装的 keybox 兜底。
    //
    // R-09：管理器不再通过明文 HTTP 拉 keybox。`CloudLinks.KEYBOX_URLS` 目前仍是
    // http:// 镜像地址，`KeyboxFeedPolicy` 会把它们全部拦下并给出明确 Skipped/
    // 提示；等镜像提供 https:// 后再替换地址即可自动恢复云端拉取。
    private const val CLOUD_SOURCE_NAME = "XECKernel Ultra keybox"
    private const val CLOUD_FEED_NAME = "XECKernel Ultra cloud keybox"
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS).build()

    private class Source(val name: String, val urls: List<String>, val hex: Boolean)

    /** 校验失败的原因码。只放固定文案，绝不带密钥、证书或响应正文。 */
    private class Rejected(val reason: String) : Exception(reason)

    internal fun reasonText(error: Throwable): String =
        if (error is Rejected) error.reason else "Invalid structure, private key or certificate chain"

    /** One feed's outcome, so the UI can say *why* nothing came back. */
    private class SourceResult(
        val candidates: List<Candidate>,
        val rejected: Int,
        val reachable: Boolean,
        val empty: Boolean,
        val rejectReason: String? = null,
    )

    class Candidate(
        val id: String,
        val source: String,
        val sourceUrl: String,
        val fetchedAt: Long,
        val sourceModifiedAt: String?,
        val validFrom: Long,
        val expiresAt: Long,
        val keyCount: Int,
        private val xml: ByteArray,
        /** 信任根类型：`google`（RSA 根）或 `google_rkp`（Key Attestation CA1）。 */
        val rootType: String = "unknown",
    ) {
        /** RKP 硬件链优先于旧的 Google RSA 根；自动选箱和管理器列表遵循同一规则。 */
        val isRkp: Boolean get() = rootType == "google_rkp"

        fun isCurrent(now: Long = System.currentTimeMillis()) = now in validFrom..expiresAt
        internal fun bytes() = xml
    }
    class Pool(val candidates: List<Candidate>, val notices: List<String>)
    private class Node(val name: String, val attrs: Map<String, String>) {
        val children = mutableListOf<Node>()
        val text = StringBuilder()
        fun only(name: String) = children.single { it.name == name }
    }

    // APK 内置副本：`_scratch/keybox_build_feed.py` 把当期 RKP 箱与一份长期有效的
    // 旧箱合并写进 assets，随包发布。断网、没有 root 时它也能直接应用，池子不会
    // 再出现「0 份」——这是不走上游路径之后的第一条来源。
    private const val ASSET_KEYBOX = "xec_keybox.xml"

    // 与引擎侧 `third_party/tricky-addon-enhanced/rust/src/keybox/roots/{google,google_rkp}.pem`
    // 相同的 SPKI（SubjectPublicKeyInfo DER 的 base64）。校验通过自签根还不够：
    // 任何自签根都能过，必须把链末证书的公钥钉到 Google 的两把信任锚上，否则
    // 管理器会把自签箱当成“通过校验”，引擎再把它判 invalid 并回退真实 TEE。
    private const val GOOGLE_ROOT_SPKI =
        "MIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEAr7bHgiuxpwHsK7Qui8xUFmOr75gvMsd/dTEDDJdSSxtf6An7xyqpRR90PL2abxM1dEqlXnf2tqw1Ne4Xwl5jlRfdnJLmN0pTy/4lj4/7tv0Sk3iiKkypnEUtR6WfMgH0QZfKHM1+di+y9TFRtv6y//0rb+T+W8a9nsNL/ggjnar86461qO0rOs2cXjp3kOG1FEJ5MVmFmBGtnrKpa73XpXyTqRxB/M0n1n/W9nGqC4FSYa04T6N5RIZGBN2z2MT5IKGbFlbC8UrW0DxW7AYImQQcHtGl/m00QLVWutHQoVJYnFPlXTcHYvASLu+RhhsbDmxMgJJ0mcDpvsC4PjvB+TxywElgS70vE0XmLD+OJtvsBslHZvPBKCOdT0MS+tgSOIfga+z1Z1g7+DVagf7quvmag8jfPioyKvxnK/EgsTUVi2ghzq8wm27ud/mIM7AY2qEORR8Go3TVB4HzWQgpZrt3i5MIlCaY504LzSRiigHCzAPlHws+W0rB5N+er5/2pJKnfBSDiCiFAVtCLOZ7gLiMm0jhO2B6tUXHI/+MRPjy02i59lINMRRev56GKtcd9qO/0kUJWdZTdA2XoS82ixPvZtXQpUpuL12ab+9EaDK8Z4RHJYYfCT3Q5vNAXaiWQ+8PTWm2QgBR/bkwSWc+NpUFgNPN9PvQi8WEg5UmAGMCAwEAAQ=="
    private const val GOOGLE_RKP_ROOT_SPKI =
        "MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEI9ojcU7fPlsFCjxy6IRqzgeOoK0b+YsV9FPQywiyw8EQRTkJ9u3qwfnI4DGoSLlBqClTXJfgfCcZvs60FikNMHnu4fkRzObfgDkU2KNXezT9/RQ+XvNslxPHrHCowhGr"

    internal fun rootKindFor(cert: X509Certificate): String {
        val spki = cert.publicKey.encoded
        return when {
            spki.contentEquals(Base64.decode(GOOGLE_ROOT_SPKI, Base64.DEFAULT)) -> "google"
            spki.contentEquals(Base64.decode(GOOGLE_RKP_ROOT_SPKI, Base64.DEFAULT)) -> "google_rkp"
            else -> "unknown"
        }
    }

    // 设备上已经装好的 keybox。内置引擎随包带了一份（userspace/ksud/builtin/
    // tricky_store/keybox.xml 会装进模块目录），TrickyStore 系引擎还有自己的拷贝。
    // 2026-11-18 真机「0 / 10」的直接原因就在这里：网络两路都拿不到时，明明设备里
    // 有一份可用 keybox，界面却只报 0。现在本地先列、网络随后补，任何时候都不会再是 0。
    private val localPaths = listOf(
        "/data/adb/tricky_store/keybox.xml",
        "/data/adb/ksu/builtin/tricky_store/keybox.xml",
        "/data/adb/modules/tricky_store/keybox.xml",
        "/data/adb/modules_update/tricky_store/keybox.xml",
    )

    private suspend fun readLocalFile(path: String): ByteArray? = withContext(Dispatchers.IO) {
        val shell = runCatching { awaitRootShell() }.getOrNull() ?: return@withContext null
        if (!shell.isRoot) return@withContext null
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val ok = shell.newJob()
            .add("cat " + shQuote(path) + " 2>/dev/null")
            .to(out, err)
            .exec()
            .isSuccess
        if (!ok || out.isEmpty()) null else out.joinToString("\n").toByteArray(Charsets.UTF_8)
    }

    /** 把设备上已安装的 keybox 也当成候选；读不到/校验不过只记一条说明，不抛异常。 */
    private suspend fun localCandidates(): Pair<List<Candidate>, List<String>> {
        val found = mutableListOf<Candidate>()
        val notices = mutableListOf<String>()
        if (runCatching { awaitRootShell() }.getOrNull()?.isRoot != true) {
            notices += "Device keybox: no root access, local read skipped."
            return found to notices
        }
        for (path in localPaths) {
            currentCoroutineContext().ensureActive()
            if (found.size >= LIMIT) break
            val raw = readLocalFile(path) ?: continue
            try {
                val root = parse(raw)
                if (root.name != "AndroidAttestation") continue
                for (box in root.children.filter { it.name == "Keybox" }) {
                    if (found.size >= LIMIT) break
                    found += validate(box, "Device", path, null)
                }
                if (found.isNotEmpty()) break
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                notices += "Device keybox: $path failed local validation (${reasonText(error)})."
            }
        }
        return found to notices
    }

    /** APK 内置副本：不需要网络也不需要 root，池子离线时也至少有一份。 */
    private fun assetCandidates(): Pair<List<Candidate>, List<String>> {
        val found = mutableListOf<Candidate>()
        val notices = mutableListOf<String>()
        val raw = runCatching { ksuApp.assets.open(ASSET_KEYBOX).use { it.readBytes() } }.getOrNull()
        if (raw == null || raw.isEmpty()) {
            notices += "Built-in keybox: could not read the APK asset, skipped."
            return found to notices
        }
        try {
            val root = parse(raw)
            check(root.name == "AndroidAttestation")
            var rejected = 0
            var lastReason: String? = null
            for (box in root.children.filter { it.name == "Keybox" }) {
                if (found.size >= LIMIT) break
                try {
                    found += validate(box, "Built-in", "asset://$ASSET_KEYBOX", null)
                } catch (error: Exception) {
                    rejected++
                    lastReason = reasonText(error)
                }
            }
            if (rejected > 0) {
                notices += "Built-in keybox: $rejected failed local validation ($lastReason)."
            }
        } catch (_: Exception) {
            notices += "Built-in keybox: XML parsing failed, skipped."
        }
        return found to notices
    }

    /**
     * 用户自带 keybox：把文件选择器读到的字节走**同一条**本地校验，只取第一份合格
     * 箱子。字节点必须是 `<AndroidAttestation>` 根——CLI 的 `keybox set-custom`
     * 用 quick-xml 反序列化同一个根，裸 `<Keybox>` 会被它整份拒绝，这里先拦下来，
     * 免得用户选完文件才看到失败。
     *
     * 失败抛 [Rejected]（[reasonText] 给出固定文案），成功返回可交给 [apply] 的候选。
     */
    suspend fun importLocal(raw: ByteArray, displayName: String): Candidate = withContext(Dispatchers.IO) {
        check(raw.isNotEmpty() && raw.size <= MAX_BYTES)
        val root = parse(raw)
        check(root.name == "AndroidAttestation")
        val boxes = root.children.filter { it.name == "Keybox" }
        check(boxes.isNotEmpty())
        var lastReason: String? = null
        for (box in boxes.take(LIMIT)) {
            currentCoroutineContext().ensureActive()
            try {
                return@withContext validate(box, "Local file", displayName, null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastReason = reasonText(error)
            }
        }
        throw Rejected(lastReason ?: "Invalid structure, private key or certificate chain")
    }

    suspend fun fetch(): Pool = withContext(Dispatchers.IO) {
        val candidates = linkedMapOf<String, Candidate>()
        val notices = mutableListOf<String>()
        // 1) APK 内置副本：断网、无 root 也能列出来，池子离线不会是 0。
        val (builtin, builtinNotices) = assetCandidates()
        builtin.forEach { candidates.putIfAbsent(it.id, it) }
        notices += builtinNotices
        if (builtin.isNotEmpty()) {
            notices += "Built-in keybox: ${builtin.size} listed, ready to apply."
        }
        // 2) 设备上已装 keybox：不依赖网络，离线也能应用。
        val (local, localNotices) = localCandidates()
        local.forEach { candidates.putIfAbsent(it.id, it) }
        notices += localNotices
        if (local.isNotEmpty()) {
            notices += "Device keybox: ${local.size} listed, ready to apply."
        }
        // 3) 我们自己的国内镜像（唯一的上游入口，不再碰 GitHub）。R-09：只允许 HTTPS；
        //    HTTP/畸形地址由 KeyboxFeedPolicy 直接拦下并给出说明，绝不发起明文请求。
        val feed = KeyboxFeedPolicy.select(CloudLinks.KEYBOX_URLS)
        if (feed.allowed.isEmpty()) {
            notices += ksuApp.getString((feed.primaryBlock ?: KeyboxFeedPolicy.BlockReason.NO_ENDPOINT).label)
        } else {
            feed.blocked.firstOrNull()?.let { notices += ksuApp.getString(it.second.label) }
            val source = Source(CLOUD_SOURCE_NAME, feed.allowed, false)
            currentCoroutineContext().ensureActive()
            var result: SourceResult? = null
            var lastError: Exception? = null
            // Try our mirror paths in order; stop at the first address that yields a
            // usable keybox.
            for (url in source.urls) {
                currentCoroutineContext().ensureActive()
                try {
                    result = fetchOne(source, url)
                    if (result.candidates.isNotEmpty()) break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    lastError = error
                }
            }
            val outcome = result
            if (outcome == null) {
                notices += "${source.name}: ${reasonOf(lastError)}"
            } else {
                outcome.candidates.forEach { candidates.putIfAbsent(it.id, it) }
                when {
                    outcome.candidates.isNotEmpty() && outcome.rejected > 0 ->
                        notices += "${source.name}: ${outcome.rejected} failed local validation" +
                            (outcome.rejectReason?.let { " ($it)" } ?: "") + "."
                    outcome.candidates.isEmpty() && outcome.empty ->
                        notices += "${source.name}: mirror is currently empty."
                    outcome.candidates.isEmpty() && outcome.reachable ->
                        notices += "${source.name}: no keybox passed local validation" +
                            (outcome.rejectReason?.let { " ($it)" } ?: "") + "."
                    else -> Unit
                }
            }
        }
        Pool(candidates.values.toList(), notices)
    }

    /**
     * 云端候选拉取结果。`blockReason != null` 表示**策略拦截**（没有任何 HTTPS 源，
     * 例如当前只有明文 HTTP 镜像），调用方必须把它当作 Skipped 展示/记录，而不是
     * 静默失败或继续尝试明文拉取（R-09）。
     */
    internal data class CloudFetch(
        val candidates: List<Candidate>,
        val blockReason: KeyboxFeedPolicy.BlockReason?,
    )

    /**
     * 只拉云端地址（跳过 APK 内置副本和设备本地 keybox），供启动时的自动更新使用。
     * 每个地址都会尝试并合并去重；单个地址解析失败直接跳过，不抛给调用方。
     * R-09：非 HTTPS 地址在发起请求前就被 [KeyboxFeedPolicy] 拒绝。
     */
    internal suspend fun fetchCloudCandidates(): CloudFetch = withContext(Dispatchers.IO) {
        val selection = KeyboxFeedPolicy.select(CloudLinks.KEYBOX_URLS)
        if (selection.allowed.isEmpty()) {
            return@withContext CloudFetch(
                candidates = emptyList(),
                blockReason = selection.primaryBlock ?: KeyboxFeedPolicy.BlockReason.NO_ENDPOINT,
            )
        }
        val found = LinkedHashMap<String, Candidate>()
        val source = Source(CLOUD_FEED_NAME, selection.allowed, false)
        for (url in selection.allowed) {
            currentCoroutineContext().ensureActive()
            val result = try {
                fetchOne(source, url)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } ?: continue
            result.candidates.forEach { found.putIfAbsent(it.id, it) }
        }
        CloudFetch(found.values.toList(), null)
    }

    /** Human-readable reason for a failed source, without echoing any response bytes. */
    private fun reasonOf(error: Exception?): String = when {
        error == null -> "All addresses are unreachable."
        error is java.net.UnknownHostException -> "DNS lookup failed, all mirrors are unreachable."
        error is java.net.SocketTimeoutException -> "Connection timed out."
        error is java.io.IOException -> "Network error."
        else -> "Download or secure parsing failed."
    }

    private suspend fun fetchOne(source: Source, url: String): SourceResult {
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "HTTP ${response.code}" }
            val body = requireNotNull(response.body) { "empty body" }
            check(body.contentLength() <= MAX_BYTES) { "body too large" }
            val raw = body.byteStream().use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n == -1) break
                    check(out.size() + n <= MAX_BYTES) { "body too large" }
                    out.write(buffer, 0, n)
                }
                out.toByteArray().toString(Charsets.UTF_8).trim()
            }
            if (raw.isEmpty()) return SourceResult(emptyList(), 0, reachable = true, empty = true)
            val encoded = if (source.hex) {
                // Hex feeds are commonly wrapped across lines; parity and the digit
                // check must run on the compacted text, otherwise a perfectly good
                // feed is rejected as "not hex" and the pool silently has one source.
                val compact = raw.filterNot { it.isWhitespace() }
                check(compact.isNotEmpty() && compact.length % 2 == 0) { "hex payload malformed" }
                check(compact.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) { "hex payload malformed" }
                compact.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    .toString(Charsets.US_ASCII)
            } else {
                raw
            }
            // 镜像既可以是 base64 文本，也可以直接是明文 XML：明文省掉一层编码，
            // 手工上传/排障时更不容易出错。
            val xml = if (encoded.trimStart().startsWith('<')) {
                encoded.toByteArray(Charsets.UTF_8)
            } else {
                Base64.decode(encoded.filterNot { it.isWhitespace() }, Base64.DEFAULT)
            }
            check(xml.size <= MAX_BYTES) { "decoded payload too large" }
            val root = parse(xml)
            check(root.name == "AndroidAttestation") { "unexpected root element" }
            val boxes = root.children.filter { it.name == "Keybox" }
            check(boxes.isNotEmpty()) { "no keybox element" }
            val accepted = mutableListOf<Candidate>()
            var rejected = 0
            var rejectReason: String? = null
            for (box in boxes) {
                currentCoroutineContext().ensureActive()
                if (accepted.size >= LIMIT) break
                try {
                    accepted += validate(box, source.name, url, response.header("Last-Modified"))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    rejected++
                    rejectReason = rejectReason ?: reasonText(error)
                }
            }
            return SourceResult(accepted, rejected, reachable = true, empty = false, rejectReason = rejectReason)
        }
    }

    private fun parse(bytes: ByteArray): Node {
        // Reject declarations before parsing, including in otherwise ignored comments.
        // XmlPullParser never enables DTD processing and no external resolver is supplied.
        val text = bytes.toString(Charsets.UTF_8)
        check(!Regex("<!\\s*(DOCTYPE|ENTITY)", RegexOption.IGNORE_CASE).containsMatchIn(text))
        check(!text.contains('\u0000'))
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(text.reader())
        val stack = mutableListOf<Node>()
        var root: Node? = null
        var nodes = 0
        while (true) {
            when (parser.nextToken()) {
                XmlPullParser.END_DOCUMENT -> break
                XmlPullParser.DOCDECL, XmlPullParser.ENTITY_REF -> error("XML declaration/entity rejected")
                XmlPullParser.START_TAG -> {
                    check(++nodes <= 4096 && stack.size < 16)
                    val node = Node(parser.name, (0 until parser.attributeCount).associate {
                        parser.getAttributeName(it) to parser.getAttributeValue(it)
                    })
                    if (stack.isEmpty()) { check(root == null); root = node }
                    else stack.last().children += node
                    stack += node
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> if (stack.isNotEmpty()) stack.last().text.append(parser.text)
                XmlPullParser.END_TAG -> { check(stack.isNotEmpty()); stack.removeAt(stack.lastIndex) }
            }
        }
        check(stack.isEmpty())
        return requireNotNull(root)
    }

    private fun validate(box: Node, sourceName: String, sourceUrl: String, modified: String?): Candidate {
        check(box.children.all { it.name == "Key" } && box.text.isBlank())
        check(box.attrs.keys.all { it == "DeviceID" })
        val keys = box.children.filter { it.name == "Key" }
        check(keys.size in 1..2)
        val algorithms = keys.map { it.attrs["algorithm"].orEmpty().lowercase(java.util.Locale.ROOT) }
        check(algorithms.distinct().size == algorithms.size)
        check(algorithms.any { it == "ec" || it == "ecdsa" })
        val certificates = mutableListOf<X509Certificate>()
        val rootKinds = mutableListOf<String>()
        for ((index, key) in keys.withIndex()) {
            val algorithm = when (algorithms[index]) { "ec", "ecdsa" -> "EC"; "rsa" -> "RSA"; else -> error("Algorithm") }
            check(key.text.isBlank() && key.attrs.keys.all { it == "algorithm" })
            check(key.children.size == 2 && key.children.all { it.name in setOf("PrivateKey", "CertificateChain") })
            val privateNode = key.only("PrivateKey")
            check(privateNode.children.isEmpty() && privateNode.attrs.keys.all { it == "format" })
            val chainNode = key.only("CertificateChain")
            check(chainNode.text.isBlank() && chainNode.attrs.isEmpty())
            check(chainNode.children.all { it.name in setOf("NumberOfCertificates", "Certificate") })
            check(chainNode.only("NumberOfCertificates").children.isEmpty())
            val chain = chainNode.children.filter { it.name == "Certificate" }.map {
                check(it.children.isEmpty() && it.attrs.keys.all { attr -> attr == "format" })
                CertificateFactory.getInstance("X.509").generateCertificate(pem(it.text.toString()).inputStream()) as X509Certificate
            }
            check(chain.size in 2..8)
            check(chainNode.only("NumberOfCertificates").text.toString().trim().toInt() == chain.size)
            check(chain.first().publicKey.algorithm.equals(algorithm, true))
            chain.forEach {
                try {
                    it.checkValidity(Date())
                } catch (_: CertificateExpiredException) {
                    throw Rejected("Certificate has expired")
                } catch (_: CertificateNotYetValidException) {
                    throw Rejected("Certificate is not yet valid (check the device time)")
                }
            }
            for (i in 0 until chain.lastIndex) {
                check(chain[i].issuerX500Principal == chain[i + 1].subjectX500Principal)
                check(chain[i + 1].basicConstraints >= 0)
                val usage = chain[i + 1].keyUsage
                check(usage == null || (usage.size > 5 && usage[5]))
                chain[i].verify(chain[i + 1].publicKey)
            }
            check(chain.last().issuerX500Principal == chain.last().subjectX500Principal)
            chain.last().verify(chain.last().publicKey)
            val rootType = rootKindFor(chain.last())
            check(rootType != "unknown") { "Root certificate is not a Google trust root" }
            val privatePem = key.only("PrivateKey").text.toString()
            val raw = pem(privatePem)
            try {
                val pkcs8 = if (privatePem.contains("-----BEGIN PRIVATE KEY-----")) raw else {
                    check(privatePem.contains(if (algorithm == "RSA") "-----BEGIN RSA PRIVATE KEY-----" else "-----BEGIN EC PRIVATE KEY-----"))
                    // Reuse the certificate's AlgorithmIdentifier (including EC curve OID).
                    val spki = chain.first().publicKey.encoded
                    val sequenceBody = derBody(spki, 0)
                    val algorithmEnd = derEnd(spki, sequenceBody)
                    der(0x30, byteArrayOf(2, 1, 0) + spki.copyOfRange(sequenceBody, algorithmEnd) + der(4, raw))
                }
                val privateKey = KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(pkcs8))
                val signatureAlgorithm = if (algorithm == "RSA") "SHA256withRSA" else "SHA256withECDSA"
                val challenge = "KernelSU keybox pool key match".toByteArray(Charsets.US_ASCII)
                val signature = Signature.getInstance(signatureAlgorithm).run { initSign(privateKey); update(challenge); sign() }
                // 用 PublicKey 初始化，不用 Certificate 重载：RKP 箱的第一张证书是
                // keyUsage=keyCertSign 的 TEE CA 证书，`initVerify(Certificate)` 会按
                // keyUsage 判它不能验签，直接抛 InvalidKeyException("Wrong key usage")。
                // 2026-11-18 真机「可用 0 / 10」就是这里——箱子本身完全合格，是校验
                // 自己把它全否了。PrivateKey→PublicKey 的配对语义不变。
                val matched = runCatching {
                    Signature.getInstance(signatureAlgorithm).run {
                        initVerify(chain.first().publicKey)
                        update(challenge)
                        verify(signature)
                    }
                }.getOrDefault(false)
                if (!matched) throw Rejected("Private key does not match the certificate")
                if (pkcs8 !== raw) pkcs8.fill(0)
            } finally { raw.fill(0) }
            certificates += chain
            rootKinds += rootType
        }
        val digest = MessageDigest.getInstance("SHA-256")
        certificates.map { it.encoded }.sortedBy { Base64.encodeToString(it, Base64.NO_WRAP) }.forEach { digest.update(it) }
        val id = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        val writer = StringWriter()
        val serializer = Xml.newSerializer()
        serializer.setOutput(writer)
        fun emit(node: Node) {
            serializer.startTag(null, node.name)
            node.attrs.forEach { (name, value) ->
                // Downstream writers match algorithm="ec"/"ecdsa"/"rsa" literally;
                // validation already folded the value, so serialise the folded form
                // instead of preserving a legal-but-unmatched "ECDSA"/"RSA".
                val folded = if (node.name == "Key" && name == "algorithm") {
                    value.lowercase(java.util.Locale.ROOT)
                } else {
                    value
                }
                serializer.attribute(null, name, folded)
            }
            if (node.text.isNotBlank()) serializer.text(node.text.toString())
            node.children.forEach { emit(it) }
            serializer.endTag(null, node.name)
        }
        serializer.startTag(null, "AndroidAttestation")
        serializer.startTag(null, "NumberOfKeyboxes").text("1").endTag(null, "NumberOfKeyboxes")
        emit(box)
        serializer.endTag(null, "AndroidAttestation")
        serializer.flush()
        val safeModified = modified?.takeIf {
            it.matches(Regex("[A-Za-z]{3}, [0-9]{2} [A-Za-z]{3} [0-9]{4} [0-9]{2}:[0-9]{2}:[0-9]{2} GMT"))
        }
        // 同一份 keybox 里多条链必须挂在同一类 Google 根上；混根文档会被引擎按
        // 单条链分别判定，管理器直接拒绝，避免列表与引擎结论不一致。
        check(rootKinds.distinct().size == 1) { "One keybox mixes different trust roots" }
        return Candidate(id, sourceName, sourceUrl, System.currentTimeMillis(), safeModified,
            certificates.maxOf { it.notBefore.time }, certificates.minOf { it.notAfter.time }, keys.size,
            writer.toString().toByteArray(Charsets.UTF_8), rootKinds.first())
    }

    private fun pem(value: String): ByteArray {
        check(value.length <= 65_536)
        val body = value.lineSequence().filterNot { it.trim().startsWith("-----") }.joinToString("").filterNot { it.isWhitespace() }
        check(body.isNotEmpty() && body.all { it.isLetterOrDigit() && it.code < 128 || it in "+/=" })
        return Base64.decode(body, Base64.DEFAULT)
    }
    private fun derBody(bytes: ByteArray, offset: Int): Int {
        val length = bytes[offset + 1].toInt() and 255
        return offset + 2 + if (length < 128) 0 else (length and 127).also { check(it in 1..4) }
    }
    private fun derEnd(bytes: ByteArray, offset: Int): Int {
        val body = derBody(bytes, offset)
        val first = bytes[offset + 1].toInt() and 255
        var length = if (first < 128) first else 0
        if (first >= 128) for (i in offset + 2 until body) length = (length shl 8) or (bytes[i].toInt() and 255)
        return (body + length).also { check(it in body..bytes.size) }
    }
    private fun der(tag: Int, body: ByteArray): ByteArray {
        var length = body.size
        val octets = mutableListOf<Byte>()
        do { octets.add(0, length.toByte()); length = length ushr 8 } while (length > 0)
        val header = if (body.size < 128) byteArrayOf(body.size.toByte())
            else byteArrayOf((128 or octets.size).toByte()) + octets.toByteArray()
        return byteArrayOf(tag.toByte()) + header + body
    }

    data class LiveKeyboxState(
        val userManaged: Boolean,
        val sha256: String?,
        /** OMK 引擎真正读取的那份（`/data/misc/keystore/omk/keybox.xml`）的 sha256。 */
        val omkSha256: String? = null,
    )

    /**
     * Read-only state of the live carrier keybox. Used only to decide whether an
     * automatic update may replace a bundled/auto-managed box; a user-managed
     * marker or a different hash always wins and is left alone.
     */
    internal suspend fun liveKeyboxState(): LiveKeyboxState? = withContext(Dispatchers.IO) {
        val shell = runCatching { awaitRootShell() }.getOrNull() ?: return@withContext null
        if (!shell.isRoot) return@withContext null
        val out = runCatching {
            shell.newJob().add(
                """
                    if [ -f /data/adb/tricky_store/.keybox-user-managed ]; then echo managed=1; else echo managed=0; fi
                    if [ -f /data/adb/tricky_store/keybox.xml ]; then
                        sha=${'$'}(sha256sum /data/adb/tricky_store/keybox.xml 2>/dev/null | cut -d' ' -f1)
                        echo "sha=${'$'}sha"
                    else
                        echo sha=
                    fi
                    if [ -f /data/misc/keystore/omk/keybox.xml ]; then
                        omk=${'$'}(sha256sum /data/misc/keystore/omk/keybox.xml 2>/dev/null | cut -d' ' -f1)
                        echo "omk=${'$'}omk"
                    else
                        echo omk=
                    fi
                """.trimIndent(),
            ).exec().out
        }.getOrNull() ?: return@withContext null
        var managed = false
        var sha: String? = null
        var omkSha: String? = null
        for (line in out) {
            val text = line.trim()
            if (text == "managed=1") managed = true
            if (text.startsWith("sha=")) sha = text.removePrefix("sha=").takeIf { it.length == 64 }
            if (text.startsWith("omk=")) omkSha = text.removePrefix("omk=").takeIf { it.length == 64 }
        }
        LiveKeyboxState(managed, sha, omkSha)
    }

    /**
     * 对象级写入互斥（R-11）：carrier + OMK 整个事务同一时刻只允许一条路径在写。
     * 自动更新、手动签发、WebUI、KeyboxPoolDialog 最终都落到 [applyDetailed]，
     * 共享这一把锁。
     *
     * 注意：`kotlinx.coroutines.sync.Mutex` 不可重入。公开入口自己拿锁，内部只调用
     * `*Locked` 私有实现；不要在持锁代码里再调用公开入口。
     * 跨进程：每次 root shell 写入脚本都会先对引擎同一个锁文件
     * `/data/adb/tricky_store/.keybox-update.lock` 做 best-effort `flock`
     * （[crossProcessLockPrelude]），与引擎 `keybox-feed.sh` 的 `keybox_lock` 对齐；
     * 没有 flock/busybox 时退化为不锁（不阻断写入）。注意两次 shell 调用之间锁会释放，
     * 所以它保证的是“单次写不与引擎交错”，不是整个 carrier+OMK 事务的原子性。
     */
    internal suspend fun <T> withApplyLock(block: suspend () -> T): T = applyMutex.withLock { block() }

    private val applyMutex = Mutex()

    /** 与引擎 `keybox-feed.sh` 共用的跨进程锁文件。 */
    internal const val CROSS_PROCESS_LOCK = "/data/adb/tricky_store/.keybox-update.lock"

    /**
     * 生成一段 POSIX sh 前置片段：打开 fd 9 并尝试持有引擎同一把 flock。
     * 与 `keybox-feed.sh:keybox_lock` 的路径/fd 约定一致；工具不可用时直接返回，
     * 不阻断写入（best effort）。fd 9 在子 shell 退出时自动关闭并释放锁。
     */
    internal fun crossProcessLockPrelude(): String = buildString {
        append("{ exec 9>").append(shQuote(CROSS_PROCESS_LOCK)).append("; } 2>/dev/null || true\n")
        append("if command -v flock >/dev/null 2>&1; then\n")
        append("    flock -w 15 9 >/dev/null 2>&1 || flock -n 9 >/dev/null 2>&1 || true\n")
        append("else\n")
        append("    _xec_bb=\$(command -v busybox 2>/dev/null)\n")
        append("    [ -n \"\$_xec_bb\" ] || _xec_bb=/data/adb/ksu/bin/busybox\n")
        append("    [ -x \"\$_xec_bb\" ] || _xec_bb=/data/adb/xudc/bin/busybox\n")
        append("    if [ -n \"\$_xec_bb\" ]; then \"\$_xec_bb\" flock -w 15 9 >/dev/null 2>&1 || true; fi\n")
        append("fi\n")
    }

    /**
     * 密钥池「应用」入口（手动）；统一委托给 [applyDetailed]（真实 gate 复核 + 对象锁 +
     * carrier/OMK 两阶段写入）。拉取列表不会调用这里，也不会获得 root 或写 live 文件。
     */
    suspend fun apply(context: Context, candidate: Candidate): Boolean =
        applyDetailed(context, candidate) == null

    /**
     * 写入两条链路；返回 null 表示成功，否则返回固定失败码供 UI/日志定位：
     * `stale-candidate`、`gate:<reason>`（R-06 真实 boot gate 拒绝）、
     * `carrier:<stage>`（ta-enhanced / carrier 侧）或 `omk:<stage>`（OMK 引擎副本侧）。
     * 失败码里不含密钥、证书或命令输出。
     *
     * 为什么需要区分阶段：carrier 写成功、OMK 写失败时，若只回一个布尔值，
     * 下一次点击会看到 carrier 哈希已匹配而错误地报“已是最新”，引擎却仍拿着旧箱。
     *
     * R-06/R-07：事务内部自己再查一次真实 boot gate（默认 [KeyboxGate.evaluate]，
     * 单测可注入），任何调用方都无法绕过闸门直接写 carrier/OMK。
     * R-11：整个事务在 [withApplyLock] 内执行，carrier 与 OMK 不会来自不同箱子。
     */
    internal suspend fun applyDetailed(
        context: Context,
        candidate: Candidate,
        gate: suspend () -> KeyboxGate.Evaluation = { KeyboxGate.evaluate() },
    ): String? = withApplyLock {
        applyDetailedLocked(context, candidate, gate)
    }

    private suspend fun applyDetailedLocked(
        context: Context,
        candidate: Candidate,
        gate: suspend () -> KeyboxGate.Evaluation,
    ): String? {
        if (!candidate.isCurrent()) return "stale-candidate"
        val verdict = try {
            gate()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            KeyboxGate.Evaluation(KeyboxGate.Verdict.UNKNOWN, detail = "gate probe threw")
        }
        if (!verdict.allowed) return verdict.failureCode
        // 两条写入链的格式不同：
        // - `ta-enhanced keybox set-custom`（carrier）只吃 PKCS#8；
        // - OMK 1.3.0 的 keymint 导入器只吃 SEC1（带 named-curve 参数）。
        // 所以 EC-only 版本要算两份，不能拿 PKCS#8 去喂 OMK。
        val ecOnly = ecOnlyXml(candidate.bytes()) ?: candidate.bytes()
        applyBytesLocked(context, ecOnly)?.let { return "carrier:$it" }
        val ecOnlySec1 = ecOnlySec1Xml(candidate.bytes()) ?: ecOnly
        // carrier 的 keybox-omk.xml / OMK 真源一起更新，不能只写 live 让旧 EC-only 副本继续生效。
        installOmkCopyLocked(context, ecOnlySec1)?.let { return "omk:$it" }
        return null
    }

    /** 去掉 RSA 条目，只留 EC/ECDSA；没有 EC 条目时返回 null。 */
    internal fun ecOnlyXml(xml: ByteArray): ByteArray? {
        val text = xml.toString(Charsets.UTF_8)
        val ecOnly = if (!text.contains("algorithm=\"rsa\"")) {
            if (!text.contains("algorithm=\"ec")) return null
            text
        } else {
            val stripped = Regex("(?s)<Key\\s+algorithm=\"rsa\"[^>]*>.*?</Key>").replace(text, "")
            if (!stripped.contains("algorithm=\"ec")) return null
            stripped
        }
        return normalizeEcPrivateKey(ecOnly).toByteArray(Charsets.UTF_8)
    }

    /**
     * 剥掉 RSA 并把 EC 私钥统一成 OMK 1.3.0 能导入的 SEC1（带 named-curve
     * `[0] parameters`）；给 OMK 真源用。
     *
     * 云端池的 EC 私钥本来就是带参数的 SEC1，但随包/本地/用户导入的候选是
     * PKCS#8。OMK 的 keybox 导入器只调 `import_sec1_private_key`，收到 PKCS#8
     * 会退回旧箱或 AOSP 模板，所以这里不能只删 RSA，必须把 PKCS#8 还原成带曲线
     * 参数的 SEC1；反过来，缺参数的 SEC1 也要补回参数。
     */
    internal fun ecOnlySec1Xml(xml: ByteArray): ByteArray? {
        val text = xml.toString(Charsets.UTF_8)
        val ecOnly = if (!text.contains("algorithm=\"rsa\"")) {
            if (!text.contains("algorithm=\"ec")) return null
            text
        } else {
            val stripped = Regex("(?s)<Key\\s+algorithm=\"rsa\"[^>]*>.*?</Key>").replace(text, "")
            if (!stripped.contains("algorithm=\"ec")) return null
            stripped
        }
        return normalizeEcPrivateKeySec1(ecOnly).toByteArray(Charsets.UTF_8)
    }

    /**
     * 校验 carrier 侧 OMK 实际文件（`/data/adb/tricky_store/keybox-omk.xml`）本身是否合格，
     * 供健康检查在旧版 xudc 不支持 `keybox check` 时做兜底（R-04）。
     *
     * 复用候选校验同一套规则：单 `<Keybox>`、恰好一个 EC 条目（无 RSA）、私钥与叶证书
     * 配对、链签验/Google 根/全链有效期。这样“carrier 与 OMK 哈希相等但两者都是坏文件
     * （或都是 PKCS#8）”不会被误判成一致。不联网做吊销检查（在线吊销由 ta-enhanced
     * validate 对 live 箱子负责）。
     */
    internal fun validateOmkCarrierXml(raw: ByteArray): Boolean = runCatching {
        if (raw.isEmpty() || raw.size > MAX_BYTES) return false
        val root = parse(raw)
        check(root.name == "AndroidAttestation")
        val boxes = root.children.filter { it.name == "Keybox" }
        check(boxes.size == 1)
        val box = boxes.first()
        val keys = box.children.filter { it.name == "Key" }
        check(keys.size == 1)
        val algorithm = keys.first().attrs["algorithm"].orEmpty().lowercase(java.util.Locale.ROOT)
        check(algorithm == "ec" || algorithm == "ecdsa")
        validate(box, "omk", "omk", null)
        true
    }.getOrDefault(false)

    /**
     * 云端池里的 EC 私钥是 SEC1（`BEGIN EC PRIVATE KEY`），而 `ta-enhanced keybox
     * set-custom` 的导入路径只接受 PKCS#8；`keybox-omk.xml` 的长期回退箱已经由
     * 打包流程转成 PKCS#8，云端 feed 没转。这里用第一张证书的 SubjectPublicKeyInfo
     * 拼出 PKCS#8 外壳，避免“私钥存在但无法匹配”导致整个 Apply 失败。
     */
    private fun normalizeEcPrivateKey(xml: String): String {
        val keyBlock = Regex("(?s)<Key\\s+algorithm=\"ec(?:dsa)?\">.*?</Key>").find(xml) ?: return xml
        val privateKey = Regex("(?s)(<PrivateKey[^>]*>)(.*?)(</PrivateKey>)").find(keyBlock.value) ?: return xml
        val pemText = privateKey.groupValues[2]
        if (pemText.contains("BEGIN PRIVATE KEY") || !pemText.contains("BEGIN EC PRIVATE KEY")) return xml
        val certificate = Regex("(?s)<Certificate\\s+[^>]*>(.*?)</Certificate>").find(keyBlock.value) ?: return xml
        return runCatching {
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(pem(certificate.groupValues[1]).inputStream()) as X509Certificate
            val sec1 = stripEcParameters(pem(pemText))
            val spki = cert.publicKey.encoded
            val sequenceBody = derBody(spki, 0)
            val algorithmEnd = derEnd(spki, sequenceBody)
            val pkcs8 = der(
                0x30,
                byteArrayOf(2, 1, 0) +
                    spki.copyOfRange(sequenceBody, algorithmEnd) +
                    der(4, sec1),
            )
            val wrapped = "-----BEGIN PRIVATE KEY-----\n" +
                Base64.encodeToString(pkcs8, Base64.NO_WRAP).chunked(64).joinToString("\n") +
                "\n-----END PRIVATE KEY-----"
            xml.replace(privateKey.value, privateKey.groupValues[1] + "\n" + wrapped + "\n" + privateKey.groupValues[3])
        }.getOrDefault(xml)
    }

    /**
     * SEC1 `ECPrivateKey` 里的 `[0] parameters` 是可选项；OMK 1.3.0 的导入器
     * 对带内嵌曲线的 PKCS#8 会报 `failed to import EC private key: DER INTEGER`。
     * Python/OpenSSL 走 PKCS#8 序列化时会把这段参数移到外层 AlgorithmIdentifier，
     * 内层 SEC1 只留 version/privateKey/[1] publicKey。这里照做：重建 SEC1
     * SEQUENCE，去掉 `A0 0A 06 08 2A 86 48 CE 3D 03 01 07`。
     */
    private fun stripEcParameters(sec1: ByteArray): ByteArray {
        val marker = byteArrayOf(
            0xA0.toByte(), 0x0A, 0x06, 0x08, 0x2A, 0x86.toByte(), 0x48,
            0xCE.toByte(), 0x3D, 0x03, 0x01, 0x07,
        )
        val bodyStart = derBody(sec1, 0)
        val bodyEnd = derEnd(sec1, 0)
        val body = sec1.copyOfRange(bodyStart, bodyEnd)
        val index = body.indices.firstOrNull { candidate ->
            candidate + marker.size <= body.size &&
                marker.indices.all { body[candidate + it] == marker[it] }
        }
        if (index == null) return sec1
        val cleaned = body.copyOfRange(0, index) + body.copyOfRange(index + marker.size, body.size)
        return der(0x30, cleaned)
    }

    /**
     * 把 EC 私钥统一成 OMK 要求的 SEC1：`ECPrivateKey` 必须带 `[0] parameters`
     * （named-curve OID）。PKCS#8 输入取内层 SEC1 并按叶证书 SPKI 补回曲线参数；
     * 带参数的 SEC1 原样保留。
     */
    private fun normalizeEcPrivateKeySec1(xml: String): String {
        val keyBlock = Regex("(?s)<Key\\s+algorithm=\"ec(?:dsa)?\">.*?</Key>").find(xml) ?: return xml
        val privateKey = Regex("(?s)(<PrivateKey[^>]*>)(.*?)(</PrivateKey>)").find(keyBlock.value) ?: return xml
        val pemText = privateKey.groupValues[2]
        val isPkcs8 = pemText.contains("BEGIN PRIVATE KEY")
        val isSec1 = pemText.contains("BEGIN EC PRIVATE KEY")
        if (!isPkcs8 && !isSec1) return xml
        val certificate = Regex("(?s)<Certificate\\s+[^>]*>(.*?)</Certificate>").find(keyBlock.value) ?: return xml
        return runCatching {
            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(pem(certificate.groupValues[1]).inputStream()) as X509Certificate
            val encoded = pem(pemText)
            val sec1 = if (isPkcs8) sec1FromPkcs8(encoded, cert) else withCurveParameters(encoded, cert)
            if (sec1.contentEquals(encoded)) return@runCatching xml
            val wrapped = "-----BEGIN EC PRIVATE KEY-----\n" +
                Base64.encodeToString(sec1, Base64.NO_WRAP).chunked(64).joinToString("\n") +
                "\n-----END EC PRIVATE KEY-----"
            xml.replace(privateKey.value, privateKey.groupValues[1] + "\n" + wrapped + "\n" + privateKey.groupValues[3])
        }.getOrDefault(xml)
    }

    /** 从 PKCS#8 PrivateKeyInfo 取出内层 ECPrivateKey，并保证带 `[0] parameters`。 */
    private fun sec1FromPkcs8(pkcs8: ByteArray, cert: X509Certificate): ByteArray {
        val contentStart = derBody(pkcs8, 0)
        val afterVersion = derEnd(pkcs8, contentStart)
        val afterAlgorithm = derEnd(pkcs8, afterVersion)
        val keyStart = derBody(pkcs8, afterAlgorithm)
        val keyEnd = derEnd(pkcs8, afterAlgorithm)
        return withCurveParameters(pkcs8.copyOfRange(keyStart, keyEnd), cert)
    }

    /** 给 SEC1 `ECPrivateKey` 补上 `[0] parameters`；已有参数时原样返回。 */
    private fun withCurveParameters(sec1: ByteArray, cert: X509Certificate): ByteArray {
        val bodyStart = derBody(sec1, 0)
        val bodyEnd = derEnd(sec1, 0)
        val keyEnd = derEnd(sec1, derEnd(sec1, bodyStart))
        if (keyEnd < bodyEnd && (sec1[keyEnd].toInt() and 0xFF) == 0xA0) return sec1
        val params = curveParameters(cert)
        return der(0x30, sec1.copyOfRange(bodyStart, keyEnd) + params + sec1.copyOfRange(keyEnd, bodyEnd))
    }

    /** 叶证书 SubjectPublicKeyInfo 里 id-ecPublicKey 之后的曲线 OID，包成 `[0] EXPLICIT`。 */
    private fun curveParameters(cert: X509Certificate): ByteArray {
        val spki = cert.publicKey.encoded
        val algorithmStart = derBody(spki, 0)
        val algorithmEnd = derEnd(spki, algorithmStart)
        val algorithmBody = derBody(spki, algorithmStart)
        val keyTypeEnd = derEnd(spki, algorithmBody)
        check(keyTypeEnd < algorithmEnd) { "EC certificate has no named-curve parameter" }
        return der(0xA0, spki.copyOfRange(keyTypeEnd, algorithmEnd))
    }

    /**
     * carrier 写入（EC-only PKCS#8）：只由 [applyDetailedLocked] 在 gate 复核后调用。
     * 以前暴露的 `applyBytes` 入口没有 gate 复核且无人调用（审计 M-6），已删除。
     */
    private suspend fun applyBytesLocked(context: Context, xml: ByteArray): String? = withContext(Dispatchers.IO) {
        val shell = awaitRootShell()
        if (!shell.isRoot) return@withContext "no-root"
        val file = runCatching { File.createTempFile("keybox_pool_", ".xml", context.cacheDir) }
            .getOrNull() ?: return@withContext "temp-file"
        try {
            val prepared = runCatching {
                file.setReadable(false, false) && file.setWritable(false, false) &&
                    file.setReadable(true, true) && file.setWritable(true, true) &&
                    run { file.writeBytes(xml); true }
            }.getOrDefault(false)
            if (!prepared) return@withContext "temp-file"
            // Import API handles validation, backup, atomic write and mode 0600.
            // Suppress all daemon output: never render/log upstream text or private material.
            // Only fixed `stage=...` markers may leave the script, so the caller can say
            // *which* step failed without exposing keybox bytes.
            val script = buildString {
                append("(\n")
                append(crossProcessLockPrelude())
                append(taResolveShell())
                append("if [ -z \"\$tool\" ]; then echo \"stage=ta-missing\"; exit 20; fi\n")
                append("command -v timeout >/dev/null 2>&1 || { echo \"stage=no-timeout\"; exit 19; }\n")
                append("previous=\$(timeout 15 \"\$tool\" config get keybox.enabled 2>/dev/null) || { echo \"stage=config-get\"; exit 21; }\n")
                append("case \"\$previous\" in true|false) ;; *) echo \"stage=config-invalid\"; exit 22 ;; esac\n")
                append("timeout 15 \"\$tool\" config set keybox.enabled false >/dev/null 2>&1 || { echo \"stage=config-set-off\"; exit 23; }\n")
                append("if timeout 60 \"\$tool\" keybox set-custom ${shQuote(file.absolutePath)} >/dev/null 2>&1; then\n")
                append("    mkdir -p /data/adb/tricky_store 2>/dev/null\n")
                append("    : > /data/adb/tricky_store/.keybox-user-managed 2>/dev/null || { echo \"stage=marker\"; exit 24; }\n")
                append("    exit 0\n")
                append("fi\n")
                // 失败要把 keybox.enabled 还原；成功则保持 false，防止 ta-enhanced 自己的
                // 后台换箱任务把用户刚签发的箱子覆盖掉（它不看 .keybox-user-managed）。
                append("timeout 15 \"\$tool\" config set keybox.enabled \"\$previous\" >/dev/null 2>&1\n")
                append("echo \"stage=set-custom\"\n")
                append("exit 25\n")
                append(")\n")
            }
            val stage = runShellStage(shell, script) ?: return@withContext "job"
            if (stage.isEmpty()) null else stage
        } finally { file.delete() }
    }

    /**
     * 把 EC-only 箱子直接落到 OMK 的真源，并同步 carrier 的 `keybox-omk.xml`。
     * 只由 [applyDetailedLocked] 在 gate 复核后调用；以前公开的 `installOmkCopy`
     * 无 gate 且无人调用（审计 M-6/L-1），已删除。
     */
    private suspend fun installOmkCopyLocked(context: Context, xml: ByteArray): String? = withContext(Dispatchers.IO) {
        val shell = awaitRootShell()
        if (!shell.isRoot) return@withContext "no-root"
        val file = runCatching { File.createTempFile("keybox_omk_", ".xml", context.cacheDir) }
            .getOrNull() ?: return@withContext "temp-file"
        try {
            val prepared = runCatching {
                file.setReadable(false, false) && file.setWritable(false, false) &&
                    file.setReadable(true, true) && file.setWritable(true, true) &&
                    run { file.writeBytes(xml); true }
            }.getOrDefault(false)
            if (!prepared) return@withContext "temp-file"
            val script = buildString {
                append("(\n")
                append(crossProcessLockPrelude())
                append("src=${shQuote(file.absolutePath)}\n")
                append("carrier=/data/adb/tricky_store/keybox-omk.xml\n")
                append("target=/data/misc/keystore/omk/keybox.xml\n")
                append("mkdir -p /data/misc/keystore/omk 2>/dev/null || { echo \"stage=mkdir\"; exit 31; }\n")
                append("cp -f \"\$src\" \"\$carrier\" || { echo \"stage=cp-carrier\"; exit 32; }\n")
                append("chmod 644 \"\$carrier\" || { echo \"stage=chmod-carrier\"; exit 33; }\n")
                append("tmp=/data/misc/keystore/omk/.keybox.xml.tmp.\$\$\n")
                append("cp -f \"\$src\" \"\$tmp\" || { echo \"stage=cp-tmp\"; exit 34; }\n")
                append("chown 1017:1017 \"\$tmp\" || { rm -f \"\$tmp\"; echo \"stage=chown\"; exit 35; }\n")
                append("chmod 0600 \"\$tmp\" || { rm -f \"\$tmp\"; echo \"stage=chmod\"; exit 36; }\n")
                append("mv -f \"\$tmp\" \"\$target\" || { rm -f \"\$tmp\"; echo \"stage=mv\"; exit 37; }\n")
                append("exit 0\n")
                append(")\n")
            }
            val stage = runShellStage(shell, script) ?: return@withContext "job"
            if (stage.isEmpty()) null else stage
        } finally { file.delete() }
    }

    /**
     * Run a fixed shell script and return the `stage=...` token it printed on failure.
     * Returns `""` on success and `null` when the job could not be observed at all.
     * Never returns command output beyond our own fixed stage marker.
     */
    private fun runShellStage(shell: Shell, script: String): String? {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val result = runCatching { shell.newJob().add(script).to(out, err).exec() }.getOrNull()
            ?: return null
        if (result.isSuccess) return ""
        val marker = (out + err).asReversed().firstOrNull { it.trim().startsWith("stage=") }
        return marker?.trim()?.removePrefix("stage=")?.takeIf { it.isNotEmpty() } ?: "job"
    }
}
