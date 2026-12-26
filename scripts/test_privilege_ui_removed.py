"""Guard: the GhostLock privilege console stays deleted.

The console was a large, confusing screen with device info, CPU pairs, run logs,
manual profile import and bootloader cards. It was removed from the settings page
and from the install page's "privilege update" entry. This test fails if any of
that UI comes back.
"""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / 'manager/app/src/main/java'
RES = ROOT / 'manager/app/src/main/res'
PRIVILEGE_SCREEN = JAVA / 'me/weishu/kernelsu/ui/screen/privilege/PrivilegeScreen.kt'
VALUES = [RES / 'values/strings.xml', RES / 'values-zh-rCN/strings.xml']


def iter_java():
    for path in JAVA.rglob('*.kt'):
        yield path, path.read_text(encoding='utf-8', errors='replace')


class PrivilegeUiRemovedTests(unittest.TestCase):
    def test_privilege_screen_file_is_gone(self):
        self.assertFalse(PRIVILEGE_SCREEN.exists())

    def test_no_privilege_screen_or_route_references(self):
        banned = (
            'PrivilegeScreen',
            'Route.Privilege',
            'onOpenPrivilege',
            'onPrivilegeUpdate',
            'InstallMethod.PrivilegeUpdate',
            'R.string.privilege_',
        )
        hits = []
        for path, text in iter_java():
            for needle in banned:
                if needle in text:
                    hits.append('%s: %s' % (path.relative_to(ROOT).as_posix(), needle))
        self.assertEqual([], hits)

    def test_no_privilege_console_strings(self):
        # HOME_PRIVILEGE is a home-canvas block id kept for the theme editor; it is
        # not the console. Everything else with these prefixes belonged to it.
        prefixes = ('privilege_', 'bl_', 'permanent_')
        hits = []
        for path in VALUES:
            text = path.read_text(encoding='utf-8', errors='replace')
            for name in re.findall(r'<string name="([^"]+)"', text):
                if name.startswith(prefixes):
                    hits.append('%s: %s' % (path.relative_to(ROOT).as_posix(), name))
        self.assertEqual([], hits)

    def test_install_method_has_no_privilege_update(self):
        source = (JAVA / 'me/weishu/kernelsu/ui/screen/install/InstallUtils.kt').read_text(encoding='utf-8')
        self.assertNotIn('PrivilegeUpdate', source)

    def test_settings_actions_do_not_open_privilege(self):
        source = (JAVA / 'me/weishu/kernelsu/ui/screen/settings/SettingsUiState.kt').read_text(encoding='utf-8')
        self.assertNotIn('onOpenPrivilege', source)


if __name__ == '__main__':
    unittest.main(verbosity=2)
