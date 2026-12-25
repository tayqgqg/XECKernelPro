package me.weishu.kernelsu.ui.screen.settings

import me.weishu.kernelsu.ui.component.LanguageDropdown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.automirrored.rounded.Rule
import androidx.compose.material.icons.rounded.Adb
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DeveloperMode
import androidx.compose.material.icons.rounded.Opacity
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.Handyman
import androidx.compose.material.icons.rounded.GetApp
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LayersClear
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Style
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.weishu.kernelsu.R
import me.weishu.kernelsu.BuildConfig
import me.weishu.kernelsu.ui.component.KsuIsValid
import me.weishu.kernelsu.ui.component.dialog.XDialog
import me.weishu.kernelsu.ui.component.dialog.XDialogTitle
import me.weishu.kernelsu.ui.component.dialog.rememberLoadingDialog
import me.weishu.kernelsu.ui.component.miuix.SendLogDialog
import me.weishu.kernelsu.ui.component.dialog.rememberConfirmDialog
import me.weishu.kernelsu.ui.component.uninstalldialog.UninstallDialog
import me.weishu.kernelsu.ui.design.island.IslandTopBar
import me.weishu.kernelsu.ui.design.panel.Xc8Dropdown
import me.weishu.kernelsu.ui.design.panel.Xc8Chevron
import me.weishu.kernelsu.ui.design.panel.Xc8Panel
import me.weishu.kernelsu.ui.design.panel.Xc8Row
import me.weishu.kernelsu.ui.design.panel.Xc8Switch
import me.weishu.kernelsu.ui.design.token.Xc
import me.weishu.kernelsu.ui.theme.LocalEnableBlur
import me.weishu.kernelsu.ui.util.rememberBlurBackdrop
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * @author weishu
 * @date 2023/1/1.
 */
