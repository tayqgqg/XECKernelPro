package me.weishu.kernelsu.ui.screen.install

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.weishu.kernelsu.R
import me.weishu.kernelsu.ui.component.dialog.rememberConfirmDialog
import me.weishu.kernelsu.ui.design.glass.xGlassBody
import me.weishu.kernelsu.ui.design.token.Xc
import me.weishu.kernelsu.ui.theme.LocalEnableBlur
import me.weishu.kernelsu.ui.util.BlurredBar
import me.weishu.kernelsu.ui.util.LkmSelection
import me.weishu.kernelsu.ui.util.rememberBlurBackdrop
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.icon.extended.Close
import top.yukonga.miuix.kmp.icon.extended.ConvertFile
import top.yukonga.miuix.kmp.icon.extended.ExpandLess
import top.yukonga.miuix.kmp.icon.extended.ExpandMore
import top.yukonga.miuix.kmp.icon.extended.MoveFile
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import me.weishu.kernelsu.ui.design.token.XcRadius
import me.weishu.kernelsu.ui.design.panel.Xc8Dropdown
import me.weishu.kernelsu.ui.design.panel.Xc8Panel

/**
 * @author weishu
 * @date 2024/3/12.
 */
@Composable
internal fun InstallScreenMiuix(
    uiState: InstallUiState,
    actions: InstallScreenActions,
    snackbarHost: SnackbarHostState,
) {
    val enableBlur = LocalEnableBlur.current
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop(enableBlur)
    val blurActive = backdrop != null
    val barColor = Color.Transparent

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopBar(
                onBack = actions.onBack,
                scrollBehavior = scrollBehavior,
                backdrop = backdrop,
                barColor = barColor,
            )
        },
        popupHost = { },
        snackbarHost = {
            SnackbarHost(
                state = snackbarHost,
                modifier = Modifier.padding(bottom = 20.dp),
            )
        },
        contentWindowInsets = WindowInsets.systemBars.add(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)
    ) { innerPadding ->
        Box(modifier = if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxHeight()
                    .scrollEndHaptic()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .padding(top = 12.dp)
                    .padding(horizontal = 16.dp),
                contentPadding = innerPadding,
                overscrollEffect = null,
            ) {
                item {
                    Card(cornerRadius = XcRadius.md, 
                        modifier = Modifier.fillMaxWidth().xGlassBody(backdrop = backdrop, shape = Xc.shapes.md),
                        colors = CardDefaults.defaultColors(color = Color.Transparent),
                    ) {
                        SelectInstallMethod(
                            state = uiState,
                            onSelected = actions.onSelectMethod,
                            onDownloadFile = actions.onDownloadFile,
                            onSelectBootImage = actions.onSelectBootImage,
                            onSelectAnyKernel = actions.onSelectAnyKernel,
                            onSelectBootImageForKpatch = actions.onSelectBootImageForKpatch,
                            onSelectBootImageForMagisk = actions.onSelectBootImageForMagisk,
                            onSelectMagiskKeepVerity = actions.onSelectMagiskKeepVerity,
                            onSelectMagiskKeepForceEncrypt = actions.onSelectMagiskKeepForceEncrypt,
                            onSelectMagiskPatchVbmetaFlag = actions.onSelectMagiskPatchVbmetaFlag,
                            onSelectMagiskRecoveryMode = actions.onSelectMagiskRecoveryMode,
                        )
                    }
                    AnimatedVisibility(
                        visible = uiState.canSelectPartition,
                        enter = expandVertically(),
                        exit = shrinkVertically()
                    ) {
                        val isDownload = uiState.installMethod is InstallMethod.DownloadFile
                        val partitionItems = if (isDownload) {
                            uiState.remoteDisplayPartitions
                        } else {
                            uiState.displayPartitions
                        }
                        val partitionIndex = if (isDownload) {
                            uiState.remotePartitionSelectionIndex
                        } else {
                            uiState.partitionSelectionIndex
                        }
                        Xc8Panel(modifier = Modifier.padding(top = 12.dp)) {
                            Xc8Dropdown(
                                items = partitionItems,
                                selectedIndex = partitionIndex,
                                leading = MiuixIcons.ConvertFile,
                                cancelText = stringResource(android.R.string.cancel),
                                title = if (isDownload) {
                                    stringResource(R.string.install_select_partition)
                                } else {
                                    "${stringResource(R.string.install_select_partition)} (${uiState.slotSuffix})"
                                },
                                onSelectedIndexChange = actions.onSelectPartition,
                            )
                        }
                    }
                    AnimatedVisibility(
                        visible = uiState.canForceBackup,
                        enter = expandVertically(),
                        exit = shrinkVertically()
                    ) {
                        Card(cornerRadius = XcRadius.md, 
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp)
                                .xGlassBody(backdrop = backdrop, shape = Xc.shapes.md),
                            colors = CardDefaults.defaultColors(color = Color.Transparent),
                        ) {
                            CheckboxPreference(
                                title = stringResource(id = R.string.install_force_backup),
                                checked = uiState.forceBackup,
                                summary = stringResource(id = R.string.install_force_backup_summary),
                                onCheckedChange = actions.onSelectForceBackup
                            )
                        }
                    }
                    Card(cornerRadius = XcRadius.md, 
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                            .xGlassBody(backdrop = backdrop, shape = Xc.shapes.md),
                        colors = CardDefaults.defaultColors(color = Color.Transparent),
                    ) {
                        BasicComponent(
                            title = stringResource(id = R.string.install_upload_lkm_file),
                            summary = (uiState.lkmSelection as? LkmSelection.LkmUri)?.let {
                                stringResource(id = R.string.selected_lkm, it.uri.lastPathSegment ?: "(file)")
                            },
                            onClick = actions.onUploadLkm,
                            startAction = {
                                Icon(
                                    MiuixIcons.MoveFile,
                                    tint = colorScheme.onSurface,
                                    modifier = Modifier.padding(end = 12.dp),
                                    contentDescription = null
                                )
                            },
                            endActions = {
                                if (uiState.lkmSelection is LkmSelection.LkmUri) {
                                    IconButton(onClick = actions.onClearLkm) {
                                        Icon(
                                            MiuixIcons.Close,
                                            modifier = Modifier.size(16.dp),
                                            contentDescription = stringResource(android.R.string.cancel),
                                            tint = colorScheme.onSurfaceVariantActions
                                        )
                                    }
                                } else {
                                    val layoutDirection = LocalLayoutDirection.current
                                    Icon(
                                        modifier = Modifier
                                            .size(width = 10.dp, height = 16.dp)
                                            .graphicsLayer {
                                                scaleX = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
                                            }
                                            .align(Alignment.CenterVertically),
                                        imageVector = MiuixIcons.Basic.ArrowRight,
                                        contentDescription = null,
                                        tint = colorScheme.onSurfaceVariantActions,
                                    )
                                }
                            }
                        )
                    }
                    Card(cornerRadius = XcRadius.md, 
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                            .xGlassBody(backdrop = backdrop, shape = Xc.shapes.md),
                        colors = CardDefaults.defaultColors(color = Color.Transparent),
                    ) {
                        BasicComponent(
                            title = stringResource(id = R.string.advanced_options),
                            onClick = actions.onAdvancedOptionsClicked,
                            endActions = {
                                Icon(
                                    if (uiState.advancedOptionsShown) MiuixIcons.ExpandLess else MiuixIcons.ExpandMore,
                                    modifier = Modifier.size(16.dp),
                                    tint = colorScheme.onSurfaceVariantActions,
                                    contentDescription = stringResource(R.string.expand),
                                )
                            }
                        )
                        AnimatedVisibility(
                            visible = uiState.advancedOptionsShown,
                            enter = expandVertically() + fadeIn(),
                            exit = shrinkVertically() + fadeOut()
                        ) {
                            Column {
                                CheckboxPreference(
                                    title = stringResource(id = R.string.allow_shell),
                                    checked = uiState.allowShell,
                                    summary = stringResource(id = R.string.allow_shell_summary),
                                    onCheckedChange = actions.onSelectAllowShell
                                )
                                CheckboxPreference(
                                    title = stringResource(id = R.string.enable_adb),
                                    checked = uiState.enableAdb,
                                    summary = stringResource(id = R.string.enable_adb_summary),
                                    onCheckedChange = actions.onSelectEnableAdb
                                )
                                // Magisk 路线专属选项（= boot_patch.sh 的五个环境变量）。
                                // 前四项默认 false（官方默认行为）；LEGACYSAR 的默认值是设备
                                // 自动判定（官方判据），用户没动过时 summary 上标「自动」。
                                // **只在选中该路线时出现** —— GKI / 内核态用户看不到任何
                                // Magisk 相关的选项，这是"两套路线互不污染"在界面上的落实。
                                if (uiState.installMethod is InstallMethod.MagiskPatch) {
                                    CheckboxPreference(
                                        title = stringResource(id = R.string.magisk_patch_keep_verity),
                                        checked = uiState.magiskKeepVerity,
                                        summary = stringResource(id = R.string.magisk_patch_keep_verity_summary),
                                        onCheckedChange = actions.onSelectMagiskKeepVerity
                                    )
                                    CheckboxPreference(
                                        title = stringResource(id = R.string.magisk_patch_keep_forceencrypt),
                                        checked = uiState.magiskKeepForceEncrypt,
                                        summary = stringResource(id = R.string.magisk_patch_keep_forceencrypt_summary),
                                        onCheckedChange = actions.onSelectMagiskKeepForceEncrypt
                                    )
                                    CheckboxPreference(
                                        title = stringResource(id = R.string.magisk_patch_vbmeta_flag),
                                        checked = uiState.magiskPatchVbmetaFlag,
                                        summary = stringResource(id = R.string.magisk_patch_vbmeta_flag_summary),
                                        onCheckedChange = actions.onSelectMagiskPatchVbmetaFlag
                                    )
                                    CheckboxPreference(
                                        title = stringResource(id = R.string.magisk_patch_recovery_mode),
                                        checked = uiState.magiskRecoveryMode,
                                        summary = stringResource(id = R.string.magisk_patch_recovery_mode_summary),
                                        onCheckedChange = actions.onSelectMagiskRecoveryMode
                                    )
                                    // LEGACYSAR：默认值是设备自动判定（Magisk 官方判据），
                                    // 没动过就在 summary 上标「自动」；判错了可以在这里强制打开。
                                    CheckboxPreference(
                                        title = stringResource(id = R.string.magisk_patch_legacy_sar),
                                        checked = uiState.magiskLegacySar,
                                        summary = if (uiState.magiskLegacySarIsAuto) {
                                            stringResource(id = R.string.magisk_patch_legacy_sar_summary) +
                                                " (" + stringResource(id = R.string.magisk_patch_legacy_sar_auto) + ")"
                                        } else {
                                            stringResource(id = R.string.magisk_patch_legacy_sar_summary)
                                        },
                                        onCheckedChange = actions.onSelectMagiskLegacySar
                                    )
                                }
                            }
                        }
                    }
                    TextButton(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp),
                        text = stringResource(id = R.string.install_next),
                        enabled = uiState.installMethod != null,
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        onClick = actions.onNext
                    )
                    Spacer(
                        Modifier.height(
                            WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
                                    WindowInsets.captionBar.asPaddingValues().calculateBottomPadding()
                        )
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectInstallMethod(
    state: InstallUiState,
    onSelected: (InstallMethod) -> Unit,
    onDownloadFile: () -> Unit,
    onSelectBootImage: () -> Unit,
    onSelectAnyKernel: () -> Unit,
    onSelectBootImageForKpatch: () -> Unit,
    onSelectBootImageForMagisk: () -> Unit,
    onSelectMagiskKeepVerity: (Boolean) -> Unit,
    onSelectMagiskKeepForceEncrypt: (Boolean) -> Unit,
    onSelectMagiskPatchVbmetaFlag: (Boolean) -> Unit,
    onSelectMagiskRecoveryMode: (Boolean) -> Unit,
) {
    val confirmDialog = rememberConfirmDialog(
        onConfirm = {
            onSelected(InstallMethod.DirectInstallToInactiveSlot)
        }
    )
    val dialogTitle = stringResource(id = android.R.string.dialog_alert_title)
    val dialogContent = stringResource(id = R.string.install_inactive_slot_warning)

    val onClick = { option: InstallMethod ->
        when (option) {
            is InstallMethod.SelectFile -> onSelectBootImage()
            is InstallMethod.DownloadFile -> onDownloadFile()
            is InstallMethod.AnyKernel -> onSelectAnyKernel()
            is InstallMethod.MagiskPatch -> onSelectBootImageForMagisk()
            is InstallMethod.KernelPatch -> onSelectBootImageForKpatch()
            is InstallMethod.DirectInstall -> onSelected(option)
            is InstallMethod.DirectInstallToInactiveSlot -> confirmDialog.showConfirm(dialogTitle, dialogContent)
        }
    }

    Column {
        // root 形态声明（内核态 5.10+ / 挂载态 5.10 以下）：两种形态互斥、不会共存，
        // ksud 侧由 root_mode 闸门强制，这里让用户在选安装方式前就看到自己所处的一侧。
        state.rootModeTip?.let { tip ->
            Text(
                text = tip,
                fontSize = 12.sp,
                color = colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }
        state.installMethodOptions.forEach { option ->
            // 需要 root + GKI 的三项始终在列表里，条件不满足时只是变灰 + 显示原因，
            // 而不是整项消失（消失就是用户报的"没看见 GKI 功能"）。
            val gated = option is InstallMethod.AnyKernel ||
                    option is InstallMethod.DirectInstall ||
                    option is InstallMethod.DirectInstallToInactiveSlot
            val blockedReason = when {
                // Magisk 路线的不可用原因是「本 APK 没带 Magisk 官方载荷」，与 root/GKI 无关
                option is InstallMethod.MagiskPatch -> state.magiskPatchBlockedReason
                // KernelPatch 的不可用原因是「本 APK 没带 kptools 载荷」，与 root/GKI 无关
                option is InstallMethod.KernelPatch -> state.kernelPatchBlockedReason
                gated -> state.gatedInstallBlockedReason
                else -> null
            }
            val available = blockedReason == null
            val interactionSource = remember { MutableInteractionSource() }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(if (available) 1f else 0.45f)
                    .toggleable(
                        value = option.javaClass == state.installMethod?.javaClass,
                        onValueChange = { if (available) onClick(option) },
                        enabled = available,
                        role = Role.RadioButton,
                        indication = LocalIndication.current,
                        interactionSource = interactionSource
                    )
            ) {
                CheckboxPreference(
                    title = stringResource(id = option.label),
                    summary = blockedReason ?: option.summary,
                    checked = option.javaClass == state.installMethod?.javaClass,
                    onCheckedChange = { if (available) onClick(option) },
                )
            }
        }
    }
}

@Composable
private fun TopBar(
    onBack: () -> Unit = {},
    scrollBehavior: ScrollBehavior,
    backdrop: LayerBackdrop?,
    barColor: Color,
) {
    BlurredBar(backdrop) {
        TopAppBar(
            color = barColor,
            title = stringResource(R.string.install),
            navigationIcon = {
                IconButton(
                    onClick = onBack
                ) {
                    val layoutDirection = LocalLayoutDirection.current
                    Icon(
                        modifier = Modifier.graphicsLayer {
                            if (layoutDirection == LayoutDirection.Rtl) scaleX = -1f
                        },
                        imageVector = MiuixIcons.Back,
                        tint = colorScheme.onSurface,
                        contentDescription = null,
                    )
                }
            },
            scrollBehavior = scrollBehavior
        )
    }
}
