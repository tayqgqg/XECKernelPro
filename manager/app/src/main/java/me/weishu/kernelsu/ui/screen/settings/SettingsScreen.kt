package me.weishu.kernelsu.ui.screen.settings

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import me.weishu.kernelsu.ui.design.sukisu.SukiTheme
import me.weishu.kernelsu.ui.design.sukisu.UiLayer
import me.weishu.kernelsu.ui.design.sukisu.UiLayerStore
import me.weishu.kernelsu.ui.navigation3.Navigator
import me.weishu.kernelsu.ui.navigation3.Route
import me.weishu.kernelsu.ui.theme.isInDarkTheme
import me.weishu.kernelsu.ui.viewmodel.SettingsViewModel
import me.weishu.kernelsu.ui.webui.KeyboxWebUIActivity

@Composable
fun SettingPager(
    navigator: Navigator,
    bottomInnerPadding: Dp,
    isCurrentPage: Boolean = true,
) {
    val viewModel = viewModel<SettingsViewModel>()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val latestIsCurrentPage by rememberUpdatedState(isCurrentPage)
    val initialResumeHandled = rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val isDark = isInDarkTheme()

    LaunchedEffect(isCurrentPage) {
        if (isCurrentPage) {
            viewModel.refresh()
        }
    }

    LifecycleResumeEffect(Unit) {
        if (initialResumeHandled.value && latestIsCurrentPage) {
            viewModel.refresh()
        }
        initialResumeHandled.value = true
        onPauseOrDispose { }
    }

    val actions = SettingsScreenActions(
        onSetCheckUpdate = viewModel::setCheckUpdate,
        onSetComponentTransparent = viewModel::setComponentTransparent,
        onSetPanelOpacity = viewModel::setPanelOpacity,
        onSetCheckModuleUpdate = viewModel::setCheckModuleUpdate,
        // Keybox 签发是一个本地 WebUI 面板（和 yuri 的模块 WebUI 同构），
        // 不是 Compose 页面：直接起独立 WebView Activity。
        onOpenKeyboxIssue = {
            context.startActivity(
                Intent(context, KeyboxWebUIActivity::class.java)
                    .putExtra(KeyboxWebUIActivity.EXTRA_DARK, isDark),
            )
        },
        onOpenTheme = { navigator.push(Route.ColorPalette) },
        // 主题商城/编辑器是独立一屏：调色屏改的是"当前外观"，主题屏管的是"整套皮肤"。
        onOpenThemes = { navigator.push(Route.Themes) },
        onOpenWallpaper = { navigator.push(Route.Wallpaper) },
        onOpenHomeCanvas = { navigator.push(Route.HomeCanvasEditor) },
        onOpenProfileTemplate = { navigator.push(Route.AppProfileTemplate) },
        onOpenRemoteAssistant = { navigator.push(Route.RemoteAssistant) },
        onOpenUploadAccount = viewModel::openUploadAccount,
        onCloseUploadAccount = viewModel::closeUploadAccount,
        onUploadAccountUserChange = viewModel::setUploadAccountUser,
        onUploadAccountPassChange = viewModel::setUploadAccountPass,
        onSaveUploadAccount = viewModel::saveUploadAccount,
        onClearUploadAccount = viewModel::clearUploadAccount,
        onOpenTools = { navigator.push(Route.Tools) },
        onOpenSusfs = { navigator.push(Route.Susfs) },
        onSetSuCompatMode = viewModel::setSuCompatMode,
        onSetKernelUmountEnabled = viewModel::setKernelUmountEnabled,
        onSetSelinuxHideEnabled = viewModel::setSelinuxHideEnabled,
        onSetSulogEnabled = viewModel::setSulogEnabled,
        onSetAdbRootEnabled = viewModel::setAdbRootEnabled,
        onSetDefaultUmountModules = viewModel::setDefaultUmountModules,
        onSetEnableWebDebugging = viewModel::setEnableWebDebugging,
        onSetAutoJailbreak = viewModel::setAutoJailbreak,
        onSetSusfsEnabled = viewModel::setSusfsEnabled,
        onSetTeeEngineEnabled = viewModel::setTeeEngineEnabled,
        onOpenTeeDiagnostics = viewModel::openTeeDiagnostics,
        onCloseTeeDiagnostics = viewModel::closeTeeDiagnostics,
        onRefreshTeeDiagnostics = viewModel::refreshTeeDiagnostics,
        onRunTeeRepair = viewModel::runTeeRepair,
        onRunTeeAttestation = viewModel::runTeeAttestation,
        onRunTeeRkpRepair = viewModel::runTeeRkpRepair,
        onSetUseSoftReboot = viewModel::setUseSoftReboot,
        onOpenAbout = { navigator.push(Route.About) },
    )

    val uiLayer by remember(context) { UiLayerStore.state(context) }.collectAsStateWithLifecycle()
    if (uiLayer == UiLayer.SUKI) {
        SukiTheme(isDark = isInDarkTheme()) {
            SettingPagerSuki(uiState, actions, bottomInnerPadding)
        }
    } else {
        SettingPagerMiuix(uiState, actions, bottomInnerPadding)
    }
    TeeDiagnosticsDialog(uiState = uiState, actions = actions)
}
