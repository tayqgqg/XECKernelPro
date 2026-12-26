#!/usr/bin/env python3
"""Host guard for CI coverage (audit M-8).

The release branch must be covered by the Rust/shell static checks, and the
host-kernel-tests workflow must run the TEE/keybox/UAPI/workflow/secret guards
instead of only the original four steps. Pure YAML parsing, no network.
"""
from __future__ import annotations

import pathlib
import unittest

import yaml

ROOT = pathlib.Path(__file__).resolve().parents[1]
WORKFLOWS = ROOT / ".github/workflows"
BRANCH = "codex/next-31455"


def load(name: str) -> dict:
    doc = yaml.safe_load((WORKFLOWS / name).read_text(encoding="utf-8"))
    assert isinstance(doc, dict), name
    # YAML 1.1 parses bare `on:` as the boolean True.
    return doc


def on_block(doc: dict) -> dict:
    block = doc.get("on", doc.get(True))
    assert isinstance(block, dict), "trigger block must be a mapping"
    return block


def branches(trigger: dict) -> list[str]:
    value = trigger.get("branches") or []
    return value if isinstance(value, list) else [value]


class WorkflowCoverageTests(unittest.TestCase):
    def test_release_branch_runs_clippy_rustfmt_shellcheck(self):
        for name in ("clippy.yml", "rustfmt.yml", "shellcheck.yml"):
            with self.subTest(workflow=name):
                block = on_block(load(name))
                self.assertIn(BRANCH, branches(block["push"]))
                self.assertIn(BRANCH, branches(block["pull_request"]))

    def test_clippy_still_has_workflow_dispatch(self):
        block = on_block(load("clippy.yml"))
        self.assertIn("workflow_dispatch", block)

    def test_host_kernel_tests_runs_extended_guards(self):
        text = (WORKFLOWS / "host-kernel-tests.yml").read_text(encoding="utf-8")
        for script in (
            "scripts/test_tee_reliability.py",
            "scripts/test_startup_perf.py",
            "scripts/test_privilege_ui_removed.py",
            "scripts/check_keybox_freshness.py",
            "scripts/check_server_secrets.py",
            "scripts/check_uapi_mirror.py",
            "scripts/check_workflows.py",
            "scripts/check_network_security.py",
            "scripts/test_kernel_regressions.py",
            "tests/kernel/check_kernel_sources.py",
            "userspace/ksud/tests",
        ):
            with self.subTest(script=script):
                self.assertIn(script, text)
        # Every step must be a valid `run` or `uses` (check_workflows also enforces this).
        doc = load("host-kernel-tests.yml")
        for job in doc["jobs"].values():
            for step in job["steps"]:
                self.assertTrue("run" in step or "uses" in step, step)

    def test_host_kernel_tests_triggers_on_push_and_pr(self):
        block = on_block(load("host-kernel-tests.yml"))
        self.assertIn("push", block)
        self.assertIn("pull_request", block)


if __name__ == "__main__":
    unittest.main(verbosity=2)