@Composable
fun SettingPagerMiuix(
    uiState: SettingsUiState,
    actions: SettingsScreenActions,
    bottomInnerPadding: Dp,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val enableBlur = LocalEnableBlur.current
    val backdrop = rememberBlurBackdrop(enableBlur)
    val blurActive = backdrop != null
    val barColor = Color.Transparent
    val loadingDialog = rememberLoadingDialog()
    val showUninstallDialog = rememberSaveable { mutableStateOf(false) }
    val showUnloadConfirm = rememberSaveable { mutableStateOf(false) }
    var unloading by rememberSaveable { mutableStateOf(false) }

    // 零足迹卸载确认：跑 ksud unload（恢复钩子、停守护、删模块），随后 stop/start
    // 全部 Android 服务——界面会闪一下，属预期。
    val unloadConfirm = rememberConfirmDialog(
        onConfirm = {
            unloading = true
            com.topjohnwu.superuser.Shell.cmd(
                me.weishu.kernelsu.ui.util.getKsuDaemonPath() + " unload"
            ).submit { unloading = false }
        }
    )
    if (showUnloadConfirm.value) {
        unloadConfirm.showConfirm(
            title = stringResource(id = R.string.settings_unload_title),
            content = stringResource(id = R.string.settings_unload_confirm),
        )
        showUnloadConfirm.value = false
    }
    val showSendLogDialog = rememberSaveable { mutableStateOf(false) }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            // 灵动岛：顶栏本身就是岛的展开态（无玻璃底）；上滑收缩成岛。
            IslandTopBar(
                islandTitle = stringResource(R.string.settings),
                islandLive = null,
                statusActive = me.weishu.kernelsu.Natives.isFullFeatured() || BuildConfig.PREVIEW_UNLOCK_ALL,
            ) {
                TopAppBar(
                    color = Color.Transparent,
                    title = stringResource(R.string.settings),
                    scrollBehavior = scrollBehavior
                )
            }
        },
        popupHost = { },
        contentWindowInsets = WindowInsets.systemBars.add(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal),
    ) { innerPadding ->
        Box(modifier = if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxHeight()
                    .scrollEndHaptic()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .padding(horizontal = 12.dp),
                contentPadding = innerPadding,
                overscrollEffect = null,
            ) {
                item {
                    // MIUI 8 白色分组面板：整行可点等价于原来 miuix 开关的"点行即切换"，
                    // 开关本体仍单独响应，两者都走同一个 onSet 回调。
                    Xc8Panel(modifier = Modifier.padding(top = 12.dp)) {
                        Xc8Row(
                            title = stringResource(id = R.string.settings_check_update),
                            leading = Icons.Rounded.SystemUpdate,
                            onClick = { actions.onSetCheckUpdate(!uiState.checkUpdate) },
                            trailing = {
                                Xc8Switch(
                                    checked = uiState.checkUpdate,
                                    onCheckedChange = actions.onSetCheckUpdate,
                                )
                            },
                        )
                        KsuIsValid {
                            Xc8Row(
                                title = stringResource(id = R.string.settings_module_check_update),
                                leading = Icons.Rounded.SystemUpdateAlt,
                                onClick = { actions.onSetCheckModuleUpdate(!uiState.checkModuleUpdate) },
                                trailing = {
                                    Xc8Switch(
                                        checked = uiState.checkModuleUpdate,
                                        onCheckedChange = actions.onSetCheckModuleUpdate,
                                    )
                                },
                            )
                        }
                    }

                    // 备份与恢复：一年用两次，但用的时候都是在救机器（误删模块、换机搬家、
                    // 刷坏之后想回到上一个可用组合）。
                    // 2026-11-10：不再包在 KsuIsValid 里 —— 它只依赖 root shell，而内核接口
                    // 没被认成 manager（isManager=false）时这段会整段静默消失，真机上表现为
                    // "设置里根本没有备份入口"。面板自己探 root、探不到就禁用并写明原因。
                    ModuleBackupSection()

                    // 密钥库 / 指纹自检已移到「工具箱」（那是排障工具，不是日常设置项）。

                    // 主题 / 主题商城 / 壁纸都是"进去改外观"的入口，收进同一块面板，
                    // 与上面的开关行保持同一种分组语言（原来是三张 miuix 卡里的箭头行）。
                    Xc8Panel(modifier = Modifier.padding(top = 12.dp)) {
                        // 界面风格不再是独立页面：点哪儿就在哪儿弹出 M3 Expressive 浮层。
                        UiLayerPicker { open ->
                            Xc8Row(
                                title = stringResource(R.string.settings_ui_mode),
                                subtitle = stringResource(R.string.settings_ui_mode_summary),
                                leading = Icons.Rounded.Tune,
                                onClick = open,
                                trailing = {
                                    Text(
                                        text = stringResource(R.string.settings_miuix),
                                        modifier = Modifier.padding(end = 4.dp),
                                        color = Xc.colors.textSecondary,
                                        fontSize = 13.sp,
                                    )
                                    Xc8Chevron()
                                },
                            )
                        }
                        // 2026-11-09 用户定案：安装/刷入入口不做在设置里 —— 首页那块
                        // 状态标题（内核未运行 / 已准备就绪 / 内核正常运行）本身就是入口。
                        Xc8Row(
                            title = stringResource(R.string.settings_keybox_issue),
                            subtitle = stringResource(R.string.settings_keybox_issue_summary),
                            leading = Icons.Rounded.Key,
                            onClick = actions.onOpenKeyboxIssue,
                            trailing = { Xc8Chevron() },
                        )
                        Xc8Row(
                            title = stringResource(id = R.string.settings_theme),
                            leading = Icons.Rounded.Palette,
                            onClick = actions.onOpenTheme,
                            trailing = { Xc8Chevron() },
                        )
                        // 主题商城与编辑器：调色屏改的是"当前外观"，这里管整套皮肤
                        // （配色 + 圆角 + 玻璃 + 背景），可以下载别人的、也可以自己做完发布。
                        LanguageDropdown()
                        val themesTitle = stringResource(id = R.string.settings_themes)
                        Xc8Row(
                            title = themesTitle,
                            leading = Icons.Rounded.Style,
                            onClick = actions.onOpenThemes,
                            trailing = { Xc8Chevron() },
                        )
                        // 2026-11-14：整页壁纸已按槽位恢复自定义底图（MainActivity 绘制），
                        // 2026-11-09 移除它的理由（"进去也看不见"）不再成立，入口一并恢复。
                        // 摘要直接说清哪一档已经是自定义图，免得进去才发现选错了档。
                        val wallpaperSummary = when {
                            uiState.wallpaperLight.isNotEmpty() && uiState.wallpaperDark.isNotEmpty() ->
                                R.string.wallpaper_summary_both
                            uiState.wallpaperLight.isNotEmpty() -> R.string.wallpaper_summary_light
                            uiState.wallpaperDark.isNotEmpty() -> R.string.wallpaper_summary_dark
                            else -> R.string.wallpaper_summary_builtin
                        }
                        Xc8Row(
                            title = stringResource(id = R.string.settings_wallpaper),
                            subtitle = stringResource(wallpaperSummary),
                            leading = Icons.Rounded.Wallpaper,
                            onClick = actions.onOpenWallpaper,
                            trailing = { Xc8Chevron() },
                        )
                    }

                    Xc8Panel(modifier = Modifier.padding(top = 12.dp)) {
                        val remoteAssistant = stringResource(id = R.string.remote_assistant_title)
                        // S-1：上传账号不再编进 APK，由用户在这里运行时填写（Keystore 加密保存）。
                        Xc8Row(
                            title = stringResource(id = R.string.settings_upload_account),
                            subtitle = uploadAccountSummary(uiState),
                            leading = Icons.Rounded.Security,
                            onClick = actions.onOpenUploadAccount,
                            trailing = { Xc8Chevron() },
                        )
                        Xc8Row(
                            title = remoteAssistant,
                            leading = Icons.Rounded.GetApp,
                            onClick = actions.onOpenRemoteAssistant,
                            trailing = { Xc8Chevron() },
                        )
                    }

                    KsuIsValid {
                        Xc8Panel(modifier = Modifier.padding(top = 12.dp)) {
                            val profileTemplate = stringResource(id = R.string.settings_profile_template)
                            Xc8Row(
                                title = profileTemplate,
                                leading = Icons.Rounded.Description,
                                onClick = actions.onOpenProfileTemplate,
                                trailing = { Xc8Chevron() },
                            )
                        }
                    }

                    KsuIsValid {
                        Xc8Panel(modifier = Modifier.padding(top = 12.dp)) {
                            val suCompatModeItems = listOf(
                                stringResource(id = R.string.settings_mode_enable_by_default),
                                stringResource(id = R.string.settings_mode_disable_until_reboot),
                                stringResource(id = R.string.settings_mode_disable_always),
                            )

                            val suSummary = when (uiState.suCompatStatus) {
                                "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                                "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                                else -> stringResource(id = R.string.settings_sucompat_summary)
                            }
                            Xc8Dropdown(
                                title = stringResource(id = R.string.settings_sucompat),
                                subtitle = suSummary,
                                items = suCompatModeItems,
                                enabled = uiState.suCompatStatus == "supported",
                                selectedIndex = uiState.suCompatMode,
                                onSelectedIndexChange = actions.onSetSuCompatMode,
                                cancelText = stringResource(id = android.R.string.cancel),
                            )
                        }

                        // 内核特性开关收进一块面板：sucompat 是下拉选择，语义不同，留在卡片里。
                        Xc8Panel(modifier = Modifier.padding(top = 12.dp)) {
                            val umountSupported = uiState.kernelUmountStatus == "supported"
                            val umountSummary = when (uiState.kernelUmountStatus) {
                                "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                                "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                                else -> stringResource(id = R.string.settings_kernel_umount_summary)
                            }
                            Xc8Row(
                                title = stringResource(id = R.string.settings_kernel_umount),
                                subtitle = umountSummary,
                                leading = Icons.Rounded.LayersClear,
                                onClick = if (umountSupported) {
                                    { actions.onSetKernelUmountEnabled(!uiState.isKernelUmountEnabled) }
                                } else {
                                    null
                                },
                                // 不支持时整行置灰：只把开关变浅会留下"标题还能点"的假可用。
                                enabled = umountSupported,
                                trailing = {
                                    Xc8Switch(
                                        checked = uiState.isKernelUmountEnabled,
                                        onCheckedChange = actions.onSetKernelUmountEnabled,
                                        enabled = umountSupported,
                                    )
                                },
                            )

                            val selinuxHideSupported = uiState.selinuxHideStatus == "supported"
                            val selinuxHideSummary = when (uiState.selinuxHideStatus) {
                                "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                                "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                                else -> stringResource(id = R.string.settings_selinux_hide_summary)
                            }
                            Xc8Row(
                                title = stringResource(id = R.string.settings_selinux_hide),
                                subtitle = selinuxHideSummary,
                                leading = Icons.Rounded.Security,
                                onClick = if (selinuxHideSupported) {
                                    { actions.onSetSelinuxHideEnabled(!uiState.isSelinuxHideEnabled) }
                                } else {
                                    null
                                },
                                // 状态不是 supported 时内核侧没有这个特性，整行同步置灰。
                                enabled = selinuxHideSupported,
                                trailing = {
                                    Xc8Switch(
                                        checked = uiState.isSelinuxHideEnabled,
                                        onCheckedChange = actions.onSetSelinuxHideEnabled,
                                        enabled = selinuxHideSupported,
                                    )
                                },
                            )

                            val sulogSupported = uiState.sulogStatus == "supported"
                            val sulogSummary = when (uiState.sulogStatus) {
                                "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                                "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                                else -> stringResource(id = R.string.settings_sulog_summary)
                            }
                            Xc8Row(
                                title = stringResource(id = R.string.settings_sulog),
                                subtitle = sulogSummary,
                                leading = Icons.AutoMirrored.Rounded.Article,
                                onClick = if (sulogSupported) {
                                    { actions.onSetSulogEnabled(!uiState.isSulogEnabled) }
                                } else {
                                    null
                                },
                                // 日志特性未就绪时标题/副标题/图标一起转灰，避免误以为可开。
                                enabled = sulogSupported,
                                trailing = {
                                    Xc8Switch(
                                        checked = uiState.isSulogEnabled,
                                        onCheckedChange = actions.onSetSulogEnabled,
                                        enabled = sulogSupported,
                                    )
                                },
                            )

                            val adbRootSupported = uiState.adbRootStatus == "supported"
                            val adbRootSummary = when (uiState.adbRootStatus) {
                                "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                                "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                                else -> stringResource(id = R.string.settings_adb_root_summary)
                            }
                            Xc8Row(
                                title = stringResource(id = R.string.settings_adb_root),
                                subtitle = adbRootSummary,
                                leading = Icons.Rounded.Adb,
                                onClick = if (adbRootSupported) {
                                    { actions.onSetAdbRootEnabled(!uiState.isAdbRootEnabled) }
                                } else {
                                    null
                                },
                                // ADB root 由内核特性位决定，不支持时整行置灰。
                                enabled = adbRootSupported,
                                trailing = {
                                    Xc8Switch(
                                        checked = uiState.isAdbRootEnabled,
                                        onCheckedChange = actions.onSetAdbRootEnabled,
                                        enabled = adbRootSupported,
                                    )
                                },
                            )
                            val susfsAvailable = uiState.isSusfsEnabled != null
                            // TEE 引擎 / 软重启都依赖管理器侧 root shell；没有 root
                            // 时整行置灰，避免“点了才失败”的假可用。
                            val advancedAvailable = me.weishu.kernelsu.Natives.isFullFeatured() || BuildConfig.PREVIEW_UNLOCK_ALL
                            Xc8Row(
                                title = stringResource(id = R.string.settings_susfs),
                                leading = Icons.Rounded.AdminPanelSettings,
                                enabled = susfsAvailable,
                                onClick = if (susfsAvailable) {
                                    { actions.onSetSusfsEnabled(uiState.isSusfsEnabled != true) }
                                } else null,
                                trailing = {
                                    Xc8Switch(
                                        checked = uiState.isSusfsEnabled == true,
                                        onCheckedChange = actions.onSetSusfsEnabled,
                                        enabled = susfsAvailable,
                                    )
                                },
                            )
                            // SUSFS 管理页：总开关之下给一个"进去细调"的入口，
                            // 与 SukiSU Nova 一致 —— 隐藏路径 / 伪装 / 日志都在那一页。
                            Xc8Row(
                                title = stringResource(id = R.string.susfs_manager_title),
                                leading = Icons.Rounded.Tune,
                                onClick = actions.onOpenSusfs,
                                trailing = { Xc8Chevron() },
                            )
                            // 内置 TEE/TS 引擎总开关。只关伪造的证明链，不动 root：
                            // 引擎是纯用户态注入，LKM、su、模块、隐藏全部照常。
                            Xc8Row(
                                title = stringResource(id = R.string.settings_tee_engine),
                                leading = Icons.Rounded.AdminPanelSettings,
                                enabled = advancedAvailable,
                                onClick = if (advancedAvailable) {
                                    { actions.onSetTeeEngineEnabled(!uiState.isTeeEngineEnabled) }
                                } else null,
                                trailing = {
                                    Xc8Switch(
                                        checked = uiState.isTeeEngineEnabled,
                                        onCheckedChange = actions.onSetTeeEngineEnabled,
                                        enabled = advancedAvailable,
                                    )
                                },
                            )
                            // TEE 诊断与修复（S-04）：keybox 校验/注入/路由/硬件证明探测与一键修复。
                            Xc8Row(
                                title = stringResource(id = R.string.settings_tee_diag),
                                leading = Icons.Rounded.Tune,
                                onClick = actions.onOpenTeeDiagnostics,
                                trailing = { Xc8Chevron() },
                            )
                            // late-load 下软重启不可用（内核还没接管），开关与整行一起禁用。
                            val softRebootEnabled = !uiState.isLateLoadMode && advancedAvailable
                            Xc8Row(
                                title = stringResource(id = R.string.settings_soft_reboot),
                                leading = Icons.Rounded.RestartAlt,
                                onClick = if (softRebootEnabled) {
                                    { actions.onSetUseSoftReboot(!(uiState.isLateLoadMode || uiState.useSoftReboot)) }
                                } else {
                                    null
                                },
                                enabled = softRebootEnabled,
                                trailing = {
                                    Xc8Switch(
                                        checked = uiState.isLateLoadMode || uiState.useSoftReboot,
                                        onCheckedChange = actions.onSetUseSoftReboot,
                                        enabled = softRebootEnabled,
                                    )
                                },
                            )
                        }

                        Xc8Panel(modifier = Modifier.padding(top = 12.dp)) {
                            Xc8Row(
                                title = stringResource(id = R.string.settings_umount_modules_default),
                                leading = Icons.AutoMirrored.Rounded.Rule,
                                onClick = {
                                    actions.onSetDefaultUmountModules(!uiState.isDefaultUmountModules)
                                },
                                trailing = {
                                    Xc8Switch(
                                        checked = uiState.isDefaultUmountModules,
                                        onCheckedChange = actions.onSetDefaultUmountModules,
                                    )
                                },
                            )
                            Xc8Row(
                                title = stringResource(id = R.string.enable_web_debugging),
                                leading = Icons.Rounded.DeveloperMode,
                                onClick = { actions.onSetEnableWebDebugging(!uiState.enableWebDebugging) },
                                trailing = {
                                    Xc8Switch(
                                        checked = uiState.enableWebDebugging,
                                        onCheckedChange = actions.onSetEnableWebDebugging,
                                    )
                                },
                            )
                            // 自动越狱只在 late-load 下有意义，其余形态整行与开关都禁用。
                            val autoJailbreakEnabled = uiState.isLateLoadMode
                            Xc8Row(
                                title = stringResource(id = R.string.settings_auto_jailbreak),
                                leading = Icons.Rounded.FlashOn,
                                onClick = if (autoJailbreakEnabled) {
                                    { actions.onSetAutoJailbreak(!uiState.autoJailbreak) }
                                } else {
                                    null
                                },
                                enabled = autoJailbreakEnabled,
                                trailing = {
                                    Xc8Switch(
                                        checked = uiState.autoJailbreak,
                                        onCheckedChange = actions.onSetAutoJailbreak,
                                        enabled = autoJailbreakEnabled,
                                    )
                                },
                            )
                        }
                    }

                    // 外观：背景板透明度。2026-11-18 用户要求"所有背景板能自己调透明度"，
                    // 于是把一个 0/1 开关扩展成 0..100 的滑杆；开关保留为"一键全透明"的
                    // 快捷方式（它和把滑杆拖到 0 是同一个结果）。单独一块而不是塞进功能开关堆里
                    // —— 它改的是"所有面板的底色有多实"，属于外观。
                    Xc8Panel(modifier = Modifier.padding(top = 12.dp)) {
                        Xc8Row(
                            title = stringResource(R.string.home_canvas_title),
                            onClick = actions.onOpenHomeCanvas,
                            trailing = { Xc8Chevron() },
                        )
                        Xc8Row(
                            title = stringResource(id = R.string.settings8_component_transparent),
                            leading = Icons.Rounded.Opacity,
                            onClick = {
                                actions.onSetComponentTransparent(!uiState.componentTransparent)
                            },
                            trailing = {
                                Xc8Switch(
                                    checked = uiState.componentTransparent,
                                    onCheckedChange = actions.onSetComponentTransparent,
                                )
                            },
                        )
                        if (!uiState.componentTransparent) {
                            PanelOpacityRow(
                                percent = uiState.panelOpacity,
                                onChange = actions.onSetPanelOpacity,
                            )
                        }
                    }

                    if (uiState.isLkmMode) {
                        Xc8Panel(modifier = Modifier.padding(top = 12.dp)) {
                            Xc8Row(
                                title = stringResource(id = R.string.settings_uninstall),
                                leading = Icons.Rounded.Delete,
                                onClick = { showUninstallDialog.value = true },
                                // late-load 下内核还没接管，卸载入口必须整行看起来不可用。
                                enabled = !uiState.isLateLoadMode,
                                trailing = { Xc8Chevron() },
                            )
                        }
                        // 对话框不是行，放在面板外：它自己就是一层浮层，塞进面板只会被裁切。
                        UninstallDialog(
                            show = showUninstallDialog.value,
                            onDismissRequest = { showUninstallDialog.value = false }
                        )
                    }

                    Xc8Panel(modifier = Modifier.padding(vertical = 12.dp)) {
                        // GhostLock 提权 / 越狱：放在工具箱上面，避免被收进二级菜单。
                        Xc8Row(
                            title = stringResource(id = R.string.privilege_title),
                            leading = Icons.Rounded.FlashOn,
                            onClick = actions.onOpenPrivilege,
                            trailing = { Xc8Chevron() },
                        )
                        // 工具箱：终端 / 安全锁（超级密钥）/ 隐身入口 收进一个菜单（低频工具不再占设置一整屏）。
                        Xc8Row(
                            title = stringResource(id = R.string.tools_title),
                            leading = Icons.Rounded.Handyman,
                            onClick = actions.onOpenTools,
                            trailing = { Xc8Chevron() },
                        )
                        Xc8Row(
                            title = stringResource(id = R.string.settings_unload_title),
                            leading = Icons.Rounded.Delete,
                            onClick = { showUnloadConfirm.value = true },
                            trailing = { Xc8Chevron() },
                        )
                        Xc8Row(
                            title = stringResource(id = R.string.send_log),
                            leading = Icons.Rounded.BugReport,
                            onClick = { showSendLogDialog.value = true },
                            trailing = { Xc8Chevron() },
                        )
                        val about = stringResource(id = R.string.about)
                        Xc8Row(
                            title = about,
                            leading = Icons.Rounded.Info,
                            onClick = actions.onOpenAbout,
                            trailing = { Xc8Chevron() },
                        )
                    }
                    // 发送日志对话框与面板同层：它需要自己的全屏遮罩，不能留在面板内容里。
                    SendLogDialog(
                        show = showSendLogDialog.value,
                        onDismissRequest = { showSendLogDialog.value = false },
                        loadingDialog = loadingDialog
                    )
                    // 2026-11-11：与首页一致，最后一项再留 12dp 呼吸位。
                    // 只给"底栏高度"的话，最后一行会紧贴托盘上沿，看着仍像被压住。
                    Spacer(Modifier.height(bottomInnerPadding + 12.dp))
                }
            }
        }
    }
    // 上传账号对话框登记到根层宿主，不占布局。
    UploadAccountDialogMiuix(uiState, actions)
}

