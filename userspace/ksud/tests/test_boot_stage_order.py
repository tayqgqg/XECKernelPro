"""Boot orchestration regressions that run without Android or a Rust build.

Run: python -m unittest discover -s userspace/ksud/tests -p 'test_*.py'
These checks cover ordering and deadline placement, not on-device script execution.
"""

import pathlib
import re
import unittest


SOURCE = pathlib.Path(__file__).resolve().parents[1] / "src" / "init_event.rs"
LATE_LOAD_SOURCE = pathlib.Path(__file__).resolve().parents[1] / "src" / "late_load.rs"

TIMEOUT_DECLARATION = (
    "let wait = ScriptWait::Until(Instant::now() + defs::BOOT_STAGE_TIMEOUT);"
)
COMMON_POST_FS_DATA = 'crate::module::exec_common_scripts("post-fs-data.d", wait)'
POST_FS_DATA_STAGES = (
    'metamodule::exec_stage_script("post-fs-data", wait)',
    'crate::module::exec_stage_script("post-fs-data", wait)',
    'crate::builtin::exec_stage_script("post-fs-data", wait)',
)
MODULE_PREPARATION = (
    "assets::ensure_binaries(true)",
    "crate::module::recover_install_guards()",
    "crate::hot_install::clean_trash()",
    "crate::module::clear_zygisk_failure_markers()",
    "handle_updated_modules()",
    "crate::kmi_modules::prepare_first_boot()",
    "prune_modules()",
    "crate::builtin::install_builtin_modules()",
    "crate::late_load::load_susfs_lkm_for_current_kmi()",
    "crate::module::regenerate_preinit()",
    "restorecon::restorecon()",
    "crate::module::load_sepolicy_rule()",
    "crate::builtin::load_sepolicy_rules()",
    "crate::profile::apply_sepolies()",
    "crate::feature::init_forced_features()",
    "crate::feature::init_features()",
)


def function_body(source, signature):
    """Return a top-level Rust function from its signature through its closing brace."""
    lines = source[source.index(signature) :].splitlines()
    for index, line in enumerate(lines[1:], start=1):
        if line == "}":
            return "\n".join(lines[: index + 1])
    raise AssertionError(f"unterminated function: {signature}")


class BootStageOrderTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = SOURCE.read_text(encoding="utf-8")
        cls.boot = function_body(cls.source, "pub fn post_fs_data() -> Result<bool> {")
        cls.stage = function_body(
            cls.source, "pub fn run_stage(stage: &str, wait: ScriptWait) {"
        )
        cls.services = function_body(
            cls.source, "pub fn on_services() -> Result<()> {"
        )
        cls.late_load = function_body(
            LATE_LOAD_SOURCE.read_text(encoding="utf-8"),
            "pub fn run(package_name: &String, kmi: Option<String>, allow_shell: bool) -> Result<()> {",
        )
        cls.boot_completed_hook = function_body(
            cls.source, "pub fn on_boot_completed() -> Result<()> {"
        )
        cls.boot_completed = function_body(
            cls.source,
            "fn run_boot_completed("
            "commit_boot_txn: bool, lifecycle: &Lifecycle) -> Result<bool> {",
        )

    def position(self, body, statement):
        self.assertIn(statement, body)
        return body.index(statement)

    def assert_order(self, body, statements):
        positions = [self.position(body, statement) for statement in statements]
        self.assertEqual(
            positions,
            sorted(positions),
            msg="expected order: " + " -> ".join(statements),
        )

    def test_boot_transaction_and_uapi_report_precede_bootstate(self):
        # A pending direct-flash transaction and the UAPI gate run before any
        # bootstate rewrite or module preparation.
        self.assert_order(
            self.boot,
            (
                "crate::boot_txn::on_post_fs_data()",
                "ksucalls::recover_manager_at_boot()",
                "ksucalls::ensure_uapi_version_matched()",
                "ksucalls::report_post_fs_data()",
                "crate::bootstate::apply_locked_view()",
                "crate::bootstate::apply_if_ready()",
                "handle_updated_modules()",
                POST_FS_DATA_STAGES[0],
                "mount_modules(module_dir)",
            ),
        )
        # Rollback and UAPI mismatch abort before bootstate/module startup.
        self.assert_order(
            self.boot,
            (
                "boot transaction rollback completed",
                "skip on_post_fs_data",
                "crate::bootstate::apply_if_ready()",
            ),
        )

    def test_bootstate_is_not_applied_before_tee_evidence(self):
        # R-05: the kernel path must not spoof locked during post-fs-data before
        # the engine is running. Only the mount-state legacy path keeps the
        # immediate full apply; the kernel path waits for apply_if_ready().
        self.assertNotIn("crate::bootstate::apply()", self.boot)
        self.assertNotIn("crate::bootstate::harden_readability()", self.boot)
        self.assertNotIn("crate::bootstate::apply_bootparam_overlay()", self.boot)
        self.assertLess(
            self.position(self.boot, "if mount_state {"),
            self.position(self.boot, "crate::bootstate::apply_locked_view()"),
        )
        self.assertLess(
            self.position(self.boot, "crate::bootstate::apply_locked_view()"),
            self.position(self.boot, "crate::bootstate::apply_if_ready()"),
        )
        # The service stage spawns the reconciliation as soon as the engine
        # scripts are launched, so the locked view can land before boot-completed.
        self.assert_order(
            self.services,
            (
                'run_stage("service", ScriptWait::NoWait)',
                "!utils::is_mount_state() && crate::bootstate::should_spoof()",
                "crate::bootstate::spawn_sync_after_boot(45)",
            ),
        )
        # late-load follows the same rule: no early spoof, sync after the stages.
        self.assertNotIn("crate::bootstate::apply()", self.late_load)
        self.assert_order(
            self.late_load,
            (
                "crate::bootstate::apply_if_ready()",
                'init_event::run_stage("service", ScriptWait::NoWait)',
                "crate::bootstate::spawn_sync_after_boot(45)",
            ),
        )

    def test_module_budget_starts_after_preparation(self):
        # Slow first-boot preparation must not expire the module deadline:
        # exec_script_with skips waiting when its deadline has passed.
        module_stage = self.position(self.boot, POST_FS_DATA_STAGES[0])
        budgets = list(
            re.finditer(re.escape(TIMEOUT_DECLARATION), self.boot[:module_stage])
        )
        self.assertGreaterEqual(
            len(budgets), 2, "common and module scripts need separate budgets"
        )
        module_budget = budgets[-1].start()
        self.assertGreater(module_budget, self.position(self.boot, COMMON_POST_FS_DATA))
        for setup in MODULE_PREPARATION:
            with self.subTest(setup=setup):
                self.assertGreater(module_budget, self.position(self.boot, setup))

    def test_common_scripts_have_a_separate_budget(self):
        common = self.position(self.boot, COMMON_POST_FS_DATA)
        setup = self.position(self.boot, "assets::ensure_binaries(true)")
        module = self.position(self.boot, POST_FS_DATA_STAGES[0])
        budgets = [
            match.start()
            for match in re.finditer(re.escape(TIMEOUT_DECLARATION), self.boot)
        ]
        self.assertEqual(
            len(budgets), 2, "common and module scripts each need their own budget"
        )
        self.assertLess(budgets[0], common)
        self.assertLess(common, setup)
        self.assertLess(setup, budgets[1])
        self.assertLess(budgets[1], module)

    def test_updated_modules_are_ready_before_scripts_and_mount(self):
        self.assert_order(
            self.boot,
            MODULE_PREPARATION
            + POST_FS_DATA_STAGES
            + (
                "crate::module::load_system_prop()",
                "mount_modules(module_dir)",
                'run_stage("post-mount", wait)',
            ),
        )

    def test_post_fs_data_scripts_run_metamodule_then_modules_then_builtin(self):
        self.assert_order(self.boot, POST_FS_DATA_STAGES)

    def test_service_stage_runs_common_metamodule_modules_then_builtin(self):
        # run_stage formats "{stage}.d", so the service stage runs
        # /data/adb/service.d before metamodule and regular module scripts.
        self.assert_order(
            self.stage,
            (
                'crate::module::exec_common_scripts(&format!("{stage}.d"), wait)',
                "metamodule::exec_stage_script(stage, wait)",
                "crate::module::exec_stage_script(stage, wait)",
                "crate::builtin::exec_stage_script(stage, wait)",
            ),
        )
        common = self.position(
            self.stage,
            'crate::module::exec_common_scripts(&format!("{stage}.d"), wait)',
        )
        # Disabled/unsafe boots return before any stage script runs.
        for gate in (
            "module startup blocked for this boot",
            "safe mode, skip {stage} scripts",
            # 2026-12-25: Magisk/safe-mode now force-starts the bundled engine and
            # returns from this branch; the old "Magisk detected, skip" log is gone.
            "service stage gated (magisk/safe-mode)",
        ):
            with self.subTest(gate=gate):
                self.assertLess(self.position(self.stage, gate), common)

    def test_on_services_reports_before_dispatching_service_scripts(self):
        self.assert_order(
            self.services,
            (
                "let lifecycle = Lifecycle::acquire()?;",
                "ksucalls::ensure_uapi_version_matched()",
                "lifecycle.run_services(ksucalls::report_services",
                'run_stage("service", ScriptWait::NoWait)',
            ),
        )
        # A UAPI mismatch defers the hook instead of running service scripts.
        mismatch = self.position(self.services, "skip on_services")
        self.assertLess(
            mismatch, self.position(self.services, "lifecycle.run_services(")
        )

    def test_on_boot_completed_respects_lifecycle_origin(self):
        # A soft reboot must not commit the boot transaction for this cycle.
        self.assert_order(
            self.boot_completed_hook,
            (
                "let lifecycle = Lifecycle::acquire()?;",
                "lifecycle.run_once(Stage::BootCompleted, || {",
                "run_boot_completed(!lifecycle.is_soft_reboot(), &lifecycle)",
            ),
        )

    def test_boot_completed_commits_then_reports_then_runs_scripts(self):
        self.assert_order(
            self.boot_completed,
            (
                'utils::getprop("sys.boot_completed")',
                "crate::bootlog_scrub::spawn()",
                "if commit_boot_txn {",
                "crate::boot_txn::commit_boot_success()",
                "ksucalls::recover_manager_at_boot()",
                "ksucalls::finish_manager_recovery()",
                "ksucalls::ensure_uapi_version_matched()",
                "ksucalls::report_boot_complete()",
                "crate::preinit::on_boot_completed()",
                "crate::stealth::on_boot()",
                "lifecycle.run_once(Stage::BootCompletedScripts",
                'run_stage("boot-completed", ScriptWait::NoWait)',
                "crate::kmi_modules::on_boot_completed()",
            ),
        )

    def test_offline_manager_install_requires_a_completed_boot(self):
        manager = "crate::kmi_modules::on_boot_completed()"
        # post-fs-data must never install the offline manager.
        self.assertNotIn(manager, self.boot)
        self.assert_order(
            self.boot_completed,
            (
                "crate::boot_txn::commit_boot_success()",
                'run_stage("boot-completed", ScriptWait::NoWait)',
                manager,
            ),
        )


if __name__ == "__main__":
    unittest.main()
