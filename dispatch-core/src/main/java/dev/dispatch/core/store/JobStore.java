package dev.dispatch.core.store;

import dev.dispatch.core.internal.ClaimRules;
import dev.dispatch.core.job.Job;
import dev.dispatch.core.job.JobActionResult;
import dev.dispatch.core.job.JobState;
import dev.dispatch.core.job.JobSubmission;
import dev.dispatch.core.job.Lease;
import dev.dispatch.core.retry.RetryPolicy;
import dev.dispatch.core.store.memory.InMemoryJobRows;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Where jobs live, and the only place claiming happens.
 *
 * <p>Every rule about jobs in storage lives here, once: which rows are claimable and in what order
 * ({@link JobSelection}), when a cancel or a manual retry is refused, and the check that a worker
 * still holds its lease before its result is recorded. {@link JobRows} provides ordinary reads
 * and exclusive access for updates. The map uses a single lock. JDBC takes row locks with
 * {@code FOR UPDATE} when a decision depends on the state of a row.
 *
 * <p>That split is the point. These rules used to be written once per adapter, and two of them had
 * quietly come apart: the in-memory claim order carried an id tiebreak the SQL did not, and the
 * in-memory expired-lease sweep applied its batch cap with no ordering at all. Both adapters passed
 * the contract suite, because the suite happened not to cover either case. A rule with one home
 * cannot drift.
 *
 * <h2>What callers can rely on</h2>
 * <ol>
 *   <li><b>Exclusive claims.</b> A given job is handed to at most one caller of {@link #claim} at a
 *       time, across every thread <em>and every process</em> sharing the storage.</li>
 *   <li><b>Claim ordering.</b> Highest {@code priority} first, then earliest {@code scheduledAt},
 *       then earliest {@code createdAt}, then id. One {@link JobSelection} every adapter renders,
 *       so a test written against one holds for the other. The id tiebreak makes the order total
 *       rather than universal; see {@link JobSelection} for what that does and does not buy.</li>
 *   <li><b>Lease ownership.</b> {@link #complete}, {@link #fail} and {@link #deadLetter} take the
 *       {@link Lease} the claim handed out, apply only while the job is still held under it, and
 *       return {@link Optional#empty()} otherwise. That is what stops a worker that stalled past
 *       its visibility timeout from stomping on whoever legitimately took the job over, including
 *       that same worker's own later attempt. Every lease gets a new id, so this holds even
 *       when a manual retry makes the later claim attempt 1 again. There is no way to record an
 *       outcome without a lease, so there is no way to skip the check.</li>
 *   <li><b>Atomic transitions.</b> Checking a row and changing it happen in the same
 *       exclusive scope. Ordinary queries give no guarantee about later writes.</li>
 *   <li><b>One failure vocabulary.</b> Storage failures become {@link JobStoreException} values,
 *       whatever the underlying technology. "No such job" and "wrong state" are answers, not
 *       failures, and arrive as return values.</li>
 * </ol>
 *
 * <p>All methods take {@code now} explicitly rather than reading the clock, so tests can drive time
 * forward without sleeping.
 */
public final class JobStore implements AutoCloseable {

    private final JobRows rows;
    private final Supplier<UUID> idGenerator;

    private JobStore(JobRows rows, Supplier<UUID> idGenerator) {
        this.rows = Objects.requireNonNull(rows, "rows");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator");
    }

    /** A store over any adapter. */
    public static JobStore over(JobRows rows) {
        return new JobStore(rows, UUID::randomUUID);
    }

    /** Overload taking the id source, so tests can make ids predictable. */
    public static JobStore over(JobRows rows, Supplier<UUID> idGenerator) {
        return new JobStore(rows, idGenerator);
    }

    /** A store over a map, for tests and single-process use. */
    public static JobStore inMemory() {
        return over(new InMemoryJobRows());
    }

    /** Overload taking the id source, so tests can make ids predictable. */
    public static JobStore inMemory(Supplier<UUID> idGenerator) {
        return over(new InMemoryJobRows(), idGenerator);
    }

    // ---------------------------------------------------------------- producing

    /** Persists a new job, PENDING if due now or SCHEDULED if {@code scheduledAt} is in the future. */
    public Job insert(JobSubmission submission, Instant now) {
        Job job = Job.newJob(idGenerator.get(), submission, now);
        return rows.inExclusiveScope(scope -> {
            scope.insert(job);
            return job;
        });
    }

    // ---------------------------------------------------------------- querying

    public Optional<Job> find(UUID id) {
        return rows.inExclusiveScope(scope -> scope.read(id));
    }

    /**
     * @throws IllegalArgumentException if the page exceeds 8,388,608 UTF-16 code units of
     *         payload and error text combined
     */
    public List<Job> list(JobFilter filter) {
        return rows.inExclusiveScope(scope -> {
            Page page = new Page();
            scope.list(filter, page::add);
            return List.copyOf(page.jobs);
        });
    }

    /** Check the budget while reading, before the next row or any JSON trees are collected. */
    private static final class Page {
        private static final int MAX_TEXT_UNITS = 8 * 1024 * 1024;
        private final List<Job> jobs = new ArrayList<>();
        private long units;

        private void add(Job job) {
            if (job.payload() != null) {
                units += job.payload().length();
            }
            if (job.lastError() != null) {
                units += job.lastError().length();
            }
            if (units > MAX_TEXT_UNITS) {
                throw new IllegalArgumentException(
                        "Page exceeds the payload and error text budget. Request a smaller limit.");
            }
            jobs.add(job);
        }
    }

    /** Current queue depth per state. Every state is present; states with no rows map to zero. */
    public Map<JobState, Long> countsByState() {
        return rows.inExclusiveScope(JobRows.Scope::countsByState);
    }

    // ---------------------------------------------------------------- claiming

    /**
     * Atomically takes up to {@code limit} claimable jobs that match
     * {@link JobSelection#CLAIMABLE},
     * moving each to RUNNING with a lease held by {@code workerId} until
     * {@code now + visibilityTimeout}. Each job gets a lease with a new id, so no two leases share one.
     *
     * @param visibilityTimeout how long the lease lasts, strictly positive
     * @return the claimed jobs in execution order, possibly empty, never null
     */
    public List<Job> claim(String workerId, int limit, Duration visibilityTimeout, Instant now) {
        ClaimRules.validate(workerId, visibilityTimeout);
        if (limit <= 0) {
            return List.of();
        }
        return rows.inExclusiveScope(scope -> {
            // Lease ids come from UUID.randomUUID, not from idGenerator. That source names jobs,
            // and tests feed it fixed or finite sequences that a claim must not use up.
            List<Job> claimed = scope.matching(JobSelection.CLAIMABLE,
                            now.truncatedTo(ChronoUnit.MICROS), limit).stream()
                    .map(job -> job.claimedBy(workerId, UUID.randomUUID(), now, visibilityTimeout))
                    .toList();
            scope.write(claimed);
            return claimed;
        });
    }

    // ---------------------------------------------------------------- outcomes

    /**
     * RUNNING -> COMPLETED. Empty if the job is no longer held under {@code lease}: it was
     * reclaimed, or superseded by a later attempt.
     *
     * @param lease the lease of the snapshot {@link #claim} returned ({@link Job#lease()})
     */
    public Optional<Job> complete(Lease lease, Instant now) {
        return transitionLeased(lease, job -> job.completed(now));
    }

    /**
     * RUNNING -> FAILED, parked until the backoff {@code retryPolicy} gives has passed, or DEAD if
     * this was the last permitted attempt ({@link Job#attemptFailed}). The budget is checked on the
     * row held under the lease, in the same step as the write, and the policy is asked only when a
     * retry is left. Empty if the lease was lost, as for {@link #complete}.
     *
     * @return the job as written, so the caller can tell a scheduled retry from a dead letter
     */
    public Optional<Job> fail(Lease lease, String error, RetryPolicy retryPolicy, Instant now) {
        return transitionLeased(lease, job -> job.attemptFailed(error, retryPolicy, now));
    }

    /** RUNNING -> DEAD. Empty if the lease was lost, as for {@link #complete}. */
    public Optional<Job> deadLetter(Lease lease, String error, Instant now) {
        return transitionLeased(lease, job -> job.deadLettered(error, now));
    }

    // ---------------------------------------------------------------- sweeping

    /**
     * Promotes {@link JobSelection#DUE} jobs to PENDING. This is what actually makes delayed jobs
     * and retry backoff take effect.
     *
     * @return how many jobs were promoted
     */
    public int promoteDueJobs(Instant now, int limit) {
        return sweep(JobSelection.DUE, now, limit, job -> job.promotedToPending(now)).size();
    }

    /**
     * Returns {@link JobSelection#EXPIRED_LEASE} jobs to PENDING, which is the crash-recovery path. A worker
     * that died mid-job leaves its row RUNNING forever otherwise. A job whose expired attempt was
     * its last permitted one goes to DEAD instead (see {@link Job#reclaimed}), so a job that keeps
     * killing its workers cannot be retried without end.
     *
     * @return the number reclaimed and how many of those became dead letters
     */
    public ReclaimResult reclaimExpiredLeases(Instant now, int limit) {
        List<Job> changed = sweep(JobSelection.EXPIRED_LEASE, now, limit, job -> job.reclaimed(now));
        long dead = changed.stream().filter(job -> job.state() == JobState.DEAD).count();
        return new ReclaimResult(changed.size(), Math.toIntExact(dead));
    }

    /** Counts from one committed batch. The reclaimed total includes the dead letters. */
    public record ReclaimResult(int reclaimed, int deadLettered) {}

    // ---------------------------------------------------------------- operator actions

    /**
     * Cancels a job that has not started. {@link JobState#isCancellable()} defines the rule. The
     * method removes the row (the lifecycle deliberately has no CANCELLED state). The decision and the
     * removal happen in one atomic step, so a refusal carries the state that was actually observed.
     *
     * @return {@link JobActionResult.Done} with the removed snapshot, or why not
     */
    public JobActionResult cancel(UUID id) {
        return decide(id, JobState.cancellableStates(), (scope, job) -> {
            scope.delete(id);
            return job;
        });
    }

    /**
     * DEAD -> PENDING with a fresh retry budget. The decision and the transition happen in one
     * atomic step.
     *
     * @return {@link JobActionResult.Done} with the retried snapshot, or why not
     */
    public JobActionResult retryDeadJob(UUID id, Instant now) {
        return decide(id, JobState.manuallyRetryableStates(), (scope, job) -> {
            Job retried = job.manuallyRetried(now);
            scope.write(List.of(retried));
            return retried;
        });
    }

    // ---------------------------------------------------------------- lifecycle

    /**
     * Removes every job, regardless of state. For test harnesses and operator resets that own the
     * store outright; production code has no business calling it.
     */
    public void deleteAll() {
        rows.inExclusiveScope(scope -> {
            scope.deleteAll();
            return null;
        });
    }

    @Override
    public void close() {
        rows.close();
    }

    // ---------------------------------------------------------------- internals

    /**
     * Loads a job exclusively, refuses unless it is still held under {@code lease}, applies the
     * transition and writes it back. This is the one place that rule is applied.
     */
    private Optional<Job> transitionLeased(Lease lease, UnaryOperator<Job> transition) {
        return rows.inExclusiveScope(scope -> {
            Optional<Job> existing = scope.byId(lease.jobId());
            // Refuse writes from a worker (or an earlier claim) whose lease was reclaimed while it
            // was still running.
            if (existing.isEmpty() || !existing.get().heldUnder(lease)) {
                return Optional.<Job>empty();
            }
            Job updated = transition.apply(existing.get());
            scope.write(List.of(updated));
            return Optional.of(updated);
        });
    }

    /** The shared shape of the two maintenance sweeps. */
    private List<Job> sweep(JobSelection selection, Instant now, int limit, UnaryOperator<Job> transition) {
        if (limit <= 0) {
            return List.of();
        }
        return rows.inExclusiveScope(scope -> {
            List<Job> changed = scope.matching(selection, now.truncatedTo(ChronoUnit.MICROS), limit)
                    .stream().map(transition).toList();
            scope.write(changed);
            return changed;
        });
    }

    /**
     * The shared shape of the two operator actions: hold the row, check it against the states the
     * action accepts, act. Holding first is what lets a refusal report the state that was really
     * there rather than one read a moment later.
     */
    private JobActionResult decide(UUID id, Set<JobState> allowed, Action action) {
        return rows.inExclusiveScope(scope -> {
            Optional<Job> existing = scope.byId(id);
            if (existing.isEmpty()) {
                return new JobActionResult.NotFound(id);
            }
            Job job = existing.get();
            if (!allowed.contains(job.state())) {
                return new JobActionResult.WrongState(job, allowed);
            }
            return new JobActionResult.Done(action.apply(scope, job));
        });
    }

    @FunctionalInterface
    private interface Action {
        /** @return the snapshot the caller should see: the removed row, or the transitioned one */
        Job apply(JobRows.Scope scope, Job job);
    }
}
