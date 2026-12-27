package me.weishu.kernelsu.ui.util

import androidx.annotation.StringRes
import me.weishu.kernelsu.R
import me.weishu.kernelsu.ui.screen.settings.TeeAttestation
import me.weishu.kernelsu.ui.screen.settings.TeeDiagnostics

/**
 * TEE 引擎健康度：只报「证据齐全且真实验证通过」的绿色，不再只看状态指标。
 *
 * 早期版本只看引擎开关/进程/注入/keybox 校验/路由；审计 R-08 指出这些全是**状态指标**，
 * 只要 KeyMint 签名/配置/注入载荷有问题，依然可能报 15/15。现在必须同时有：
 *  - 引擎证据（开关、内置树、keymint 进程、keystore2 注入、keybox 校验与有效期、检测器路由）；
 *  - OMK 实际文件证据（`/data/misc/keystore/omk/keybox.xml` 与 carrier 一致，R-04）；
 *  - 一次现场硬件证明挑战的结果（`TeeAttestation`：TEE/StrongBox 证明、deviceLocked、
 *    verifiedBootState=VERIFIED、challenge 匹配、证书链验签通过、根 SPKI 钉在 Google、
 *    链长 ≥ 2、KeyDescription 成功解析，R-08 / S-2）。
 *
 * 任何一项缺失都返回 `ok=false` 与可本地化原因，绝不因为「指标全绿」而白送 TEE 分。
 */
internal object TeeEngineHealth {
    enum class Status { Ready, Broken, Unknown }

    /** 健康度不通过的具体原因；文案资源在 `home_tee_reason_*`，中英各一份。 */
    enum class Reason(@param:StringRes val label: Int) {
        ENGINE_DISABLED(R.string.home_tee_reason_engine_disabled),
        ENGINE_TREE_MISSING(R.string.home_tee_reason_engine_tree_missing),
        KEYMINT_NOT_RUNNING(R.string.home_tee_reason_keymint_stopped),
        NOT_INJECTED(R.string.home_tee_reason_not_injected),
        INJECTION_UNKNOWN(R.string.home_tee_reason_injection_unknown),
        KEYBOX_UNAVAILABLE(R.string.home_tee_reason_keybox_unavailable),
        KEYBOX_INVALID(R.string.home_tee_reason_keybox_invalid),
        KEYBOX_EXPIRED(R.string.home_tee_reason_keybox_expired),
        DETECTOR_ROUTE_MISSING(R.string.home_tee_reason_route_missing),
        DETECTOR_ROUTE_OFF(R.string.home_tee_reason_route_off),
        OMK_MISSING(R.string.home_tee_reason_omk_missing),
        OMK_UNKNOWN(R.string.home_tee_reason_omk_unknown),
        OMK_OUT_OF_SYNC(R.string.home_tee_reason_omk_out_of_sync),
        PROOF_PENDING(R.string.home_tee_reason_proof_pending),
        PROOF_FAILED(R.string.home_tee_reason_proof_failed),
        PROOF_UNVERIFIED(R.string.home_tee_reason_proof_unverified),
        PROOF_DEVICE_UNLOCKED(R.string.home_tee_reason_proof_unlocked),
        PROOF_BOOT_UNVERIFIED(R.string.home_tee_reason_proof_boot_unverified),
        PROOF_ROOT_UNTRUSTED(R.string.home_tee_reason_proof_root_untrusted),
        PROOF_CHAIN_SHORT(R.string.home_tee_reason_proof_chain_short),
        PROOF_SOFTWARE(R.string.home_tee_reason_proof_software),
        PROOF_LEVEL_UNKNOWN(R.string.home_tee_reason_proof_level_unknown),
        PROOF_CHALLENGE_MISMATCH(R.string.home_tee_reason_proof_challenge_mismatch),
        PROOF_CHAIN_UNVERIFIED(R.string.home_tee_reason_proof_chain_unverified),
    }

    /** 一条原因，可带一个固定格式参数（例如关闭的检测器路由值）。 */
    data class Issue(val reason: Reason, val detail: String? = null)

