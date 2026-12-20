package dev.dispatch.core.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.dispatch.core.job.Job;
import dev.dispatch.core.job.JobActionResult;
import dev.dispatch.core.job.JobState;
import dev.dispatch.core.job.JobSubmission;
import dev.dispatch.core.job.Lease;
import dev.dispatch.core.retry.RetryPolicy;
import dev.dispatch.core.store.JobFilter;
import dev.dispatch.core.store.JobRows;
import dev.dispatch.core.store.JobStore;
import dev.dispatch.core.store.JobStoreException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The behaviour every {@link JobStore} must exhibit, written once and run against each
 * implementation.
 *
 * <p>Putting persistence behind an interface lets the in-memory store and the PostgreSQL store
 * share one suite. They are not merely swappable in principle. The suite includes the
 * claim-exclusivity test that checks the queue's locking guarantee.
 *
 * <p>Subclasses supply fresh, empty rows from {@link #createRows()}. Each test can exercise
 * the store and the underlying scope against the same rows.
 */
public abstract class JobStoreContract {

    protected static final Duration LEASE = Duration.ofMinutes(5);
    protected static final String WORKER = "worker-a";
    protected static final String OTHER_WORKER = "worker-b";

    protected MutableClock clock;
    protected JobStore store;
    private JobRows rows;

    /** @return an empty adapter for this test */
    protected abstract JobRows createRows();

    /** @return an empty store whose new-job ids come from {@code ids} */
    protected JobStore createStore(Supplier<UUID> ids) {
        return JobStore.over(createRows(), ids);
    }

    @BeforeEach
    void setUpContract() {
        clock = MutableClock.atEpoch();
        rows = createRows();
        store = JobStore.over(rows);
    }

    @AfterEach
    void tearDownContract() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    protected Instant now() {
        return clock.instant();
    }

    protected Job insertDue(String type, int priority) {
        return store.insert(
                new JobSubmission(type, "{\"to\":\"a@b.c\"}", priority, 3, null), now());
    }

    protected Job insertDue() {
        return insertDue("send-email", 0);
    }

    protected Job reload(Job job) {
        return store.find(job.id()).orElseThrow(() -> new AssertionError("job vanished: " + job.id()));
    }

    @Test
    @DisplayName("generated two-attempt histories agree with the lifecycle model after every step")
    void lifecycleHistories() {
        LifecycleModel.check(store);
    }

    @Test
    @DisplayName("a failed scope restores updated and deleted rows and removes new rows")
    void mixedWritesRollBack() {
        Job original = insertDue();
        Job removed = insertDue();
        Job added = Job.newJob(UUID.randomUUID(), JobSubmission.of("other", "{}"), now());
        Job running = original.claimedBy(WORKER, UUID.randomUUID(), now(), LEASE);
        RuntimeException failure = new IllegalStateException("after the last write");

        assertThatThrownBy(() -> rows.inExclusiveScope(scope -> {
            scope.write(List.of(running));
            scope.write(List.of(running.completed(now())));
            scope.delete(removed.id());
            scope.insert(added);
            assertThat(scope.read(added.id())).contains(added);
            assertThat(scope.read(removed.id())).isEmpty();
            throw failure;
        })).isSameAs(failure);

        assertThat(store.list(JobFilter.all())).containsExactlyInAnyOrder(original, removed);
    }

    @Test
    @DisplayName("an error after clearing and reusing ids restores the original rows")
    void clearRollsBackOnError() {
        Job original = insertDue();
        Job untouched = insertDue();
        Job added = Job.newJob(UUID.randomUUID(), JobSubmission.of("other", "{}"), now());
        AssertionError failure = new AssertionError("after clearing the store");

        assertThatThrownBy(() -> rows.inExclusiveScope(scope -> {
            scope.insert(added);
            scope.deleteAll();
            scope.insert(Job.newJob(original.id(), JobSubmission.of("replacement", "{}"), now()));
            throw failure;
        })).isSameAs(failure);

        assertThat(store.list(JobFilter.all())).containsExactlyInAnyOrder(original, untouched);
    }

    @Test
    @DisplayName("a scope update cannot recreate a deleted row")
    void writeOnlyUpdatesExistingRows() {
        Job removed = insertDue();
        Job kept = insertDue();
        Job running = kept.claimedBy(WORKER, UUID.randomUUID(), now(), LEASE);

        rows.inExclusiveScope(scope -> {
            scope.delete(removed.id());
            scope.write(List.of(removed, running));
            return null;
        });

        assertThat(store.find(removed.id())).isEmpty();
        assertThat(reload(kept)).isEqualTo(running);
    }

    @Test
    @DisplayName("a scope update changes lease and state but preserves the submission fields")
    void updatePreservesSubmission() {
        Job original = insertDue();
        Instant later = now().plusSeconds(5);
        UUID leaseId = UUID.randomUUID();
        JobSubmission different = new JobSubmission("other", null, 8, 0, original.scheduledAt());
        Job update = Job.newJob(original.id(), different, later).claimedBy(WORKER, leaseId, later, LEASE);

        rows.inExclusiveScope(scope -> {
            scope.write(List.of(update));
            return null;
        });

        assertThat(reload(original)).isEqualTo(original.claimedBy(WORKER, leaseId, later, LEASE));
    }

    // ------------------------------------------------------------------ insert

    @Nested
    @DisplayName("insert")
    class Insert {

        @Test
        @DisplayName("an id collision cannot replace a running job or invalidate its lease")
        void duplicateIdPreservesRunningJob() {
            UUID id = UUID.randomUUID();
            try (JobStore fixed = createStore(() -> id)) {
                fixed.insert(JobSubmission.of("original", "first"), now());
                Job running = fixed.claim(WORKER, 1, LEASE, now()).getFirst();

                assertThatThrownBy(() -> fixed.insert(JobSubmission.of("other", "second"), now()))
                        .isInstanceOf(JobStoreException.class);

                assertThat(fixed.find(id)).contains(running);
                assertThat(fixed.complete(running.lease(), now())).isPresent();
            }
        }

        @Test
        @DisplayName("a job due now starts PENDING")
        void dueJobStartsPending() {
            Job job = insertDue();

            assertThat(job.state()).isEqualTo(JobState.PENDING);
            assertThat(job.attempt()).isZero();
            assertThat(job.scheduledAt()).isEqualTo(now());
            assertThat(job.lockedBy()).isNull();
            assertThat(job.lockedUntil()).isNull();
            assertThat(reload(job)).isEqualTo(job);
        }

        @Test
        @DisplayName("a job with a future scheduledAt starts SCHEDULED")
        void futureJobStartsScheduled() {
            Instant runAt = now().plus(Duration.ofMinutes(10));
            Job job = store.insert(
                    new JobSubmission("send-email", "{}", 0, 3, runAt), now());

            assertThat(job.state()).isEqualTo(JobState.SCHEDULED);
            assertThat(job.scheduledAt()).isEqualTo(runAt);
            assertThat(reload(job).state()).isEqualTo(JobState.SCHEDULED);
        }

        @Test
        @DisplayName("a schedule already due within this microsecond needs no sweep")
        void dueWithinCurrentMicrosecond() {
            Instant start = now().plusNanos(800);
            Job zero = store.insert(JobSubmission.delayed("test", "{}", Duration.ZERO, start), start);
            Job past = store.insert(new JobSubmission("test", "{}", 0, 3, start.minusNanos(1)), start);
            Job future = store.insert(JobSubmission.delayed("test", "{}", Duration.ofNanos(1), start), start);

            for (Job due : List.of(zero, past)) {
                assertThat(due.state()).isEqualTo(JobState.PENDING);
                assertThat(due.scheduledAt()).isEqualTo(now());
                assertThat(reload(due)).isEqualTo(due);
            }
            assertThat(future.state()).isEqualTo(JobState.SCHEDULED);
            assertThat(future.scheduledAt()).isEqualTo(now().plusNanos(1000));
            assertThat(store.claim(WORKER, 3, LEASE, start)).extracting(Job::id)
                    .containsExactlyInAnyOrder(zero.id(), past.id());
            assertThat(store.promoteDueJobs(start, 1)).isZero();
            assertThat(store.promoteDueJobs(future.scheduledAt(), 1)).isOne();
        }

        @Test
        @DisplayName("a fractional microsecond schedule waits for the next whole microsecond")
        void scheduleNeverRoundsEarly() {
            Instant due = now().plusNanos(1000);
            Job job = store.insert(new JobSubmission("send-email", "{}", 0, 3, now().plusNanos(400)), now());
            assertThat(job.scheduledAt()).isEqualTo(due);
            assertThat(reload(job)).isEqualTo(job);
            assertThat(store.promoteDueJobs(due.minusNanos(1), 1)).isZero();
            assertThat(store.promoteDueJobs(due, 1)).isOne();
            assertThat(store.claim(WORKER, 1, LEASE, due.minusNanos(1))).isEmpty();
            assertThat(store.claim(WORKER, 1, LEASE, due)).hasSize(1);
        }

        @Test
        @DisplayName("immediate jobs stay due and a lease lasts at least its full duration")
        void fractionalLease() {
            Instant start = now().plusNanos(800);
            Job job = store.insert(JobSubmission.of("send-email", "{}"), start);
            assertThat(job.createdAt()).isEqualTo(now());
            assertThat(reload(job)).isEqualTo(job);
            Job running = store.claim(WORKER, 1, Duration.ofNanos(400), start).getFirst();
            Instant expiry = now().plusNanos(2000);
            assertThat(running.lockedUntil()).isEqualTo(expiry);
            assertThat(reload(job)).isEqualTo(running);
            assertThat(store.reclaimExpiredLeases(expiry.minusNanos(1), 1).reclaimed()).isZero();
            assertThat(store.reclaimExpiredLeases(expiry, 1).reclaimed()).isOne();
        }

        @Test
        @DisplayName("retry deadlines round up after adding the backoff to the full clock reading")
        void fractionalBackoff() {
            Job job = insertDue();
            Lease lease = store.claim(WORKER, 1, LEASE, now()).getFirst().lease();
            Job failed = store.fail(lease, "error", RetryPolicy.fixed(Duration.ofNanos(400)),
                    now().plusNanos(800)).orElseThrow();
            Instant due = now().plusNanos(2000);
            assertThat(failed.scheduledAt()).isEqualTo(due);
            assertThat(reload(job)).isEqualTo(failed);
            assertThat(store.promoteDueJobs(due.minusNanos(1), 1)).isZero();
            assertThat(store.promoteDueJobs(due, 1)).isOne();
        }

        @Test
        @DisplayName("scheduledAt at both ends of the four-digit-year range round-trips exactly")
        void scheduledAtRangeEdgesRoundTrip() {
            Instant earliest = Instant.parse("0001-01-01T00:00:00Z");
            Instant latest = Instant.parse("9999-12-31T23:59:59.999999Z");

            Job early = store.insert(new JobSubmission("send-email", "{}", 0, 3, earliest), now());
            Job late = store.insert(new JobSubmission("send-email", "{}", 0, 3, latest), now());

            assertThat(reload(early).scheduledAt()).isEqualTo(earliest);
            assertThat(reload(late).scheduledAt()).isEqualTo(latest);
            assertThat(reload(early).state()).isEqualTo(JobState.PENDING);
            assertThat(reload(late).state()).isEqualTo(JobState.SCHEDULED);
            // The early one is due, so it is claimable and the claim can write it back.
            List<Job> claimed = store.claim(WORKER, 8, LEASE, now());
            assertThat(claimed).extracting(Job::id).containsExactly(early.id());
            assertThat(reload(early).scheduledAt()).isEqualTo(earliest);
        }

        @Test
        @DisplayName("payload, priority and retry budget round-trip unchanged")
        void fieldsRoundTrip() {
            String payload = "{\"to\":\"someone@example.com\",\"subject\":\"héllo → ✉\"}";
            Job job = store.insert(new JobSubmission("send-email", payload, 7, 5, null), now());

            Job loaded = reload(job);
            assertThat(loaded.payload()).isEqualTo(payload);
            assertThat(loaded.priority()).isEqualTo(7);
            assertThat(loaded.maxRetries()).isEqualTo(5);
            assertThat(loaded.type()).isEqualTo("send-email");
        }

        @Test
        @DisplayName("find on an unknown id is empty rather than an error")
        void findUnknownIsEmpty() {
            assertThat(store.find(UUID.randomUUID())).isEmpty();
        }
    }

    // ------------------------------------------------------------------- claim

    @Nested
    @DisplayName("claim")
    class Claim {

        @Test
        @DisplayName("a nonpositive visibility timeout cannot spend an attempt")
        void invalidVisibilityTimeout() {
            Job job = insertDue();
            for (Duration timeout : List.of(Duration.ZERO, Duration.ofNanos(-1))) {
                assertThatThrownBy(() -> store.claim(WORKER, 1, timeout, now()))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("visibilityTimeout");
                assertThat(reload(job)).isEqualTo(job);
            }
            assertThat(store.claim(WORKER, 1, LEASE, now()).getFirst().attempt()).isOne();
        }

        @Test
        @DisplayName("a rejected worker id spends no attempt and a valid boundary id keeps its lease")
        void workerIdRoundTrip() {
            String name = "t".repeat(253) + "😀";
            Job job = store.insert(JobSubmission.of(name, "😀"), now());
            for (String worker : List.of("bad\uD800", "bad\u0000id", "w".repeat(256), " ")) {
                assertThatThrownBy(() -> store.claim(worker, 1, LEASE, now()))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("workerId");
                assertThat(reload(job)).isEqualTo(job);
            }
            Job claimed = store.claim(name, 1, LEASE, now()).getFirst();
            assertThat(reload(job)).isEqualTo(claimed);
            assertThat(store.complete(claimed.lease(), now())).isPresent();
        }

        @Test
        @DisplayName("takes a PENDING job, opens a lease and counts the attempt")
        void takesPendingJob() {
            Job job = insertDue();

            List<Job> claimed = store.claim(WORKER, 10, LEASE, now());

            assertThat(claimed).hasSize(1);
            Job running = claimed.get(0);
            assertThat(running.id()).isEqualTo(job.id());
            assertThat(running.state()).isEqualTo(JobState.RUNNING);
            assertThat(running.attempt()).isEqualTo(1);
            assertThat(running.lockedBy()).isEqualTo(WORKER);
            assertThat(running.lockedUntil()).isEqualTo(now().plus(LEASE));
            assertThat(reload(job)).isEqualTo(running);
        }

        @Test
        @DisplayName("leaves SCHEDULED jobs alone until they are promoted")
        void ignoresScheduledJobs() {
            store.insert(new JobSubmission("send-email", "{}", 0, 3,
                    now().plus(Duration.ofMinutes(10))), now());

            assertThat(store.claim(WORKER, 10, LEASE, now())).isEmpty();
        }

        @Test
        @DisplayName("never hands the same job to two callers")
        void isExclusive() {
            Job job = insertDue();

            List<Job> first = store.claim(WORKER, 10, LEASE, now());
            List<Job> second = store.claim(OTHER_WORKER, 10, LEASE, now());

            assertThat(first).extracting(Job::id).containsExactly(job.id());
            assertThat(second).isEmpty();
        }

        @Test
        @DisplayName("returns highest priority first, then oldest")
        void ordersByPriorityThenAge() {
            Job low = insertDue("send-email", 0);
            clock.advance(Duration.ofMillis(10));
            Job high = insertDue("send-email", 10);
            clock.advance(Duration.ofMillis(10));
            Job highButNewer = insertDue("send-email", 10);
            clock.advance(Duration.ofMillis(10));
            Job medium = insertDue("send-email", 5);

            List<Job> claimed = store.claim(WORKER, 10, LEASE, now());

            assertThat(claimed).extracting(Job::id)
                    .containsExactly(high.id(), highButNewer.id(), medium.id(), low.id());
        }

        @Test
        @DisplayName("a capped claim takes the top of the order, not an arbitrary row")
        void cappedClaimTakesTheHighestPriority() {
            insertDue("send-email", 1);
            clock.advance(Duration.ofMillis(10));
            Job high = insertDue("send-email", 9);
            clock.advance(Duration.ofMillis(10));
            insertDue("send-email", 5);

            assertThat(store.claim(WORKER, 1, LEASE, now()))
                    .extracting(Job::id)
                    .containsExactly(high.id());
        }

        @Test
        @DisplayName("honours the batch limit")
        void honoursLimit() {
            for (int i = 0; i < 5; i++) {
                insertDue();
            }

            assertThat(store.claim(WORKER, 2, LEASE, now())).hasSize(2);
            assertThat(store.claim(WORKER, 10, LEASE, now())).hasSize(3);
            assertThat(store.claim(WORKER, 10, LEASE, now())).isEmpty();
        }

        @Test
        @DisplayName("hands each job to exactly one of many concurrent claimants")
        void isExclusiveUnderConcurrency() throws Exception {
            int jobCount = 200;
            int claimants = 8;
            for (int i = 0; i < jobCount; i++) {
                insertDue();
            }

            List<UUID> claimedIds = new CopyOnWriteArrayList<>();
            CountDownLatch startLine = new CountDownLatch(1);
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < claimants; i++) {
                    String workerId = "claimant-" + i;
                    pool.execute(() -> {
                        try {
                            startLine.await();
                            while (claimedIds.size() < jobCount && System.nanoTime() < deadline) {
                                List<Job> batch = store.claim(workerId, 3, LEASE, now());
                                if (batch.isEmpty()) {
                                    // An empty batch does not prove the queue is empty: under
                                    // SKIP LOCKED it can also mean a peer currently holds every
                                    // row this claimant can see. Yield and look again.
                                    Thread.sleep(1);
                                    continue;
                                }
                                batch.forEach(job -> claimedIds.add(job.id()));
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
                }
                startLine.countDown();
                pool.shutdown();
                assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
            }

            // The property that matters: every job claimed once, none claimed twice.
            assertThat(claimedIds).hasSize(jobCount).doesNotHaveDuplicates();
            assertThat(store.countsByState().get(JobState.RUNNING)).isEqualTo(jobCount);
        }
    }

    // -------------------------------------------------------- recording results

    @Nested
    @DisplayName("recording a result")
    class RecordingResults {

        @Test
        @DisplayName("complete moves a claimed job to COMPLETED and releases the lease")
        void completeReleasesLease() {
            insertDue();
            Lease lease = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            clock.advance(Duration.ofSeconds(2));

            Optional<Job> completed = store.complete(lease, now());

            assertThat(completed).isPresent();
            assertThat(completed.get().state()).isEqualTo(JobState.COMPLETED);
            assertThat(completed.get().lockedBy()).isNull();
            assertThat(completed.get().lockedUntil()).isNull();
            assertThat(completed.get().updatedAt()).isEqualTo(now());
        }

        @Test
        @DisplayName("a worker that no longer holds the lease cannot record anything")
        void rejectsForeignWorker() {
            Job job = insertDue();
            Lease held = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            // Everything but the worker matches, so this is the worker check on its own.
            Lease foreign = new Lease(job.id(), OTHER_WORKER, 1, held.leaseId());

            assertThat(store.complete(foreign, now())).isEmpty();
            assertThat(store.fail(foreign, "nope", RetryPolicy.immediate(), now())).isEmpty();
            assertThat(store.deadLetter(foreign, "nope", now())).isEmpty();
            assertThat(reload(job).state()).isEqualTo(JobState.RUNNING);
        }

        @Test
        @DisplayName("an earlier attempt of the same worker cannot record over the attempt that superseded it")
        void rejectsAnEarlierAttemptOfTheSameWorker() {
            Job job = insertDue();
            Lease first = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            // Attempt 1 outruns its visibility timeout, is reclaimed, and the same worker claims
            // the job again as attempt 2. Both attempts carry the same worker id.
            clock.advance(LEASE.plusSeconds(1));
            store.reclaimExpiredLeases(now(), 100);
            Job second = store.claim(WORKER, 1, LEASE, now()).get(0);
            assertThat(second.attempt()).isEqualTo(2);

            assertThat(store.complete(first, now())).isEmpty();
            assertThat(store.fail(first, "late", RetryPolicy.immediate(), now())).isEmpty();
            assertThat(store.deadLetter(first, "late", now())).isEmpty();
            Job seen = reload(job);
            assertThat(seen.state()).isEqualTo(JobState.RUNNING);
            assertThat(seen.attempt()).isEqualTo(2);
            assertThat(seen.lockedBy()).isEqualTo(WORKER);
            assertThat(seen.lastError()).doesNotContain("late");

            // The attempt that actually holds the lease still can.
            assertThat(store.complete(second.lease(), now())).isPresent();
            assertThat(reload(job).state()).isEqualTo(JobState.COMPLETED);
        }

        @Test
        @DisplayName("the attempt counts from 1 again after a manual retry of a dead job")
        void attemptRestartsAfterManualRetry() {
            Job job = insertDue();
            Lease buried = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            store.deadLetter(buried, "gave up", now());
            store.retryDeadJob(job.id(), now());

            Job retried = store.claim(WORKER, 1, LEASE, now()).get(0);

            assertThat(retried.attempt()).isEqualTo(1);
            assertThat(store.complete(retried.lease(), now())).isPresent();
        }

        @Test
        @DisplayName("a stalled attempt cannot record over the claim that followed a manual retry, though both are attempt 1 of the same worker")
        void rejectsAStalledAttemptAfterAManualRetry() {
            // maxRetries=0, so the sweep dead-letters the stalled attempt rather than return it to
            // PENDING.
            Job job = store.insert(new JobSubmission("send-email", "{}", 0, 0, null), now());
            Lease stalled = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            clock.advance(LEASE.plusSeconds(1));
            assertThat(store.reclaimExpiredLeases(now(), 100).reclaimed()).isEqualTo(1);
            assertThat(reload(job).state()).isEqualTo(JobState.DEAD);
            // The manual retry resets the attempt count, so the next claim is attempt 1 again.
            assertThat(store.retryDeadJob(job.id(), now())).isInstanceOf(JobActionResult.Done.class);
            Job retried = store.claim(WORKER, 1, LEASE, now()).get(0);
            assertThat(retried.attempt()).isEqualTo(stalled.attempt());
            assertThat(retried.lockedBy()).isEqualTo(stalled.workerId());

            assertThat(store.complete(stalled, now())).isEmpty();
            assertThat(store.fail(stalled, "from the stalled attempt", RetryPolicy.immediate(), now())).isEmpty();
            assertThat(store.deadLetter(stalled, "from the stalled attempt", now())).isEmpty();
            Job seen = reload(job);
            assertThat(seen.state()).isEqualTo(JobState.RUNNING);
            assertThat(seen.lease()).isEqualTo(retried.lease());
            assertThat(seen.lastError()).doesNotContain("stalled attempt");

            // The claim that actually holds the lease still can.
            assertThat(store.complete(retried.lease(), now())).isPresent();
            assertThat(reload(job).state()).isEqualTo(JobState.COMPLETED);
        }

        @Test
        @DisplayName("malformed error text cannot prevent a retry or a permanent dead letter")
        void errorTextRoundTrips() {
            Job job = insertDue();
            String error = "bad\u0000input \uD800! \uDC00? 😀";
            String expected = "bad\uFFFDinput \uFFFD! \uFFFD? 😀";
            Lease first = store.claim(WORKER, 1, LEASE, now()).getFirst().lease();
            Job failed = store.fail(first, error, RetryPolicy.immediate(), now()).orElseThrow();
            assertThat(failed.state()).isEqualTo(JobState.FAILED);
            assertThat(failed.lastError()).isEqualTo(expected);
            assertThat(reload(job)).isEqualTo(failed);

            assertThat(store.promoteDueJobs(now(), 1)).isOne();
            Lease second = store.claim(WORKER, 1, LEASE, now()).getFirst().lease();
            Job dead = store.deadLetter(second, error, now()).orElseThrow();
            assertThat(dead.state()).isEqualTo(JobState.DEAD);
            assertThat(dead.lastError()).isEqualTo(expected);
            assertThat(reload(job)).isEqualTo(dead);
        }

        @Test
        @DisplayName("an invalid policy result leaves the original lease intact")
        void invalidBackoff() {
            insertDue();
            Job running = store.claim(WORKER, 1, LEASE, now()).getFirst();
            Lease lease = running.lease();

            assertThatThrownBy(() -> store.fail(lease, "error", attempt -> Duration.ofSeconds(-1), now()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("backoff");
            assertThatThrownBy(() -> store.fail(lease, "error", attempt -> null, now()))
                    .isInstanceOf(NullPointerException.class).hasMessageContaining("backoff");

            assertThat(reload(running)).isEqualTo(running);
            assertThat(store.fail(lease, "error", RetryPolicy.immediate(), now())).isPresent();
        }

        @Test
        @DisplayName("a retry can reach the last supported microsecond but cannot exceed it")
        void retryScheduleRange() {
            insertDue();
            Job running = store.claim(WORKER, 1, LEASE, now()).getFirst();
            Lease lease = running.lease();
            Duration remaining = Duration.between(now(), JobSubmission.LATEST_SCHEDULED_AT);

            for (Duration delay : List.of(remaining.plusNanos(1), Duration.ofSeconds(Long.MAX_VALUE))) {
                assertThatThrownBy(() -> store.fail(lease, "error", RetryPolicy.fixed(delay), now()))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("scheduledAt");
                assertThat(reload(running)).isEqualTo(running);
            }

            Job failed = store.fail(lease, "error", RetryPolicy.fixed(remaining), now()).orElseThrow();
            assertThat(failed.scheduledAt()).isEqualTo(JobSubmission.LATEST_SCHEDULED_AT);
            assertThat(reload(running)).isEqualTo(failed);
        }

        @Test
        @DisplayName("fail parks the job in FAILED until its backoff elapses")
        void failParksJob() {
            insertDue();
            Lease lease = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            Instant retryAt = now().plus(Duration.ofSeconds(30));

            Optional<Job> failed = store.fail(lease, "boom", RetryPolicy.fixed(Duration.ofSeconds(30)), now());

            assertThat(failed).isPresent();
            assertThat(failed.get().state()).isEqualTo(JobState.FAILED);
            assertThat(failed.get().scheduledAt()).isEqualTo(retryAt);
            assertThat(failed.get().lastError()).isEqualTo("boom");
            assertThat(failed.get().attempt()).isEqualTo(1);
            assertThat(failed.get().lockedBy()).isNull();
            // Still not claimable: the backoff has not elapsed.
            assertThat(store.claim(WORKER, 10, LEASE, now())).isEmpty();
        }

        @Test
        @DisplayName("fail on the last permitted attempt dead-letters the job instead of parking it")
        void failOnTheLastAttemptDeadLetters() {
            // maxRetries=1 allows two attempts. The first failure parks the job, the second
            // spends the budget.
            Job job = store.insert(new JobSubmission("send-email", "{}", 0, 1, null), now());
            Lease first = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            assertThat(store.fail(first, "first", RetryPolicy.immediate(), now()).orElseThrow().state())
                    .isEqualTo(JobState.FAILED);
            assertThat(store.promoteDueJobs(now(), 100)).isEqualTo(1);
            Lease last = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            assertThat(last.attempt()).isEqualTo(2);
            clock.advance(Duration.ofSeconds(2));
            RetryPolicy neverAsked = attempt -> {
                throw new AssertionError("no retry is left, so no backoff is asked for");
            };

            Optional<Job> dead = store.fail(last, "second", neverAsked, now());

            assertThat(dead).isPresent();
            assertThat(dead.get().state()).isEqualTo(JobState.DEAD);
            assertThat(dead.get().lastError()).isEqualTo("second");
            assertThat(dead.get().attempt()).isEqualTo(2);
            assertThat(dead.get().lockedBy()).isNull();
            assertThat(dead.get().lockedUntil()).isNull();
            assertThat(dead.get().updatedAt()).isEqualTo(now());
            assertThat(reload(job)).isEqualTo(dead.get());
            // Terminal: nothing promotes it, however long the clock runs.
            clock.advance(Duration.ofSeconds(30));
            assertThat(store.promoteDueJobs(now(), 100)).isZero();
            assertThat(store.claim(WORKER, 10, LEASE, now())).isEmpty();
        }

        @Test
        @DisplayName("deadLetter is terminal and keeps the error for inspection")
        void deadLetterIsTerminal() {
            insertDue();
            Lease lease = store.claim(WORKER, 1, LEASE, now()).get(0).lease();

            Optional<Job> dead = store.deadLetter(lease, "gave up", now());

            assertThat(dead).isPresent();
            assertThat(dead.get().state()).isEqualTo(JobState.DEAD);
            assertThat(dead.get().lastError()).isEqualTo("gave up");
            assertThat(store.claim(WORKER, 10, LEASE, now())).isEmpty();
        }

        @Test
        @DisplayName("recording against a job that was never claimed does nothing")
        void rejectsUnclaimedJob() {
            Job job = insertDue();

            assertThat(store.complete(new Lease(job.id(), WORKER, 1, UUID.randomUUID()), now()))
                    .isEmpty();
            assertThat(reload(job).state()).isEqualTo(JobState.PENDING);
        }
    }

    // ------------------------------------------------------------- maintenance

    @Nested
    @DisplayName("maintenance")
    class Maintenance {

        @Test
        @DisplayName("promotes SCHEDULED jobs once their time arrives")
        void promotesDueScheduledJobs() {
            Job job = store.insert(new JobSubmission("send-email", "{}", 0, 3,
                    now().plus(Duration.ofMinutes(5))), now());

            assertThat(store.promoteDueJobs(now(), 100)).isZero();

            clock.advance(Duration.ofMinutes(5));
            assertThat(store.promoteDueJobs(now(), 100)).isEqualTo(1);
            assertThat(reload(job).state()).isEqualTo(JobState.PENDING);
            assertThat(store.claim(WORKER, 10, LEASE, now())).hasSize(1);
        }

        @Test
        @DisplayName("promotes FAILED jobs once their backoff elapses")
        void promotesJobsOutOfBackoff() {
            Job job = insertDue();
            Lease lease = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            store.fail(lease, "boom", RetryPolicy.fixed(Duration.ofSeconds(30)), now());

            assertThat(store.promoteDueJobs(now(), 100)).isZero();

            clock.advance(Duration.ofSeconds(30));
            assertThat(store.promoteDueJobs(now(), 100)).isEqualTo(1);

            Job promoted = reload(job);
            assertThat(promoted.state()).isEqualTo(JobState.PENDING);
            // The attempt counter survives promotion: the retry budget must keep shrinking.
            assertThat(promoted.attempt()).isEqualTo(1);
        }

        @Test
        @DisplayName("reclaims a job whose worker died and let the lease lapse")
        void reclaimsExpiredLease() {
            Job job = insertDue();
            store.claim(WORKER, 1, LEASE, now());

            // Lease still live: nothing to reclaim.
            clock.advance(LEASE.minusSeconds(1));
            assertThat(store.reclaimExpiredLeases(now(), 100).reclaimed()).isZero();

            clock.advance(Duration.ofSeconds(2));
            assertThat(store.reclaimExpiredLeases(now(), 100)).isEqualTo(new JobStore.ReclaimResult(1, 0));

            Job reclaimed = reload(job);
            assertThat(reclaimed.state()).isEqualTo(JobState.PENDING);
            assertThat(reclaimed.lockedBy()).isNull();
            assertThat(reclaimed.attempt()).isEqualTo(1);
            assertThat(store.claim(OTHER_WORKER, 10, LEASE, now())).hasSize(1);
        }

        @Test
        @DisplayName("a late completion wins if the sweep has not reclaimed the lease")
        void completionBeforeReclaim() {
            Job job = store.insert(new JobSubmission("send-email", "{}", 0, 0, null), now());
            Lease lease = store.claim(WORKER, 1, LEASE, now()).getFirst().lease();
            clock.advance(LEASE.plusSeconds(1));

            Job completed = store.complete(lease, now()).orElseThrow();
            assertThat(completed.state()).isEqualTo(JobState.COMPLETED);
            assertThat(completed.attempt()).isOne();
            assertThat(completed.leaseId()).isNull();
            assertThat(store.reclaimExpiredLeases(now(), 1)).isEqualTo(new JobStore.ReclaimResult(0, 0));
            assertThat(reload(job)).isEqualTo(completed);
        }

        @Test
        @DisplayName("no late outcome can recreate a job cancelled after reclaim")
        void cancelAfterReclaim() {
            Job job = insertDue();
            Lease expired = store.claim(WORKER, 1, LEASE, now()).getFirst().lease();
            clock.advance(LEASE);
            assertThat(store.reclaimExpiredLeases(now(), 1)).isEqualTo(new JobStore.ReclaimResult(1, 0));
            Job pending = reload(job);
            assertThat(pending.state()).isEqualTo(JobState.PENDING);
            assertThat(pending.attempt()).isOne();
            assertThat(pending.leaseId()).isNull();
            assertThat(store.cancel(job.id())).isEqualTo(new JobActionResult.Done(pending));

            assertThat(store.complete(expired, now())).isEmpty();
            assertThat(store.fail(expired, "late", RetryPolicy.immediate(), now())).isEmpty();
            assertThat(store.deadLetter(expired, "late", now())).isEmpty();
            assertThat(store.find(job.id())).isEmpty();
        }

        @Test
        @DisplayName("a reclaim on the last permitted attempt dead-letters the job instead of returning it to PENDING")
        void reclaimOnTheLastAttemptDeadLetters() {
            // maxRetries=0: exactly one attempt, and a worker that dies mid-way has spent it.
            Job job = store.insert(new JobSubmission("send-email", "{}", 0, 0, null), now());
            Lease lost = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            clock.advance(LEASE.plusSeconds(1));

            assertThat(store.reclaimExpiredLeases(now(), 100)).isEqualTo(new JobStore.ReclaimResult(1, 1));

            Job dead = reload(job);
            assertThat(dead.state()).isEqualTo(JobState.DEAD);
            assertThat(dead.attempt()).isEqualTo(1);
            assertThat(dead.lockedBy()).isNull();
            assertThat(dead.lockedUntil()).isNull();
            assertThat(dead.lastError()).contains(WORKER);
            // Nobody picks it up again, and the worker that lost it cannot resurrect it.
            assertThat(store.claim(OTHER_WORKER, 10, LEASE, now())).isEmpty();
            assertThat(store.complete(lost, now())).isEmpty();
            assertThat(reload(job).state()).isEqualTo(JobState.DEAD);
            // It is an ordinary dead letter: a manual retry gives it a fresh budget.
            assertThat(store.retryDeadJob(job.id(), now())).isInstanceOf(JobActionResult.Done.class);
            assertThat(reload(job).state()).isEqualTo(JobState.PENDING);
            assertThat(reload(job).attempt()).isZero();
        }

        @Test
        @DisplayName("each crash spends one attempt: three retries survive three reclaims and die on the fourth")
        void everyReclaimedAttemptCountsAgainstTheBudget() {
            Job job = store.insert(new JobSubmission("send-email", "{}", 0, 3, null), now());

            for (int attempt = 1; attempt <= 3; attempt++) {
                assertThat(store.claim(WORKER, 1, LEASE, now())).hasSize(1);
                clock.advance(LEASE.plusSeconds(1));
                assertThat(store.reclaimExpiredLeases(now(), 100).reclaimed()).isEqualTo(1);
                assertThat(reload(job).state()).as("after crash %d", attempt)
                        .isEqualTo(JobState.PENDING);
                assertThat(reload(job).attempt()).isEqualTo(attempt);
            }

            assertThat(store.claim(WORKER, 1, LEASE, now())).hasSize(1);
            clock.advance(LEASE.plusSeconds(1));
            assertThat(store.reclaimExpiredLeases(now(), 100).reclaimed()).isEqualTo(1);
            assertThat(reload(job).state()).isEqualTo(JobState.DEAD);
            assertThat(reload(job).attempt()).isEqualTo(4);
        }

        @Test
        @DisplayName("the original worker cannot record a result after being reclaimed")
        void reclaimedJobRejectsOriginalWorker() {
            Job job = insertDue();
            Lease expired = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            clock.advance(LEASE.plusSeconds(1));
            store.reclaimExpiredLeases(now(), 100);
            store.claim(OTHER_WORKER, 1, LEASE, now());

            // The expired worker finally finishes and tries to report success. The store must reject it.
            assertThat(store.complete(expired, now())).isEmpty();
            assertThat(reload(job).lockedBy()).isEqualTo(OTHER_WORKER);
        }

        @Test
        @DisplayName("respects the batch limit")
        void respectsBatchLimit() {
            for (int i = 0; i < 5; i++) {
                store.insert(new JobSubmission("send-email", "{}", 0, 3,
                        now().plus(Duration.ofSeconds(1))), now());
            }
            clock.advance(Duration.ofSeconds(2));

            assertThat(store.promoteDueJobs(now(), 2)).isEqualTo(2);
            assertThat(store.promoteDueJobs(now(), 100)).isEqualTo(3);
        }

        @Test
        @DisplayName("a capped promotion takes the jobs that came due first")
        void cappedPromotionTakesTheEarliestDue() {
            Job soon = store.insert(new JobSubmission("send-email", "{}", 0, 3,
                    now().plus(Duration.ofSeconds(1))), now());
            Job later = store.insert(new JobSubmission("send-email", "{}", 0, 3,
                    now().plus(Duration.ofSeconds(2))), now());
            clock.advance(Duration.ofSeconds(3));

            assertThat(store.promoteDueJobs(now(), 1)).isEqualTo(1);

            assertThat(reload(soon).state()).isEqualTo(JobState.PENDING);
            assertThat(reload(later).state()).isEqualTo(JobState.SCHEDULED);
        }

        @Test
        @DisplayName("a capped reclaim takes the leases that lapsed longest ago")
        void cappedReclaimTakesTheOldestLeases() {
            // Three jobs claimed a minute apart, so their leases lapse in that same order.
            insertDue();
            insertDue();
            insertDue();
            Job first = store.claim(WORKER, 1, LEASE, now()).get(0);
            clock.advance(Duration.ofMinutes(1));
            Job second = store.claim(WORKER, 1, LEASE, now()).get(0);
            clock.advance(Duration.ofMinutes(1));
            Job third = store.claim(WORKER, 1, LEASE, now()).get(0);

            clock.advance(LEASE.plusMinutes(1));
            assertThat(store.reclaimExpiredLeases(now(), 2).reclaimed()).isEqualTo(2);

            // A cap must take the most-abandoned work, not an arbitrary two of the three.
            // otherwise a queue that is always over the cap can starve one job indefinitely.
            assertThat(reload(first).state()).isEqualTo(JobState.PENDING);
            assertThat(reload(second).state()).isEqualTo(JobState.PENDING);
            assertThat(reload(third).state()).isEqualTo(JobState.RUNNING);
        }
    }

    // ------------------------------------------------------- operator actions

    @Nested
    @DisplayName("operator actions")
    class OperatorActions {

        @Test
        @DisplayName("cancel removes a job that has not started and returns its final snapshot")
        void cancelRemovesPendingJob() {
            Job pending = insertDue();
            Job scheduled = store.insert(new JobSubmission("send-email", "{}", 0, 3,
                    now().plus(Duration.ofMinutes(5))), now());

            assertThat(store.cancel(pending.id()))
                    .isInstanceOfSatisfying(JobActionResult.Done.class,
                            done -> assertThat(done.job().id()).isEqualTo(pending.id()));
            assertThat(store.cancel(scheduled.id()))
                    .isInstanceOf(JobActionResult.Done.class);
            assertThat(store.find(pending.id())).isEmpty();
            assertThat(store.find(scheduled.id())).isEmpty();
        }

        @Test
        @DisplayName("cancel refuses a running job, reporting the state it observed")
        void cancelRefusesRunningJob() {
            Job job = insertDue();
            store.claim(WORKER, 1, LEASE, now());

            assertThat(store.cancel(job.id()))
                    .isInstanceOfSatisfying(JobActionResult.WrongState.class, refusal -> {
                        assertThat(refusal.observed().state()).isEqualTo(JobState.RUNNING);
                        assertThat(refusal.allowedStates())
                                .containsExactlyInAnyOrder(JobState.PENDING, JobState.SCHEDULED);
                    });
            assertThat(reload(job).state()).isEqualTo(JobState.RUNNING);
        }

        @Test
        @DisplayName("cancel on an unknown id reports not found")
        void cancelUnknownJob() {
            UUID id = UUID.randomUUID();
            assertThat(store.cancel(id))
                    .isInstanceOfSatisfying(JobActionResult.NotFound.class,
                            missing -> assertThat(missing.id()).isEqualTo(id));
        }

        @Test
        @DisplayName("a dead job can be manually retried, with a fresh retry budget")
        void retryDeadJob() {
            Job job = insertDue();
            Lease lease = store.claim(WORKER, 1, LEASE, now()).get(0).lease();
            store.deadLetter(lease, "gave up", now());
            clock.advance(Duration.ofMinutes(1));

            assertThat(store.retryDeadJob(job.id(), now()))
                    .isInstanceOfSatisfying(JobActionResult.Done.class, done -> {
                        assertThat(done.job().state()).isEqualTo(JobState.PENDING);
                        assertThat(done.job().attempt()).isZero();
                        assertThat(done.job().scheduledAt()).isEqualTo(now());
                    });
            assertThat(store.claim(WORKER, 10, LEASE, now())).hasSize(1);
        }

        @Test
        @DisplayName("deleteAll empties the store, whatever the states")
        void deleteAllEmptiesTheStore() {
            insertDue();
            store.insert(new JobSubmission("send-email", "{}", 0, 3,
                    now().plus(Duration.ofMinutes(5))), now());
            store.claim(WORKER, 1, LEASE, now());

            store.deleteAll();

            assertThat(store.countsByState().values()).containsOnly(0L);
            assertThat(store.list(new JobFilter(null, null, 10, 0))).isEmpty();
        }

        @Test
        @DisplayName("only DEAD jobs can be manually retried, and the refusal says why")
        void retryRefusesLiveJob() {
            Job job = insertDue();

            assertThat(store.retryDeadJob(job.id(), now()))
                    .isInstanceOfSatisfying(JobActionResult.WrongState.class, refusal -> {
                        assertThat(refusal.observed().state()).isEqualTo(JobState.PENDING);
                        assertThat(refusal.allowedStates()).containsExactly(JobState.DEAD);
                    });
            assertThat(store.retryDeadJob(UUID.randomUUID(), now()))
                    .isInstanceOf(JobActionResult.NotFound.class);
        }
    }

    // ------------------------------------------------------------ querying

    @Nested
    @DisplayName("querying")
    class Querying {

        @Test
        @DisplayName("counts report depth per state")
        void countsByState() {
            insertDue();
            insertDue();
            store.insert(new JobSubmission("send-email", "{}", 0, 3,
                    now().plus(Duration.ofMinutes(5))), now());
            Job running = insertDue();
            store.claim(WORKER, 1, LEASE, now());

            assertThat(store.countsByState())
                    .containsEntry(JobState.PENDING, 2L)
                    .containsEntry(JobState.SCHEDULED, 1L)
                    .containsEntry(JobState.RUNNING, 1L)
                    .containsEntry(JobState.COMPLETED, 0L)
                    .containsEntry(JobState.FAILED, 0L)
                    .containsEntry(JobState.DEAD, 0L)
                    .as("every state is present, zero-filled")
                    .hasSize(JobState.values().length);
            assertThat(running.id()).isNotNull();
        }

        @Test
        @DisplayName("a listing admits the exact text budget and refuses an oversized page without truncation")
        void listTextBudget() {
            String payload = "x".repeat(1024 * 1024);
            for (int i = 0; i < 8; i++) {
                store.insert(JobSubmission.of("large", payload), now());
            }
            assertThat(store.list(JobFilter.all())).hasSize(8);
            Job extra = store.insert(JobSubmission.of("small", "1"), now().plusSeconds(1));
            assertThatThrownBy(() -> store.list(JobFilter.all()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("smaller limit");
            assertThat(store.list(JobFilter.all().withOffset(1))).hasSize(8);
            assertThat(store.list(JobFilter.byType("small"))).containsExactly(extra);
            assertThat(reload(extra)).isEqualTo(extra);

            Lease lease = store.claim(WORKER, 1, LEASE, now()).getFirst().lease();
            store.deadLetter(lease, "x", now()).orElseThrow();
            assertThatThrownBy(() -> store.list(JobFilter.byType("large")))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("smaller limit");
        }

        @Test
        @DisplayName("list filters by state and by type")
        void listFilters() {
            List<Job> emails = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                emails.add(insertDue("send-email", 0));
                clock.advance(Duration.ofMillis(1));
            }
            // Higher priority, so the single claim below deterministically takes this one and
            // leaves the three emails PENDING.
            Job resize = insertDue("resize-image", 10);
            assertThat(store.claim(WORKER, 1, LEASE, now())).extracting(Job::id)
                    .containsExactly(resize.id());

            assertThat(store.list(JobFilter.byType("resize-image")))
                    .extracting(Job::id).containsExactly(resize.id());
            assertThat(store.list(JobFilter.byState(JobState.RUNNING))).hasSize(1);
            assertThat(store.list(JobFilter.byState(JobState.PENDING)))
                    .extracting(Job::id)
                    .containsExactlyInAnyOrderElementsOf(emails.stream().map(Job::id).toList());
            assertThat(store.list(JobFilter.all())).hasSize(4);
            assertThat(store.list(JobFilter.all().withLimit(2))).hasSize(2);
        }

        @Test
        @DisplayName("list pages through results without repeating or skipping rows")
        void listPages() {
            for (int i = 0; i < 5; i++) {
                insertDue();
                clock.advance(Duration.ofMillis(1));
            }

            List<Job> firstPage = store.list(JobFilter.all().withLimit(2));
            List<Job> secondPage = store.list(JobFilter.all().withLimit(2).withOffset(2));
            List<Job> thirdPage = store.list(JobFilter.all().withLimit(2).withOffset(4));

            assertThat(firstPage).hasSize(2);
            assertThat(secondPage).hasSize(2);
            assertThat(thirdPage).hasSize(1);
            assertThat(List.of(firstPage, secondPage, thirdPage).stream()
                    .flatMap(List::stream).map(Job::id).toList())
                    .hasSize(5)
                    .doesNotHaveDuplicates();
        }
    }

    // ---------------------------------------------------------- contract symmetry

    @Nested
    @DisplayName("implementations follow the same contract")
    class SeamSymmetry {

        @Test
        @DisplayName("equal timestamps break ties by unsigned UUID in claims and reverse it in listings")
        void uuidTiebreakUsesUnsignedOrder() {
            UUID first = new UUID(0, Long.MAX_VALUE);
            UUID second = new UUID(0, Long.MIN_VALUE);
            UUID third = new UUID(Long.MIN_VALUE, 0);
            var ids = List.of(second, third, first).iterator();
            try (JobStore tied = createStore(ids::next)) {
                JobSubmission submission = JobSubmission.of("send-email", "{}");
                for (int i = 0; i < 3; i++) {
                    tied.insert(submission, now());
                }

                assertThat(tied.claim(WORKER, 3, LEASE, now())).extracting(Job::id)
                        .containsExactly(first, second, third);
                assertThat(tied.list(JobFilter.all())).extracting(Job::id)
                        .containsExactly(third, second, first);
            }
        }

        @Test
        @DisplayName("job ids come from the injected id source")
        void idsComeFromTheInjectedSource() throws Exception {
            UUID pinned = UUID.fromString("00000000-0000-0000-0000-000000000042");
            try (JobStore deterministic = createStore(() -> pinned)) {
                Job job = deterministic.insert(
                        new JobSubmission("send-email", "{}", 0, 3, null), now());

                assertThat(job.id()).isEqualTo(pinned);
                assertThat(deterministic.find(pinned)).isPresent();
            }
        }

        @Test
        @DisplayName("close is safe to call twice")
        void closeIsIdempotent() throws Exception {
            JobStore closeable = JobStore.over(createRows());
            closeable.close();
            closeable.close();
        }
    }
}
