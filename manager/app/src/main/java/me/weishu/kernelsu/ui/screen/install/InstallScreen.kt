package me.weishu.kernelsu.ui.screen.install

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.dropUnlessResumed
import me.weishu.kernelsu.ui.util.KsuCli
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.R
import me.weishu.kernelsu.getKernelVersion
import me.weishu.kernelsu.kpatch.KPatch
import me.weishu.kernelsu.mountstate.MagiskPatch
import me.weishu.kernelsu.ui.component.choosekmidialog.ChooseKmiDialog
import me.weishu.kernelsu.ui.component.dialog.DownloadDialog
import me.weishu.kernelsu.ui.component.dialog.rememberLoadingDialog
import me.weishu.kernelsu.ui.navigation3.LocalNavigator
import me.weishu.kernelsu.ui.navigation3.Route
import me.weishu.kernelsu.ui.screen.flash.FlashIt
import me.weishu.kernelsu.ui.util.LkmSelection
import me.weishu.kernelsu.ui.util.getAvailablePartitions
import me.weishu.kernelsu.ui.util.getCurrentKmi
import me.weishu.kernelsu.ui.util.getDefaultPartition
import me.weishu.kernelsu.ui.util.getSlotSuffix
import me.weishu.kernelsu.ui.util.isAbDevice
import me.weishu.kernelsu.ui.util.isMountState
import me.weishu.kernelsu.ui.util.probeRemoteBootPartitions
import me.weishu.kernelsu.ui.util.rootAvailable
import top.yukonga.miuix.kmp.basic.SnackbarHostState as MiuixSnackbarHostState

