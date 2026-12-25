package me.weishu.kernelsu.ui.screen.settings

import me.weishu.kernelsu.ui.component.LanguageDropdown
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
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
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.GetApp
import androidx.compose.material.icons.rounded.Handyman
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LayersClear
import androidx.compose.material.icons.rounded.Opacity
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Style
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt
import me.weishu.kernelsu.BuildConfig
import me.weishu.kernelsu.Natives
import me.weishu.kernelsu.R
import me.weishu.kernelsu.ui.component.KsuIsValid
import me.weishu.kernelsu.ui.component.suki.SendLogDialogSuki
import me.weishu.kernelsu.ui.component.suki.UninstallDialogSuki
import me.weishu.kernelsu.ui.design.sukisu.Suki
import me.weishu.kernelsu.ui.design.sukisu.SukiCard
import me.weishu.kernelsu.ui.design.sukisu.SukiDuration
import me.weishu.kernelsu.ui.design.sukisu.SukiDialog
import me.weishu.kernelsu.ui.design.sukisu.SukiDialogAction
import me.weishu.kernelsu.ui.design.sukisu.SukiRow
import me.weishu.kernelsu.ui.design.sukisu.SukiSpace
import me.weishu.kernelsu.ui.design.sukisu.SukiTrailing
import me.weishu.kernelsu.ui.design.sukisu.SukiType
import me.weishu.kernelsu.ui.design.sukisu.rememberSukiConfirmDialog
import me.weishu.kernelsu.ui.design.sukisu.rememberSukiLoadingDialog
import me.weishu.kernelsu.ui.design.sukisu.sukiAppear

/** Highest [sukiAppear] index used below; the one-shot entrance is switched off after it. */
private const val APPEAR_SLOTS = 10

/** Opacity slider geometry. */
private val SLIDER_HEIGHT = 32.dp
private val SLIDER_TRACK = 6.dp
private val SLIDER_THUMB = 9.dp

/** Same key points / magnet as the first-layer miuix slider. */
private val OPACITY_KEY_POINTS = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)
private const val OPACITY_MAGNET = 0.02f

/**
 * Second UI layer: settings page.
 *
 * Same state ([SettingsUiState]) and same callbacks ([SettingsScreenActions]) as
 * [SettingPagerMiuix], only the presentation changes. Every group, row, switch and entry
 * of the first layer is here, in the same order, under the same visibility condition;
 * no setting is added and none is dropped.
 *
 * Layer boundaries:
 * - The nav bar is drawn by the shell (MainScreen), so this page draws none. It only takes
 *   [bottomInnerPadding] as bottom content padding, so the last row is not hidden.
 * - [ModuleBackupSectionSuki] and the dialogs (uninstall / send log / confirm / loading)
 *   are second-layer now: they use the Suki primitives and share nothing visual with the
 *   first layer, only the handle interfaces behind the dialogs.
 */
