package me.weishu.kernelsu.ui.screen.settings

import android.os.Build
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Date

/**
 * 现场取硬件证明：生成带 attestation challenge 的密钥，解析证书里的 KeyDescription。
 *
 * 首页健康度（R-08）需要把「一次真实验证」纳入判断，但每次 Home 刷新都去 KeyStore
 * 生成/删除密钥会明显拖慢刷新并反复打扰 KeyMint；因此提供 [probeCached]：进程内缓存
 * 90 秒，手动诊断（设置页按钮）仍走 [probe] 强制取最新结果并刷新缓存。
 */
object TeeAttestation {

    private const val ALIAS = "xec_tee_probe"
    private const val KEY_DESCRIPTION_OID = "1.3.6.1.4.1.11129.2.1.17"
    internal const val CACHE_TTL_MS = 90_000L
    private const val CHALLENGE_BYTES = 32

    // 与 KeyboxPoolRepository / 引擎侧 roots/{google,google_rkp}.pem 完全相同的
    // SubjectPublicKeyInfo（DER 的 base64）。根信任只认链末证书公钥的精确字节；
    // Subject DN 只用于展示，绝不能作为"Google 根"的判据（S-2）。
    internal const val GOOGLE_ROOT_SPKI =
        "MIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEAr7bHgiuxpwHsK7Qui8xUFmOr75gvMsd/dTEDDJdSSxtf6An7xyqpRR90PL2abxM1dEqlXnf2tqw1Ne4Xwl5jlRfdnJLmN0pTy/4lj4/7tv0Sk3iiKkypnEUtR6WfMgH0QZfKHM1+di+y9TFRtv6y//0rb+T+W8a9nsNL/ggjnar86461qO0rOs2cXjp3kOG1FEJ5MVmFmBGtnrKpa73XpXyTqRxB/M0n1n/W9nGqC4FSYa04T6N5RIZGBN2z2MT5IKGbFlbC8UrW0DxW7AYImQQcHtGl/m00QLVWutHQoVJYnFPlXTcHYvASLu+RhhsbDmxMgJJ0mcDpvsC4PjvB+TxywElgS70vE0XmLD+OJtvsBslHZvPBKCOdT0MS+tgSOIfga+z1Z1g7+DVagf7quvmag8jfPioyKvxnK/EgsTUVi2ghzq8wm27ud/mIM7AY2qEORR8Go3TVB4HzWQgpZrt3i5MIlCaY504LzSRiigHCzAPlHws+W0rB5N+er5/2pJKnfBSDiCiFAVtCLOZ7gLiMm0jhO2B6tUXHI/+MRPjy02i59lINMRRev56GKtcd9qO/0kUJWdZTdA2XoS82ixPvZtXQpUpuL12ab+9EaDK8Z4RHJYYfCT3Q5vNAXaiWQ+8PTWm2QgBR/bkwSWc+NpUFgNPN9PvQi8WEg5UmAGMCAwEAAQ=="
    internal const val GOOGLE_RKP_ROOT_SPKI =
        "MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAEI9ojcU7fPlsFCjxy6IRqzgeOoK0b+YsV9FPQywiyw8EQRTkJ9u3qwfnI4DGoSLlBqClTXJfgfCcZvs60FikNMHnu4fkRzObfgDkU2KNXezT9/RQ+XvNslxPHrHCowhGr"

    internal const val ROOT_KIND_GOOGLE = "google"
    internal const val ROOT_KIND_GOOGLE_RKP = "google_rkp"
    internal const val ROOT_KIND_UNKNOWN = "unknown"

    // java.util.Base64（minSdk 31）而不是 android.util.Base64：纯 JVM 单测可直接调用
    // rootKindForSpki，不需要 Robolectric。
    private val googleRootSpkiBytes: ByteArray by lazy { Base64.getDecoder().decode(GOOGLE_ROOT_SPKI) }
    private val googleRkpRootSpkiBytes: ByteArray by lazy { Base64.getDecoder().decode(GOOGLE_RKP_ROOT_SPKI) }

    /** 进程内证明结果缓存（纯逻辑，便于单测 TTL 与时钟回退）。 */
    internal class AttestationCache(private val ttlMs: Long = CACHE_TTL_MS) {
        private var cached: Result? = null
        private var cachedAtMs: Long = 0L
        private var generation: Long = 0L

        @Synchronized
        fun get(nowMs: Long): Result? {
            val value = cached ?: return null
            return value.takeIf { nowMs - cachedAtMs in 0..ttlMs }
        }

        @Synchronized
        fun put(nowMs: Long, value: Result) {
            cached = value
            cachedAtMs = nowMs
        }

        @Synchronized
        fun clear() {
            cached = null
            cachedAtMs = 0L
            generation++
        }

