package dev.dispatch.core.testing;

import static org.assertj.core.api.Assertions.assertThat;

import dev.dispatch.core.job.Job;
import dev.dispatch.core.job.JobActionResult;
import dev.dispatch.core.job.JobState;
import dev.dispatch.core.job.JobSubmission;
import dev.dispatch.core.job.Lease;
import dev.dispatch.core.retry.RetryPolicy;
import dev.dispatch.core.store.JobStore;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A one-job reference model. Enumerate the first interruption, then every way the next
 * attempt can end, including cancellation before the claim. Use the same worker throughout
 * so a manual retry can repeat both the worker and the attempt number.
 */
final class LifecycleModel {
    private static final Duration DELAY = Duration.ofSeconds(1);
    private static final String WORKER = "model";

    private enum Outcome { FAIL, EXPIRE, PERMANENT, COMPLETE, CANCEL }

    // This table uses only the permitted number of starts. Keep it independent of Job and Transition.
    private record Model(JobState state, int attempt) {
        Model ready() {
            return new Model(JobState.PENDING, state == JobState.DEAD ? 0 : attempt);
        }

        Model claimed() {
            return new Model(JobState.RUNNING, attempt + 1);
        }

        Model finish(Outcome outcome, int permittedStarts) {
            JobState next = switch (outcome) {
                case COMPLETE -> JobState.COMPLETED;
                case PERMANENT -> JobState.DEAD;
                case EXPIRE -> attempt < permittedStarts ? JobState.PENDING : JobState.DEAD;
                case FAIL -> attempt < permittedStarts ? JobState.FAILED : JobState.DEAD;
                case CANCEL -> throw new AssertionError("cancel must precede the claim");
            };
            return new Model(next, attempt);
        }
    }

    static void check(JobStore store) {
        for (int retries : List.of(0, 1)) {
            for (Outcome first : List.of(Outcome.FAIL, Outcome.EXPIRE, Outcome.PERMANENT)) {
                for (Outcome second : Outcome.values()) {
                    try {
                        new LifecycleModel(store, retries).run(first, second);
                    } catch (AssertionError | RuntimeException failure) {
                        throw new AssertionError("retries=" + retries + ", outcomes=" + first + ", " + second,
                                failure);
                    }
                }
            }
        }
    }

    private final JobStore store;
    private final int permittedStarts;
    private final UUID id;
    private Instant now = Instant.EPOCH;
    private Model expected = new Model(JobState.SCHEDULED, 0);

    private LifecycleModel(JobStore store, int retries) {
        this.store = store;
        this.permittedStarts = retries + 1;
        store.deleteAll();
        id = store.insert(new JobSubmission("model", "{}", 0, retries, now.plus(DELAY)), now).id();
        checkRow(null);
    }

    private void run(Outcome first, Outcome second) {
        makeReady();
        Lease old = claim();
        finish(old, first);
        makeReady();
        if (second == Outcome.CANCEL) {
            assertThat(store.cancel(id)).isInstanceOf(JobActionResult.Done.class);
            rejectStale(old);
            assertThat(store.find(id)).isEmpty();
            return;
        }

        Lease current = claim();
        assertThat(current.leaseId()).isNotEqualTo(old.leaseId());
        rejectStale(old);
        checkRow(current);
        finish(current, second);
    }

    private void makeReady() {
        switch (expected.state()) {
            case SCHEDULED, FAILED -> {
                assertThat(store.promoteDueJobs(now.plus(DELAY).minusNanos(1), 1)).isZero();
                checkRow(null);
                now = now.plus(DELAY);
                assertThat(store.promoteDueJobs(now, 1)).isOne();
            }
            case DEAD -> assertThat(store.retryDeadJob(id, now)).isInstanceOf(JobActionResult.Done.class);
            case PENDING -> { }
            default -> throw new AssertionError(expected);
        }
        expected = expected.ready();
        checkRow(null);
    }

    private Lease claim() {
        Job claimed = store.claim(WORKER, 1, DELAY, now).getFirst();
        expected = expected.claimed();
        checkRow(claimed.lease());
        return claimed.lease();
    }

    private void finish(Lease lease, Outcome outcome) {
        expected = expected.finish(outcome, permittedStarts);
        switch (outcome) {
            case COMPLETE -> assertThat(store.complete(lease, now)).isPresent();
            case PERMANENT -> assertThat(store.deadLetter(lease, "stop", now)).isPresent();
            case FAIL -> assertThat(store.fail(lease, "retry", RetryPolicy.fixed(DELAY), now)).isPresent();
            case EXPIRE -> {
                now = now.plus(DELAY);
                int dead = expected.state() == JobState.DEAD ? 1 : 0;
                assertThat(store.reclaimExpiredLeases(now, 1)).isEqualTo(new JobStore.ReclaimResult(1, dead));
            }
            case CANCEL -> throw new AssertionError(outcome);
        }
        checkRow(null);
    }

    private void rejectStale(Lease old) {
        assertThat(store.complete(old, now)).isEmpty();
        assertThat(store.fail(old, "late", RetryPolicy.immediate(), now)).isEmpty();
        assertThat(store.deadLetter(old, "late", now)).isEmpty();
    }

    private void checkRow(Lease lease) {
        Job row = store.find(id).orElseThrow();
        assertThat(row.state()).isEqualTo(expected.state());
        assertThat(row.attempt()).isEqualTo(expected.attempt());
        assertThat(row.payload()).isEqualTo("{}");
        if (lease == null) {
            assertThat(row.leaseId()).isNull();
            assertThat(row.lockedBy()).isNull();
            assertThat(row.lockedUntil()).isNull();
        } else {
            assertThat(row.lease()).isEqualTo(lease);
            assertThat(row.lockedBy()).isEqualTo(WORKER);
            assertThat(row.lockedUntil()).isEqualTo(now.plus(DELAY));
        }
    }
}