@Composable
fun SettingPagerSuki(
    uiState: SettingsUiState,
    actions: SettingsScreenActions,
    bottomInnerPadding: Dp,
    modifier: Modifier = Modifier,
) {
    val loadingDialog = rememberSukiLoadingDialog()
    val showUninstallDialog = rememberSaveable { mutableStateOf(false) }
    val showUnloadConfirm = rememberSaveable { mutableStateOf(false) }
    val showSendLogDialog = rememberSaveable { mutableStateOf(false) }

    // Zero-footprint unload: runs `ksud unload` (hooks restored, daemon stopped, module
    // removed), then Android services restart once - the screen flickers, as expected.
    val unloadConfirm = rememberSukiConfirmDialog(
        onConfirm = {
            com.topjohnwu.superuser.Shell.cmd(
                me.weishu.kernelsu.ui.util.getKsuDaemonPath() + " unload"
            ).submit { _ -> }
        }
    )
    if (showUnloadConfirm.value) {
        unloadConfirm.showConfirm(
            title = stringResource(id = R.string.settings_unload_title),
            content = stringResource(id = R.string.settings_unload_confirm),
        )
        showUnloadConfirm.value = false
    }

    // Whole-page entrance plays once: once it is over sukiAppear is switched off, so
    // scrolling back through the list does not replay it.
    var appearDone by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay((SukiDuration.medium + SukiDuration.stagger * APPEAR_SLOTS + 120).toLong())
        appearDone = true
    }

    Box(modifier = modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = SukiSpace.page),
            contentPadding = PaddingValues(
                top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 6.dp,
                bottom = bottomInnerPadding + 12.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(SukiSpace.cardGap),
        ) {
            item {
                Text(
                    text = stringResource(R.string.settings),
                    fontSize = SukiType.title,
                    fontWeight = FontWeight.Bold,
                    color = Suki.colors.ink,
                    modifier = Modifier
                        .padding(top = 6.dp)
                        .sukiAppear(index = 0, enabled = !appearDone),
                )
            }

            // Update checks. The whole row toggles, like the first layer.
            item {
                SukiCard(modifier = Modifier.sukiAppear(index = 1, enabled = !appearDone)) {
                    SukiRow(
                        title = stringResource(id = R.string.settings_check_update),
                        leading = Icons.Rounded.SystemUpdate,
                        trailing = SukiTrailing.Toggle(uiState.checkUpdate),
                        divider = false,
                        onClick = { actions.onSetCheckUpdate(!uiState.checkUpdate) },
                    )
                    KsuIsValid {
                        SukiRow(
                            title = stringResource(id = R.string.settings_module_check_update),
                            leading = Icons.Rounded.SystemUpdateAlt,
                            trailing = SukiTrailing.Toggle(uiState.checkModuleUpdate),
                            onClick = { actions.onSetCheckModuleUpdate(!uiState.checkModuleUpdate) },
                        )
                    }
                }
            }

            // Backup / restore: not wrapped in KsuIsValid (it only needs a root shell; the
            // section probes root itself).
            item {
                ModuleBackupSectionSuki()
            }

            // Appearance entries: interface style / theme / theme store / wallpaper.
            item {
                SukiCard(modifier = Modifier.sukiAppear(index = 2, enabled = !appearDone)) {
                    // 界面风格不再是独立页面：点哪儿就在哪儿弹出 M3 Expressive 浮层。
                    UiLayerPicker { open ->
                        SukiRow(
                            title = stringResource(R.string.settings_ui_mode),
                            subtitle = stringResource(R.string.settings_ui_mode_summary),
                            // 这一页只在第二层渲染，所以值就是第二层自己的名字；
                            // 沿用 settings_miuix 会在这里显示成「当前是 MiuiX」。
                            value = stringResource(R.string.settings_suki),
                            leading = Icons.Rounded.Tune,
                            divider = false,
                            onClick = open,
                        )
                    }
                    SukiRow(
                        title = stringResource(R.string.settings_keybox_issue),
                        subtitle = stringResource(R.string.settings_keybox_issue_summary),
                        leading = Icons.Rounded.Key,
                        onClick = actions.onOpenKeyboxIssue,
                    )
                    SukiRow(
                        title = stringResource(id = R.string.settings_theme),
                        leading = Icons.Rounded.Palette,
                        onClick = actions.onOpenTheme,
                    )
                    // Theme store / editor: the palette screen edits the current look, this
                    // one manages whole skins (colors + radius + glass + background).
                    LanguageDropdown()
                    SukiRow(
                        title = stringResource(id = R.string.settings_themes),
                        leading = Icons.Rounded.Style,
                        onClick = actions.onOpenThemes,
                    )
                    // The summary says which slots already hold a custom image.
                    val wallpaperSummary = when {
                        uiState.wallpaperLight.isNotEmpty() && uiState.wallpaperDark.isNotEmpty() ->
                            R.string.wallpaper_summary_both
                        uiState.wallpaperLight.isNotEmpty() -> R.string.wallpaper_summary_light
                        uiState.wallpaperDark.isNotEmpty() -> R.string.wallpaper_summary_dark
                        else -> R.string.wallpaper_summary_builtin
                    }
                    SukiRow(
                        title = stringResource(id = R.string.settings_wallpaper),
                        subtitle = stringResource(wallpaperSummary),
                        leading = Icons.Rounded.Wallpaper,
                        onClick = actions.onOpenWallpaper,
                    )
                }
            }

            item {
                SukiCard(modifier = Modifier.sukiAppear(index = 3, enabled = !appearDone)) {
                    // S-1：上传账号不再编进 APK，由用户运行时在这里填写（Keystore 加密保存）。
                    SukiRow(
                        title = stringResource(id = R.string.settings_upload_account),
                        subtitle = uploadAccountSummary(uiState),
                        leading = Icons.Rounded.Security,
                        onClick = actions.onOpenUploadAccount,
                    )
                    SukiRow(
                        title = stringResource(id = R.string.remote_assistant_title),
                        leading = Icons.Rounded.GetApp,
                        divider = false,
                        onClick = actions.onOpenRemoteAssistant,
                    )
                }
            }

            item {
                KsuIsValid {
                    SukiCard(modifier = Modifier.sukiAppear(index = 4, enabled = !appearDone)) {
                        SukiRow(
                            title = stringResource(id = R.string.settings_profile_template),
                            leading = Icons.Rounded.Description,
                            divider = false,
                            onClick = actions.onOpenProfileTemplate,
                        )
                    }
                }
            }

            item {
                KsuIsValid {
                    Column(verticalArrangement = Arrangement.spacedBy(SukiSpace.cardGap)) {
                        // Classic SU command: the first layer shows a dropdown, this layer
                        // shows the same three items inline as radio rows.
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
                        val suSupported = uiState.suCompatStatus == "supported"
                        SukiCard(modifier = Modifier.sukiAppear(index = 5, enabled = !appearDone)) {
                            SukiRow(
                                title = stringResource(id = R.string.settings_sucompat),
                                subtitle = suSummary,
                                trailing = SukiTrailing.None,
                                divider = false,
                                enabled = suSupported,
                            )
                            suCompatModeItems.forEachIndexed { index, label ->
                                SukiRow(
                                    title = label,
                                    trailing = SukiTrailing.Radio(checked = index == uiState.suCompatMode),
                                    enabled = suSupported,
                                    onClick = { actions.onSetSuCompatMode(index) },
                                )
                            }
                        }

                        // Kernel feature switches. A row is greyed out as a whole when the
                        // status is not "supported", so it never looks tappable when it is not.
                        SukiCard(modifier = Modifier.sukiAppear(index = 6, enabled = !appearDone)) {
                            val umountSupported = uiState.kernelUmountStatus == "supported"
                            val umountSummary = when (uiState.kernelUmountStatus) {
                                "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                                "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                                else -> stringResource(id = R.string.settings_kernel_umount_summary)
                            }
                            SukiRow(
                                title = stringResource(id = R.string.settings_kernel_umount),
                                subtitle = umountSummary,
                                leading = Icons.Rounded.LayersClear,
                                trailing = SukiTrailing.Toggle(uiState.isKernelUmountEnabled),
                                divider = false,
                                enabled = umountSupported,
                                onClick = { actions.onSetKernelUmountEnabled(!uiState.isKernelUmountEnabled) },
                            )

                            val selinuxHideSupported = uiState.selinuxHideStatus == "supported"
                            val selinuxHideSummary = when (uiState.selinuxHideStatus) {
                                "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                                "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                                else -> stringResource(id = R.string.settings_selinux_hide_summary)
                            }
                            SukiRow(
                                title = stringResource(id = R.string.settings_selinux_hide),
                                subtitle = selinuxHideSummary,
                                leading = Icons.Rounded.Security,
                                trailing = SukiTrailing.Toggle(uiState.isSelinuxHideEnabled),
                                enabled = selinuxHideSupported,
                                onClick = { actions.onSetSelinuxHideEnabled(!uiState.isSelinuxHideEnabled) },
                            )

                            val sulogSupported = uiState.sulogStatus == "supported"
                            val sulogSummary = when (uiState.sulogStatus) {
                                "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                                "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                                else -> stringResource(id = R.string.settings_sulog_summary)
                            }
                            SukiRow(
                                title = stringResource(id = R.string.settings_sulog),
                                subtitle = sulogSummary,
                                leading = Icons.AutoMirrored.Rounded.Article,
                                trailing = SukiTrailing.Toggle(uiState.isSulogEnabled),
                                enabled = sulogSupported,
                                onClick = { actions.onSetSulogEnabled(!uiState.isSulogEnabled) },
                            )

                            val adbRootSupported = uiState.adbRootStatus == "supported"
                            val adbRootSummary = when (uiState.adbRootStatus) {
                                "unsupported" -> stringResource(id = R.string.feature_status_unsupported_summary)
                                "managed" -> stringResource(id = R.string.feature_status_managed_summary)
                                else -> stringResource(id = R.string.settings_adb_root_summary)
                            }
                            SukiRow(
                                title = stringResource(id = R.string.settings_adb_root),
                                subtitle = adbRootSummary,
                                leading = Icons.Rounded.Adb,
                                trailing = SukiTrailing.Toggle(uiState.isAdbRootEnabled),
                                enabled = adbRootSupported,
                                onClick = { actions.onSetAdbRootEnabled(!uiState.isAdbRootEnabled) },
                            )

                            val susfsAvailable = uiState.isSusfsEnabled != null
                            // TEE engine / soft reboot need a manager-side root shell; without
                            // root the whole row is greyed out instead of failing on tap.
                            val advancedAvailable = Natives.isFullFeatured() || BuildConfig.PREVIEW_UNLOCK_ALL
                            SukiRow(
                                title = stringResource(id = R.string.settings_susfs),
                                leading = Icons.Rounded.AdminPanelSettings,
                                trailing = SukiTrailing.Toggle(uiState.isSusfsEnabled == true),
                                enabled = susfsAvailable,
                                onClick = { actions.onSetSusfsEnabled(uiState.isSusfsEnabled != true) },
                            )
                            // SUSFS manager page: hidden paths / spoofing / logs live there.
                            SukiRow(
                                title = stringResource(id = R.string.susfs_manager_title),
                                leading = Icons.Rounded.Tune,
                                onClick = actions.onOpenSusfs,
                            )
                            // Built-in TEE/TS engine master switch: only the forged attestation
                            // chain goes away; root, modules and hiding are untouched.
                            SukiRow(
                                title = stringResource(id = R.string.settings_tee_engine),
                                leading = Icons.Rounded.AdminPanelSettings,
                                trailing = SukiTrailing.Toggle(uiState.isTeeEngineEnabled),
                                enabled = advancedAvailable,
                                onClick = { actions.onSetTeeEngineEnabled(!uiState.isTeeEngineEnabled) },
                            )
                            // TEE diagnostics & repair: engine, injection, keybox, route, attestation.
                            SukiRow(
                                title = stringResource(id = R.string.settings_tee_diag),
                                leading = Icons.Rounded.Tune,
                                onClick = actions.onOpenTeeDiagnostics,
                            )
                            // Soft reboot is unavailable under late-load (the kernel has not
                            // taken over yet): switch and row are disabled together.
                            val softRebootEnabled = !uiState.isLateLoadMode && advancedAvailable
                            SukiRow(
                                title = stringResource(id = R.string.settings_soft_reboot),
                                leading = Icons.Rounded.RestartAlt,
                                trailing = SukiTrailing.Toggle(uiState.isLateLoadMode || uiState.useSoftReboot),
                                enabled = softRebootEnabled,
                                onClick = {
                                    actions.onSetUseSoftReboot(!(uiState.isLateLoadMode || uiState.useSoftReboot))
                                },
                            )
                        }

                        SukiCard(modifier = Modifier.sukiAppear(index = 7, enabled = !appearDone)) {
                            SukiRow(
                                title = stringResource(id = R.string.settings_umount_modules_default),
                                leading = Icons.AutoMirrored.Rounded.Rule,
                                trailing = SukiTrailing.Toggle(uiState.isDefaultUmountModules),
                                divider = false,
                                onClick = { actions.onSetDefaultUmountModules(!uiState.isDefaultUmountModules) },
                            )
                            SukiRow(
                                title = stringResource(id = R.string.enable_web_debugging),
                                leading = Icons.Rounded.DeveloperMode,
                                trailing = SukiTrailing.Toggle(uiState.enableWebDebugging),
                                onClick = { actions.onSetEnableWebDebugging(!uiState.enableWebDebugging) },
                            )
                            // Auto jailbreak only means something under late-load; in every
                            // other form row and switch are disabled.
                            val autoJailbreakEnabled = uiState.isLateLoadMode
                            SukiRow(
                                title = stringResource(id = R.string.settings_auto_jailbreak),
                                leading = Icons.Rounded.FlashOn,
                                trailing = SukiTrailing.Toggle(uiState.autoJailbreak),
                                enabled = autoJailbreakEnabled,
                                onClick = { actions.onSetAutoJailbreak(!uiState.autoJailbreak) },
                            )
                        }
                    }
                }
            }

            // Appearance: home canvas entry, the "all panels transparent" switch and, when
            // that switch is off, the panel opacity slider (0..100).
            item {
                SukiCard(modifier = Modifier.sukiAppear(index = 8, enabled = !appearDone)) {
                    SukiRow(
                        title = stringResource(R.string.home_canvas_title),
                        divider = false,
                        onClick = actions.onOpenHomeCanvas,
                    )
                    SukiRow(
                        title = stringResource(id = R.string.settings8_component_transparent),
                        leading = Icons.Rounded.Opacity,
                        trailing = SukiTrailing.Toggle(uiState.componentTransparent),
                        onClick = { actions.onSetComponentTransparent(!uiState.componentTransparent) },
                    )
                    if (!uiState.componentTransparent) {
                        SukiPanelOpacityRow(
                            percent = uiState.panelOpacity,
                            onChange = actions.onSetPanelOpacity,
                        )
                    }
                }
            }

            item {
                if (uiState.isLkmMode) {
                    SukiCard(modifier = Modifier.sukiAppear(index = 9, enabled = !appearDone)) {
                        SukiRow(
                            title = stringResource(id = R.string.settings_uninstall),
                            leading = Icons.Rounded.Delete,
                            divider = false,
                            // Under late-load the kernel has not taken over: the entry must
                            // look unavailable.
                            enabled = !uiState.isLateLoadMode,
                            onClick = { showUninstallDialog.value = true },
                        )
                    }
                }
            }

            item {
                SukiCard(modifier = Modifier.sukiAppear(index = APPEAR_SLOTS, enabled = !appearDone)) {
                    // GhostLock privilege / jailbreak sits above the toolbox on purpose.
                    SukiRow(
                        title = stringResource(id = R.string.privilege_title),
                        leading = Icons.Rounded.FlashOn,
                        divider = false,
                        onClick = actions.onOpenPrivilege,
                    )
                    SukiRow(
                        title = stringResource(id = R.string.tools_title),
                        leading = Icons.Rounded.Handyman,
                        onClick = actions.onOpenTools,
                    )
                    SukiRow(
                        title = stringResource(id = R.string.settings_unload_title),
                        leading = Icons.Rounded.Delete,
                        onClick = { showUnloadConfirm.value = true },
                    )
                    SukiRow(
                        title = stringResource(id = R.string.send_log),
                        leading = Icons.Rounded.BugReport,
                        onClick = { showSendLogDialog.value = true },
                    )
                    SukiRow(
                        title = stringResource(id = R.string.about),
                        leading = Icons.Rounded.Info,
                        onClick = actions.onOpenAbout,
                    )
                }
            }
        }

        // Dialogs are not rows: they are their own overlay, so they stay outside the cards.
        if (uiState.isLkmMode) {
            UninstallDialogSuki(
                show = showUninstallDialog.value,
                onDismissRequest = { showUninstallDialog.value = false },
            )
        }
        SendLogDialogSuki(
            show = showSendLogDialog.value,
            onDismissRequest = { showSendLogDialog.value = false },
            loadingDialog = loadingDialog,
        )
        UploadAccountDialogSuki(uiState, actions)
    }
}