/**
 * 背景板透明度滑杆（2026-11-18 用户要求）。
 *
 * 拖动时只改本地状态，松手才写设置：每移动 1% 都写一次 SharedPreferences 会让
 * 整个 Activity 跟着重组（`LocalComponentAlpha` 在根层），拖起来会顿。
 * 松手后写盘 → MainActivityViewModel 监听到 `panel_opacity` → XcTheme 重新下发
 * `surfaceAlpha` → 所有面板（Xc8Panel / Xc8Row / 玻璃面）一起变透明。
 *
 * 0 与"组件透明"开关等价（只剩 1px 描边和文字），100 = 完全不透明。
 */
@Composable
private fun PanelOpacityRow(percent: Int, onChange: (Int) -> Unit) {
    var local by remember(percent) { mutableFloatStateOf(percent.coerceIn(0, 100) / 100f) }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(id = R.string.settings8_panel_opacity),
                fontSize = 15.sp,
                color = Xc.colors.text,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${(local * 100).roundToInt()}%",
                fontSize = 15.sp,
                color = Xc.colors.textSecondary,
            )
        }
        Spacer(Modifier.height(8.dp))
        Slider(
            value = local,
            onValueChange = { local = it },
            onValueChangeFinished = { onChange((local * 100).roundToInt()) },
            modifier = Modifier.fillMaxWidth(),
            valueRange = 0f..1f,
            showKeyPoints = true,
            keyPoints = listOf(0f, 0.25f, 0.5f, 0.75f, 1f),
            magnetThreshold = 0.02f,
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
        )
    }
}

