package dev.dispatch.core.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.dispatch.core.job.Job;
import dev.dispatch.core.job.JobState;
import dev.dispatch.core.job.JobSubmission;
import dev.dispatch.core.store.JobFilter;
import dev.dispatch.core.store.JobRows;
import dev.dispatch.core.store.JobSelection;
import dev.dispatch.core.store.JobStore;
import dev.dispatch.core.store.JobStoreException;
import dev.dispatch.core.store.memory.InMemoryJobRows;
import dev.dispatch.core.testing.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The sweeper's survival promise, previously stated only in a comment: a storage error during one
 * sweep must never end the sweeper thread, because nothing would recover it.
 */
@DisplayName("Queue maintenance")
class QueueMaintenanceTest {

    /**
     * In-memory rows that can be told to break. {@code failing} makes every selection throw, which
     * is what a sweep does first. Faking the {@link JobRows} boundary rather than
     * {@link JobStore} means one overridden method instead of thirteen delegating ones.
     */
    private static final class FlakyRows implements JobRows {
        final JobRows delegate = new InMemoryJobRows();
        final AtomicBoolean failing = new AtomicBoolean(false);
        final AtomicInteger failuresSeen = new AtomicInteger();
        JobSelection brokenSelection;

        @Override
        public <R> R inExclusiveScope(Function<Scope, R> work) {
            return delegate.inExclusiveScope(scope -> work.apply(new Scope() {

                @Override
                public List<Job> matching(JobSelection selection, Instant now, int limit) {
                    if (failing.get() || selection.equals(brokenSelection)) {
                        failuresSeen.incrementAndGet();
                        throw new JobStoreException("failed to select " + selection.name());
                    }
                    return scope.matching(selection, now, limit);
                }

                @Override
                public void insert(Job job) {
                    scope.insert(job);
                }

                @Override
                public Optional<Job> byId(UUID id) {
                    return scope.byId(id);
                }

                @Override
                public Optional<Job> read(UUID id) {
                    return scope.read(id);
                }

                @Override
                public void write(List<Job> jobs) {
                    scope.write(jobs);
                }

                @Override
                public void delete(UUID id) {
                    scope.delete(id);
                }

                @Override
                public void list(JobFilter filter, Consumer<Job> visitor) {
                    scope.list(filter, visitor);
                }

                @Override
                public Map<JobState, Long> countsByState() {
                    return scope.countsByState();
                }

                @Override
                public void deleteAll() {
                    scope.deleteAll();
                }
            }));
        }
    }

    private MutableClock clock;
    private FlakyRows rows;
    private JobStore store;
    private QueueMaintenance maintenance;
    private final QueueMetrics metrics = new QueueMetrics();
    private final AtomicInteger wakeUps = new AtomicInteger();

    @BeforeEach
    void setUp() {
        clock = MutableClock.atEpoch();
        rows = new FlakyRows();
        store = JobStore.over(rows);
        maintenance = new QueueMaintenance(store,
                QueueConfig.builder()
                        .workerId("maintenance-test")
                        .maintenanceInterval(Duration.ofMillis(20))
                        .build(),
                metrics, clock, wakeUps::incrementAndGet);
    }

    @AfterEach
    void tearDown() {
        maintenance.close();
    }