@Composable
fun InstallScreen() {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val miuixSnackbarHost = remember { MiuixSnackbarHostState() }
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var probeJob by remember { mutableStateOf<Job?>(null) }
    val loadingDialog = rememberLoadingDialog()

    var installMethod by rememberSaveable { mutableStateOf<InstallMethod?>(null) }
    var downloadDialogShown by rememberSaveable { mutableStateOf(false) }
    var remotePartitions by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var remotePartitionSelectionIndex by rememberSaveable { mutableIntStateOf(0) }
    var lkmSelection by rememberSaveable { mutableStateOf<LkmSelection>(LkmSelection.KmiNone) }
    var partitionSelectionIndex by rememberSaveable { mutableIntStateOf(0) }
    var hasCustomSelected by rememberSaveable { mutableStateOf(false) }
    val showChooseKmiDialog = rememberSaveable { mutableStateOf(false) }
    var advancedOptionsShown by rememberSaveable { mutableStateOf(false) }
    var allowShell by rememberSaveable { mutableStateOf(false) }
    var enableAdb by rememberSaveable { mutableStateOf(false) }
    var forceBackup by rememberSaveable { mutableStateOf(false) }
    // Magisk 修补的高级选项（= boot_patch.sh 的五个环境变量，默认全 false = 官方默认）
    var magiskKeepVerity by rememberSaveable { mutableStateOf(false) }
    var magiskKeepForceEncrypt by rememberSaveable { mutableStateOf(false) }
    var magiskPatchVbmetaFlag by rememberSaveable { mutableStateOf(false) }
    var magiskRecoveryMode by rememberSaveable { mutableStateOf(false) }
    // legacy SAR（boot_patch.sh 的第五个环境变量）：默认跟随设备自动判定值，
    // null = 用户还没显式设置过 → 一直算"自动"。用户改过就按用户的，不再被探测结果覆盖。
    var magiskLegacySar by rememberSaveable { mutableStateOf<Boolean?>(null) }

    val rootReady by KsuCli.rootReady.collectAsStateWithLifecycle()
    val rootProbeSettled by KsuCli.probeSettled.collectAsStateWithLifecycle()
    val currentKmi by produceState(initialValue = "") { value = withContext(Dispatchers.IO) { getCurrentKmi() } }
    // Boot metadata may be read through the non-root fallback during startup.
    // Refresh it with the root gate so a later grant also restores partitions
    // and replaces the guessed default before direct installation.
    val partitions by produceState(initialValue = emptyList(), rootReady, rootProbeSettled) {
        value = withContext(Dispatchers.IO) { getAvailablePartitions() }
    }
    val defaultPartition by produceState(initialValue = "", rootReady, rootProbeSettled) {
        value = withContext(Dispatchers.IO) { getDefaultPartition() }
    }
    // root 与 GKI 用 null 表示「尚未探测完成」：探测期间这几项按可用渲染，
    // 结果回来后再决定是否降级成「可见但不可用」，避免首帧闪一下灰态。
    // Re-probe when the background shell acquisition changes state. A first
    // non-root fallback must not leave direct installation disabled forever.
    val rootAvailable by produceState<Boolean?>(initialValue = null, rootReady, rootProbeSettled) {
        value = withContext(Dispatchers.IO) { rootAvailable() }
    }
    val isAbDevice by produceState(initialValue = false, rootReady, rootProbeSettled) {
        value = withContext(Dispatchers.IO) { isAbDevice() }
    }
    val isGkiDevice by produceState<Boolean?>(initialValue = null) { value = getKernelVersion().isGKI() }
    // 路线判据只有一处（ui/util/RootRoute.kt 的 isMountState）：没有 KSU 驱动应答且内核
    // 低于 5.10。Magisk 官方修补只在挂载态出现；<5.10 但有 KSU 驱动（KPatch）是内核态，
    // 不能把挂载态那套 UI 露给它。remember 掉：不必每次重组都去问一遍驱动。
    // isMountState 会 netlink 读挂载环境，不能放在 remember 的合成线程上跑。
    val isMountStateDevice by produceState(initialValue = false) {
        value = withContext(Dispatchers.IO) { isMountState }
    }
    // KernelPatch 载荷是否真的随这个 APK 打包（kptools 在 nativeLibraryDir 里）。
    // 发版工作流会下载并校验 sha256；管理器单独构建的工作流（build-manager.yml）不会。
    // 不探测就会在 5.10 以下设备上给出一个「点了必失败」的入口。
    val kpatchAvailable by produceState<Boolean?>(initialValue = null) {
        value = runCatching { KPatch.available(context) }.getOrDefault(false)
    }
    // Magisk 路线的载荷（官方 magiskboot/magiskinit/... + boot_patch.sh）是否随包：
    // 与 kptools 同性质，发版 APK 必有、build-manager.yml 单独构建的没有。
    val magiskPatchAvailable by produceState<Boolean?>(initialValue = null) {
        value = runCatching { MagiskPatch.available(context) }.getOrDefault(false)
    }
    // legacy SAR 自动判定（官方脚本靠这个环境变量决定要不要改内核 skip_initramfs）。
    // 判据要读 /proc/mounts，不能压在组合 / 主线程上，扔到 IO 里算。
    val magiskLegacySarDetected by produceState(initialValue = false) {
        value = withContext(Dispatchers.IO) {
            runCatching { MagiskPatch.detectLegacySar() }.getOrDefault(false)
        }
    }
    // 实际传给脚本的值：用户没动过就是自动判定值（"自动"）。
    val magiskLegacySarEffective = magiskLegacySar ?: magiskLegacySarDetected

    val selectFileTip = stringResource(id = R.string.select_file_tip, defaultPartition)
    val selectFileTipNoGki = stringResource(id = R.string.select_file_tip_nogki)
    val downloadFileMsg = stringResource(id = R.string.download_dialog_msg)
    val anyKernelTip = stringResource(id = R.string.install_anykernel_tip)
    val kernelPatchTip = stringResource(id = R.string.kernel_patch_summary)
    val kernelPatchUnavailableTip = stringResource(id = R.string.kernel_patch_unavailable)
    // Magisk 路线（<5.10 的正式路线）：**用 Magisk 官方的修补方式** —— 用户选 boot.img
    // （A-only legacy SAR 机型选 recovery），管理器把官方载荷摆好、跑官方脚本，
    // 产出 new-boot.img 再导出。不需要 root，也不进 Flash 流程。
    val magiskPatchTip = stringResource(id = R.string.magisk_patch_summary)
    val magiskPatchUnavailableTip = stringResource(id = R.string.magisk_patch_unavailable)
    // root 形态说明：判据只有一处（isMountState），首帧就是准的。
    val rootModeTip = if (isMountStateDevice) {
        stringResource(id = R.string.root_mode_mount)
    } else {
        stringResource(id = R.string.root_mode_kernel)
    }
    val installRequiresRoot = stringResource(id = R.string.install_requires_root)
    val installRequiresGki = stringResource(id = R.string.install_requires_gki)
    // kpatch 补丁成品（cache 内），等待用户选保存位置。
    var pendingPatchedFile by remember { mutableStateOf<java.io.File?>(null) }

    // AnyKernel3 / 直接安装 / 安装到未使用槽位这三项以前被
    // `rootAvailable && isGkiDevice` 在 buildList 阶段整体丢弃，条件不满足时
    // 界面上不留任何痕迹，用户会以为这个版本干脆没有 GKI 功能。现在三项始终
    // 入列，只在条件不满足时降级成「可见但不可用」，并把原因写进 summary。
    // `null`（尚未探测完成）视为可用，避免首帧闪灰；只有明确探测出为 false 才降级。
    // 这里用 `== false` 而不是 `!rootAvailable`：这两个值来自 produceState 的委托属性，
    // 委托属性不支持 smart cast，取反后仍是 Boolean? 会编译不过。
    val gatedInstallBlockedReason: String? = when {
        rootAvailable == false -> installRequiresRoot
        isGkiDevice == false -> installRequiresGki
        else -> null
    }
    // KernelPatch 路线只在 5.10 以下的内核态（有 KSU 驱动，非挂载态）设备上出现；出现了
    // 但 APK 里没有 kptools（载荷缺失）时把原因写到 summary 上并禁用，而不是让用户点到
    // 一半才失败。
    val kernelPatchBlockedReason: String? =
        if (isGkiDevice == false && !isMountStateDevice && kpatchAvailable == false) {
            kernelPatchUnavailableTip
        } else {
            null
        }
    // Magisk 路线同理，但判据是官方载荷（magiskboot 等）在不在。
    val magiskPatchBlockedReason: String? =
        if (isMountStateDevice && magiskPatchAvailable == false) magiskPatchUnavailableTip else null
    // `isGkiDevice` 必须留在 key 里：探测完成时它从 null 变成 true/false，
    // 下面 SelectFile 的 summary 要跟着从「非 GKI」提示换成 GKI 提示。
    val installMethodOptions = remember(isAbDevice, isGkiDevice, isMountStateDevice, kpatchAvailable, magiskPatchAvailable, kernelPatchBlockedReason, magiskPatchBlockedReason, selectFileTip, selectFileTipNoGki, downloadFileMsg, anyKernelTip, kernelPatchTip, magiskPatchTip) {
        buildList {
            add(InstallMethod.SelectFile(summary = if (isGkiDevice == true) selectFileTip else selectFileTipNoGki))
            add(InstallMethod.DownloadFile(summary = downloadFileMsg))
            add(InstallMethod.AnyKernel(summary = anyKernelTip))
            add(InstallMethod.DirectInstall)
            if (isAbDevice) add(InstallMethod.DirectInstallToInactiveSlot)
            add(InstallMethod.PrivilegeUpdate)
            // 两条非 GKI 路线按形态二分，互斥：
            //  - 挂载态（没有 KSU 驱动 + <5.10）：Magisk 官方修补是正式路线；
            //  - 内核态（<5.10 但有 KSU 驱动，KPatch）：只剩 KernelPatch 通道。
            // GKI 设备走上面的直刷；非 GKI 但有驱动的设备不许看到任何 Magisk 入口。
            if (isMountStateDevice) {
                add(InstallMethod.MagiskPatch(summary = magiskPatchBlockedReason ?: magiskPatchTip))
            } else if (isGkiDevice == false) {
                add(InstallMethod.KernelPatch(summary = kernelPatchBlockedReason ?: kernelPatchTip))
            }
        }
    }

    val isOta = installMethod is InstallMethod.DirectInstallToInactiveSlot
    val slotSuffix by produceState(initialValue = "", isOta, rootReady, rootProbeSettled) { value = getSlotSuffix(isOta) }
    val defaultIndex = remember(partitions, defaultPartition) {
        partitions.indexOf(defaultPartition).coerceAtLeast(0)
    }

    LaunchedEffect(partitions, defaultIndex, hasCustomSelected) {
        if (partitions.isEmpty()) return@LaunchedEffect
        if (!hasCustomSelected) {
            partitionSelectionIndex = defaultIndex.coerceIn(0, partitions.lastIndex)
        } else if (partitionSelectionIndex > partitions.lastIndex) {
            partitionSelectionIndex = partitions.lastIndex
        }
    }

    val displayPartitions = remember(partitions, defaultPartition) {
        partitions.map { name -> if (defaultPartition == name) "$name (default)" else name }
    }
    val remoteDisplayPartitions = remember(remotePartitions, defaultPartition) {
        remotePartitions.map { name -> if (defaultPartition == name) "$name (default)" else name }
    }

    fun showMessage(message: String) {
        scope.launch {
            miuixSnackbarHost.showSnackbar(message)
        }
    }

    val onInstall = {
        installMethod?.let { method ->
            navigator.push(
                Route.Flash(
                    when (method) {
                        is InstallMethod.DownloadFile -> FlashIt.DownloadBoot(
                            url = method.url ?: return@let,
                            partition = method.partition ?: return@let,
                            lkm = lkmSelection,
                            allowShell = allowShell,
                            enableAdb = enableAdb,
                            // 备份开关只对 SelectFile 展示；其它 method 不再偷偷带上它。
                            backup = method is InstallMethod.SelectFile && forceBackup
                        )
                        is InstallMethod.AnyKernel -> FlashIt.FlashAnyKernel(
                            uri = method.uri ?: return@let
                        )
                        // Magisk 路线不走 Flash（产物由用户自己刷），万一被调到这里
                        // 也绝不能退化成 `boot = null` 的 root 直刷。
                        is InstallMethod.MagiskPatch -> return@let
                        else -> FlashIt.FlashBoot(
                            boot = if (method is InstallMethod.SelectFile) method.uri else null,
                            lkm = lkmSelection,
                            ota = method is InstallMethod.DirectInstallToInactiveSlot,
                            partition = partitions.getOrNull(partitionSelectionIndex),
                            allowShell = allowShell,
                            enableAdb = enableAdb,
                            backup = method is InstallMethod.SelectFile && forceBackup
                        )
                    }
                )
            )
        }
    }

    ChooseKmiDialog(
        show = showChooseKmiDialog.value,
        onDismissRequest = { showChooseKmiDialog.value = false },
        onSelected = { kmi ->
            kmi?.let {
                lkmSelection = LkmSelection.KmiString(it)
                onInstall()
            }
        }
    )

    DownloadDialog(
        show = downloadDialogShown,
        onConfirm = { url ->
            downloadDialogShown = false
            probeJob?.cancel()
            probeJob = scope.launch {
                try {
                    loadingDialog.showLoading()
                    val result = probeRemoteBootPartitions(url)
                    if (result.partitions.isEmpty()) {
                        showMessage(resources.getString(R.string.download_no_boot_partition))
                    } else {
                        val defaultIdx = result.partitions.indexOf(defaultPartition).coerceAtLeast(0)
                        remotePartitions = result.partitions
                        remotePartitionSelectionIndex = defaultIdx
                        installMethod = InstallMethod.DownloadFile(
                            url = url,
                            partition = result.partitions[defaultIdx],
                            summary = downloadFileMsg,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    showMessage(
                        resources.getString(R.string.download_probe_failed, e.message ?: "")
                    )
                } finally {
                    loadingDialog.hide()
                }
            }
        },
        onDismiss = { downloadDialogShown = false }
    )

    val selectLkmLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (it.resultCode == Activity.RESULT_OK) {
            it.data?.data?.let { uri ->
                if (isKoFile(context, uri)) {
                    lkmSelection = LkmSelection.LkmUri(uri)
                } else {
                    lkmSelection = LkmSelection.KmiNone
                    showMessage(resources.getString(R.string.install_only_support_ko_file))
                }
            }
        }
    }
    val selectImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (it.resultCode == Activity.RESULT_OK) {
            it.data?.data?.let { uri ->
                installMethod = InstallMethod.SelectFile(uri, summary = if (isGkiDevice == true) selectFileTip else selectFileTipNoGki)
            }
        }
    }
    val selectAnyKernelLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (it.resultCode == Activity.RESULT_OK) {
            it.data?.data?.let { uri ->
                installMethod = InstallMethod.AnyKernel(uri, summary = anyKernelTip)
            }
        }
    }
    val selectKpatchImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (it.resultCode == Activity.RESULT_OK) {
            it.data?.data?.let { uri ->
                installMethod = InstallMethod.KernelPatch(uri, summary = kernelPatchTip)
            }
        }
    }
    val selectMagiskImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (it.resultCode == Activity.RESULT_OK) {
            it.data?.data?.let { uri ->
                installMethod = InstallMethod.MagiskPatch(uri, summary = magiskPatchTip)
            }
        }
    }
    // kpatch 补丁产物保存：用户选位置后把 cache 里的成品拷过去。
    val savePatchedLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val patched = pendingPatchedFile
        if (uri != null && patched != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    patched.inputStream().use { it.copyTo(out) }
                } ?: error("cannot open $uri")
            }.onSuccess {
                showMessage(resources.getString(R.string.kernel_patch_saved))
            }.onFailure {
                showMessage(resources.getString(R.string.kernel_patch_failed, it.message ?: ""))
            }
        }
    }

    val state = InstallUiState(
        installMethod = installMethod,
        lkmSelection = lkmSelection,
        partitionSelectionIndex = partitionSelectionIndex,
        displayPartitions = displayPartitions,
        remoteDisplayPartitions = remoteDisplayPartitions,
        remotePartitionSelectionIndex = remotePartitionSelectionIndex,
        currentKmi = currentKmi,
        slotSuffix = slotSuffix,
        installMethodOptions = installMethodOptions,
        gatedInstallBlockedReason = gatedInstallBlockedReason,
        kernelPatchBlockedReason = kernelPatchBlockedReason,
        rootModeTip = rootModeTip,
        magiskPatchBlockedReason = magiskPatchBlockedReason,
        magiskKeepVerity = magiskKeepVerity,
        magiskKeepForceEncrypt = magiskKeepForceEncrypt,
        magiskPatchVbmetaFlag = magiskPatchVbmetaFlag,
        magiskRecoveryMode = magiskRecoveryMode,
        magiskLegacySar = magiskLegacySarEffective,
        magiskLegacySarIsAuto = magiskLegacySar == null,
        canSelectPartition = installMethod is InstallMethod.DirectInstall ||
            installMethod is InstallMethod.DirectInstallToInactiveSlot ||
            installMethod is InstallMethod.DownloadFile,
        advancedOptionsShown = advancedOptionsShown,
        allowShell = allowShell,
        enableAdb = enableAdb,
        forceBackup = forceBackup,
        canForceBackup = installMethod is InstallMethod.SelectFile,
    )
    val actions = InstallScreenActions(
        onBack = dropUnlessResumed { navigator.pop() },
        onSelectMethod = { method -> installMethod = method },
        onDownloadFile = { downloadDialogShown = true },
        onSelectBootImage = {
            selectImageLauncher.launch(Intent(Intent.ACTION_GET_CONTENT).apply { type = "application/octet-stream" })
        },
        onSelectAnyKernel = {
            selectAnyKernelLauncher.launch(Intent(Intent.ACTION_GET_CONTENT).apply { type = "application/zip" })
        },
        onSelectBootImageForKpatch = {
            selectKpatchImageLauncher.launch(Intent(Intent.ACTION_GET_CONTENT).apply { type = "application/octet-stream" })
        },
        onSelectBootImageForMagisk = {
            selectMagiskImageLauncher.launch(Intent(Intent.ACTION_GET_CONTENT).apply { type = "application/octet-stream" })
        },
        onSelectMagiskKeepVerity = { magiskKeepVerity = it },
        onSelectMagiskKeepForceEncrypt = { magiskKeepForceEncrypt = it },
        onSelectMagiskPatchVbmetaFlag = { magiskPatchVbmetaFlag = it },
        onSelectMagiskRecoveryMode = { magiskRecoveryMode = it },
        onSelectMagiskLegacySar = { magiskLegacySar = it },
        onPrivilegeUpdate = dropUnlessResumed { navigator.push(Route.Privilege(updateMode = true)) },
        onUploadLkm = {
            selectLkmLauncher.launch(Intent(Intent.ACTION_GET_CONTENT).apply { type = "application/octet-stream" })
        },
        onClearLkm = { lkmSelection = LkmSelection.KmiNone },
        onSelectPartition = { index ->
            hasCustomSelected = true
            val method = installMethod
            if (method is InstallMethod.DownloadFile) {
                remotePartitionSelectionIndex = index
                val picked = remotePartitions.getOrNull(index)
                if (picked == null) {
                    // 越界时旧代码把分区置空，随后安装被 `?: return@let` 静默吃掉，
                    // 用户只看到什么都没发生。这里给出提示并保持原选择。
                    scope.launch { miuixSnackbarHost.showSnackbar("The partition list changed, select the package again") }
                } else {
                    installMethod = method.copy(partition = picked)
                }
            } else {
                partitionSelectionIndex = index
            }
        },
        onNext = {
            val method = installMethod
            if (method is InstallMethod.MagiskPatch) {
                // Magisk 路线（<5.10 的正式路线）：选 boot.img（A-only legacy SAR 选 recovery）
                // → 跑 Magisk 官方 boot_patch.sh → 导出它自己产出的 new-boot.img。
                // 管理器不实现任何修补算法，也不进 Flash 流程（那条链建立在 root shell 上）。
                val uri = method.uri
                if (uri == null) {
                    selectMagiskImageLauncher.launch(
                        Intent(Intent.ACTION_GET_CONTENT).apply { type = "application/octet-stream" }
                    )
                } else {
                    scope.launch {
                        val bootFile = java.io.File(context.cacheDir, "magisk_boot_input.img")
                        try {
                            loadingDialog.showLoading()
                            context.contentResolver.openInputStream(uri)?.use { input ->
                                bootFile.outputStream().use(input::copyTo)
                            } ?: error("cannot open boot image")
                            val options = MagiskPatch.Options(
                                keepVerity = magiskKeepVerity,
                                keepForceEncrypt = magiskKeepForceEncrypt,
                                patchVbmetaFlag = magiskPatchVbmetaFlag,
                                recoveryMode = magiskRecoveryMode,
                                // 用户没动过就传自动判定值（见上面的 LEGACYSAR 复选项）。
                                legacySar = magiskLegacySarEffective,
                            )
                            val result = MagiskPatch.patch(context, bootFile, options) { }
                            if (result.success && result.output != null) {
                                pendingPatchedFile = result.output
                                savePatchedLauncher.launch("magisk-patched.img")
                            } else {
                                val tail = result.log.lineSequence()
                                    .lastOrNull { it.isNotBlank() } ?: result.log.take(200)
                                showMessage(resources.getString(R.string.magisk_patch_failed, tail))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            showMessage(resources.getString(R.string.magisk_patch_failed, e.message ?: ""))
                        } finally {
                            loadingDialog.hide()
                            bootFile.delete()
                        }
                    }
                }
            } else if (method is InstallMethod.KernelPatch) {
                // KernelPatch 路线（<5.10）：选 boot.img → kptools 打 kpimg →
                // 成品另存（fastboot/recovery 手动刷）。不进 Flash 流程。
                val uri = method.uri
                if (uri == null) {
                    selectKpatchImageLauncher.launch(
                        Intent(Intent.ACTION_GET_CONTENT).apply { type = "application/octet-stream" }
                    )
                } else {
                    scope.launch {
                        try {
                            loadingDialog.showLoading()
                            val bootFile = java.io.File(context.cacheDir, "kpatch_boot.img")
                            context.contentResolver.openInputStream(uri)?.use { input ->
                                bootFile.outputStream().use(input::copyTo)
                            } ?: error("cannot open boot image")
                            val result = KPatch.patch(context, bootFile) { }
                            if (result.success && result.output != null) {
                                pendingPatchedFile = result.output
                                savePatchedLauncher.launch("boot-patched.img")
                            } else {
                                val tail = result.log.lineSequence()
                                    .lastOrNull { it.isNotBlank() } ?: result.log.take(120)
                                showMessage(resources.getString(R.string.kernel_patch_failed, tail))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            showMessage(resources.getString(R.string.kernel_patch_failed, e.message ?: ""))
                        } finally {
                            loadingDialog.hide()
                        }
                    }
                }
            } else {
                val isLkmSelected = lkmSelection != LkmSelection.KmiNone
                val isKmiUnknown = currentKmi.isBlank()
                val isKmiUnresolved = when (installMethod) {
                    // The download flow extracts the KMI itself; no manual
                    // selection needed.
                    is InstallMethod.DownloadFile -> false
                    is InstallMethod.SelectFile -> true
                    is InstallMethod.AnyKernel -> false
                    else -> isKmiUnknown
                }
                if (!isLkmSelected && isKmiUnresolved) {
                    showChooseKmiDialog.value = true
                } else {
                    onInstall()
                }
            }
        },
        onAdvancedOptionsClicked = {
            advancedOptionsShown = !advancedOptionsShown
        },
        onSelectAllowShell = {
            allowShell = it
        },
        onSelectEnableAdb = {
            enableAdb = it
        },
        onSelectForceBackup = {
            forceBackup = it
        }
    )

    InstallScreenMiuix(state, actions, miuixSnackbarHost)
}