        /** 清理代数：在途探测若跨过一次 [clear]，其结果不能再写回缓存。 */
        @Synchronized
        fun generation(): Long = generation

        @Synchronized
        fun putIfGeneration(nowMs: Long, value: Result, expectedGeneration: Long): Boolean {
            if (generation != expectedGeneration) return false
            cached = value
            cachedAtMs = nowMs
            return true
        }

        /** 缓存写入时间（elapsedRealtime 毫秒）；没有缓存时为 null。 */
        @Synchronized
        fun timestampMs(): Long? = if (cached != null) cachedAtMs else null
    }

    private val cache = AttestationCache(CACHE_TTL_MS)
    private val probeLock = Mutex()

    /** 清空进程内证明缓存：修复 / 换箱 / 手动重新探测后必须让下一次刷新重新挑战。 */
    fun clear() {
        cache.clear()
    }

    /** 缓存写入的 elapsedRealtime 时间戳；null = 当前没有缓存（L-3 诊断用）。 */
    fun cacheTimestampMs(): Long? = cache.timestampMs()

    /** 当前缓存年龄（毫秒）；无缓存或时钟回退返回 null。 */
    fun cacheAgeMs(nowMs: Long = SystemClock.elapsedRealtime()): Long? {
        val at = cache.timestampMs() ?: return null
        return (nowMs - at).takeIf { it in 0..CACHE_TTL_MS }
    }

    /** KeyDescription 的 SecurityLevel 枚举。 */
    object Level {
        const val SOFTWARE = KeyDescription.Level.SOFTWARE
        const val TEE = KeyDescription.Level.TEE
        const val STRONGBOX = KeyDescription.Level.STRONGBOX
        const val UNKNOWN = KeyDescription.Level.UNKNOWN
    }

    /** verifiedBootState 枚举（AOSP VerifiedBootState）。 */
    object BootState {
        const val VERIFIED = KeyDescription.BootState.VERIFIED
        const val SELF_SIGNED = KeyDescription.BootState.SELF_SIGNED
        const val UNVERIFIED = KeyDescription.BootState.UNVERIFIED
        const val FAILED = KeyDescription.BootState.FAILED
        const val UNKNOWN = KeyDescription.BootState.UNKNOWN
    }

    data class Result(
        val ok: Boolean,
        val backend: String,
        val securityLevel: Int,
        val keymasterLevel: Int,
        val verifiedBootState: Int,
        val deviceLocked: Boolean?,
        val osVersion: Int?,
        val osPatchLevel: Int?,
        val chainSize: Int,
        val chainSubjects: List<String>,
        val googleRoot: Boolean,
        val error: String?,
        /** 本次随机 challenge 是否与 KeyDescription 里的 attestationChallenge 逐字节一致。 */
        val challengeMatched: Boolean = false,
        /** 链末证书公钥 SPKI 是否精确等于 Google 根（RSA 或 RKP）之一。 */
        val rootSpkiMatched: Boolean = false,
        /** 整条链签名 / issuer-subject 连续性 / 根自签（或根 SPKI 钉扎）是否通过。 */
        val chainVerified: Boolean = false,
    ) {
        val levelText: String
            get() = when (securityLevel) {
                Level.SOFTWARE -> "Software attestation"
                Level.TEE -> "TEE"
                Level.STRONGBOX -> "StrongBox"
                else -> "Unknown"
            }

        val bootText: String
            get() = when (verifiedBootState) {
                BootState.VERIFIED -> "Verified"
                BootState.SELF_SIGNED -> "Self-signed"
                BootState.UNVERIFIED -> "Unverified (unlocked)"
                BootState.FAILED -> "Verification failed"
                else -> "Unknown"
            }
    }

    /**
     * 现场要一张硬件证明（强制取最新结果并更新缓存）。TEE（EC）先试；TEE 不可用再试
     * StrongBox —— 有些机器把两类密钥库挂在不同的 KeyMint 实例上，一个坏另一个还好。
     */
    suspend fun probe(): Result = withContext(Dispatchers.IO) {
        probeLock.withLock {
            val generation = cache.generation()
            probeFresh().also { cache.putIfGeneration(SystemClock.elapsedRealtime(), it, generation) }
        }
    }

    /**
     * 健康度刷新用的缓存探针：90 秒内直接复用上一次证明结果，过期后才重新挑战。
     * 并发调用由 [probeLock] 合并，避免 Home 多次刷新同时生成密钥。
     */
    suspend fun probeCached(): Result = withContext(Dispatchers.IO) {
        cache.get(SystemClock.elapsedRealtime())?.let { return@withContext it }
        probeLock.withLock {
            cache.get(SystemClock.elapsedRealtime())?.let { return@withLock it }
            val generation = cache.generation()
            probeFresh().also { cache.putIfGeneration(SystemClock.elapsedRealtime(), it, generation) }
        }
    }

