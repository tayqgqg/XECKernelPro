package me.weishu.kernelsu.ui.screen.settings

import android.content.Context
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.R
import me.weishu.kernelsu.ksuApp
import me.weishu.kernelsu.ui.screen.tools.KeyboxPoolRepository
import me.weishu.kernelsu.ui.util.KeyboxCloudIssue
import me.weishu.kernelsu.ui.util.TeeEngineHealth
import me.weishu.kernelsu.ui.util.awaitRootShell
import me.weishu.kernelsu.ui.util.getKsuDaemonPath
import me.weishu.kernelsu.ui.util.shQuote
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** TEE / 密钥库体检：引擎、keybox 校验、锁态、拦截模式。只读。 */
object TeeDiagnostics {

    private const val TS = "/data/adb/tricky_store"
    private const val SEC = "/data/adb/.xudc_secure"
    private const val LOG = "$SEC/ta-enhanced/logs/main.log"
    private const val OMK_TARGET = "/data/misc/keystore/omk/keybox.xml"
    private const val OMK_CARRIER = "$TS/keybox-omk.xml"
    private const val LIVE_KEYBOX = "$TS/keybox.xml"


    private val injectionProbe = TeeEngineHealth.injectionProbe

    /**
     * 引擎可能落地的位置：**内置那份在最前面**。
     *
     * 2026-11-11 产品裁定：管理器随包分发的内置引擎优先，`/data/adb/modules` 下的
     * 副本一律让位。检测顺序必须跟着这个优先级走，否则 UI 会把外部副本当成"当前
     * 引擎"，后续动作（重启 / 一键修复）全都打到那份不会运行的副本上。
     */
    private val ENGINE_DIRS = listOf(
        "/data/adb/ksu/builtin/tricky_store",
        "/data/adb/modules/tricky_store",
        "/data/adb/modules/.tricky_store",
    )

    /** 厂商真修复工具（RKP 重签）的候选路径。没有它就只能软件伪造，见 [realRepairTool]。 */
    private val RKP_TOOLS = listOf(
        "/vendor/bin/KmInstallKeybox",
        "/vendor/bin/km_install_keybox",
        "/system_ext/bin/KmInstallKeybox",
    )

    /**
     * 能验证「live → carrier OMK → OMK 真源」一致性的 xudc 候选。
     *
     * 随 APK 的 `libxeccli.so` 排第一：它跟管理器同一版本，最可能带 `keybox check`；
     * `/data/adb/xudc` 是开机实际跑的那份（可能比 APK 旧），后面两条是历史/备用布局。
     * 旧 xudc 没有该子命令时脚本会输出 `OMK_XC=unsupported`，退回哈希 + 本地校验。
     */
    private val XUDC_CANDIDATES = listOf(
        "/data/adb/xudc",
        "/data/adb/xudc/bin/xudc",
        "/data/adb/ksu/bin/xudc",
    )

    data class KeyboxReport(
        val ok: Boolean,
        val deviceId: String?,
        val notAfter: String?,
        val rootType: String?,
        val validityOk: Boolean?,
        val chainValid: Boolean?,
        val revocation: String?,
        val keyCount: Int,
        val errors: List<String>,
    )

    data class Snapshot(
        val engineDir: String?,
        val engineEnabled: Boolean,
        val enginePid: Int,
        /** keystore2 的 maps 里是否已有 OMY inject：目录被删/模块被卸后，旧注入仍会残留到进程重启。 */
        val engineInjected: Boolean?,
        val daemonBinary: Boolean,
        val daemonPid: Int,
        val keyboxPresent: Boolean,
        val keyboxBytes: Long,
        val keyboxMtimeMs: Long?,
        val keyboxCompat: Boolean,
        val keyboxGood: Boolean,
        val targetCount: Int,
        /** target.txt 里三种模式各自的条目数：`!`=强制 FORGE（软件生成）、`?`=强制 PATCH、其余=AUTO。 */
        val targetForge: Int,
        val targetPatch: Int,
        val targetAuto: Int,
        /** target.txt 里是否残留旧内置验机工具 `wu.keyChain.test` 的条目（已废弃，仅用于诊断残留）。 */
        val targetHasVerifier: Boolean,
        /** engineconf 写给检测器的路由结论：`on ...` 才会让检测工具拿到软件证明链。 */
        val detectorRoute: String?,
        val patchLine: String?,
        val bootStateProp: String?,
        val flashLockedProp: String?,
        val deviceStateProp: String?,
        val warrantyProp: String?,
        val logLines: List<String>,
        /** 远程配置优先（补丁 2h / keybox 自动拉取由本项目钉住）是否开启。 */
        val remotePriority: Boolean,
        /** security_patch.txt 里按应用覆盖的段数（`[包名]`）。 */
        val patchPerPackage: Int,
        val keybox: KeyboxReport?,
        /** live carrier keybox（`/data/adb/tricky_store/keybox.xml`）的 sha256；读不到为 null。 */
        val liveSha: String?,
        /** carrier 侧 OMK 副本（`keybox-omk.xml`）是否存在。 */
        val carrierOmkPresent: Boolean,
        /** OMK 引擎真正读取的文件（`/data/misc/keystore/omk/keybox.xml`）是否存在。 */
        val omkPresent: Boolean,
        val carrierOmkSha: String?,
        val omkSha: String?,
        /**
         * live / carrier OMK / OMK 真源是否一致且有效（R-04）。
         * `true` = 通过；`false` = 缺失/不一致/校验失败；`null` = 两份文件都不存在或无法判定。
         */
        val omkConsistent: Boolean?,
        /** 判定方式：`xudc`、`hash`、`hash+validate`、`missing`、`unknown`。 */
        val omkCheckMethod: String?,
        val realRepairTool: String?,
        /**
         * 管理器包是否在 OMK 的 `target.txt` 注入范围内。管理器默认不注入（走真实
         * TEE 自检）：解锁设备上真实证明的 deviceLocked/verifiedBootState 必然不满足
         * “已锁定/已验证”，不能把这项当成 OMK 引擎失败。
         */
        val managerRouted: Boolean,
        val errors: List<String>,
    ) {
        /** keybox 剩余天数（负数=已过期）。拿不到到期时间时返回 null。 */
        val keyboxDaysLeft: Long?
            get() {
                val raw = keybox?.notAfter ?: return null
                val ts = TeeDiagnostics.parseCertTime(raw) ?: return null
                return (ts - System.currentTimeMillis()) / 86_400_000L
            }
    }

