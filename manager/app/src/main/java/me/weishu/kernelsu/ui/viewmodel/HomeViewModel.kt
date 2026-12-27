package me.weishu.kernelsu.ui.viewmodel

import android.os.Build
import android.system.Os
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.topjohnwu.superuser.ShellUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.weishu.kernelsu.BuildConfig
import me.weishu.kernelsu.Natives
import me.weishu.kernelsu.R
import me.weishu.kernelsu.data.repository.SettingsRepository
import me.weishu.kernelsu.data.repository.SettingsRepositoryImpl
import me.weishu.kernelsu.getKernelVersion
import me.weishu.kernelsu.ksuApp
import me.weishu.kernelsu.ui.screen.home.HomeUiState
import me.weishu.kernelsu.ui.screen.home.SystemInfo
import me.weishu.kernelsu.ui.screen.home.XecScore
import me.weishu.kernelsu.ui.screen.home.getManagerVersion
import me.weishu.kernelsu.ui.screen.settings.TeeAttestation
import me.weishu.kernelsu.ui.screen.settings.TeeDiagnostics
import me.weishu.kernelsu.ui.screen.tools.KeyboxAutoUpdater
import me.weishu.kernelsu.ui.util.TeeEngineHealth
import me.weishu.kernelsu.widget.XecScoreWidgetProvider
import me.weishu.kernelsu.widget.XecWidgetSnapshot
import me.weishu.kernelsu.widget.XecWidgetStore
import me.weishu.kernelsu.ui.util.checkNewVersion
import me.weishu.kernelsu.ui.util.getKsuDaemonPath
import me.weishu.kernelsu.ui.util.getRootShell
import me.weishu.kernelsu.ui.util.getSELinuxStatusRaw
import me.weishu.kernelsu.ui.util.KsuCli
import me.weishu.kernelsu.ui.util.module.LatestVersionInfo
import me.weishu.kernelsu.ui.util.resolveDeviceName
import me.weishu.kernelsu.ui.util.rootAvailable
import java.util.ArrayList