    private fun probeFresh(): Result {
        val tee = tryProbe(strongBox = false)
        if (tee.ok) return tee
        val sb = tryProbe(strongBox = true)
        return when {
            sb.ok -> sb
            // 两次都失败：把 TEE 的报错留下（StrongBox 多半只是"这台机器没有"）。
            tee.error?.contains("StrongBox", ignoreCase = true) == true -> sb
            else -> tee
        }
    }

    private fun tryProbe(strongBox: Boolean): Result = try {
        // 本次挑战只生成一次：既传给 KeyGenParameterSpec，也用于和证书里的
        // attestationChallenge 逐字节比对（重放的旧证书无法匹配随机挑战）。
        val challenge = ByteArray(CHALLENGE_BYTES).also { SecureRandom().nextBytes(it) }
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAttestationChallenge(challenge)
            .apply { if (strongBox) setIsStrongBoxBacked(true) }
            .build()
        kpg.initialize(spec)
        kpg.generateKeyPair()
        val chain = try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getCertificateChain(ALIAS) as? Array<*>)
                ?.filterIsInstance<X509Certificate>()
                .orEmpty()
        } finally {
            runCatching {
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS)
            }
        }
        parse(strongBox, chain, challenge)
    } catch (e: StrongBoxUnavailableException) {
        failure(strongBox, "This device has no StrongBox (${e.javaClass.simpleName})")
    } catch (e: Throwable) {
        failure(strongBox, "${e.javaClass.simpleName}: ${e.message ?: "无错误信息"}")
    }

    private fun failure(strongBox: Boolean, reason: String) = Result(
        ok = false,
        backend = if (strongBox) "StrongBox" else "TEE",
        securityLevel = Level.UNKNOWN,
        keymasterLevel = Level.UNKNOWN,
        verifiedBootState = BootState.UNKNOWN,
        deviceLocked = null,
        osVersion = null,
        osPatchLevel = null,
        chainSize = 0,
        chainSubjects = emptyList(),
        googleRoot = false,
        error = reason,
        challengeMatched = false,
        rootSpkiMatched = false,
        chainVerified = false,
    )

    /**
     * 纯解析/验证入口（internal 便于 JVM 单测注入固定证书链）。
     *
     * [ok] 只表示"拿到并解析出一条本次挑战匹配、签名链成立的结果"；根是否钉在
     * Google SPKI 上单独用 [Result.googleRoot]/[Result.rootSpkiMatched] 表达，
     * 这样健康度才能给出 `PROOF_ROOT_UNTRUSTED` 而不是笼统的失败。
     */
    internal fun parse(
        strongBox: Boolean,
        chain: List<X509Certificate>,
        expectedChallenge: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
    ): Result {
        if (chain.isEmpty()) return failure(strongBox, "keystore returned no certificate chain")
        val leaf = chain.first()
        val desc = readKeyDescription(leaf)
        val subjects = chain.mapNotNull { it.subjectX500Principal?.name }
        val rootKind = chain.last().publicKey?.encoded?.let { rootKindForSpki(it) } ?: ROOT_KIND_UNKNOWN
        val rootSpkiMatched = rootKind != ROOT_KIND_UNKNOWN
        val chainVerified = verifyChain(chain, nowMs)
        val challengeMatched = challengeMatches(expectedChallenge, desc?.challenge)
        val error = when {
            desc == null ->
                "No KeyDescription extension in the certificate (1.3.6.1.4.1.11129.2.1.17): " +
                    "this certificate was not signed by a hardware keystore"
            !challengeMatched ->
                "Attestation challenge mismatch: missing or different from this probe (possible replay)"
            !chainVerified ->
                "Certificate chain verification failed: signature, issuer/subject continuity or root self-signature is invalid"
            else -> null
        }
        return Result(
            ok = error == null,
            backend = if (strongBox) "StrongBox" else "TEE",
            securityLevel = desc?.securityLevel ?: Level.UNKNOWN,
            keymasterLevel = desc?.keymasterLevel ?: Level.UNKNOWN,
            verifiedBootState = desc?.verifiedBootState ?: BootState.UNKNOWN,
            deviceLocked = desc?.deviceLocked,
            osVersion = desc?.osVersion,
            osPatchLevel = desc?.osPatchLevel,
            chainSize = chain.size,
            chainSubjects = subjects,
            googleRoot = rootSpkiMatched,
            error = error,
            challengeMatched = challengeMatched,
            rootSpkiMatched = rootSpkiMatched,
            chainVerified = chainVerified,
        )
    }

    // ------------------------------------------------------------------ 纯验证逻辑（可单测）

    /**
     * 只按链末证书公钥 SPKI 判定根类型：`google` / `google_rkp` / `unknown`。
     * Subject DN 字符串（哪怕含 `O=Google`）不参与任何信任判断。
     */
    internal fun rootKindForSpki(spki: ByteArray): String = when {
        MessageDigest.isEqual(spki, googleRootSpkiBytes) -> ROOT_KIND_GOOGLE
        MessageDigest.isEqual(spki, googleRkpRootSpkiBytes) -> ROOT_KIND_GOOGLE_RKP
        else -> ROOT_KIND_UNKNOWN
    }

    /**
     * 常量时间比较本次随机 challenge 与 KeyDescription 解析出的 challenge。
     * 任一侧缺失/为空都返回 false（旧证书没有 challenge 时绝不能通过）。
     */
    internal fun challengeMatches(expected: ByteArray, actual: ByteArray?): Boolean {
        if (expected.isEmpty() || actual == null || actual.isEmpty()) return false
        return MessageDigest.isEqual(expected, actual)
    }

    /**
     * 验证证书链（顺序：leaf → intermediate(s) → root）：
     *  - 至少 2 张证书，且全部在有效期内；
     *  - 每张证书 issuer DN == 下一张 subject DN，且能用下一张公钥验签；
     *  - 链末根必须自签（issuer==subject 且自验签通过）；若根公钥钉在 Google
     *    SPKI 上，则按信任锚公钥直接信任（允许非自签的钉扎根）。
     */
    internal fun verifyChain(
        chain: List<X509Certificate>,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (chain.size < 2) return false
        val now = Date(nowMs)
        for (cert in chain) {
            if (runCatching { cert.checkValidity(now) }.isFailure) return false
        }
        for (i in 0 until chain.lastIndex) {
            val child = chain[i]
            val issuer = chain[i + 1]
            if (child.issuerX500Principal != issuer.subjectX500Principal) return false
            if (runCatching { child.verify(issuer.publicKey) }.isFailure) return false
        }
        val root = chain.last()
        val selfSigned = root.issuerX500Principal == root.subjectX500Principal &&
            runCatching { root.verify(root.publicKey) }.isSuccess
        if (selfSigned) return true
        return rootKindForSpki(root.publicKey.encoded) != ROOT_KIND_UNKNOWN
    }

    // ------------------------------------------------------------------ KeyDescription

    /**
     * 从叶子证书里取出 KeyDescription。解析本体在 [KeyDescription]（纯 Kotlin，可单测）。
     *
     * `getExtensionValue()` 返回的是 **DER OCTET STRING 包着 KeyDescription**（X.509
     * 扩展的规矩），所以要先剥一层 OCTET STRING 再交给解析器。
     */
    private fun readKeyDescription(cert: X509Certificate): KeyDescription.Parsed? = try {
        val raw = cert.getExtensionValue(KEY_DESCRIPTION_OID) ?: return null
        val octets = KeyDescription.unwrapOctetString(raw) ?: return null
        KeyDescription.parse(octets)
    } catch (_: Throwable) {
        null
    }

    /** 给 UI 用的一句话结论。 */
    fun summary(result: Result, keyboxTrusted: Boolean?): String {
        if (!result.ok) return "Cannot get hardware attestation: ${result.error ?: "未知原因"}"
        val teePart = when (result.securityLevel) {
            Level.SOFTWARE -> "Software attestation (TEE not involved)"
            Level.TEE -> "Hardware TEE attestation"
            Level.STRONGBOX -> "StrongBox attestation"
            else -> "Unknown security level"
        }
        val kb = when (keyboxTrusted) {
            true -> "keybox trusted"
            false -> "keybox untrusted/invalid"
            null -> "keybox unknown"
        }
        val boot = when (result.verifiedBootState) {
            BootState.VERIFIED -> "Locked"
            BootState.UNVERIFIED, BootState.SELF_SIGNED -> "Bootloader reported unlocked"
            BootState.FAILED -> "Verification failed"
            else -> "Lock state unknown"
        }
        val proofPart = when {
            result.error != null -> "Attestation failed: ${result.error}"
            !result.challengeMatched -> "challenge not matched (possible replay)"
            !result.chainVerified -> "Certificate chain signature check failed"
            !result.rootSpkiMatched || !result.googleRoot -> "Root SPKI is not in the Google pinned set"
            else -> null
        }
        return listOfNotNull(teePart, boot, kb, proofPart).joinToString(" · ")
    }

    /** 只用于日志/诊断面板，判断当前系统版本是否支持我们探测的属性。 */
    fun apiLevel(): Int = Build.VERSION.SDK_INT
}