/**
 * Panel opacity slider row.
 *
 * Dragging only moves local state; the setting is written on release - writing on every
 * percent would recompose the whole Activity and make the drag stutter.
 *
 * 0 is the same as the "transparent components" switch (only the 1px outline and the text
 * are left), 100 is fully opaque.
 */
@Composable
private fun SukiPanelOpacityRow(percent: Int, onChange: (Int) -> Unit) {
    var local by remember(percent) { mutableFloatStateOf(percent.coerceIn(0, 100) / 100f) }
    val colors = Suki.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                // Same top line as SukiRow: dividers stay inside the card, never to its edge.
                drawLine(
                    color = colors.divider,
                    start = Offset(SukiSpace.cardPadH.toPx(), 0f),
                    end = Offset(size.width - SukiSpace.cardPadH.toPx(), 0f),
                    strokeWidth = 1.dp.toPx(),
                )
            }
            .padding(horizontal = SukiSpace.cardPadH, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(id = R.string.settings8_panel_opacity),
                fontSize = SukiType.body,
                color = colors.ink,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${(local * 100).roundToInt()}%",
                fontSize = SukiType.body,
                color = colors.secondary,
            )
        }
        Spacer(Modifier.height(8.dp))
        SukiOpacitySlider(
            value = local,
            onValueChange = { local = it },
            onValueChangeFinished = { onChange((local * 100).roundToInt()) },
        )
    }
}