    // ------------------------------------------------------------------ 探测

    @Volatile
    private var lastProbe: Pair<Long, Snapshot>? = null
    private const val PROBE_CACHE_MS = 10_000L

    /**
     * 首页刷新会连续触发多次（root 就绪、探测落定、下拉刷新）；完整探测含一次
     * keybox 校验（最长 8s），默认复用 10 秒内的结果，诊断弹窗/修复后用 fresh=true。
     */
    suspend fun probe(fresh: Boolean = false): Snapshot {
        val now = System.currentTimeMillis()
        // 手动"重新探测"（fresh=true）同时作废 90s 的证明缓存：否则弹窗显示的是
        // 旧证明，首页也会继续复用修复/换箱前的 attestation 结果（L-3）。
        if (fresh) TeeAttestation.clear()
        if (!fresh) {
            lastProbe?.let { (at, snapshot) ->
                if (now - at in 0..PROBE_CACHE_MS) return snapshot
            }
        }
        val snapshot = probeNow()
        lastProbe = System.currentTimeMillis() to snapshot
        return snapshot
    }

    private suspend fun probeNow(): Snapshot = withContext(Dispatchers.IO) {
        val shell = awaitRootShell()
        if (!shell.isRoot) {
            return@withContext empty("No root, cannot read /data/adb (check that the manager is granted root)")
        }
        val errors = ArrayList<String>()
        val values = LinkedHashMap<String, String>()
        val logLines = ArrayList<String>()
        // 管理器包名用于判断它是否在 OMK 的注入范围内；包名只含 [A-Za-z0-9_.]，
        // 这里把点转义成 ERE 的字面点，避免正则把 comXxecpro 也算命中。
        val managerPattern = ksuApp.packageName.replace(".", "\\.")

        val script = buildString {
            append("E='';")
            ENGINE_DIRS.forEach { append(" [ -d '$it' ] && [ -z \"\$E\" ] && E='$it';") }
            append(" echo \"ENGINE_DIR=\$E\";")
            append(" if [ -f /data/adb/ksu/.tee_engine_off ] || { [ -n \"\$E\" ] && [ -f \"\$E/disable\" ]; }; then echo 'ENGINE_DISABLED=1'; else echo 'ENGINE_DISABLED=0'; fi;")
            append(" echo \"ENGINE_PID=\$(pidof keymint 2>/dev/null | cut -d' ' -f1)\";")
            // 2026-11-10 真机反馈："检测页 TEE 注入是绿的，但工具箱说没有引擎"。
            // 两者可以同时成立：模块目录被删/被卸后，keystore2 里旧的注入仍然残留，
            // 直到 keystore2 重启才失效。把这件事显式探出来，UI 才能说人话。
            append(injectionProbe)
            append("echo \"ENGINE_INJECTED=\$I\";")
            append(KeyboxPoolRepository.taResolveShell())
            append(" if [ -n \"\$tool\" ]; then echo 'DAEMON_BIN=1'; else echo 'DAEMON_BIN=0'; fi;")
            append(" echo \"DAEMON_PID=\$(pidof ta-enhanced 2>/dev/null | cut -d' ' -f1)\";")
            append(" if [ -f '$TS/keybox.xml' ]; then echo 'KEYBOX=1';")
            append("   echo \"KEYBOX_SIZE=\$(stat -c %s '$TS/keybox.xml' 2>/dev/null)\";")
            append("   echo \"KEYBOX_MTIME=\$(stat -c %Y '$TS/keybox.xml' 2>/dev/null)\";")
            append(" else echo 'KEYBOX=0'; fi;")
            append(" echo \"LIVE_SHA=\$(sha256sum '$LIVE_KEYBOX' 2>/dev/null | cut -d' ' -f1)\";")
            // R-04：OMK 读的是 /data/misc/keystore/omk/keybox.xml（由 carrier keybox-omk.xml
            // 或引擎侧派生写入），只校验 live 会漏掉“live 已换、OMK 还是旧箱”的裂脑。
            append(" if [ -f '$OMK_CARRIER' ]; then echo 'CARRIER_OMK=1';")
            append("   echo \"CARRIER_OMK_SHA=\$(sha256sum '$OMK_CARRIER' 2>/dev/null | cut -d' ' -f1)\";")
            append(" else echo 'CARRIER_OMK=0'; echo 'CARRIER_OMK_SHA='; fi;")
            append(" if [ -f '$OMK_TARGET' ]; then echo 'OMK_PRESENT=1';")
            append("   echo \"OMK_SHA=\$(sha256sum '$OMK_TARGET' 2>/dev/null | cut -d' ' -f1)\";")
            append(" else echo 'OMK_PRESENT=0'; echo 'OMK_SHA='; fi;")
            append(" if [ -f '$SEC/keybox.xml' ]; then echo 'KEYBOX_COMPAT=1'; else echo 'KEYBOX_COMPAT=0'; fi;")
            append(" if [ -f '$SEC/keybox/good.xml' ]; then echo 'KEYBOX_GOOD=1'; else echo 'KEYBOX_GOOD=0'; fi;")
            append(" echo \"TARGET_COUNT=\$(grep -cvE '^[[:space:]]*(#|\$)' '$TS/target.txt' 2>/dev/null)\";")
            append(" echo \"TARGET_FORGE=\$(grep -cE '!\$' '$TS/target.txt' 2>/dev/null)\";")
            append(" echo \"TARGET_PATCH=\$(grep -cE '\\?\$' '$TS/target.txt' 2>/dev/null)\";")
            append(" if grep -qE '^[[:space:]]*$managerPattern[!?]?[[:space:]]*\$' '$TS/target.txt' 2>/dev/null; then echo 'MANAGER_ROUTED=1'; else echo 'MANAGER_ROUTED=0'; fi;")
            append(" if grep -qE '^[[:space:]]*wu\\.keyChain\\.test[!?]?[[:space:]]*$' '$TS/target.txt' 2>/dev/null; then echo 'TARGET_VERIFIER=1'; else echo 'TARGET_VERIFIER=0'; fi;")
            append(" echo \"DETECTOR_ROUTE=\$(head -n1 '$TS/.detector_route' 2>/dev/null)\";")
            append(" echo \"PATCH_LINE=\$(head -n1 '$TS/security_patch.txt' 2>/dev/null)\";")
            append(" echo \"P_VBS=\$(getprop ro.boot.verifiedbootstate)\";")
            append(" echo \"P_FLASH_LOCKED=\$(getprop ro.boot.flash.locked)\";")
            append(" echo \"P_DEVICE_STATE=\$(getprop ro.boot.vbmeta.device_state)\";")
            append(" echo \"P_WARRANTY=\$(getprop ro.boot.warranty_bit)\";")
            RKP_TOOLS.forEachIndexed { index, path ->
                append(" [ -x '$path' ] && echo 'RKP_TOOL_$index=$path';")
            }
            append(" if [ -f '$SEC/remote_priority_off' ]; then echo 'REMOTE_PRIO=0'; else echo 'REMOTE_PRIO=1'; fi;")
            append(" echo \"PATCH_PKGS=\$(grep -cE '^[[:space:]]*\\[[A-Za-z0-9_.-]+\\][[:space:]]*\$' '$TS/security_patch.txt' 2>/dev/null)\";")
            // R-04：优先让新版 xudc 做 live → carrier → OMK 的一致派生校验；旧版没有
            // `keybox check` 子命令时输出 unsupported，交给 Kotlin 侧哈希 + 本地校验兜底。
            append(xudcResolveShell())
            append(" echo \"XUDC_BIN=\$X\";")
            append(" OMK_XC=unsupported;")
            append(" if [ -n \"\$X\" ] && [ -f '$LIVE_KEYBOX' ] && [ -f '$OMK_CARRIER' ] && [ -f '$OMK_TARGET' ]; then")
            append("   if command -v timeout >/dev/null 2>&1; then _kbout=\$(timeout 10 \"\$X\" keybox check '$LIVE_KEYBOX' '$OMK_CARRIER' '$OMK_TARGET' 2>&1); _kbrc=\$?; else _kbout=\$(\"\$X\" keybox check '$LIVE_KEYBOX' '$OMK_CARRIER' '$OMK_TARGET' 2>&1); _kbrc=\$?; fi;")
            append("   case \"\$_kbout\" in")
            append("     *keybox_check=ok*) OMK_XC=ok ;;")
            append("     *keybox_check=mismatch*) OMK_XC=mismatch ;;")
            append("     *keybox_check=derive-failed*) OMK_XC=derive-failed ;;")
            append("     *) if [ \$_kbrc -eq 0 ]; then OMK_XC=ok; else OMK_XC=error; fi ;;")
            append("   esac;")
            append(" fi;")
            append(" echo \"OMK_XC=\$OMK_XC\";")
            append(" echo '---LOG---';")
            append(" grep -iE 'ERROR|WARN' '$LOG' 2>/dev/null | tail -n 4;")
        }

        val result = runCatching { shell.newJob().add(script).to(ArrayList<String>(), ArrayList<String>()).exec() }
            .getOrElse {
                return@withContext empty("Failed to run the health script: ${it.javaClass.simpleName}")
            }
        var inLog = false
        for (raw in result.out) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line == "---LOG---") {
                inLog = true
                continue
            }
            if (inLog) {
                logLines += line
                continue
            }
            val idx = line.indexOf('=')
            if (idx <= 0) continue
            values[line.substring(0, idx)] = line.substring(idx + 1)
        }
        if (!result.isSuccess && errors.isEmpty()) {
            errors += "Health script exited with an error (some fields may be empty)"
        }

        val engineDir = values["ENGINE_DIR"]?.takeIf { it.isNotEmpty() }
        val keyboxPresent = values["KEYBOX"] == "1"
        val daemonBinary = values["DAEMON_BIN"] == "1"

        val report = if (keyboxPresent && daemonBinary) validateKeybox(shell, errors) else null
        val carrierOmkPresent = values["CARRIER_OMK"] == "1"
        val omkPresent = values["OMK_PRESENT"] == "1"
        val carrierOmkSha = values["CARRIER_OMK_SHA"]?.takeIf { it.length == 64 }
        val omkSha = values["OMK_SHA"]?.takeIf { it.length == 64 }
        val omk = resolveOmkConsistency(
            shell = shell,
            carrierPresent = carrierOmkPresent,
            carrierSha = carrierOmkSha,
            omkPresent = omkPresent,
            omkSha = omkSha,
            xudcResult = values["OMK_XC"],
        )

        Snapshot(
            engineDir = engineDir,
            // 开关与引擎树是两件事：树缺了不该把原因说成"引擎开关已关闭"
            // （2026-12-18 bugreport：gate 误判 locked → 引擎树被删 → 首页报了
            // 错的原因 ENGINE_DISABLED）。开关只看 .tee_engine_off / 模块 disable。
            engineEnabled = values["ENGINE_DISABLED"] != "1",
            enginePid = values["ENGINE_PID"]?.toIntOrNull() ?: 0,
            engineInjected = TeeEngineHealth.parseInjection(values["ENGINE_INJECTED"]),
            daemonBinary = daemonBinary,
            daemonPid = values["DAEMON_PID"]?.toIntOrNull() ?: 0,
            keyboxPresent = keyboxPresent,
            keyboxBytes = values["KEYBOX_SIZE"]?.toLongOrNull() ?: 0L,
            keyboxMtimeMs = values["KEYBOX_MTIME"]?.toLongOrNull()?.times(1000L),
            keyboxCompat = values["KEYBOX_COMPAT"] == "1",
            keyboxGood = values["KEYBOX_GOOD"] == "1",
            targetCount = values["TARGET_COUNT"]?.toIntOrNull() ?: 0,
            targetForge = values["TARGET_FORGE"]?.toIntOrNull() ?: 0,
            targetPatch = values["TARGET_PATCH"]?.toIntOrNull() ?: 0,
            targetAuto = ((values["TARGET_COUNT"]?.toIntOrNull() ?: 0) -
                (values["TARGET_FORGE"]?.toIntOrNull() ?: 0) -
                (values["TARGET_PATCH"]?.toIntOrNull() ?: 0)).coerceAtLeast(0),
            targetHasVerifier = values["TARGET_VERIFIER"] == "1",
            detectorRoute = values["DETECTOR_ROUTE"]?.takeIf { it.isNotEmpty() },
            patchLine = values["PATCH_LINE"]?.takeIf { it.isNotEmpty() },
            bootStateProp = values["P_VBS"]?.takeIf { it.isNotEmpty() },
            flashLockedProp = values["P_FLASH_LOCKED"]?.takeIf { it.isNotEmpty() },
            deviceStateProp = values["P_DEVICE_STATE"]?.takeIf { it.isNotEmpty() },
            warrantyProp = values["P_WARRANTY"]?.takeIf { it.isNotEmpty() },
            logLines = logLines,
            remotePriority = values["REMOTE_PRIO"] != "0",
            patchPerPackage = values["PATCH_PKGS"]?.toIntOrNull() ?: 0,
            keybox = report,
            liveSha = values["LIVE_SHA"]?.takeIf { it.length == 64 },
            carrierOmkPresent = carrierOmkPresent,
            omkPresent = omkPresent,
            carrierOmkSha = carrierOmkSha,
            omkSha = omkSha,
            omkConsistent = omk.consistent,
            omkCheckMethod = omk.method,
            realRepairTool = RKP_TOOLS.indices.firstNotNullOfOrNull { values["RKP_TOOL_$it"] },
            managerRouted = values["MANAGER_ROUTED"] == "1",
            errors = errors,
        )
    }

    private fun empty(reason: String) = Snapshot(
        engineDir = null,
        engineEnabled = false,
        enginePid = 0,
        engineInjected = null,
        daemonBinary = false,
        daemonPid = 0,
        keyboxPresent = false,
        keyboxBytes = 0,
        keyboxMtimeMs = null,
        keyboxCompat = false,
        keyboxGood = false,
        targetCount = 0,
        targetForge = 0,
        targetPatch = 0,
        targetAuto = 0,
        targetHasVerifier = false,
        detectorRoute = null,
        patchLine = null,
        bootStateProp = null,
        flashLockedProp = null,
        deviceStateProp = null,
        warrantyProp = null,
        logLines = emptyList(),
        remotePriority = true,
        patchPerPackage = 0,
        keybox = null,
        liveSha = null,
        carrierOmkPresent = false,
        omkPresent = false,
        carrierOmkSha = null,
        omkSha = null,
        omkConsistent = null,
        omkCheckMethod = null,
        realRepairTool = null,
        managerRouted = false,
        errors = listOf(reason),
    )

    // ------------------------------------------------------------------ OMK 一致性（R-04）

    internal data class OmkStatus(val consistent: Boolean?, val method: String?)

    /**
     * 纯哈希判定（无 shell，供单测）：
     *  - 两份都不存在 -> null（无从判定）；
     *  - 缺一份 -> false；
     *  - 文件在但 sha 读不到 -> null（不猜）；
     *  - 否则比较两份 sha。
     */
    internal fun omkHashVerdict(
        carrierPresent: Boolean,
        carrierSha: String?,
        omkPresent: Boolean,
        omkSha: String?,
    ): Boolean? = when {
        !carrierPresent && !omkPresent -> null
        !carrierPresent || !omkPresent -> false
        carrierSha == null || omkSha == null -> null
        else -> carrierSha == omkSha
    }

    /**
     * 一段 POSIX sh：按顺序找**第一个支持 `keybox check` 的**可执行 xudc 存进 `$X`。
     * 不能只看“第一个可执行文件”：APK 自带 libxeccli.so 与 /data/adb/xudc 可能一新一旧，
     * 旧的那个虽然可执行但没有子命令；逐个试 --help 才能用上真正支持校验的那份。
     */
    private fun xudcResolveShell(): String = buildString {
        append("X=\n")
        append("for x in ")
        append(shQuote(getKsuDaemonPath())).append(' ')
        XUDC_CANDIDATES.forEach { append(shQuote(it)).append(' ') }
        append("; do\n")
        append("  [ -x \"\$x\" ] || continue\n")
        append("  if \"\$x\" keybox check --help >/dev/null 2>&1; then X=\"\$x\"; break; fi\n")
        append("done\n")
    }

    /**
     * 判定 OMK 实际文件是否与 carrier 副本一致（R-04）。
     *
     *  - 新版 xudc 支持 `keybox check <live> <carrier> <target>` 时采用它的派生校验结论
     *    （同时覆盖 live → carrier → OMK 三者一致）；
     *  - 旧版 xudc / 缺文件时兜底：carrier sha == OMK sha，再用现有 keybox 校验规则验证
     *    carrier 是 EC-only 且链/叶子/私钥配对有效——避免“两个文件同样坏/同样 PKCS#8”
     *    被单纯哈希相等误判成一致。
     */
    private fun resolveOmkConsistency(
        shell: Shell,
        carrierPresent: Boolean,
        carrierSha: String?,
        omkPresent: Boolean,
        omkSha: String?,
        xudcResult: String?,
    ): OmkStatus = when (xudcResult) {
        "ok" -> OmkStatus(true, "xudc")
        "mismatch", "derive-failed", "error" -> OmkStatus(false, "xudc")
        else -> when (omkHashVerdict(carrierPresent, carrierSha, omkPresent, omkSha)) {
            false -> OmkStatus(false, "hash")
            null -> OmkStatus(null, "missing")
            true -> {
                val carrierXml = readRootFile(shell, OMK_CARRIER)
                val valid = carrierXml != null && KeyboxPoolRepository.validateOmkCarrierXml(carrierXml)
                OmkStatus(valid, if (valid) "hash+validate" else "hash+validate-failed")
            }
        }
    }

    /** 读一个 root-only 文件到内存（只用于本地校验；内容绝不写日志/UI）。 */
    private fun readRootFile(shell: Shell, path: String): ByteArray? {
        val out = ArrayList<String>()
        val err = ArrayList<String>()
        val ok = runCatching {
            shell.newJob().add("cat " + shQuote(path) + " 2>/dev/null").to(out, err).exec().isSuccess
        }.getOrDefault(false)
        if (!ok || out.isEmpty()) return null
        return out.joinToString("\n").toByteArray(Charsets.UTF_8)
    }

    /** 让守护进程自己校验现场 keybox */
    private fun validateKeybox(shell: Shell, errors: MutableList<String>): KeyboxReport? {
        // 有界等待：离线/网络被劫持时在线吊销查询最多会等 12 秒，首页不应被拖住；
        // 超时按“校验不可用”处理，宁可保守报异常也不把过期/吊销箱报成绿色。
        val command = KeyboxPoolRepository.taResolveShell() +
            "if [ -z \"\$tool\" ]; then echo 'ta-missing'; exit 1; fi\n" +
            "if command -v timeout >/dev/null 2>&1; then timeout 8 \"\$tool\" keybox validate 2>&1; " +
            "else \"\$tool\" keybox validate 2>&1; fi"
        val result = runCatching { shell.newJob().add(command).to(ArrayList<String>(), ArrayList<String>()).exec() }
            .getOrElse {
                errors += "keybox validate failed to run: ${it.javaClass.simpleName}"
                return null
            }
        val text = result.out.joinToString("\n").trim()
        if (text.isEmpty()) return null
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) {
            errors += "keybox validate output no JSON: ${text.take(120)}"
            return null
        }
        return runCatching {
            val json = JSONObject(text.substring(start, end + 1))
            val keys = json.optJSONArray("keys")
            val first = if (keys != null && keys.length() > 0) keys.optJSONObject(0) else null
            val list = ArrayList<String>()
            val errArray = json.optJSONArray("errors")
            if (errArray != null) {
                for (i in 0 until errArray.length()) list += errArray.optString(i)
            }
            KeyboxReport(
                ok = json.optBoolean("ok", false),
                deviceId = first?.optString("device_id")?.takeIf { it.isNotEmpty() },
                notAfter = first?.optString("not_after")?.takeIf { it.isNotEmpty() },
                rootType = first?.optString("root_type")?.takeIf { it.isNotEmpty() },
                validityOk = if (first?.has("validity_ok") == true) first.optBoolean("validity_ok") else null,
                chainValid = if (first?.has("chain_valid") == true) first.optBoolean("chain_valid") else null,
                revocation = first?.optString("revocation_reason")?.takeIf { it.isNotEmpty() },
                keyCount = keys?.length() ?: 0,
                errors = list,
            )
        }.getOrElse {
            errors += "Cannot parse keybox validate JSON: ${it.javaClass.simpleName}"
            null
        }
    }

    // ------------------------------------------------------------------ 动作

    /** 「一键修复」里的一步：UI 逐行显示，失败也能看出停在哪一步。 */
    data class RepairStep(val label: String, val ok: Boolean, val detail: String)

    /** 修复流程走完但关键步骤未通过；携带全部步骤供 UI 展示，不再伪装成 Result.success。 */
    class RepairFailed(val steps: List<RepairStep>, message: String) : IllegalStateException(message)

    /** 引擎进程那一步的固定标签 —— [restartEngine] 靠它把结果折回 Boolean。 */
    private const val STEP_ENGINE = "Engine process"

    /** 管理器自带的 xudc 路径（= APK 的 `libxeccli.so`）：内置引擎载荷就编在它里面。 */
    private fun bundledKsud(): String = getKsuDaemonPath()

    /**
     * 强制把引擎装起来并**当场启动**（「一键修复」的真实现）。
     *
     * 以前的一键修复只有"刷新 keybox + 重启引擎"：引擎目录根本不存在时两步必然失败，
     * 用户看到的就是"一键修复不能用"。而引擎载荷其实一直随 APK 分发：`libxeccli.so`
     * 用 rust-embed 把 `userspace/ksud/builtin/` 编进了二进制，所以
     * `xudc builtin start` 能把它释放到 `/data/adb/ksu/builtin`、跑 stage 脚本、
     * 回读进程与注入 —— 不刷内核、不重启，也不依赖内核认不认这个管理器。
     *
     * 开机自动拉起仍走 ksud 的 post-fs-data（那条链有安全模式 /
     * boot 事务 / UAPI 四道闸门）；这里强制生效的是**当前这次**，重启后需要再点一次
     * 或把闸门清掉。
     */
    suspend fun repairEngine(
        onPhase: (String) -> Unit = {},
    ): Result<List<RepairStep>> = withContext(Dispatchers.IO) {
        onPhase("Checking root and the autostart switch")
        val shell = awaitRootShell(timeoutMs = 20_000L)
        if (!shell.isRoot) {
            return@withContext Result.failure(
                IllegalStateException("No root shell after 20 seconds: grant the manager root in Superuser first"),
            )
        }

        // 2026-11-11: isRoot only records that the shell was built with `su`; it does
        // not prove the shell works. A dead shell still reports isRoot=true and then
        // answers every command with empty output and exit -1, which the UI can only
        // render as "命令没有任何输出". Probe uid first so the two failures separate.
        val uidProbe = runCatching { shell.newJob().add("id -u").to(ArrayList<String>(), ArrayList<String>()).exec() }.getOrNull()
        val shellUid = uidProbe?.out?.firstOrNull()?.trim()
        if (shellUid != "0") {
            return@withContext Result.failure(
                IllegalStateException(
                    "Root shell started but unusable: id -u returned " + (shellUid ?: "<empty>") +
                        ", exit code " + (uidProbe?.code ?: -1) +
                        ". While this channel is down, every command below silently returns nothing. ",
                ),
            )
        }
        val steps = ArrayList<RepairStep>()
        // 先给"重启后强制自启"排队：这个开关只有**带钩子的 KMI 内核**才认，所以这里
        // 顺手探一次 /data/adb/xudc（内核侧的 daemon）到底认不认，别让用户以为
        // 旧内核重启一下就会自己起来。
        val kernelXudc = "/data/adb/xudc"
        val arm = runCatching {
            shell.newJob().add(
                "'${bundledKsud()}' builtin force-boot on >/dev/null 2>&1; " +
                    "V=\$('$kernelXudc' builtin force-boot 2>/dev/null); echo __K=\$V",
            ).to(ArrayList<String>(), ArrayList<String>()).exec().out
        }.getOrNull().orEmpty()
        val kernelState = arm.firstOrNull { it.startsWith("__K=") }?.removePrefix("__K=")?.trim()
        steps += RepairStep(
            label = "Force autostart after reboot",
            ok = kernelState == "on",
            detail = when (kernelState) {
                "on" -> "Switch written; /data/adb/xudc accepts it and starts the engine on next boot"
                "off" -> "Switch written, but /data/adb/xudc reads it back as off"
                else -> "Switch written in advance; /data/adb/xudc is an old version (ignores this switch), " +
                    "tap \"Refresh boot daemon\" to replace it, no kernel flash needed"
            },
        )
        // 装 + 起在同一条命令里。timeout 兜底：内核不是本项目时，脚本环境采集里
        // 的内核调用可能拖住，绝不能让 UI 一直转圈。
        onPhase("Extracting and starting the built-in engine (up to about 2 minutes)")
        val result = runCatching {
            shell.newJob().add(
                "timeout 240 '${bundledKsud()}' builtin start 2>&1; echo __XEC_EXIT=\$?",
            ).to(ArrayList<String>(), ArrayList<String>()).exec()
        }.getOrElse { return@withContext Result.failure(it) }
        val lines = result.out.map { it.trim() }.filter { it.isNotEmpty() }
        // 引擎已被释放/拉起：无论后续回读成功与否，旧的证明缓存都不再可信。
        TeeAttestation.clear()
        val exit = lines.lastOrNull { it.startsWith("__XEC_EXIT=") }
            ?.substringAfter('=')?.toIntOrNull()
        if (lines.none { it.startsWith("engine_dir=") }) {
            val why = lines.filterNot { it.startsWith("__XEC_EXIT=") }
                .takeLast(4).joinToString(" / ").ifEmpty { "The command produced no output" }
            return@withContext Result.failure(
                IllegalStateException("Built-in engine did not start (exit code ${exit ?: -1}): ${("command: timeout 240 <xudc> builtin start | output: " + why.take(600).ifEmpty { "<empty>" })}"),
            )
        }
        val modules = value(lines, "modules")?.toIntOrNull()
        val rewritten = value(lines, "rewritten")?.toIntOrNull()
        steps += RepairStep(
            label = "Extract built-in engine",
            ok = true,
            detail = when {
                modules == null -> "Extracted"
                rewritten == 0 -> "All $modules built-in trees are up to date, no files rewritten"
                else -> "$modules built-in trees, $rewritten rewritten"
            },
        )
        for (line in lines.filter { it.startsWith("yielded=") }) {
            steps += RepairStep(
                label = "External engine stands down",
                ok = true,
                detail = line.removePrefix("yielded=").take(160),
            )
        }
        for (line in lines.filter { it.startsWith("script=") }) {
            val body = line.removePrefix("script=")
            val name = body.substringBefore(" spawned=")
            val ok = body.substringAfter("spawned=").trim() == "1"
            steps += RepairStep(
                label = "Start ${name.substringBefore('/')}: ${name.substringAfter('/')}",
                ok = ok,
                detail = if (ok) "Started" else "Did not start (script missing or spawn failed)",
            )
        }
        // keybox：TA 守护每 15s 会镜像一次，这里主动拉一次，省一轮等待。
        refreshKeybox().fold(
            onSuccess = { steps += RepairStep("Fetch keybox again", true, it.take(160)) },
            onFailure = { steps += RepairStep("Fetch keybox again", false, it.message.orEmpty().take(160)) },
        )
        // 回读：注入是异步的，最多再等 18 秒。
        onPhase("Reading back the process and keystore2 injection")
        var pid = 0
        var injected = false
        var waited = 0
        while (waited < 24) {
            val probe = runCatching {
                shell.newJob().add(
                    "echo P=\$(pidof keymint 2>/dev/null | cut -d' ' -f1); " +
                        // keystore2 重启窗口里可能有多个 pid：逐个看，别只看第一个 ——
                        // 只看第一个会把"只注入到将要退出的那个"报成成功。
                        injectionProbe +
                        "echo I=\$I",
                ).to(ArrayList<String>(), ArrayList<String>()).exec().out
            }.getOrNull().orEmpty()
            pid = probe.firstOrNull { it.startsWith("P=") }
                ?.removePrefix("P=")?.trim()?.toIntOrNull() ?: 0
            injected = probe.any { it.trim() == "I=1" }
            if (pid > 0 && injected) break
            waited++
            Thread.sleep(750)
        }
        steps += RepairStep(
            label = STEP_ENGINE,
            ok = pid > 0 && injected,
            detail = when {
                pid <= 0 -> "No keymint process seen within 18 seconds"
                injected -> "keymint pid $pid, injected into keystore2"
                else -> "keymint pid $pid, but not yet injected into keystore2"
            },
        )
        steps += RepairStep(
            label = "keystore2 injection",
            ok = injected,
            detail = if (injected) "Inject payload found in keystore2 maps" else "Not injected into keystore2 yet (engine has not taken over)",
        )
        if (pid > 0 && injected) {
            Result.success(steps)
        } else {
            Result.failure(
                RepairFailed(
                    steps,
                    "Engine not ready: keymint pid=$pid, keystore2 injected=$injected",
                ),
            )
        }
    }

    private fun value(lines: List<String>, key: String): String? =
        lines.firstOrNull { it.startsWith("$key=") }?.substringAfter('=')
    /**
     * 让管理器拉一次 keybox（国内镜像 + 本地链/根/有效期校验 + 写 carrier/OMK）。
     *
     * 以前这里执行 `ta-enhanced keybox fetch`：它只访问 Yurikey/上游 GitHub 源，
     * 先 ping api.github.com，再联网查 Google 吊销，国内网络基本全失败；而且
     * `keybox.enabled` 默认关闭，失败时还可能把已有箱子报成成功。现在统一走
     * [KeyboxCloudIssue.issueLatest]，与密钥池「云端签发」、WebUI、刷机后签发同一条
     * 已验证的写入链（真实 boot gate + 第一方镜像 + 本地校验 + 原子写）。
     */
    suspend fun refreshKeybox(): Result<String> = withContext(Dispatchers.IO) {
        when (val result = KeyboxCloudIssue.issueLatest(ksuApp, manual = true)) {
            is KeyboxCloudIssue.Result.Installed -> {
                // 换箱成功：证明链可能随 keybox 变化，必须让下一次刷新重新挑战（L-3）。
                TeeAttestation.clear()
                Result.success(
                    "Issued and written, valid until ${formatTime(result.expiresAt)} (${result.keyCount} keys)",
                )
            }
            KeyboxCloudIssue.Result.Latest -> Result.success("The cloud keybox is already the latest, no change needed")
            is KeyboxCloudIssue.Result.Skipped ->
                Result.failure(IllegalStateException(ksuApp.getString(result.skip.label)))
            is KeyboxCloudIssue.Result.FeedBlocked ->
                Result.failure(IllegalStateException(ksuApp.getString(result.reason.label)))
            is KeyboxCloudIssue.Result.Failed ->
                Result.failure(IllegalStateException("Fetch failed: ${result.reason.ifEmpty { "未知错误" }}"))
        }
    }

    /**
     * 刷新开机真正执行的那个守护进程 `/data/adb/xudc`。
     *
     * 开机 rc 跑的是 `/data/adb/xudc`（`kernel/ksud.h` 的 `KSUD_PATH`），而它是 APK 里的
     * `libxeccli.so` 在 `xudc install` 时拷过去的 —— 所以「重启后强制自启」认不认，
     * 取决于这个文件是不是新版本，**跟内核镜像无关**。换它不需要重启，也不需要刷机。
     */
    suspend fun refreshBootDaemon(context: Context): Result<String> = withContext(Dispatchers.IO) {
        val shell = awaitRootShell(timeoutMs = 20_000L)
        if (!shell.isRoot) {
            return@withContext Result.failure(
                IllegalStateException("No root, cannot replace /data/adb/xudc"),
            )
        }
        val info = context.applicationInfo
        val libadbroot = File(info.nativeLibraryDir, "libadbroot.so").absolutePath
        val args = buildString {
            append("install")
            if (File(libadbroot).isFile) append(" --libadbroot '$libadbroot'")
            append(" --data-path '${info.deviceProtectedDataDir}'")
        }
        val result = runCatching { shell.newJob().add("'${bundledKsud()}' $args 2>&1").to(ArrayList<String>(), ArrayList<String>()).exec() }
            .getOrElse { return@withContext Result.failure(it) }
        val text = result.out.map { it.trim() }.filter { it.isNotEmpty() }
            .takeLast(3).joinToString(" / ")
        if (!result.isSuccess) {
            return@withContext Result.failure(
                IllegalStateException("Refresh failed: ${text.ifEmpty { "退出码 ${result.code}" }}"),
            )
        }
        // 回读：新守护进程必须认识 `builtin force-boot`，否则等于没换上。
        val state = runCatching {
            shell.newJob().add("'/data/adb/xudc' builtin force-boot 2>&1").to(ArrayList<String>(), ArrayList<String>()).exec()
        }.getOrNull()?.out?.map { it.trim() }?.firstOrNull { it == "on" || it == "off" }
        if (state == null) {
            Result.success("Replaced; the new daemon has not reported the switch state yet, check again after reboot")
        } else {
            Result.success("Replaced: /data/adb/xudc now accepts this switch (current $state)")
        }
    }

    /**
     * 一键修复：引擎不在就**强制从安装包装出来并启动**。
     *
     * 2026-11-11 产品裁定：内置引擎优先，`/data/adb/modules` 下的副本一律让位。所以
     * 这里不再按 engineDir 分流——旧逻辑在探到外部副本时只重拉 keybox + 重启那份模块，
     * `builtin start` 永远得不到调用，真机表现就是"一键修复怎么点都修不好"。
     */
    suspend fun oneTapRepair(
        engineDir: String?,
        onPhase: (String) -> Unit = {},
    ): Result<List<RepairStep>> =
        withContext(Dispatchers.IO) {
            val steps = ArrayList<RepairStep>()
            // 产品策略（2026-11-11）：内置引擎优先。以前这里按 engineDir 分流——只要探到
            // `/data/adb/modules/...` 的副本就只刷新 keybox + 重启那份外部模块，`builtin
            // start` 永远得不到调用，外部副本也就永远不会让位。真机就是这个死循环：一键
            // 修复"执行成功"，引擎却一直没起来。现在统一走 [repairEngine]：它执行的
            // `builtin start` 会先把外部副本搬走 / 压制，再释放并拉起内置引擎。
            if (engineDir != null && !engineDir.startsWith("/data/adb/ksu/builtin/")) {
                steps += RepairStep("External copy stands down", true, engineDir)
            }
            onPhase("Fetching keybox")
            refreshKeybox().fold(
                onSuccess = { steps += RepairStep("Fetch keybox again", true, it.take(160)) },
                onFailure = { steps += RepairStep("Fetch keybox again", false, it.message.orEmpty().take(160)) },
            )
            repairEngine(onPhase).fold(
                onSuccess = { repairSteps ->
                    TeeAttestation.clear()
                    Result.success(steps + repairSteps)
                },
                onFailure = { error ->
                    val combined = if (error is RepairFailed) steps + error.steps else steps
                    Result.failure(RepairFailed(combined, error.message ?: "One-tap repair failed"))
                },
            )
        }

    /**
     * 重启引擎。
     *
     * 统一走内置的 `builtin start`：内置引擎优先，外部副本由它自己让位。以前这里对
     * 外部模块目录直接 `sh $dir/service.sh`，而那份脚本在新规则下会 stand down，
     * 于是"重启"永远看不到进程。
     */
    suspend fun restartEngine(engineDir: String?): Result<Boolean> = withContext(Dispatchers.IO) {
        val shell = awaitRootShell(timeoutMs = 15_000L)
        if (!shell.isRoot) return@withContext Result.failure(IllegalStateException("No root"))
        val lines = runCatching {
            shell.newJob().add("timeout 240 '${bundledKsud()}' builtin start 2>&1")
                .to(ArrayList<String>(), ArrayList<String>()).exec().out
        }.getOrElse { return@withContext Result.failure(it) }.map { it.trim() }
        // 重启引擎后旧证明不再对应当前 KeyMint 实例，先作废缓存再回读。
        TeeAttestation.clear()
        val pid = lines.firstOrNull { it.startsWith("engine_pid=") }
            ?.substringAfter('=')?.toIntOrNull() ?: 0
        if (pid > 0 && lines.any { it == "injected=1" }) return@withContext Result.success(true)
        // `builtin start` 自己等了 30 秒；这里再兜一轮，别把"还在起"报成"没起"。
        repeat(20) {
            val probe = runCatching {
                shell.newJob().add(
                    "P=\$(pidof keymint 2>/dev/null); " + injectionProbe +
                        "[ -n \"\$P\" ] || I=0; echo injected=\$I",
                ).to(ArrayList<String>(), ArrayList<String>()).exec()
            }.getOrNull()
            if (probe?.out?.any { it.trim() == "injected=1" } == true) {
                return@withContext Result.success(true)
            }
            Thread.sleep(600)
        }
        Result.failure(
            IllegalStateException(
                "Engine did not start: ${lines.takeLast(3).joinToString(" / ").take(240)}",
            ),
        )
    }

    // ------------------------------------------------------------------ 格式化

    fun parseCertTime(raw: String): Long? {
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss",
            "MMM d HH:mm:ss yyyy 'GMT'",
        )
        val text = raw.trim()
        for (pattern in patterns) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(text)?.time
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    fun formatTime(ms: Long?): String {
        val v = ms ?: return "Unknown"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(v))
    }
}
