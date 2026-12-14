# Verify a change

From the repository root, run this before editing and again after each change.
Use the actual integration ref and check that its history is current.

```sh
python3 -I scripts/verification-plan.py origin/main
```

The planner only asks Git for paths. It combines changes since the merge base with
staged, unstaged and non-ignored untracked files. Moves count on both sides.
Missing or unrelated history stops planning. If a tag shadows the branch,
pass the full ref, for example `refs/remotes/origin/main`.
Review the commands before running them. The suggestions cannot see runtime callers,
ignored settings or changes in external services. Widen coverage when unsure.

## Prepare a trusted checkout

Check `git status`, `git diff --cached` and `git worktree list`. Give concurrent work
separate worktrees with access to Git metadata. Check hooks and environment overrides.
Use JDK 21, Git, Python 3 and curl. In a trusted checkout, the first Gradle command
downloads the pinned distribution and resolves dependencies on demand.
Share the host Gradle user home. Keep build directories, ports, data and evidence
private to each run. Give concurrent Gradle containers separate volumes.

## Iterate and prove the change

Start with the failing case on the clean base. Repeat the same command or request
on the change with the same fixtures, clock and configuration. Keep both exit codes,
output streams and test reports. Confirm the failure was the symptom. For HTTP,
save the status, body and follow-up GET. Check the manual retry response for
`PENDING` since a later read may already show `DEAD`.

- For ordering, try `./gradlew :dispatch-core:test --tests '*PriorityOrderingTest'`.
  Trace `JobStore` and `JobSelection` through both adapters and the REST edge.
  Shared store behaviour belongs in `JobStoreContract`.
- For contention, run `./gradlew :dispatch-postgres:test --tests '*ConcurrentInstancesIntegrationTest'`.
  H2 cannot prove PostgreSQL claim or transaction behaviour. Check lease fencing,
  the claim index, schema bootstrap and lifecycle states together.
- Compare API defaults with the engine and configuration table. Check REST bytes
  against the [API reference](../reference/api.md). See the [paired changes](../../AGENTS.md#gotchas).
- Exercise this planner with `python3 -I scripts/test-verification-plan.py`.
  It uses temporary repositories. Gradle does not run these tests.

`UP-TO-DATE` means Gradle reused local outputs. `FROM-CACHE` means it restored
outputs, which can include test results. Use `--info` to investigate inputs,
toolchains and flags. Repeat decisive tests with `--rerun-tasks` for fresh proof.
Keep the caches and normal worker settings.

For performance changes, alternate warmed base and candidate runs with identical
fixtures, JDK, database and concurrency. For example, time repeated `GET /stats`
on the same retained job count and verify `totalJobs`. Keep samples, median, p95,
errors and noise. Use [isolated PostgreSQL](../../CONTRIBUTING.md#isolated-postgresql-runs)
for database measurements. Report what the workload misses.

## Before a PR

Keep hooks and the full `./gradlew build` gate with Docker. The existing
[verifier](../../.agents/skills/verify-dispatch/SKILL.md) runs that gate and
drives its own loopback H2 app through submission, refusal, retry and cancellation.

```sh
DISPATCH_VERIFY_ARTIFACTS="$(mktemp -d)" && export DISPATCH_VERIFY_ARTIFACTS &&
  .agents/skills/verify-dispatch/scripts/verify.sh all
```

Check the exit status and every skip. Without Docker the build can skip with
exit zero. Confirm `checkRepo` and the PostgreSQL tests ran. Keep the evidence
directory and Gradle test XML private. Give a fresh independent reviewer the issue,
base and head revisions, full diff and secret-free raw evidence. Ask them to
repeat the decisive check, inspect reuse and skips and probe failure paths.
Investigate findings and repeat review after substantial fixes. Report real
results, review coverage and remaining gaps in the PR.