    data class Assessment(
        val ok: Boolean,
        val issues: List<Issue>,
        /** 现场证明挑战是否满足全部条件；与 [ok] 分开，便于诊断/测试。 */
        val proofVerified: Boolean = false,
    ) {
        val reasons: List<Reason> get() = issues.map { it.reason }
    }

    const val injectionProbe =
        "sh /data/adb/ksu/builtin/tricky_store/injection-status.sh 2>/dev/null; " +
            "S=\$?; case \$S in 0) I=1;; 1) I=0;; *) I=unknown;; esac; "

    fun parseInjection(value: String?): Boolean? = when (value) {
        "1" -> true
        "0" -> false
        else -> null
    }

    fun assess(treePresent: Boolean?, keymintPid: Int?, injected: Boolean?): Status = when {
        treePresent == false || keymintPid == 0 || injected == false -> Status.Broken
        treePresent == true && keymintPid != null && keymintPid > 0 && injected == true -> Status.Ready
        else -> Status.Unknown
    }

    /**
     * 纯评估一次硬件证明挑战结果（R-08）。只有以下条件**全部**满足才算 verified：
     *  - probe 返回 ok；
     *  - 没有错误（`error == null`，代表 KeyDescription 扩展成功解析）；
     *  - `securityLevel` 与 `keymasterLevel` 都是 TEE 或 StrongBox（S-2：软件级证明拒绝）；
     *  - `challengeMatched`（证书里的 attestationChallenge 等于本次随机挑战，防重放）；
     *  - `chainVerified`（证书链签名 / issuer-subject 连续性 / 根自签通过）；
     *  - `rootSpkiMatched` 且 `googleRoot`（链末证书 SPKI 精确钉在 Google 根）；
     *  - `deviceLocked == true`；
     *  - `verifiedBootState == VERIFIED`；
     *  - 链至少两张证书（叶子 + 中间/根，`chainSize >= 2`）。
     *
     * `null` 表示首页刷新尚未取得/未能完成证明（pending），不是「通过」。
     */
    fun assessAttestation(result: TeeAttestation.Result?): List<Issue> {
        if (result == null) return listOf(Issue(Reason.PROOF_PENDING))
        if (!result.ok) return listOf(Issue(Reason.PROOF_FAILED))
        val issues = ArrayList<Issue>()
        if (result.error != null) issues += Issue(Reason.PROOF_UNVERIFIED)
        // S-2: 软件 KeyMint（或级别未知）签出的证明不能算硬件证明。
        val levels = listOf(result.securityLevel, result.keymasterLevel)
        if (levels.any { it == TeeAttestation.Level.SOFTWARE }) {
            issues += Issue(Reason.PROOF_SOFTWARE)
        } else if (levels.any { it != TeeAttestation.Level.TEE && it != TeeAttestation.Level.STRONGBOX }) {
            issues += Issue(Reason.PROOF_LEVEL_UNKNOWN)
        }
        if (!result.challengeMatched) issues += Issue(Reason.PROOF_CHALLENGE_MISMATCH)
        if (!result.chainVerified) issues += Issue(Reason.PROOF_CHAIN_UNVERIFIED)
        if (result.deviceLocked != true) issues += Issue(Reason.PROOF_DEVICE_UNLOCKED)
        if (result.verifiedBootState != TeeAttestation.BootState.VERIFIED) {
            issues += Issue(Reason.PROOF_BOOT_UNVERIFIED)
        }
        if (!result.googleRoot || !result.rootSpkiMatched) issues += Issue(Reason.PROOF_ROOT_UNTRUSTED)
        if (result.chainSize < 2) issues += Issue(Reason.PROOF_CHAIN_SHORT)
        return issues
    }