    @Test
    @DisplayName("a failing sweep does not end the sweeper thread")
    void sweepSurvivesStorageFailures() {
        Job delayed = store.insert(new JobSubmission("record", "{}", 0, 3,
                clock.instant().plus(Duration.ofMinutes(1))), clock.instant());

        rows.failing.set(true);
        maintenance.start();

        // Let the sweeper hit the failure repeatedly; one throw that escaped would end its thread.
        await().atMost(Duration.ofSeconds(5)).until(() -> rows.failuresSeen.get() >= 3);

        // Storage recovers and the job comes due: the still-alive sweeper must promote it.
        rows.failing.set(false);
        clock.advance(Duration.ofMinutes(2));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(store.find(delayed.id()).orElseThrow().state())
                        .isEqualTo(JobState.PENDING));
    }

    @Test
    @DisplayName("a sweep that promotes work wakes the dispatcher; an idle sweep does not")
    void wakeUpOnlyWhenWorkAppeared() {
        maintenance.sweep();
        assertThat(wakeUps).hasValue(0);

        store.insert(new JobSubmission("record", "{}", 0, 3,
                clock.instant().plus(Duration.ofSeconds(1))), clock.instant());
        clock.advance(Duration.ofSeconds(2));
        QueueMaintenance.SweepResult result = maintenance.sweep();

        assertThat(result.promoted()).isEqualTo(1);
        assertThat(wakeUps).hasValue(1);
    }

    @Test
    @DisplayName("a failed reclaim cannot hide work that promotion already committed")
    void reclaimFailureAfterPromotion() {
        Job delayed = store.insert(JobSubmission.delayed("record", "{}", Duration.ofSeconds(1),
                clock.instant()), clock.instant());
        clock.advance(Duration.ofSeconds(1));
        rows.brokenSelection = JobSelection.EXPIRED_LEASE;

        assertThatThrownBy(maintenance::sweep).isInstanceOf(JobStoreException.class);
        assertThat(store.find(delayed.id()).orElseThrow().state()).isEqualTo(JobState.PENDING);
        assertThat(wakeUps).hasValue(1);
        assertThat(metrics.leasesReclaimed()).isZero();

        rows.brokenSelection = null;
        assertThat(maintenance.sweep().promoted()).isZero();
        assertThat(wakeUps).hasValue(1);
    }

    @Test
    @DisplayName("a promotion failure still allows recovery of abandoned jobs")
    void reclaimDespitePromotionFailure() {
        Job lost = store.insert(JobSubmission.of("record", "{}"), clock.instant());
        store.insert(new JobSubmission("record", "{}", 0, 0, null), clock.instant());
        assertThat(store.claim("lost", 2, Duration.ofSeconds(1), clock.instant())).hasSize(2);
        clock.advance(Duration.ofSeconds(1));
        rows.brokenSelection = JobSelection.DUE;

        assertThatThrownBy(maintenance::sweep).isInstanceOf(JobStoreException.class);
        assertThat(store.find(lost.id()).orElseThrow().state()).isEqualTo(JobState.PENDING);
        assertThat(metrics.leasesReclaimed()).isEqualTo(2);
        assertThat(metrics.deadLettered()).isOne();
        assertThat(wakeUps).hasValue(1);

        rows.brokenSelection = null;
        assertThat(maintenance.sweep().reclaimed()).isZero();
        assertThat(metrics.deadLettered()).isOne();
        assertThat(wakeUps).hasValue(1);
    }

    @Test
    @DisplayName("if both sweep operations fail the first failure retains the second")
    void bothSelectionsFail() {
        rows.failing.set(true);
        assertThatThrownBy(maintenance::sweep)
                .isInstanceOf(JobStoreException.class)
                .hasMessage("failed to select due")
                .satisfies(failure -> assertThat(failure.getSuppressed())
                        .extracting(Throwable::getMessage).containsExactly("failed to select expired lease"));
        assertThat(wakeUps).hasValue(0);
    }

    @Test
    @DisplayName("an interrupted promotion failure starts no further storage work")
    void interruptedPromotion() {
        rows.failing.set(true);
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(maintenance::sweep).isInstanceOf(JobStoreException.class);
            assertThat(rows.failuresSeen).hasValue(1);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @DisplayName("promotion and reclaim each signal their own newly pending jobs")
    void bothBatchesReady() {
        Duration delay = Duration.ofSeconds(1);
        store.insert(JobSubmission.of("record", "{}"), clock.instant());
        assertThat(store.claim("lost", 1, delay, clock.instant())).hasSize(1);
        store.insert(JobSubmission.delayed("record", "{}", delay, clock.instant()), clock.instant());
        clock.advance(delay);

        assertThat(maintenance.sweep()).isEqualTo(new QueueMaintenance.SweepResult(1, 1));
        assertThat(wakeUps).hasValue(2);
        assertThat(store.claim("next", 2, delay, clock.instant())).hasSize(2);
    }

    @Test
    @DisplayName("a mixed sweep counts only exhausted jobs as dead letters and only wakes for pending work")
    void mixedExpiry() {
        store.insert(new JobSubmission("record", "{}", 0, 0, null), clock.instant());
        store.insert(new JobSubmission("record", "{}", 0, 0, null), clock.instant());
        store.insert(new JobSubmission("record", "{}", 0, 1, null), clock.instant());
        Duration lease = Duration.ofSeconds(1);
        assertThat(store.claim("lost", 3, lease, clock.instant())).hasSize(3);
        clock.advance(lease);
        assertThat(maintenance.sweep().reclaimed()).isEqualTo(3);
        assertThat(metrics.leasesReclaimed()).isEqualTo(3);
        assertThat(metrics.deadLettered()).isEqualTo(2);
        assertThat(wakeUps).hasValue(1);

        assertThat(store.claim("lost", 1, lease, clock.instant())).hasSize(1);
        clock.advance(lease);
        assertThat(maintenance.sweep().reclaimed()).isOne();
        assertThat(metrics.leasesReclaimed()).isEqualTo(4);
        assertThat(metrics.deadLettered()).isEqualTo(3);
        assertThat(wakeUps).hasValue(1);
    }

    @Test
    @DisplayName("starting twice is a programming error and throws")
    void doubleStartThrows() {
        maintenance.start();
        assertThatThrownBy(maintenance::start).isInstanceOf(IllegalStateException.class);
    }
}
