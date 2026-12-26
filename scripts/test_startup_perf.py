"""启动关键路径回归守卫：进入管理器不能再被 TEE 体检 / 版本检查 / 应用列表扫描串行阻塞。"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / 'manager/app/src/main/java/me/weishu/kernelsu'


def read(rel: str) -> str:
    return (JAVA / rel).read_text(encoding='utf-8')


class StartupCriticalPathTests(unittest.TestCase):
    def test_home_refresh_publishes_base_state_before_slow_probes(self):
        source = read('ui/viewmodel/HomeViewModel.kt')
        refresh = source[source.index('fun refresh('):source.index('private fun scheduleTeeAssessment(')]
        self.assertIn('_uiState.update', refresh)
        self.assertLess(refresh.index('_uiState.update'), refresh.index('scheduleTeeAssessment('))
        self.assertLess(refresh.index('_uiState.update'), refresh.index('scheduleVersionCheck('))
        # 慢探测只能在后台协程里跑，不能塞回 refresh 主路径。
        self.assertNotIn('TeeDiagnostics.probe(', refresh)
        self.assertNotIn('checkNewVersion(', refresh)
        self.assertIn('private fun scheduleTeeAssessment(', source)
        self.assertIn('private fun scheduleVersionCheck(', source)

    def test_only_user_refresh_shows_the_spinner(self):
        source = read('ui/viewmodel/HomeViewModel.kt')
        refresh = source[source.index('fun refresh('):source.index('private fun scheduleTeeAssessment(')]
        self.assertIn('showIndicator: Boolean = false', refresh)
        self.assertIn('if (showIndicator) {', refresh)
        # 自动刷新路径（init/rootReady/probeSettled）不能再无条件把 isRefreshing 置 true。
        self.assertNotIn('_uiState.update { it.copy(isRefreshing = true) }\n            try', refresh)
        home = read('ui/screen/home/HomeScreen.kt')
        self.assertIn('showIndicator = true', home)

    def test_root_maintenance_runs_off_the_first_frame_path(self):
        source = read('ui/viewmodel/HomeViewModel.kt')
        init = source[source.index('init {'):source.index('fun refresh(')]
        self.assertIn('ROOT_MAINTENANCE_DELAY_MS', init)
        self.assertIn('TeeEngineStartup.ensureStarted()', init)
        self.assertLess(init.index('delay(ROOT_MAINTENANCE_DELAY_MS)'), init.index('TeeEngineStartup.ensureStarted()'))
        self.assertIn('viewModelScope.launch', init[init.index('delay(ROOT_MAINTENANCE_DELAY_MS)'):])

    def test_root_side_probes_share_one_shell_round_trip(self):
        source = read('ui/viewmodel/HomeViewModel.kt')
        build = source[source.index('private fun buildState('):source.index('private companion object')]
        self.assertIn('probeRootDetails()', build)
        self.assertNotIn('susfs version', build)
        self.assertNotIn('test -e /data/adb/xudc', build)
        probe = source[source.index('private fun probeRootDetails'):]
        for marker in ('XDAEMON', 'XSUSFS', 'XVARIANT', 'XSELINUX', 'timeout 3 getenforce'):
            self.assertIn(marker, probe)
        # fastCmd 只返回最后一行：多行 root 探测必须读 Job 的完整 out 列表。
        self.assertNotIn('ShellUtils.fastCmd(shell, script)', probe)
        self.assertIn('newJob().add(script)', probe)

    def test_version_check_has_hard_timeout_and_cache(self):
        source = read('ui/util/Downloader.kt')
        self.assertIn('callTimeout(', source)
        self.assertIn('VERSION_CACHE_TTL_MS', source)
        self.assertIn('fun checkNewVersion(force: Boolean = false)', source)
        # 版本检查不能再走无超时的全局客户端。
        for fn in ('checkNewVersionFromSite', 'checkNewVersionFromGithub'):
            block = source[source.index('private fun ' + fn):][:1200]
            self.assertIn('versionCheckClient.newCall', block)
            self.assertNotIn('ksuApp.okhttpClient.newCall', block)

    def test_application_does_not_scan_apps_on_process_start(self):
        source = read('KernelSUApplication.kt')
        self.assertNotIn('ViewModelProvider', source)
        self.assertNotIn('import me.weishu.kernelsu.ui.viewmodel.SuperUserViewModel', source)

    def test_launch_screen_and_preload_do_not_block_first_frame(self):
        source = read('ui/MainActivity.kt')
        self.assertNotIn('superUserViewModel.loadAppList().join()', source)
        self.assertIn('beyondViewportPageCount = if (contentReady) 1 else 0', source)
        self.assertIn('delay(800)', source)
        self.assertRegex(source, r'splashAnimationDurationMs = [0-3]\d\dL')
        self.assertRegex(source, r'delay\([1-4]\d\d\)\s*\n\s*showBootSplash = false')
        self.assertIn('xec-stealth-repair', source)
        home = read('ui/screen/home/HomeScreen.kt')
        self.assertIn('delay(700)', home)
        self.assertIn('viewModel.refresh(forceVersionCheck = true, showIndicator = true)', home)


if __name__ == '__main__':
    unittest.main(verbosity=2)
