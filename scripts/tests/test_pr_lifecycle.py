"""Runs the real 'Ensure PR closes the referenced issue' step script with a fake gh CLI (#418)."""
import os
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/project-pr-lifecycle.yml"
STEP = "- name: Ensure PR closes the referenced issue"


def step_script():
    lines = WORKFLOW.read_text(encoding="utf-8").splitlines()
    start = next(i for i, line in enumerate(lines) if line.strip() == STEP)
    run = next(i for i in range(start, len(lines)) if lines[i].strip() == "run: |")
    indent = len(lines[run + 1]) - len(lines[run + 1].lstrip())
    body = []
    for line in lines[run + 1:]:
        if line.strip() and len(line) - len(line.lstrip()) < indent:
            break
        body.append(line[indent:])
    return "\n".join(body) + "\n"


FAKE_GH = """#!/usr/bin/env bash
set -euo pipefail
case "$1 $2" in
  "pr view")
    if [[ "$*" == *".title"* ]]; then printf '%s' "$FAKE_TITLE"; else printf '%s' "$FAKE_BODY"; fi ;;
  "issue view") exit 0 ;;
  "pr edit")
    shift 2; while [[ $# -gt 0 ]]; do if [[ "$1" == "--body" ]]; then printf '%s' "$2" > "$EDITED"; fi; shift; done ;;
esac
"""


class EnsureClosingKeywordTest(unittest.TestCase):
    def run_step(self, title, body, issue="413"):
        with tempfile.TemporaryDirectory() as tmp:
            gh = Path(tmp) / "gh"
            gh.write_text(FAKE_GH, encoding="utf-8")
            gh.chmod(gh.stat().st_mode | stat.S_IEXEC)
            edited = Path(tmp) / "edited"
            env = dict(os.environ, PATH=f"{tmp}:{os.environ['PATH']}", FAKE_TITLE=title, FAKE_BODY=body,
                       EDITED=str(edited), ISSUE=issue, PR="1", REPO="owner/repo", GH_TOKEN="unused")
            result = subprocess.run(["bash", "-c", step_script()], env=env, capture_output=True, text=True,
                                    check=True)
            return (edited.read_text(encoding="utf-8") if edited.exists() else None), result.stdout

    def test_appends_when_no_reference(self):
        edited, _ = self.run_step("Add a slice", "Body text.")
        self.assertEqual(edited, "Body text.\n\nCloses #413")

    def test_existing_closing_keyword_is_kept(self):
        edited, out = self.run_step("Add a slice", "Fixes #413")
        self.assertIsNone(edited)
        self.assertIn("already references", out)

    def test_explicit_non_closing_reference_opts_out(self):
        for body in ("Refs #413", "Body\n\nRef #413, #370", "Part of #413.", "relates to #413", "(refs #413)"):
            with self.subTest(body=body):
                edited, out = self.run_step("Slice", body)
                self.assertIsNone(edited)
                self.assertIn("without closing it", out)
        edited, _ = self.run_step("Slice (Refs #413)", "No reference here.")
        self.assertIsNone(edited)

    def test_other_issue_or_longer_number_does_not_opt_out(self):
        for body in ("Refs #4130", "Refs #41", "Refs #370", "prefers #413", "xrefs #413"):
            with self.subTest(body=body):
                edited, _ = self.run_step("Slice", body)
                self.assertEqual(edited, body + "\n\nCloses #413")


if __name__ == "__main__":
    unittest.main()
