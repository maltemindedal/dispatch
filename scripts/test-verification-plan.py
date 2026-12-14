"""Exercise the advisory command against disposable Git repositories."""

import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().with_name("verification-plan.py")
CORE = "dispatch-core/src/main/java/Job.java"
DB = "dispatch-postgres/src/main/resources/db/jobs-schema.sql"
API = "dispatch-api/src/test/java/JobApiTest.java"


class PlanTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        self.git("init", "-q")
        self.write(".gitignore", "build/\n")
        self.write(CORE)
        self.write(DB)
        self.commit()
        self.git("branch", "base")

    def git(self, *args):
        subprocess.run(["git", "-c", "core.hooksPath=/dev/null", "-c", "user.name=Test",
                        "-c", "user.email=test@example.org", *args], cwd=self.root, env=self.env, check=True)

    def commit(self):
        self.git("add", ".")
        self.git("commit", "-qm", "Fixture", "--no-gpg-sign")

    def write(self, name, text="original"):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)

    def plan(self, base="base", success=True):
        result = subprocess.run([sys.executable, "-I", SCRIPT, base], cwd=self.root,
                                env=self.env, capture_output=True, text=True)
        if success:
            self.assertEqual(result.returncode, 0, result.stderr)
        else:
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(result.stdout, "")
        return result.stdout

    def test_clean_and_bad_bases(self):
        self.write("build/output")
        self.assertIn("No changes found", self.plan())
        for base in ("missing", "--help", "HEAD:foo", ""):
            with self.subTest(base=base):
                self.plan(base, success=False)

    def test_ambiguous_base_requires_full_ref_even_if_warnings_are_off(self):
        self.git("update-ref", "refs/remotes/origin/main", "HEAD")
        self.write(API)
        self.commit()
        self.git("update-ref", "refs/tags/origin/main", "HEAD")
        self.git("config", "core.warnAmbiguousRefs", "false")
        self.plan("origin/main", success=False)
        self.assertIn(API, self.plan("refs/remotes/origin/main"))

    def test_branch_index_worktree_and_untracked_are_independent(self):
        self.write(CORE, "branch")
        self.commit()
        self.write(CORE)
        self.write(DB, "staged")
        self.git("add", DB)
        self.write(DB)
        self.write("docs/reference/configuration.md")
        self.write("docs/line\nbreak.md")
        self.write(API)
        index = self.root / ".git/index"
        before = index.read_bytes()
        result = self.plan()
        self.assertEqual(index.read_bytes(), before)
        for path in (CORE, DB, API, "docs/line\nbreak.md"):
            self.assertIn(ascii(path), result)
        self.assertIn("ConfigurationDocTableTest' --rerun-tasks", result)
        self.assertIn("./gradlew :dispatch-core:test :dispatch-postgres:test :dispatch-api:test", result)

    def test_upstream_only_changes_do_not_widen_a_branch_plan(self):
        self.git("checkout", "-qb", "topic")
        self.write(API)
        self.commit()
        self.git("checkout", "-q", "base")
        self.write("settings.gradle.kts")
        self.commit()
        self.git("checkout", "-q", "topic")
        result = self.plan()
        self.assertNotIn("settings.gradle.kts", result)
        self.assertIn("./gradlew :dispatch-api:test :dispatch-lint:checkRepo", result)

    def test_unstaged_paths_do_not_run_a_clean_filter(self):
        self.git("config", "filter.probe.clean", "touch ran && cat")
        self.write(".gitattributes", "*.java filter=probe\n")
        self.write(CORE, "modified")
        self.assertIn(CORE, self.plan())
        self.assertFalse((self.root / "ran").exists())

    def test_move_and_unstaged_deletion(self):
        (self.root / API).parent.mkdir(parents=True)
        self.git("mv", CORE, API)
        (self.root / DB).unlink()
        result = self.plan()
        for path in (CORE, API, DB):
            self.assertIn(path, result)
        self.assertIn("engine, JDBC and REST", result)

    def test_shared_contract_and_jdbc_consumers(self):
        self.write("dispatch-core/src/testFixtures/java/JobStoreContract.java")
        self.assertIn("./gradlew :dispatch-core:test :dispatch-postgres:test :dispatch-lint:checkRepo",
                      self.plan())
        self.commit()
        self.write(DB, "new schema")
        self.assertIn("./gradlew :dispatch-postgres:test :dispatch-api:test :dispatch-lint:checkRepo",
                      self.plan("HEAD"))

    def test_shared_or_unknown_inputs_widen_without_running_commands(self):
        self.write("gradlew", "#!/bin/sh\ntouch ran\n")
        (self.root / "gradlew").chmod(0o755)
        self.commit()
        for path in ("dispatch-lint/src/main/java/Rule.java", "build.gradle.kts",
                     "dispatch-api/src/main/resources/application.yml", "unmapped"):
            with self.subTest(path=path):
                self.write(path)
                self.assertIn("\n./gradlew build\n", self.plan("HEAD"))
                (self.root / path).unlink()
        self.write(".github/workflows/ci.yml")
        self.assertIn("vendor.github-workflows", self.plan("HEAD"))
        self.assertFalse((self.root / "ran").exists())

    def scripts(self):
        self.write("scripts/verification-plan.py")
        self.write("scripts/test-verification-plan.py")
        self.write("scripts/with-postgres.sh")
        self.write("scripts/test-postgres-cancel.sh")
        self.write("scripts/test-postgres-logs.sh")

    def test_removed_tests_require_review_and_keep_surviving_checks(self):
        self.scripts()
        self.commit()
        (self.root / "scripts/test-verification-plan.py").unlink()
        (self.root / "scripts/test-postgres-cancel.sh").unlink()
        result = self.plan("HEAD")
        self.assertIn("check replacement manually", result)
        self.assertIn("./gradlew build", result.splitlines())
        self.assertIn("./scripts/test-postgres-logs.sh", result.splitlines())
        self.assertNotIn("./scripts/test-postgres-cancel.sh", result.splitlines())
        self.assertNotIn("python3 -I scripts/test-verification-plan.py", result.splitlines())

    def test_non_gradle_checks_survive_a_full_build(self):
        self.scripts()
        self.write("docker-compose.yml")
        result = self.plan()
        for command in ("python3 -I scripts/test-verification-plan.py", "./gradlew build",
                        "./scripts/test-postgres-cancel.sh", "./scripts/test-postgres-logs.sh"):
            self.assertIn(command, result.splitlines())


if __name__ == "__main__":
    unittest.main(verbosity=2)
