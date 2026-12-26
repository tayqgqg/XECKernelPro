package me.weishu.kernelsu.ui.screen.settings

import androidx.compose.runtime.Immutable
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamiccolor.ColorSpec
import me.weishu.kernelsu.Natives

@Immutable
data class SettingsUiState(
    val checkUpdate: Boolean = true,
    val checkModuleUpdate: Boolean = true,
    val themeMode: Int = 0,
    val miuixMonet: Boolean = false,
    val keyColor: Int = 0,
    val colorStyle: String = PaletteStyle.TonalSpot.name,
    val colorSpec: String = ColorSpec.SpecVersion.SPEC_2025.name,
    val enablePredictiveBack: Boolean = false,
    val enableBlur: Boolean = true,
    val enableFloatingBottomBar: Boolean = false,
    val enableFloatingBottomBarBlur: Boolean = false,
    val enableNavigationBadge: Boolean = true,

    /** 组件透明：所有面板/行/按钮底色设为全透明，只留描边与文字。 */
    val componentTransparent: Boolean = false,
    /** 背景板透明度 0..100（100 = 不透明；0 = 全透明，只剩 1px 描边与文字）。默认 0，跟仓库默认值一致。 */
    val panelOpacity: Int = 0,
    val pageScale: Float = 1.0f,
    val enableWebDebugging: Boolean = false,

    /** 自定义背景文件名，空串 = 使用内置随机池；纯色档是 `WallpaperStore.SOLID_*` 哨兵。 */
    val wallpaperLight: String = "",
    val wallpaperDark: String = "",

    /** 背景模糊强度，百分比 0..100（0 = 关）。 */
    val wallpaperBlur: Int = 0,

    // Su Compat
    val suCompatStatus: String = "",
    val suCompatMode: Int = 0, // 0: enable default, 1: disable until reboot, 2: disable always
    val isSuEnabled: Boolean = false,

    // Kernel Umount
    val kernelUmountStatus: String = "",
    val isKernelUmountEnabled: Boolean = false,

    // SELinux Hide
    val selinuxHideStatus: String = "",
    val isSelinuxHideEnabled: Boolean = false,

    // SU Log
    val sulogStatus: String = "",
    val isSulogEnabled: Boolean = false,

    // Umount Modules
    val isDefaultUmountModules: Boolean = false,

    // ADB Root
    val adbRootStatus: String = "",
    val isAdbRootEnabled: Boolean = false,

    val isLkmMode: Boolean = false,
    val isLateLoadMode: Boolean = false,

    // Auto Jailbreak
    val autoJailbreak: Boolean = false,

    // 内置 SUSFS 总开关：关闭后写入持久配置并自动重启
    val isSusfsEnabled: Boolean? = null,
    val isTeeEngineEnabled: Boolean = true,

    // TEE 诊断与修复弹窗（S-04）：探测快照、修复步骤、硬件证明与厂商 RKP 重签结果。
    val teeDiagnosticsOpen: Boolean = false,
    val teeDiagnostics: TeeDiagnostics.Snapshot? = null,
    val teeDiagnosticsBusy: Boolean = false,
    val teeRepairBusy: Boolean = false,
    val teeRepairSteps: List<TeeDiagnostics.RepairStep> = emptyList(),
    val teeRepairMessage: String? = null,
    val teeAttestationBusy: Boolean = false,
    val teeAttestationSummary: String? = null,
    val teeVendorRepairAvailable: Boolean = false,
    val teeVendorRepairBusy: Boolean = false,
    val teeVendorRepairMessage: String? = null,

    // 上传账号（S-1）：运行时由用户填写，Keystore 加密保存在本机。
    // 输入框里的口令只在对话框打开期间驻留内存，不落盘；关闭/保存后立即清空。
    val uploadAccountDialogOpen: Boolean = false,
    val uploadAccountConfigured: Boolean = false,
    val uploadAccountUser: String = "",
    val uploadAccountInputUser: String = "",
    val uploadAccountInputPass: String = "",
    val uploadAccountError: String? = null,
    /** 当前构建是否注入了合法的 HTTPS 上传基址（XEC_UPLOAD_BASE）。 */
    val uploadBaseConfigured: Boolean = false,

    // Soft Reboot
    val useSoftReboot: Boolean = false
)

@Immutable
data class SettingsScreenActions(
    val onSetCheckUpdate: (Boolean) -> Unit,
    /** 组件透明（所有面板/行底色 alpha 归零，只留 1px 描边与文字）。 */
    val onSetComponentTransparent: (Boolean) -> Unit,
    /** 背景板透明度 0..100。 */
    val onSetPanelOpacity: (Int) -> Unit,
    val onSetCheckModuleUpdate: (Boolean) -> Unit,
    /** Keybox 签发（云端拉取 + WebUI 面板）。 */
    val onOpenKeyboxIssue: () -> Unit,
    val onOpenTheme: () -> Unit,
    /** 主题商城 / 我的主题 / 编辑器（换肤与分享）。 */
    val onOpenThemes: () -> Unit,
    val onOpenWallpaper: () -> Unit,
    val onOpenHomeCanvas: () -> Unit,
    val onOpenProfileTemplate: () -> Unit,
    val onOpenRemoteAssistant: () -> Unit,
    /** 打开「上传账号」对话框（运行时填写上传账号/口令；S-1）。 */
    val onOpenUploadAccount: () -> Unit,
    val onCloseUploadAccount: () -> Unit,
    val onUploadAccountUserChange: (String) -> Unit,
    val onUploadAccountPassChange: (String) -> Unit,
    val onSaveUploadAccount: () -> Unit,
    val onClearUploadAccount: () -> Unit,
    val onOpenTools: () -> Unit,
    /** 打开 SUSFS 管理页。 */
    val onOpenSusfs: () -> Unit,
    val onSetSuCompatMode: (Int) -> Unit,
    val onSetKernelUmountEnabled: (Boolean) -> Unit,
    val onSetSelinuxHideEnabled: (Boolean) -> Unit,
    val onSetSulogEnabled: (Boolean) -> Unit,
    val onSetAdbRootEnabled: (Boolean) -> Unit,
    val onSetDefaultUmountModules: (Boolean) -> Unit,
    val onSetEnableWebDebugging: (Boolean) -> Unit,
    val onSetAutoJailbreak: (Boolean) -> Unit,
    val onSetSusfsEnabled: (Boolean) -> Unit,
    val onSetTeeEngineEnabled: (Boolean) -> Unit,
    val onOpenTeeDiagnostics: () -> Unit,
    val onCloseTeeDiagnostics: () -> Unit,
    val onRefreshTeeDiagnostics: () -> Unit,
    val onRunTeeRepair: () -> Unit,
    val onRunTeeAttestation: () -> Unit,
    val onRunTeeRkpRepair: () -> Unit,
    val onSetUseSoftReboot: (Boolean) -> Unit,
    val onOpenAbout: () -> Unit,
)
