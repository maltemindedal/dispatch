"""Print suggested checks from the repository root. Only run Git."""

import os
import subprocess
import sys


def git(*args, resolve=False):
    result = subprocess.run(
        ["git", "--no-optional-locks", "-c", "core.fsmonitor=false", *args],
        env=dict(os.environ, GIT_NO_LAZY_FETCH="1"), stdout=subprocess.PIPE,
        stderr=subprocess.PIPE if resolve else None)
    if result.stderr:
        sys.stderr.buffer.write(result.stderr)
        sys.exit("Supply a full, unambiguous base ref such as refs/remotes/origin/main.")
    result.check_returncode()
    return result.stdout


def changed(base):
    if git("rev-parse", "--show-prefix").strip():
        sys.exit("Run from the repository root.")
    # Git can resolve an ambiguous name to a tag and still exit successfully.
    tip = git("-c", "core.warnAmbiguousRefs=true", "rev-parse", "--verify",
              "--end-of-options", base + "^{commit}", resolve=True).strip()
    head = git("rev-parse", "--verify", "HEAD").strip()
    bases = git("merge-base", "--all", tip, head).splitlines()
    if len(bases) != 1:
        sys.exit("Need a unique merge base. Check history and run the full build.")

    # Keep both ends of moves and changes that cancel out across layers.
    diff = ("diff", "--name-only", "-z", "--no-renames", "--no-ext-diff",
            "--no-textconv", "--ignore-submodules=none")
    # Even --name-only can run a clean filter selected by a new .gitattributes.
    # Override drivers for this invocation only. A raw difference can widen the plan.
    options = []
    for key in git("config", "--name-only", "--list", "-z").split(b"\0"):
        if key.startswith(b"filter.") and key.endswith((b".clean", b".process", b".required")):
            options.extend(["-c", key + (b"=false" if key.endswith(b".required") else b"=")])

    paths = set()
    for listing in (git(*diff, bases[0], head, "--"), git(*diff, "--cached", head, "--"),
                    git(*options, *diff, "--"), git("ls-files", "-z", "--others", "--exclude-standard")):
        paths.update(os.fsdecode(path) for path in listing.split(b"\0") if path)
    print(f"Advisory only. No checks ran. Merge base {bases[0].decode()}, HEAD {head.decode()}")
    return paths


CORE = ":dispatch-core:test"
DB = ":dispatch-postgres:test"
API = ":dispatch-api:test"
LINT = ":dispatch-lint:test"
REPO = ":dispatch-lint:checkRepo"
PLANNER = ("scripts/verification-plan.py", "scripts/test-verification-plan.py")
SCRATCH = ("./scripts/test-postgres-cancel.sh", "./scripts/test-postgres-logs.sh")


def checks(path):
    if path in PLANNER:
        if not all(map(os.path.isfile, PLANNER)):
            return "planner or test removed, check replacement manually", ("build",)
        return "planner and Git fixtures", ("python3 -I " + PLANNER[1],)
    if (path in ("scripts/with-postgres.sh", "docker-compose.yml", "compose.scratch.yml")
            or "./" + path in SCRATCH):
        available = tuple(cmd for cmd in SCRATCH if os.path.isfile(cmd))
        if not os.path.isfile("scripts/with-postgres.sh"):
            return "scratch PostgreSQL helper removed, check replacement manually", ("build",)
        if available != SCRATCH:
            return "scratch test removed, check replacement manually", (*available, "build")
        if path.endswith(".yml"):
            return "check PostgreSQL image in Compose and both test modules", (DB, API, *SCRATCH, "build")
        return "scratch PostgreSQL startup, diagnostics and teardown", SCRATCH
    if path == "docs/architecture/job-lifecycle.md":
        return "lifecycle diagram and schema states", (CORE, DB)
    if path == "docs/reference/api.md":
        return "compare REST bytes with the reference by hand", (API,)
    if path == "docs/reference/configuration.md":
        return "configuration table is outside Gradle test inputs", (
            "./gradlew :dispatch-api:test --tests '*ConfigurationDocTableTest' --rerun-tasks",)
    if (path.startswith("docs/") and path.endswith(".md")) or path in ("README.md", "CONTRIBUTING.md"):
        return "repo text rules, check examples by hand", (REPO,)
    if path in (".github/dependabot.yml", ".github/workflows/ci.yml"):
        if not os.path.isfile(path):
            return "shared configuration removed, check its replacement", ("build",)
        schema = "dependabot" if path.endswith("dependabot.yml") else "github-workflows"
        return "shared configuration, validate surviving file", (
            "build", f"uvx check-jsonschema --builtin-schema vendor.{schema} {path}")
    if path.startswith("dispatch-core/src/main/java/") and path.endswith(".java"):
        return "engine, JDBC and REST consumers", (CORE, DB, API)
    if path.startswith("dispatch-core/src/testFixtures/java/") and path.endswith(".java"):
        return "shared fixtures for memory, H2 and PostgreSQL", (CORE, DB)
    if path.startswith("dispatch-postgres/src/main/") and path.endswith((".java", "/jobs-schema.sql")):
        return "JDBC, schema and REST consumer", (DB, API)
    if path.startswith("dispatch-api/src/main/java/") and path.endswith(".java"):
        return "HTTP, wiring and PostgreSQL end to end", (API,)
    if path.startswith("dispatch-lint/src/main/"):
        return "lint plugin runs across modules", ("build",)
    if path.startswith("dispatch-api/src/main/resources/application") and path.endswith(".yml"):
        return "check engine defaults, configuration table and database profiles", ("build",)
    for task in (CORE, DB, API, LINT):
        module = task.split(":")[1]
        if path.startswith(f"{module}/src/test/java/") and path.endswith(".java"):
            return "module tests", (task,)
    return "shared build, lint, configuration or unknown input", ("build",)


def plan(paths):
    if not paths:
        print("No changes found.")
    commands = set()
    for path in sorted(paths):
        reason, selected = checks(path)
        commands.update(selected)
        print(f"  {ascii(path)} -> {reason} ({', '.join(selected)})")
    if paths:
        print("Suggested checks from the root (JDBC and API suites need Docker)")
        tasks = (CORE, DB, API, LINT, REPO)
        for command in sorted(commands.difference(tasks, {"build"})):
            print(command)
        commands.add(REPO)
        selected = [task for task in tasks if task in commands]
        if "build" in commands:
            selected = ["build"]
        print("./gradlew", *selected)
    print("Inspect callers and non-Gradle checks. Before PR, keep ./gradlew build with Docker")
    print("and the H2 REST exercise via .agents/skills/verify-dispatch/scripts/verify.sh all")


if __name__ == "__main__":
    if len(sys.argv) != 2 or not sys.argv[1] or sys.argv[1].startswith("-"):
        sys.exit("Usage: python3 -I scripts/verification-plan.py <base-ref>")
    try:
        plan(changed(sys.argv[1]))
    except subprocess.CalledProcessError:
        sys.exit("Git could not determine the changes. Check the base and history before planning.")