class HomeViewModel(
    private val settingsRepo: SettingsRepository = SettingsRepositoryImpl()
) : ViewModel() {

    // 2026-11-11 审计 P0：这里原来是 `MutableStateFlow(buildState())` —— 构造器跑在
    // **主线程**（HomeScreen.kt:40 用 viewModel() 创建），而 buildState() 里有 3 条
    // root shell `fastCmd` + `getSELinuxStatusRaw()`（每次都 new 一条 `sh`）+ 设备名解析。
    // 冷启动就等于在主线程上等 2 次进程创建和最多 5 次 root shell 往返。
    //
    // 现在首帧只做**纯内存**的部分（deep = false：不碰任何 shell），真正的探测交给
    // init 里的 refresh()，那条路本来就在 Dispatchers.IO 上。
    // 首帧会显示「正在获取 Root」而不是「获取 Root 失败」，这正是 rootProbeSettled
    // 那道闸门存在的意义（见 HomeUiState.kt:56 的注释）。
    private val _uiState = MutableStateFlow(buildState(deep = false))
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    /** 当前在跑的那一轮刷新；用于重入合并（见 [refresh]）。 */
    private var refreshJob: Job? = null
    private var refreshPending = false

    /**
     * 慢探测独立于首屏刷新：TEE 健康（keybox 校验 + 硬件证明）和版本检查都含
     * root shell / 网络等待，绝不能让首页状态停在 isRefreshing 上等它们。
     */
    private var teeJob: Job? = null
    private var teeCheckPending = false
    private var teeCheckFresh = false
    private var versionJob: Job? = null
    private var versionCheckPending = false
    private var indicatorRequested = false

    init {
        // 首帧只是"占位"，真正的状态靠这一轮拿到（在 IO 线程上）。
        viewModelScope.launch { refresh() }
        // 开机早期被拉起时首帧算出的是"没有 root"。KsuCli 的后台补探晚一点拿到 root
        // 之后必须让首页重算一次，否则界面会一直停在无 root —— 用户看到的"重启后
        // root 掉了"有一半是这种界面滞留，而不是 root 真的丢。
        viewModelScope.launch {
            KsuCli.rootReady
                .filter { it }
                .collect {
                    refresh()
                    // 引擎自修与自动换箱会长时间占用 root shell（builtin start 最长 240s），
                    // 先让首页基础状态落定，再在后台单独跑；不再和首屏刷新串行或抢 shell 队头。
                    viewModelScope.launch {
                        delay(ROOT_MAINTENANCE_DELAY_MS)
                        try {
                            me.weishu.kernelsu.ui.util.TeeEngineStartup.ensureStarted()
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            android.util.Log.w("HomeViewModel", "Engine readiness check failed", error)
                        }
                        // Home 首次组合可能早于 root / boot gate / 网络就绪；root 就绪后重试一次
                        // 自动换箱（KeyboxAutoUpdater 内部有 Mutex + 真实 gate + HTTPS 策略）。
                        try {
                            val outcome = KeyboxAutoUpdater.maybeUpdate(ksuApp)
                            // 自动换箱成功会改变证明链；作废缓存，下面 refresh() 会重新挑战（L-3）。
                            if (outcome is KeyboxAutoUpdater.Outcome.Applied) TeeAttestation.clear()
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // 自动换箱失败不影响首页；结果已由 KeyboxAutoUpdater 记录。
                        }
                        // 引擎自修/换箱可能改变证明链，回来强制重探一次 TEE（后台跑，不挡界面）。
                        refresh(forceTee = true)
                    }
                }
        }
        // 第一次探测落定（成功或失败）也要重算一次：首帧的 isRootAvailable 只是
        // "还没问到"，探测落定之后才允许出现「获取 Root 失败」这类告警。
        viewModelScope.launch {
            KsuCli.probeSettled
                .filter { it }
                .collect { refresh() }
        }
    }

    fun refresh(
        forceVersionCheck: Boolean = false,
        forceTee: Boolean = false,
        showIndicator: Boolean = false,
    ) {
        // 2026-11-09：首页、工具箱、下拉刷新、顶栏刷新会同时打进来；以前每次调用都
        // 新开一个协程，几条探测（root shell / 更新检查）并发跑会互相覆盖状态流。
        // 这里做**重入合并**：已经有一轮在跑就忽略新请求 —— 一轮跑完状态一定比旧的新。
        //
        // 2026-12-26：只有用户主动下拉/点刷新才显示转圈。init / rootReady / probeSettled /
        // 首次进入 / 回前台这些自动刷新都在后台静默进行，否则一打开就满屏「加载中」。
        if (showIndicator) {
            indicatorRequested = true
            _uiState.update { it.copy(isRefreshing = true) }
        }
        if (forceVersionCheck) versionCheckPending = true
        if (forceTee) {
            teeCheckFresh = true
            teeCheckPending = true
        }
        if (refreshJob?.isActive == true) {
            refreshPending = true
            return
        }
        refreshJob = viewModelScope.launch {
            try {
                val baseState = withContext(Dispatchers.IO) { buildState() }
                // 先落基础状态并立刻收起刷新指示器：TEE 体检（keybox 校验最长 8s + 硬件
                // 证明 8s）与版本请求（两路网络）都放到后台补充，拿到结果再各自 update。
                // 旧实现等完全部结果才 update，冷启动会一直卡在「加载中」。
                _uiState.update { current ->
                    baseState.copy(
                        // 用户主动刷新的转圈保持到这一轮结束（finally 里清掉）；
                        // 自动刷新则始终保持 false。
                        isRefreshing = current.isRefreshing,
                        // buildState 每次都会重置版本信息；保留当前值，避免更新卡在
                        // 后台复查期间闪没。
                        latestVersionInfo = current.latestVersionInfo,
                        // root 可用时保留上一次 TEE 结论直至新探针返回；root 不可用时清掉。
                        teeHealthy = if (baseState.isRootAvailable) current.teeHealthy else null,
                        teeHealthIssues = if (baseState.isRootAvailable) current.teeHealthIssues else emptyList(),
                    )
                }
                publishWidgetState(_uiState.value)
                scheduleTeeAssessment(baseState.isRootAvailable)
                scheduleVersionCheck(force = versionCheckPending)
            } finally {
                // 失败也要收指示器：宁可让用户看到"没刷出来"，也不要一直转圈。
                _uiState.update { it.copy(isRefreshing = false) }
                refreshJob = null
                if (refreshPending && isActive) {
                    refreshPending = false
                    if (indicatorRequested) _uiState.update { it.copy(isRefreshing = true) }
                    refresh()
                } else {
                    indicatorRequested = false
                }
            }
        }
    }

    /**
     * 完整 TEE 健康：状态指标（keybox 校验 / 路由 / OMK 实际文件）+ 一次现场硬件
     * 证明挑战（TeeAttestation，90s 进程内缓存）。两者并发探测，任一失败都不报绿；
     * 探测失败按未知处理，证明缺失/失败会给出明确原因（R-08）。
     *
     * 只在后台跑，结果回来后再替换当前状态；同一时刻只允许一轮在飞。
     */
    private fun scheduleTeeAssessment(rootAvailable: Boolean) {
        if (!rootAvailable) return
        if (teeJob?.isActive == true) {
            teeCheckPending = true
            return
        }
        teeJob = viewModelScope.launch {
            do {
                val fresh = teeCheckFresh
                teeCheckFresh = false
                teeCheckPending = false
                val teeAssessment = withContext(Dispatchers.IO) {
                    runCatching {
                        val snapshot = TeeDiagnostics.probe(fresh = fresh)
                        // 管理器默认不注入 OMK：自检拿到的是真实 TEE 证明，不能拿
                        // deviceLocked/verifiedBootState 去判 OMK 失败；跳过这次挑战，
                        // 省掉不必要的 KeyStore 密钥生成与等待。
                        val attestation = if (snapshot.managerRouted) {
                            runCatching {
                                withTimeoutOrNull(ATTESTATION_TIMEOUT_MS) { TeeAttestation.probeCached() }
                            }.getOrNull()
                        } else {
                            null
                        }
                        TeeEngineHealth.assess(snapshot, attestation)
                    }.getOrNull()
                }
                val teeIssues = teeAssessment?.issues?.map { it.localized() }.orEmpty()
                _uiState.update { state ->
                    // 探测期间 root 已掉：不要把旧探针结果写回；baseState 已清空 TEE 字段。
                    if (!state.isRootAvailable) {
                        state
                    } else {
                        state.copy(teeHealthy = teeAssessment?.ok, teeHealthIssues = teeIssues)
                    }
                }
                publishWidgetState(_uiState.value)
            } while (teeCheckPending)
        }
    }

    /**
     * 版本/下载量检查放后台，带单次请求硬超时与 TTL 缓存（见 checkNewVersion）。
     * 刷新期间又来了新的强制检查请求时，当前这轮结束后补跑一轮。
     */
    private fun scheduleVersionCheck(force: Boolean = false) {
        if (force) versionCheckPending = true
        if (versionJob?.isActive == true) return
        versionJob = viewModelScope.launch {
            do {
                val forceNow = versionCheckPending
                versionCheckPending = false
                val latestVersionInfo = withContext(Dispatchers.IO) {
                    runCatching { checkNewVersion(force = forceNow) }.getOrNull()
                }
                if (latestVersionInfo != null) {
                    _uiState.update { it.copy(latestVersionInfo = latestVersionInfo) }
                }
            } while (versionCheckPending)
        }
    }

    /**
     * The widget is a cold-start surface: when the process is dead it cannot
     * recompute root/SELinux/TEE, so Home writes the last known result here.
     * The one-tap action itself is token-authenticated elsewhere.
     */
    private suspend fun publishWidgetState(state: HomeUiState) {
        val score = XecScore.evaluate(state)
        val summary = ksuApp.getString(
            when {
                score.total >= 90 -> R.string.xec_widget_status_s
                score.total >= 75 -> R.string.xec_widget_status_a
                score.total >= 60 -> R.string.xec_widget_status_b
                score.total >= 40 -> R.string.xec_widget_status_c
                else -> R.string.xec_widget_status_d
            },
        )
        val detail = ksuApp.getString(
            R.string.xec_widget_detail,
            score.rank.name,
            score.passed,
            score.items.size,
        )
        withContext(Dispatchers.IO) {
            runCatching {
                XecWidgetStore.write(
                    ksuApp,
                    XecWidgetSnapshot(
                        score = score.total,
                        rank = score.rank.name,
                        summary = summary,
                        detail = detail,
                        active = score.isHealthy,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                XecScoreWidgetProvider.updateAll(ksuApp)
            }
        }
    }

    /**
     * 算一份完整状态。
     *
     * @param deep false = **只做纯内存计算**，一次 shell 都不起（首帧用）；
     *             true  = 完整探测（root 壳、SELinux、SUSFS、TEE），只能在 IO 线程调用。
     */
    private fun buildState(deep: Boolean = true): HomeUiState {
        val kernelVersion = getKernelVersion()
        val isManager = Natives.isManager
        val ksuVersion = if (isManager) Natives.version else null
        // 内核里有 KernelSU、但这个包不是它认的管理器（刷了上游内核/上游 LKM 就是这种形态）。
        // 这时 ksuVersion 恒为 null，但 root 走 allowlist 是能用的；不区分就会把
        // "root 明明可用"显示成"内核未运行"。只在 deep 探测且本包不是管理器时问一句：
        //  · 内置形态没有 /sys/module/kernelsu，所以还要看上游的 /data/adb/ksud 或 /data/adb/ksu；
        //  · Magisk 设备同样"有 root 但没管理器身份"，必须排除，否则会被误标成外部 KernelSU。
        val externalKernelSu = if (deep && !isManager) {
            val hasRoot = runCatching { rootAvailable() }.getOrDefault(false)
            if (!hasRoot) {
                false
            } else {
                runCatching {
                    val shell = getRootShell()
                    ShellUtils.fastCmd(
                        shell,
                        "if command -v magisk >/dev/null 2>&1 || [ -d /data/adb/magisk ]; then " +
                            "echo -n no; " +
                            "elif [ -d /sys/module/kernelsu ] || [ -e /data/adb/ksud ] || " +
                            "[ -e /data/adb/ksu/bin/ksud ] || [ -e /data/adb/ksu/ksud ]; then " +
                            "echo -n yes; else echo -n no; fi",
                    ).trim() == "yes"
                }.getOrDefault(false)
            }
        } else {
            false
        }
        val kernelUAPIVersion = if (isManager) Natives.kernelUAPIVersion else null
        val managerUAPIVersion = Natives.managerUAPIVersion
        val lkmMode = ksuVersion?.let { if (kernelVersion.isGKI()) Natives.isLkmMode else null }
        val isRootAvailable = deep && rootAvailable()
        // 守护组件 / SUSFS / SELinux 三条探测合并成**一次** root shell 往返。
        // 旧实现是 4 条独立命令（daemon + version + variant + getenforce），冷启动
        // 每条都要等 shell 队头，合计能把首页首次完整状态拖慢数秒。
        val rootDetails = if (deep && isRootAvailable) probeRootDetails() else null
        val isDaemonPresent = rootDetails?.daemonPresent ?: false
        val susfsVersion = rootDetails?.susfsVersion
        val susfsVariant = rootDetails?.susfsVariant
        val managerVersion = getManagerVersion(ksuApp)

        // 越狱形态是"用过就一直算"：开机后内核模块还没注入时 isLateLoadMode 一定是 false，
        // 只有把这个事实记下来，首页才不会把越狱设备报成"未安装内核"。
        val lateLoadSeen = runCatching {
            if (Natives.isLateLoadMode && !settingsRepo.lateLoadSeen) {
                settingsRepo.lateLoadSeen = true
            }
            settingsRepo.lateLoadSeen || Natives.isLateLoadMode
        }.getOrDefault(Natives.isLateLoadMode)

        return HomeUiState(
            kernelVersion = kernelVersion,
            ksuVersion = ksuVersion,
            lkmMode = lkmMode,
            isLkmBundled = lkmMode == true && Natives.isLkmBundled,
            isManager = isManager,
            externalKernelSu = externalKernelSu,
            isManagerPrBuild = BuildConfig.IS_PR_BUILD,
            isKernelPrBuild = Natives.isPrBuild,
            requiresNewKernel = isManager && Natives.managerUAPIVersion > Natives.kernelUAPIVersion,
            requiresNewManager = isManager && Natives.managerUAPIVersion < Natives.kernelUAPIVersion,
            kernelUAPIVersion = kernelUAPIVersion,
            managerUAPIVersion = managerUAPIVersion,
            isRootAvailable = isRootAvailable,
            isSafeMode = Natives.isSafeMode,
            isLateLoadMode = Natives.isLateLoadMode,
            lateLoadSeen = lateLoadSeen,
            isDaemonPresent = isDaemonPresent,
            susfsVersion = susfsVersion,
            susfsVariant = susfsVariant,
            // TEE 健康由 refresh() 在完整探测后填入；buildState 不重复起第二次 shell。
            checkUpdateEnabled = settingsRepo.checkUpdate,
            latestVersionInfo = LatestVersionInfo(),
            currentManagerVersionCode = managerVersion.versionCode,
            baseVersionCode = BuildConfig.BASE_VERSION_CODE.toLong(),
            systemInfo = SystemInfo(
                kernelVersion = Os.uname().release,
                managerVersion = "${managerVersion.versionName} (${managerVersion.versionCode}-${managerUAPIVersion})",
                deviceModel = resolveDeviceName(),
                fingerprint = Build.FINGERPRINT,
                selinuxStatus = rootDetails?.selinuxStatus
                    ?: if (deep) getSELinuxStatusRaw() else "Unknown",
                seccompStatus = runCatching {
                    Os.prctl(21 /* PR_GET_SECCOMP */, 0, 0, 0, 0)
                }.getOrDefault(-1),
            ),
            rootProbeSettled = deep && KsuCli.probeSettled.value,
        )
    }

    private companion object {
        /** 首页刷新等待现场证明的上限；超时按 proof-pending 处理，绝不阻塞/崩溃首页。 */
        const val ATTESTATION_TIMEOUT_MS = 8_000L
        /** root 就绪后先让首屏基础状态与 TEE 后台体检拿到 shell，再启动引擎维护。 */
        const val ROOT_MAINTENANCE_DELAY_MS = 1_200L
    }

    private data class RootDetails(
        val daemonPresent: Boolean,
        val susfsVersion: String?,
        val susfsVariant: String?,
        val selinuxStatus: String,
    )

    /**
     * 一次 shell 往返取回 root 侧的四个事实：守护组件、SUSFS version/variant、
     * SELinux 状态。`getenforce` 用 `timeout 3` 兜住，脚本失败时返回 null，调用方
     * 仍会退回逐条探测/Unknown，不会把"读不到"报成正常。
     */
    private fun probeRootDetails(): RootDetails? = runCatching {
        val shell = getRootShell()
        val ksud = getKsuDaemonPath()
        val d = '$'
        val script = buildString {
            append("D=0; [ -e /data/adb/xudc ] && D=1; echo \"XDAEMON=${d}D\"; ")
            append("V=${d}('").append(ksud).append("' susfs version 2>/dev/null); echo \"XSUSFS=${d}V\"; ")
            append("VA=; if [ -n \"${d}V\" ] && [ \"${d}V\" != unsupport ]; then ")
            append("VA=${d}('").append(ksud).append("' susfs variant 2>/dev/null); fi; ")
            append("echo \"XVARIANT=${d}VA\"; ")
            append("S=${d}(timeout 3 getenforce 2>/dev/null); [ -z \"${d}S\" ] && S=Unknown; echo \"XSELINUX=${d}S\"")
        }
        // 不能用 ShellUtils.fastCmd：它只返回**最后一行**（libsu 的契约），会把
        // 前面的 XDAEMON / XSUSFS / XVARIANT 全丢掉，首页就误报「守护组件缺失」、
        // SUSFS 未检测到。直接读 Job 的完整 out 行列表。
        val out = shell.newJob().add(script).to(ArrayList<String>(), null).exec().out
        val values = out.asSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx) to line.substring(idx + 1).trim()
            }
            .toMap()
        if ("XDAEMON" !in values) return null
        RootDetails(
            daemonPresent = values["XDAEMON"] == "1",
            susfsVersion = values["XSUSFS"]?.takeIf { it.isNotEmpty() },
            susfsVariant = values["XVARIANT"]?.takeIf { it.isNotEmpty() },
            selinuxStatus = values["XSELINUX"]?.takeIf { it in setOf("Enforcing", "Permissive", "Disabled") }
                ?: "Unknown",
        )
    }.getOrNull()
}

/** 把纯评估器返回的原因按当前语言渲染；`detail` 仅用于固定参数（如关闭的检测器路由）。 */
private fun TeeEngineHealth.Issue.localized(): String =
    if (detail != null) ksuApp.getString(reason.label, detail) else ksuApp.getString(reason.label)