/**
 * Slider drawn with foundation gestures only (this layer must not pull in miuix).
 *
 * Tap or drag anywhere on the track jumps the thumb there. Position changes are consumed
 * so the pager behind the page does not swipe to another tab while dragging.
 */
@Composable
private fun SukiOpacitySlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Suki.colors
    val fraction = value.coerceIn(0f, 1f)
    // The gesture block is started once, so it must not capture an old callback: the
    // caller replaces its local state object when the stored percent changes.
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(SLIDER_HEIGHT)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f) }
            .pointerInput(Unit) {
                val thumb = SLIDER_THUMB.toPx()
                fun fractionAt(x: Float): Float {
                    val travel = (size.width - thumb * 2f).coerceAtLeast(1f)
                    val raw = ((x - thumb) / travel).coerceIn(0f, 1f)
                    return OPACITY_KEY_POINTS.firstOrNull { abs(it - raw) <= OPACITY_MAGNET } ?: raw
                }
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    currentOnValueChange(fractionAt(down.position.x))
                    var pressed = true
                    while (pressed) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                        if (change == null || !change.pressed) {
                            pressed = false
                        } else {
                            change.consume()
                            currentOnValueChange(fractionAt(change.position.x))
                        }
                    }
                    currentOnValueChangeFinished()
                }
            }
            .drawBehind {
                val thumb = SLIDER_THUMB.toPx()
                val track = SLIDER_TRACK.toPx()
                val centerY = size.height / 2f
                val start = thumb
                val end = (size.width - thumb).coerceAtLeast(start + 1f)
                val thumbX = start + fraction * (end - start)
                drawRoundRect(
                    color = colors.divider,
                    topLeft = Offset(start - track / 2f, centerY - track / 2f),
                    size = Size(end - start + track, track),
                    cornerRadius = CornerRadius(track / 2f, track / 2f),
                )
                drawRoundRect(
                    color = colors.accent,
                    topLeft = Offset(start - track / 2f, centerY - track / 2f),
                    size = Size(thumbX - start + track, track),
                    cornerRadius = CornerRadius(track / 2f, track / 2f),
                )
                drawCircle(color = colors.paper, radius = thumb, center = Offset(thumbX, centerY))
                drawCircle(
                    color = colors.accent,
                    radius = thumb,
                    center = Offset(thumbX, centerY),
                    style = Stroke(width = 2.dp.toPx()),
                )
            },
    )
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
 * 「设置 → 上传账号」对话框（第二层 Suki 风格）。
 *
 * 上传账号/口令是运行时凭据（审计 S-1）：保存时由 UploadCredentials 用 Android
 * Keystore AES-GCM 加密后写入本机 SharedPreferences，不会编进 APK。口令输入框
 * 始终遮罩；关闭对话框时清空输入。
 */