    /**
     * 产品级「TEE 是否真的可用」结论。
     *
     * 必须同时满足：引擎开关开着、内置树存在、keymint 进程存活、keystore2 已注入、
     * keybox 通过校验且未过期、检测器路由为 `on`、OMK 实际文件与 carrier 一致（引擎
     * 需要读取时）、以及一次满足 [assessAttestation] 全部条件的现场证明挑战。
     * 任一不满足都返回 false 与具体原因，供首页/分数/诊断 UI 展示，不再误报 15/15。
     */
    fun assessFull(
        engineEnabled: Boolean,
        engineDir: String?,
        keymintPid: Int,
        injected: Boolean?,
        keyboxOk: Boolean?,
        keyboxDaysLeft: Long?,
        detectorRoute: String?,
        omkPresent: Boolean? = null,
        omkConsistent: Boolean? = null,
        attestation: TeeAttestation.Result? = null,
        managerRouted: Boolean = true,
    ): Assessment {
        val issues = ArrayList<Issue>()
        if (!engineEnabled) issues += Issue(Reason.ENGINE_DISABLED)
        if (engineDir == null) issues += Issue(Reason.ENGINE_TREE_MISSING)
        if (keymintPid <= 0) issues += Issue(Reason.KEYMINT_NOT_RUNNING)
        when (injected) {
            true -> {}
            false -> issues += Issue(Reason.NOT_INJECTED)
            null -> issues += Issue(Reason.INJECTION_UNKNOWN)
        }
        when {
            keyboxOk == null -> issues += Issue(Reason.KEYBOX_UNAVAILABLE)
            !keyboxOk -> issues += Issue(Reason.KEYBOX_INVALID)
            keyboxDaysLeft != null && keyboxDaysLeft < 1 -> issues += Issue(Reason.KEYBOX_EXPIRED)
        }
        val route = detectorRoute?.trim().orEmpty()
        if (!route.startsWith("on")) {
            issues += if (route.isEmpty()) {
                Issue(Reason.DETECTOR_ROUTE_MISSING)
            } else {
                Issue(Reason.DETECTOR_ROUTE_OFF, route.take(48))
            }
        }
        // R-04: 引擎要读 OMK 实际文件时，它必须与 carrier 副本一致/有效；否则 UI 按新 live
        // 报绿而 OMY 仍在用旧箱（双真源裂脑）。
        // OMK 只在"引擎树在 / keymint 还在跑"时才可能被读；开关开着但树已被删时
        // 不该再叠一条 OMK 缺失（原因里已经有 ENGINE_TREE_MISSING）。
        if (engineDir != null || keymintPid > 0) {
            when {
                omkPresent == false -> issues += Issue(Reason.OMK_MISSING)
                omkConsistent == false -> issues += Issue(Reason.OMK_OUT_OF_SYNC)
                omkConsistent == null -> issues += Issue(Reason.OMK_UNKNOWN)
            }
        }
        // 管理器默认不在 OMK 注入范围里：此时现场证明来自真实 TEE，解锁设备的
        // deviceLocked/verifiedBootState 不满足“已锁定/已验证”是预期事实，不是
        // OMK 引擎故障。只有管理器确实被 OMK 注入时，才把现场证明计入健康度。
        val proofIssues = if (managerRouted) assessAttestation(attestation) else emptyList()
        issues += proofIssues
        return Assessment(
            ok = issues.isEmpty(),
            issues = issues,
            proofVerified = managerRouted && proofIssues.isEmpty(),
        )
    }

    fun assess(
        snapshot: TeeDiagnostics.Snapshot,
        attestation: TeeAttestation.Result? = null,
    ): Assessment = assessFull(
        engineEnabled = snapshot.engineEnabled,
        engineDir = snapshot.engineDir,
        keymintPid = snapshot.enginePid,
        injected = snapshot.engineInjected,
        keyboxOk = snapshot.keybox?.ok,
        keyboxDaysLeft = snapshot.keyboxDaysLeft,
        detectorRoute = snapshot.detectorRoute,
        omkPresent = snapshot.omkPresent,
        omkConsistent = snapshot.omkConsistent,
        attestation = attestation,
        managerRouted = snapshot.managerRouted,
    )
}
