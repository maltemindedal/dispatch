package dev.dispatch.core.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.dispatch.core.retry.RetryPolicy;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Job transitions and retry accounting")
class JobTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration LEASE = Duration.ofMinutes(5);

    private Job pendingJob(int maxRetries) {
        return Job.newJob(UUID.randomUUID(),
                new JobSubmission("send-email", "{}", 0, maxRetries, null), NOW);
    }

    @Test
    @DisplayName("a claim needs a positive timeout and a valid worker id")
    void claimRequiresValidLease() {
        Job job = pendingJob(3);
        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> job.claimedBy("worker", id, NOW, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("visibilityTimeout");
        assertThatThrownBy(() -> job.claimedBy(" ", id, NOW, LEASE))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("workerId");
    }

    @Test
    @DisplayName("a claim opens a lease, counts the attempt and names the holder")
    void claimOpensLease() {
        UUID leaseId = UUID.randomUUID();
        Job claimed = pendingJob(3).claimedBy("worker-1", leaseId, NOW, LEASE);

        assertThat(claimed.state()).isEqualTo(JobState.RUNNING);
        assertThat(claimed.attempt()).isEqualTo(1);
        assertThat(claimed.lockedBy()).isEqualTo("worker-1");
        assertThat(claimed.lockedUntil()).isEqualTo(NOW.plus(LEASE));
        assertThat(claimed.leaseId()).isEqualTo(leaseId);
    }

    @Test
    @DisplayName("a legacy oversized budget stops at the last representable attempt")
    void legacyBudgetCannotOverflow() {
        Job pending = new Job(UUID.randomUUID(), "test", "{}", 0, Integer.MAX_VALUE,
                Integer.MAX_VALUE - 1, JobState.PENDING, NOW, NOW, NOW, null, null, null, null);
        assertThat(pending.retriesRemaining()).isOne();
        Job last = pending.claimedBy("worker", UUID.randomUUID(), NOW, LEASE);
        assertThat(last.maxAttempts()).isEqualTo(Integer.MAX_VALUE);
        assertThat(last.attempt()).isEqualTo(Integer.MAX_VALUE);
        assertThat(last.retriesRemaining()).isZero();
        assertThat(last.attemptFailed("failed", RetryPolicy.fixed(LEASE), NOW).state()).isEqualTo(JobState.DEAD);
        assertThat(last.reclaimed(NOW.plus(LEASE)).state()).isEqualTo(JobState.DEAD);
    }

    @Test
    @DisplayName("maxRetries=2 means three attempts in total")
    void retryBudgetArithmetic() {
        Job job = pendingJob(2);
        assertThat(job.retriesRemaining()).isEqualTo(2);

        Job firstAttempt = job.claimedBy("w", UUID.randomUUID(), NOW, LEASE);
        assertThat(firstAttempt.attempt()).isEqualTo(1);
        assertThat(firstAttempt.retriesRemaining()).isEqualTo(2);
        assertThat(firstAttempt.retriesExhausted()).isFalse();

        Job secondAttempt = firstAttempt
                .attemptFailed("boom", RetryPolicy.immediate(), NOW)
                .promotedToPending(NOW)
                .claimedBy("w", UUID.randomUUID(), NOW, LEASE);
        assertThat(secondAttempt.attempt()).isEqualTo(2);
        assertThat(secondAttempt.retriesRemaining()).isEqualTo(1);

        Job thirdAttempt = secondAttempt
                .attemptFailed("boom", RetryPolicy.immediate(), NOW)
                .promotedToPending(NOW)
                .claimedBy("w", UUID.randomUUID(), NOW, LEASE);
        assertThat(thirdAttempt.attempt()).isEqualTo(3);
        assertThat(thirdAttempt.retriesRemaining()).isZero();
        // Failing here dead-letters rather than retrying.
        assertThat(thirdAttempt.retriesExhausted()).isTrue();
    }

    @Test
    @DisplayName("maxRetries=0 means the first failure is fatal")
    void zeroRetriesDiesImmediately() {
        Job firstAttempt = pendingJob(0).claimedBy("w", UUID.randomUUID(), NOW, LEASE);

        assertThat(firstAttempt.attempt()).isEqualTo(1);
        assertThat(firstAttempt.retriesExhausted()).isTrue();
        assertThat(firstAttempt.attemptFailed("boom", RetryPolicy.immediate(), NOW).state()).isEqualTo(JobState.DEAD);
    }

    @Test
    @DisplayName("completing releases the lease")
    void completeReleasesLease() {
        Job completed = pendingJob(3).claimedBy("w", UUID.randomUUID(), NOW, LEASE)
                .completed(NOW);

        assertThat(completed.state()).isEqualTo(JobState.COMPLETED);
        assertThat(completed.lockedBy()).isNull();
        assertThat(completed.lockedUntil()).isNull();
    }

    @Test
    @DisplayName("a failed attempt with retries left parks the job at its backoff time and records the error")
    void failStoresBackoffAndError() {
        Instant retryAt = NOW.plus(Duration.ofSeconds(30));
        Job failed = pendingJob(3).claimedBy("w", UUID.randomUUID(), NOW, LEASE)
                .attemptFailed("SMTP timeout", RetryPolicy.fixed(Duration.ofSeconds(30)), NOW);

        assertThat(failed.state()).isEqualTo(JobState.FAILED);
        assertThat(failed.scheduledAt()).isEqualTo(retryAt);
        assertThat(failed.lastError()).isEqualTo("SMTP timeout");
        assertThat(failed.lockedBy()).isNull();
        assertThat(failed.dueAt(NOW)).isFalse();
        assertThat(failed.dueAt(retryAt)).isTrue();
    }

    @Test
    @DisplayName("a failed attempt that was the last permitted one dead-letters the job without asking for a backoff")
    void lastFailedAttemptDeadLetters() {
        // maxRetries=1 allows two attempts; the second is the last.
        Job lastAttempt = pendingJob(1).claimedBy("w", UUID.randomUUID(), NOW, LEASE)
                .attemptFailed("first try", RetryPolicy.immediate(), NOW)
                .promotedToPending(NOW)
                .claimedBy("w", UUID.randomUUID(), NOW, LEASE);
        assertThat(lastAttempt.retriesExhausted()).isTrue();
        Instant later = NOW.plusSeconds(10);
        RetryPolicy neverAsked = attempt -> {
            throw new AssertionError("no retry is left, so no backoff is asked for");
        };

        Job dead = lastAttempt.attemptFailed("SMTP timeout", neverAsked, later);

        assertThat(dead).isEqualTo(lastAttempt.deadLettered("SMTP timeout", later));
        assertThat(dead.state()).isEqualTo(JobState.DEAD);
        assertThat(dead.attempt()).isEqualTo(2);
        assertThat(dead.lastError()).isEqualTo("SMTP timeout");
        assertThat(dead.lockedBy()).isNull();
        assertThat(dead.lockedUntil()).isNull();
    }

    @Test
    @DisplayName("an expired lease is detectable and sends the job back to PENDING")
    void expiredLeaseReturnsToPending() {
        Job running = pendingJob(3).claimedBy("worker-1", UUID.randomUUID(), NOW, LEASE);

        assertThat(running.leaseExpiredAt(NOW.plus(LEASE).minusSeconds(1))).isFalse();
        assertThat(running.leaseExpiredAt(NOW.plus(LEASE))).isTrue();

        Job reclaimed = running.leaseExpired(NOW.plus(LEASE));
        assertThat(reclaimed.state()).isEqualTo(JobState.PENDING);
        assertThat(reclaimed.lockedBy()).isNull();
        // The attempt still counts against the budget. The store never learned how it ended.
        assertThat(reclaimed.attempt()).isEqualTo(1);
        assertThat(reclaimed.lastError()).contains("worker-1");
    }

    @Test
    @DisplayName("a claimed job carries its lease, and a job nobody holds has none")
    void claimedJobCarriesItsLease() {
        Job pending = pendingJob(3);
        assertThatThrownBy(pending::lease)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("PENDING");

        UUID leaseId = UUID.randomUUID();
        Job running = pending.claimedBy("worker-1", leaseId, NOW, LEASE);
        assertThat(running.lease()).isEqualTo(new Lease(running.id(), "worker-1", 1, leaseId));

        assertThatThrownBy(() -> running.completed(NOW).lease())
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> running.leaseExpired(NOW.plus(LEASE)).lease())
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a running row an instance from before lease ids claimed holds no lease to record under")
    void runningRowWithoutALeaseIdHoldsNoLease() {
        // How such a row reads back: RUNNING, locked by its worker, and no lease_id.
        Job claimedByAnOlderInstance = new Job(UUID.randomUUID(), "send-email", "{}", 0, 3, 1,
                JobState.RUNNING, NOW, NOW, NOW, NOW.plus(LEASE), "old-worker", null, null);

        assertThatThrownBy(claimedByAnOlderInstance::lease)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("predates lease ids");
        assertThat(claimedByAnOlderInstance.heldUnder(new Lease(
                claimedByAnOlderInstance.id(), "old-worker", 1, UUID.randomUUID()))).isFalse();
    }

    @Test
    @DisplayName("a claim sets the lease id, and every transition out of RUNNING clears it")
    void onlyARunningJobCarriesALeaseId() {
        Job pending = pendingJob(3);
        assertThat(pending.leaseId()).isNull();
        Job running = pending.claimedBy("worker-1", UUID.randomUUID(), NOW, LEASE);
        assertThat(running.leaseId()).isNotNull();

        assertThat(running.completed(NOW).leaseId()).isNull();
        assertThat(running.attemptFailed("boom", RetryPolicy.immediate(), NOW).leaseId()).isNull();
        assertThat(running.deadLettered("gave up", NOW).leaseId()).isNull();
        assertThat(running.leaseExpired(NOW).leaseId()).isNull();
        assertThat(running.reclaimed(NOW).leaseId()).isNull();
        assertThat(running.deadLettered("gave up", NOW).manuallyRetried(NOW).leaseId()).isNull();
    }

    @Test
    @DisplayName("a manual retry hands a dead job back a full retry budget")
    void manualRetryResetsAttempts() {
        Job dead = pendingJob(3).claimedBy("w", UUID.randomUUID(), NOW, LEASE)
                .deadLettered("gave up", NOW);
        Instant later = NOW.plus(Duration.ofHours(1));

        Job retried = dead.manuallyRetried(later);

        assertThat(retried.state()).isEqualTo(JobState.PENDING);
        assertThat(retried.attempt()).isZero();
        assertThat(retried.retriesRemaining()).isEqualTo(3);
        assertThat(retried.scheduledAt()).isEqualTo(later);
        assertThat(retried.createdAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("transitions the lifecycle forbids are rejected on the job too")
    void illegalTransitionsRejected() {
        Job pending = pendingJob(3);

        assertThatThrownBy(() -> pending.completed(NOW))
                .isInstanceOf(IllegalJobTransitionException.class);
        assertThatThrownBy(() -> pending.attemptFailed("x", RetryPolicy.immediate(), NOW))
                .isInstanceOf(IllegalJobTransitionException.class);

        Job completed = pending.claimedBy("w", UUID.randomUUID(), NOW, LEASE).completed(NOW);
        assertThatThrownBy(() -> completed.claimedBy("w", UUID.randomUUID(), NOW, LEASE))
                .isInstanceOf(IllegalJobTransitionException.class);
    }

    @Test
    @DisplayName("only a running job can be dead-lettered")
    void deadLetteringRequiresRunning() {
        Job pending = pendingJob(3);
        Job scheduled = Job.newJob(UUID.randomUUID(),
                new JobSubmission("send-email", "{}", 0, 3, NOW.plus(Duration.ofHours(1))), NOW);
        Job failed = pending.claimedBy("w", UUID.randomUUID(), NOW, LEASE)
                .attemptFailed("x", RetryPolicy.fixed(Duration.ofMinutes(1)), NOW);

        for (Job job : new Job[] {pending, scheduled, failed}) {
            assertThatThrownBy(() -> job.deadLettered("gave up", NOW))
                    .as("%s -> DEAD", job.state())
                    .isInstanceOf(IllegalJobTransitionException.class);
        }
        assertThat(pending.claimedBy("w", UUID.randomUUID(), NOW, LEASE)
                .deadLettered("gave up", NOW).state())
                .isEqualTo(JobState.DEAD);
    }

    @Test
    @DisplayName("a future scheduledAt starts the job SCHEDULED rather than PENDING")
    void futureSubmissionIsScheduled() {
        Instant runAt = NOW.plus(Duration.ofHours(2));
        Job job = Job.newJob(UUID.randomUUID(),
                new JobSubmission("send-email", "{}", 0, 3, runAt), NOW);

        assertThat(job.state()).isEqualTo(JobState.SCHEDULED);
        assertThat(job.dueAt(NOW)).isFalse();
        assertThat(job.dueAt(runAt)).isTrue();
    }

    @Test
    @DisplayName("invalid field values are rejected at construction")
    void validatesFields() {
        assertThatThrownBy(() -> new JobSubmission("", "{}", 0, 3, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("type");
        assertThatThrownBy(() -> new JobSubmission("t", "{}", 0, -1, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxRetries");
    }

    @Test
    @DisplayName("a job is held under the lease of its current attempt and no other")
    void heldUnderTheCurrentLeaseOnly() {
        Job first = pendingJob(3).claimedBy("worker-1", UUID.randomUUID(), NOW, LEASE);
        Job second = first.leaseExpired(NOW.plus(LEASE))
                .claimedBy("worker-1", UUID.randomUUID(), NOW.plus(LEASE), LEASE);

        assertThat(first.heldUnder(first.lease())).isTrue();
        // Same job, worker and attempt under another lease id is another lease.
        assertThat(first.heldUnder(new Lease(first.id(), "worker-1", 1, UUID.randomUUID())))
                .isFalse();
        // The worker and attempt still count on their own. A row that an instance predating lease
        // ids claimed can keep an earlier lease's id.
        assertThat(first.heldUnder(new Lease(first.id(), "worker-2", 1, first.leaseId()))).isFalse();
        assertThat(first.heldUnder(new Lease(first.id(), "worker-1", 2, first.leaseId()))).isFalse();
        // The same worker holds both, which is exactly why the lease carries the attempt.
        assertThat(second.heldUnder(second.lease())).isTrue();
        assertThat(second.heldUnder(first.lease())).isFalse();
        assertThat(second.completed(NOW).heldUnder(second.lease())).isFalse();
        // The same worker and attempt on another job is another lease.
        Job otherJob = pendingJob(3).claimedBy("worker-1", UUID.randomUUID(), NOW, LEASE);
        assertThat(otherJob.heldUnder(first.lease())).isFalse();
    }

    @Test
    @DisplayName("after a manual retry, attempt 1 of the same worker is held under a new lease")
    void manualRetryClaimsUnderANewLease() {
        Job stalled = pendingJob(0).claimedBy("worker-1", UUID.randomUUID(), NOW, LEASE);
        Job retried = stalled.reclaimed(NOW.plus(LEASE)).manuallyRetried(NOW.plus(LEASE))
                .claimedBy("worker-1", UUID.randomUUID(), NOW.plus(LEASE), LEASE);

        // Job, worker and attempt all match, so only the lease id tells the two claims apart.
        assertThat(retried.attempt()).isEqualTo(stalled.attempt());
        assertThat(retried.lockedBy()).isEqualTo(stalled.lockedBy());
        assertThat(retried.lease()).isNotEqualTo(stalled.lease());
        assertThat(retried.heldUnder(retried.lease())).isTrue();
        assertThat(retried.heldUnder(stalled.lease())).isFalse();
    }

    @Test
    @DisplayName("a lease names a job, a worker, an attempt of at least 1 and a claim")
    void leaseRequiresItsParts() {
        UUID id = UUID.randomUUID();
        UUID leaseId = UUID.randomUUID();

        assertThatThrownBy(() -> new Lease(null, "w", 1, leaseId))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Lease(id, null, 1, leaseId))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new Lease(id, "w", 0, leaseId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("attempt");
        assertThatThrownBy(() -> new Lease(id, "w", 1, null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("leaseId");
    }

    @Test
    @DisplayName("reclaiming a job that still has retries returns it to PENDING, exactly as an expired lease does")
    void reclaimWithRetriesLeftReturnsToPending() {
        Job running = pendingJob(3).claimedBy("crashed-worker", UUID.randomUUID(), NOW, LEASE);
        Instant later = NOW.plus(LEASE).plusSeconds(1);

        Job reclaimed = running.reclaimed(later);

        assertThat(reclaimed).isEqualTo(running.leaseExpired(later));
        assertThat(reclaimed.state()).isEqualTo(JobState.PENDING);
        assertThat(reclaimed.attempt()).isEqualTo(1);
    }

    @Test
    @DisplayName("reclaiming a job on its last permitted attempt dead-letters it")
    void reclaimOnTheLastAttemptDeadLetters() {
        // maxRetries=1 allows two attempts; the second is the last.
        Job lastAttempt = pendingJob(1).claimedBy("w", UUID.randomUUID(), NOW, LEASE)
                .leaseExpired(NOW).claimedBy("crashed-worker", UUID.randomUUID(), NOW, LEASE);
        assertThat(lastAttempt.retriesExhausted()).isTrue();
        Instant later = NOW.plus(LEASE).plusSeconds(1);

        Job dead = lastAttempt.reclaimed(later);

        assertThat(dead.state()).isEqualTo(JobState.DEAD);
        assertThat(dead.attempt()).isEqualTo(2);
        assertThat(dead.lockedBy()).isNull();
        assertThat(dead.lockedUntil()).isNull();
        assertThat(dead.updatedAt()).isEqualTo(later);
        assertThat(dead.lastError())
                .contains("crashed-worker").contains("last permitted attempt");
    }

    @Test
    @DisplayName("with no retries allowed, the only attempt is the last one")
    void reclaimWithNoRetriesAllowedDeadLetters() {
        Job running = pendingJob(0).claimedBy("crashed-worker", UUID.randomUUID(), NOW, LEASE);

        assertThat(running.reclaimed(NOW.plus(LEASE)).state()).isEqualTo(JobState.DEAD);
    }
}