/** 上传账号入口摘要：只显示是否已配置与账号名，绝不显示口令。 */
@Composable
private fun uploadAccountSummary(uiState: SettingsUiState): String = when {
    !uiState.uploadBaseConfigured -> stringResource(R.string.settings_upload_account_summary_no_base)
    uiState.uploadAccountConfigured -> stringResource(
        R.string.settings_upload_account_summary_configured,
        uiState.uploadAccountUser,
    )
    else -> stringResource(R.string.settings_upload_account_summary_unconfigured)
}

/**
 * 「设置 → 上传账号」对话框（第一层）。
 *
 * 上传账号/口令是运行时凭据（审计 S-1）：保存时由 UploadCredentials 用 Android
 * Keystore AES-GCM 加密后写入本机 SharedPreferences，不会编进 APK。口令输入框
 * 始终遮罩；关闭对话框时清空输入。
 */
@Composable
private fun UploadAccountDialogMiuix(
    uiState: SettingsUiState,
    actions: SettingsScreenActions,
) {
    XDialog(
        show = uiState.uploadAccountDialogOpen,
        onDismissRequest = actions.onCloseUploadAccount,
    ) {
        XDialogTitle(
            text = stringResource(R.string.settings_upload_account),
            summary = stringResource(R.string.settings_upload_account_dialog_summary),
        )
        if (!uiState.uploadBaseConfigured) {
            Text(
                text = stringResource(R.string.settings_upload_account_no_base),
                color = Xc.colors.danger,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
        }
        TextField(
            value = uiState.uploadAccountInputUser,
            onValueChange = actions.onUploadAccountUserChange,
            label = stringResource(R.string.settings_upload_account_user),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        TextField(
            value = uiState.uploadAccountInputPass,
            onValueChange = actions.onUploadAccountPassChange,
            label = stringResource(R.string.settings_upload_account_pass),
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        uiState.uploadAccountError?.let { message ->
            Text(
                text = message,
                color = Xc.colors.danger,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (uiState.uploadAccountConfigured) {
                TextButton(
                    text = stringResource(R.string.settings_upload_account_clear),
                    onClick = actions.onClearUploadAccount,
                )
            }
            TextButton(
                text = stringResource(R.string.settings_upload_account_cancel),
                onClick = actions.onCloseUploadAccount,
            )
            TextButton(
                text = stringResource(R.string.settings_upload_account_save),
                onClick = actions.onSaveUploadAccount,
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}
