package me.weishu.kernelsu.ui.viewmodel

import android.system.OsConstants
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.Natives
import me.weishu.kernelsu.R
import me.weishu.kernelsu.data.repository.SettingsRepository
import me.weishu.kernelsu.data.repository.SettingsRepositoryImpl
import me.weishu.kernelsu.ksuApp
import me.weishu.kernelsu.privilege.SuperkeyStore
import me.weishu.kernelsu.ui.screen.remote.RemoteUploader
import me.weishu.kernelsu.ui.screen.settings.RkpRepair
import me.weishu.kernelsu.ui.screen.settings.SettingsUiState
import me.weishu.kernelsu.ui.screen.settings.TeeAttestation
import me.weishu.kernelsu.ui.screen.settings.TeeDiagnostics
import me.weishu.kernelsu.ui.theme.ColorMode
import me.weishu.kernelsu.ui.util.TeeEngineStartup
import me.weishu.kernelsu.ui.util.UploadCredentials
import me.weishu.kernelsu.ui.util.applyTeeEngineSwitch
import me.weishu.kernelsu.ui.util.rebootDevice
import me.weishu.kernelsu.ui.util.teeEngineEnabled

class SettingsViewModel(
    private val repo: SettingsRepository = SettingsRepositoryImpl()
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    /**
     * 守卫武装后，SET_FEATURE 一律要 fd 级认证；没有这一步，开关只会拿到
     * -EACCES，界面还会乐观地把开关翻过去（用户看到的「错误: -13」）。
     */
    private fun ensureSuperkey(): Boolean {
        if (SuperkeyStore.ensureAuthed(ksuApp)) return true
        viewModelScope.launch(Dispatchers.Main) {
            Toast.makeText(ksuApp, R.string.superkey_auth_required, Toast.LENGTH_LONG).show()
        }
        return false
    }

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val checkUpdate = repo.checkUpdate
            val checkModuleUpdate = repo.checkModuleUpdate
            val themeMode = repo.themeMode
            val miuixMonet = repo.miuixMonet
            val keyColor = repo.keyColor
            val enablePredictiveBack = repo.enablePredictiveBack
            val enableBlur = repo.enableBlur
            val enableFloatingBottomBar = repo.enableFloatingBottomBar
            val enableFloatingBottomBarBlur = repo.enableFloatingBottomBarBlur
            val enableNavigationBadge = repo.enableNavigationBadge
            val componentTransparent = repo.componentTransparent
            val panelOpacity = repo.panelOpacity
            val pageScale = repo.pageScale
            val enableWebDebugging = repo.enableWebDebugging
            val wallpaperLight = repo.wallpaperLight
            val wallpaperDark = repo.wallpaperDark
            val wallpaperBlur = repo.wallpaperBlur
            val colorStyle = repo.colorStyle
            val colorSpec = repo.colorSpec
            val isLkmMode = repo.isLkmMode()

            // Async loading for natives/features
            val suCompatStatus = repo.getSuCompatStatus()
            val suCompatPersistValue = repo.getSuCompatPersistValue()
            val isSuEnabled = repo.isSuEnabled()

            val suCompatMode = if (suCompatPersistValue == 0L) 2 else if (!isSuEnabled) 1 else 0

            val kernelUmountStatus = repo.getKernelUmountStatus()
            val isKernelUmountEnabled = repo.isKernelUmountEnabled()
            val selinuxHideStatus = repo.getSelinuxHideStatus()
            val isSelinuxHideEnabled = repo.isSelinuxHideEnabled()
            val sulogStatus = repo.getSulogStatus()
            val isSulogEnabled = repo.getSulogPersistValue() == 1L
            val adbRootStatus = repo.getAdbRootStatus()
            val isAdbRootEnabled = repo.getAdbRootPersistValue() == 1L
            val isDefaultUmountModules = repo.isDefaultUmountModules()
            val autoJailbreak = repo.autoJailbreak
            val useSoftReboot = repo.useSoftReboot
            val isLateLoadMode = Natives.isLateLoadMode
            // 走 root shell 查询，必须切到 IO；默认开着，查不到也不改变现状。
            val isSusfsEnabled = withContext(Dispatchers.IO) { repo.getSusfsEnabled() }
            val isTeeEngineEnabled = withContext(Dispatchers.IO) { teeEngineEnabled() }
            // 上传账号运行时保存在 Keystore 加密的 SharedPreferences 里；读取放到 IO。
            val uploadAccountUser = withContext(Dispatchers.IO) {
                UploadCredentials.load(ksuApp)?.user.orEmpty()
            }
            val uploadBaseConfigured = RemoteUploader.uploadBaseConfigured()

            _uiState.update {
                it.copy(
                    checkUpdate = checkUpdate,
                    checkModuleUpdate = checkModuleUpdate,
                    themeMode = themeMode,
                    miuixMonet = miuixMonet,
                    keyColor = keyColor,
                    enablePredictiveBack = enablePredictiveBack,
                    enableBlur = enableBlur,
                    enableFloatingBottomBar = enableFloatingBottomBar,
                    enableFloatingBottomBarBlur = enableFloatingBottomBarBlur,
                    enableNavigationBadge = enableNavigationBadge,
                    componentTransparent = componentTransparent,
                    panelOpacity = panelOpacity,
                    pageScale = pageScale,
                    enableWebDebugging = enableWebDebugging,
                    wallpaperLight = wallpaperLight,
                    wallpaperDark = wallpaperDark,
                    wallpaperBlur = wallpaperBlur,
                    colorStyle = colorStyle,
                    colorSpec = colorSpec,
                    suCompatStatus = suCompatStatus,
                    suCompatMode = suCompatMode,
                    isSuEnabled = isSuEnabled,
                    adbRootStatus = adbRootStatus,
                    isAdbRootEnabled = isAdbRootEnabled,
                    kernelUmountStatus = kernelUmountStatus,
                    isKernelUmountEnabled = isKernelUmountEnabled,
                    selinuxHideStatus = selinuxHideStatus,
                    isSelinuxHideEnabled = isSelinuxHideEnabled,
                    sulogStatus = sulogStatus,
                    isSulogEnabled = isSulogEnabled,
                    isDefaultUmountModules = isDefaultUmountModules,
                    isLkmMode = isLkmMode,
                    autoJailbreak = autoJailbreak,
                    useSoftReboot = useSoftReboot,
                    isSusfsEnabled = isSusfsEnabled,
                    isLateLoadMode = isLateLoadMode,
                    isTeeEngineEnabled = isTeeEngineEnabled,
                    uploadAccountConfigured = uploadAccountUser.isNotEmpty(),
                    uploadAccountUser = uploadAccountUser,
                    uploadBaseConfigured = uploadBaseConfigured,
                )
            }
        }
    }

    fun setCheckUpdate(enabled: Boolean) {
        repo.checkUpdate = enabled
        _uiState.update { it.copy(checkUpdate = enabled) }
    }

    fun setCheckModuleUpdate(enabled: Boolean) {
        repo.checkModuleUpdate = enabled
        _uiState.update { it.copy(checkModuleUpdate = enabled) }
    }

    fun setThemeMode(mode: Int) {
        val effectiveMode = if (_uiState.value.miuixMonet) {
            mode + 3
        } else {
            mode
        }
        repo.themeMode = effectiveMode
        _uiState.update { it.copy(themeMode = effectiveMode) }
    }

    fun setColorMode(mode: ColorMode) {
        repo.themeMode = mode.value
        _uiState.update { it.copy(themeMode = mode.value) }
    }

    fun setMiuixMonet(enabled: Boolean) {
        val currentThemeMode = repo.themeMode
        val colorMode = ColorMode.fromValue(currentThemeMode)
        val newThemeMode = if (enabled) {
            if (!colorMode.isMonet) colorMode.toMonetMode() else currentThemeMode
        } else {
            if (colorMode.isMonet) colorMode.toNonMonetMode() else currentThemeMode
        }
        repo.miuixMonet = enabled
        repo.themeMode = newThemeMode
        _uiState.update { it.copy(miuixMonet = enabled, themeMode = newThemeMode) }
    }

    fun setKeyColor(color: Int) {
        repo.keyColor = color
        _uiState.update { it.copy(keyColor = color) }
    }

    fun setColorStyle(style: String) {
        repo.colorStyle = style
        _uiState.update { it.copy(colorStyle = style) }
    }

    fun setColorSpec(spec: String) {
        repo.colorSpec = spec
        _uiState.update { it.copy(colorSpec = spec) }
    }

    fun setEnablePredictiveBack(enabled: Boolean) {
        repo.enablePredictiveBack = enabled
        _uiState.update { it.copy(enablePredictiveBack = enabled) }
    }

    fun setEnableBlur(enabled: Boolean) {
        repo.enableBlur = enabled
        _uiState.update { it.copy(enableBlur = enabled) }
    }

    fun setEnableFloatingBottomBar(enabled: Boolean) {
        repo.enableFloatingBottomBar = enabled
        _uiState.update { it.copy(enableFloatingBottomBar = enabled) }
    }

    fun setEnableFloatingBottomBarBlur(enabled: Boolean) {
        repo.enableFloatingBottomBarBlur = enabled
        _uiState.update { it.copy(enableFloatingBottomBarBlur = enabled) }
    }

    fun setEnableNavigationBadge(enabled: Boolean) {
        repo.enableNavigationBadge = enabled
        _uiState.update { it.copy(enableNavigationBadge = enabled) }
    }

    fun setComponentTransparent(enabled: Boolean) {
        repo.componentTransparent = enabled
        _uiState.update { it.copy(componentTransparent = enabled) }
    }

    /** 背景板透明度滑杆：0..100，写进设置后 MainActivity 立即用新 alpha 重组。 */
    fun setPanelOpacity(value: Int) {
        val clamped = value.coerceIn(0, 100)
        repo.panelOpacity = clamped
        _uiState.update { it.copy(panelOpacity = clamped) }
    }

    fun setPageScale(scale: Float) {
        repo.pageScale = scale
        _uiState.update { it.copy(pageScale = scale) }
    }

    fun setEnableWebDebugging(enabled: Boolean) {
        repo.enableWebDebugging = enabled
        _uiState.update { it.copy(enableWebDebugging = enabled) }
    }

    /**
     * 切到自定义背景（[name] 为 [WallpaperStore] 落盘后的文件名）。
     *
     * 传空串即"恢复内置随机池"。这里只改设置项，不动文件——文件的生命周期由
     * [WallpaperStore] 负责（导入成功才写设置，清空时先改设置再删文件，任何一步
     * 中断最坏结果都只是回落到内置池，不会出现"设置指向不存在的图"这种状态）。
     */
    fun setWallpaperLight(name: String) {
        repo.wallpaperLight = name
        _uiState.update { it.copy(wallpaperLight = name) }
    }

    fun setWallpaperDark(name: String) {
        repo.wallpaperDark = name
        _uiState.update { it.copy(wallpaperDark = name) }
    }

    /** 背景模糊强度（百分比 0..100）。拖动结束才落盘，拖动过程只改本地状态。 */
    fun setWallpaperBlur(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        repo.wallpaperBlur = clamped
        _uiState.update { it.copy(wallpaperBlur = clamped) }
    }

    fun setSuCompatMode(mode: Int) {
        if (!ensureSuperkey()) return
        viewModelScope.launch(Dispatchers.IO) {
            when (mode) {
                0 -> if (repo.setSuEnabled(true)) {
                    repo.execKsudFeatureSave()
                    repo.setSuCompatModePref(0)
                    _uiState.update { it.copy(suCompatMode = 0, isSuEnabled = true) }
                }

                1 -> if (repo.setSuEnabled(true)) {
                    repo.execKsudFeatureSave()
                    if (repo.setSuEnabled(false)) {
                        // "Disable until reboot" implies it should be enabled on next boot.
                        // We set the preference to 0 (Enabled) to match the persistent state.
                        repo.setSuCompatModePref(0)
                        _uiState.update { it.copy(suCompatMode = 1, isSuEnabled = false) }
                    }
                }

                2 -> if (repo.setSuEnabled(false)) {
                    repo.execKsudFeatureSave()
                    repo.setSuCompatModePref(2)
                    _uiState.update { it.copy(suCompatMode = 2, isSuEnabled = false) }
                }
            }
        }
    }

    fun setKernelUmountEnabled(enabled: Boolean) {
        if (!ensureSuperkey()) return
        viewModelScope.launch(Dispatchers.IO) {
            if (repo.setKernelUmountEnabled(enabled)) {
                repo.execKsudFeatureSave()
                _uiState.update { it.copy(isKernelUmountEnabled = enabled) }
            }
        }
    }

    fun setSelinuxHideEnabled(enabled: Boolean) {
        if (!ensureSuperkey()) return
        viewModelScope.launch(Dispatchers.IO) {
            val status = repo.setSelinuxHideEnabled(enabled)
            // 只有真的成功（或"重启后生效"）才翻 UI；-EACCES 等失败必须保持原状。
            if (status == 0 || status == -OsConstants.EAGAIN) {
                repo.execKsudFeatureSave()
                _uiState.update { it.copy(isSelinuxHideEnabled = enabled) }
            }
            when (status) {
                0 -> {}
                -OsConstants.EAGAIN -> {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(ksuApp, R.string.settings_selinux_hide_reboot_required,
                            Toast.LENGTH_LONG).show()
                    }
                }
                else -> {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(ksuApp, ksuApp.getString(R.string.settings_selinux_hide_failed, status),
                            Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    fun setAutoJailbreak(enabled: Boolean) {
        repo.autoJailbreak = enabled
        _uiState.update { it.copy(autoJailbreak = enabled) }
    }

    fun setUseSoftReboot(enabled: Boolean) {
        repo.useSoftReboot = enabled
        _uiState.update { it.copy(useSoftReboot = enabled) }
    }

    fun setSulogEnabled(enabled: Boolean) {
        if (!ensureSuperkey()) return
        viewModelScope.launch(Dispatchers.IO) {
            if (repo.setSulogEnabled(enabled)) {
                repo.execKsudFeatureSave()
                _uiState.update { it.copy(isSulogEnabled = enabled) }
            }
        }
    }

    fun setAdbRootEnabled(enabled: Boolean) {
        if (!ensureSuperkey()) return
        viewModelScope.launch(Dispatchers.IO) {
            if (repo.setAdbRootEnabled(enabled)) {
                repo.execKsudFeatureSave()
                _uiState.update { it.copy(isAdbRootEnabled = enabled) }
            }
        }
    }

    /**
     * 内置 TEE/TS 引擎总开关。
     *
     * 打开时**先就地拉起**，成功就不重启：`builtin start` 会自己落盘、起两个守护并让
     * keystore2 重新注入 —— 用户点完开关马上就有引擎，不用等下一次开机（真机反馈
     * 「TEE 引擎首次不启动」有一半是"打开了但这一轮开机没跑过 service 阶段"）。
     * 拉起失败才退回原来的"保存 + 重启"路径，并且失败原因会写成 Toast，不再静默。
     */
    fun setTeeEngineEnabled(enabled: Boolean) {
        if (!ensureSuperkey()) return
        viewModelScope.launch(Dispatchers.IO) {
            if (!applyTeeEngineSwitch(enabled)) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        ksuApp,
                        R.string.settings_tee_engine_failed,
                        Toast.LENGTH_LONG
                    ).show()
                }
                return@launch
            }
            _uiState.update { it.copy(isTeeEngineEnabled = enabled) }
            if (!enabled) {
                // `builtin tee off` 已落盘开关、清掉内置树并压制外部引擎，但已经在
                // 运行的 keymint/injector 与 keystore2 里的注入要到重启才消失；文案
                // 承诺“关掉后立即重启”，这里就真的受控重启，失败时明确报错。
                if (!rebootDevice()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(ksuApp, R.string.settings_reboot_failed, Toast.LENGTH_LONG).show()
                    }
                }
                return@launch
            }
            val started = TeeDiagnostics.restartEngine(null).getOrDefault(false)
            if (started) {
                TeeEngineStartup.markStartedByUser()
                withContext(Dispatchers.Main) {
                    Toast.makeText(ksuApp, R.string.settings_tee_engine_started, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            if (!rebootDevice()) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(ksuApp, R.string.settings_reboot_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private var changingSusfs = false

    fun openTeeDiagnostics() {
        _uiState.update {
            it.copy(
                teeDiagnosticsOpen = true,
                teeRepairSteps = emptyList(),
                teeRepairMessage = null,
                teeAttestationSummary = null,
                teeVendorRepairMessage = null,
            )
        }
        refreshTeeDiagnostics()
    }

    fun closeTeeDiagnostics() {
        _uiState.update { it.copy(teeDiagnosticsOpen = false) }
    }

    fun refreshTeeDiagnostics() {
        if (_uiState.value.teeDiagnosticsBusy) return
        _uiState.update { it.copy(teeDiagnosticsBusy = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val snapshot = runCatching { TeeDiagnostics.probe(fresh = true) }.getOrNull()
            val rkpAvailable = runCatching { RkpRepair.probeTool() }.getOrNull() != null
            _uiState.update {
                it.copy(
                    teeDiagnostics = snapshot ?: it.teeDiagnostics,
                    teeDiagnosticsBusy = false,
                    teeVendorRepairAvailable = rkpAvailable,
                )
            }
        }
    }

    /** 一键修复：失败时也带回已执行步骤与原因（不再把失败包装成成功）。 */
    fun runTeeRepair() {
        if (_uiState.value.teeRepairBusy) return
        _uiState.update {
            it.copy(teeRepairBusy = true, teeRepairSteps = emptyList(), teeRepairMessage = null)
        }
        viewModelScope.launch(Dispatchers.IO) {
            val engineDir = _uiState.value.teeDiagnostics?.engineDir
            val result = TeeDiagnostics.oneTapRepair(engineDir)
            val error = result.exceptionOrNull()
            val steps = result.getOrNull()
                ?: (error as? TeeDiagnostics.RepairFailed)?.steps.orEmpty()
            val snapshot = runCatching { TeeDiagnostics.probe(fresh = true) }.getOrNull()
            _uiState.update {
                it.copy(
                    teeRepairBusy = false,
                    teeRepairSteps = steps,
                    teeRepairMessage = error?.message,
                    teeDiagnostics = snapshot ?: it.teeDiagnostics,
                )
            }
        }
    }

    /** 现场取一次硬件证明（KeyDescription），确认证明链是否真的由硬件/TEE 签发。 */
    fun runTeeAttestation() {
        if (_uiState.value.teeAttestationBusy) return
        _uiState.update { it.copy(teeAttestationBusy = true, teeAttestationSummary = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val result = runCatching { TeeAttestation.probe() }.getOrNull()
            val keyboxTrusted = _uiState.value.teeDiagnostics?.keybox?.ok
            val summary = result?.let { TeeAttestation.summary(it, keyboxTrusted) }
                ?: "Hardware attestation probe failed (cannot read AndroidKeyStore)"
            _uiState.update {
                it.copy(teeAttestationBusy = false, teeAttestationSummary = summary)
            }
        }
    }

    /** 厂商 RKP 重签：仅当设备存在可信的 KmInstallKeybox 工具时显示。 */
    fun runTeeRkpRepair() {
        if (_uiState.value.teeVendorRepairBusy) return
        _uiState.update { it.copy(teeVendorRepairBusy = true, teeVendorRepairMessage = null) }
        viewModelScope.launch(Dispatchers.IO) {
            val result = RkpRepair.installLive()
            val message = result.getOrElse { it.message ?: "Vendor RKP re-signing failed" }
            val snapshot = runCatching { TeeDiagnostics.probe(fresh = true) }.getOrNull()
            _uiState.update {
                it.copy(
                    teeVendorRepairBusy = false,
                    teeVendorRepairMessage = message,
                    teeDiagnostics = snapshot ?: it.teeDiagnostics,
                )
            }
        }
    }

    fun setSusfsEnabled(enabled: Boolean) {
        if (changingSusfs || _uiState.value.isSusfsEnabled == null || !ensureSuperkey()) return
        changingSusfs = true
        viewModelScope.launch {
            try {
                val success = withContext(Dispatchers.IO) {
                    runCatching { repo.setSusfsEnabled(enabled) }.getOrDefault(false)
                }
                if (!success) {
                    Toast.makeText(ksuApp, R.string.settings_susfs_failed, Toast.LENGTH_LONG).show()
                    return@launch
                }
                _uiState.update { it.copy(isSusfsEnabled = enabled) }
                val rebooted = withContext(Dispatchers.IO) { rebootDevice() }
                if (!rebooted) {
                    Toast.makeText(ksuApp, R.string.settings_reboot_failed, Toast.LENGTH_LONG).show()
                }
            } finally {
                changingSusfs = false
            }
        }
    }

    fun setDefaultUmountModules(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            if (repo.setDefaultUmountModules(enabled)) {
                _uiState.update { it.copy(isDefaultUmountModules = enabled) }
            }
        }
    }

    // ---- 上传账号（S-1）：运行时凭据，Android Keystore 加密保存，不再进 BuildConfig ----

    fun openUploadAccount() {
        val saved = runCatching { UploadCredentials.load(ksuApp) }.getOrNull()
        _uiState.update {
            it.copy(
                uploadAccountDialogOpen = true,
                uploadAccountConfigured = saved != null,
                uploadAccountUser = saved?.user.orEmpty(),
                uploadAccountInputUser = saved?.user.orEmpty(),
                uploadAccountInputPass = "",
                uploadAccountError = null,
                uploadBaseConfigured = RemoteUploader.uploadBaseConfigured(),
            )
        }
    }

    fun closeUploadAccount() {
        _uiState.update {
            it.copy(
                uploadAccountDialogOpen = false,
                uploadAccountInputPass = "",
                uploadAccountError = null,
            )
        }
    }

    fun setUploadAccountUser(value: String) {
        _uiState.update { it.copy(uploadAccountInputUser = value, uploadAccountError = null) }
    }

    fun setUploadAccountPass(value: String) {
        _uiState.update { it.copy(uploadAccountInputPass = value, uploadAccountError = null) }
    }

    fun saveUploadAccount() {
        val state = _uiState.value
        val user = state.uploadAccountInputUser.trim()
        val pass = state.uploadAccountInputPass
        when (UploadCredentials.validate(user, pass)) {
            UploadCredentials.ValidationError.EMPTY_USER -> {
                _uiState.update {
                    it.copy(uploadAccountError = ksuApp.getString(R.string.settings_upload_account_err_user))
                }
                return
            }

            UploadCredentials.ValidationError.EMPTY_PASS -> {
                _uiState.update {
                    it.copy(uploadAccountError = ksuApp.getString(R.string.settings_upload_account_err_pass))
                }
                return
            }

            null -> Unit
        }
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { UploadCredentials.save(ksuApp, user, pass) }
            if (saved) {
                _uiState.update {
                    it.copy(
                        uploadAccountDialogOpen = false,
                        uploadAccountConfigured = true,
                        uploadAccountUser = user,
                        uploadAccountInputUser = user,
                        uploadAccountInputPass = "",
                        uploadAccountError = null,
                        uploadBaseConfigured = RemoteUploader.uploadBaseConfigured(),
                    )
                }
                Toast.makeText(ksuApp, R.string.settings_upload_account_saved, Toast.LENGTH_SHORT).show()
            } else {
                _uiState.update {
                    it.copy(uploadAccountError = ksuApp.getString(R.string.settings_upload_account_err_save))
                }
            }
        }
    }

    fun clearUploadAccount() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { UploadCredentials.clear(ksuApp) }
            _uiState.update {
                it.copy(
                    uploadAccountDialogOpen = false,
                    uploadAccountConfigured = false,
                    uploadAccountUser = "",
                    uploadAccountInputUser = "",
                    uploadAccountInputPass = "",
                    uploadAccountError = null,
                )
            }
            Toast.makeText(ksuApp, R.string.settings_upload_account_cleared, Toast.LENGTH_SHORT).show()
        }
    }
}