@Composable
private fun UploadAccountDialogSuki(
    uiState: SettingsUiState,
    actions: SettingsScreenActions,
) {
    SukiDialog(
        show = uiState.uploadAccountDialogOpen,
        onDismissRequest = actions.onCloseUploadAccount,
        title = stringResource(R.string.settings_upload_account),
    ) {
        Text(
            text = stringResource(R.string.settings_upload_account_dialog_summary),
            fontSize = SukiType.rowSubtitle,
            color = Suki.colors.secondary,
        )
        if (!uiState.uploadBaseConfigured) {
            Text(
                text = stringResource(R.string.settings_upload_account_no_base),
                fontSize = SukiType.rowSubtitle,
                color = Suki.colors.danger,
            )
        }
        TextField(
            value = uiState.uploadAccountInputUser,
            onValueChange = actions.onUploadAccountUserChange,
            label = { Text(stringResource(R.string.settings_upload_account_user)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        TextField(
            value = uiState.uploadAccountInputPass,
            onValueChange = actions.onUploadAccountPassChange,
            label = { Text(stringResource(R.string.settings_upload_account_pass)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        uiState.uploadAccountError?.let { message ->
            Text(
                text = message,
                fontSize = SukiType.rowSubtitle,
                color = Suki.colors.danger,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (uiState.uploadAccountConfigured) {
                SukiDialogAction(
                    text = stringResource(R.string.settings_upload_account_clear),
                    onClick = actions.onClearUploadAccount,
                )
            }
            SukiDialogAction(
                text = stringResource(R.string.settings_upload_account_cancel),
                onClick = actions.onCloseUploadAccount,
            )
            SukiDialogAction(
                text = stringResource(R.string.settings_upload_account_save),
                primary = true,
                onClick = actions.onSaveUploadAccount,
            )
        }
    }
}
