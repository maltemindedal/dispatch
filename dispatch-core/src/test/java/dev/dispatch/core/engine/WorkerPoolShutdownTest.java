package dev.dispatch.core.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.dispatch.core.handler.InMemoryJobHandlerRegistry;
import dev.dispatch.core.job.Job;
import dev.dispatch.core.job.JobState;
import dev.dispatch.core.job.JobSubmission;
import dev.dispatch.core.retry.RetryPolicy;
import dev.dispatch.core.store.JobRows;
import dev.dispatch.core.store.JobStore;
import dev.dispatch.core.store.memory.InMemoryJobRows;
import dev.dispatch.core.testing.MutableClock;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Permit conservation across the pool's shutdown paths. Shutdown races the dispatcher's claim
 * loop. Whether the pool rejects new work, jobs finish during the drain, or stragglers are
 * interrupted at the deadline, every permit must return. A leak here would
 * reduce a restarted pool's capacity.
 */
@DisplayName("Worker pool shutdown conservation")
class WorkerPoolShutdownTest {

    private static final int CONCURRENCY = 4;

    private MutableClock clock;
    private JobStore store;
    private InMemoryJobHandlerRegistry registry;
    private WorkerPool pool;

    @BeforeEach
    void setUp() {
        clock = MutableClock.atEpoch();
        store = JobStore.inMemory();
        registry = new InMemoryJobHandlerRegistry();
        pool = new WorkerPool(store, registry, RetryPolicy.immediate(),
                QueueConfig.builder()
                        .workerId("shutdown-test")
                        .concurrency(CONCURRENCY)
                        .claimBatchSize(2)
                        .pollInterval(Duration.ofMillis(20))
                        .build(),
                new QueueMetrics(), clock);
    }

    @Test
    @DisplayName("invalid drain deadlines leave a new pool free to start")
    void invalidDeadlineBeforeStart() {
        try {
            assertThatThrownBy(() -> pool.shutdown(Duration.ofNanos(-1)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> pool.shutdown(null)).isInstanceOf(NullPointerException.class);
            pool.start();
            assertThat(pool.isRunning()).isTrue();
        } finally {
            pool.close();
        }
    }

    @Test
    @DisplayName("shutdown frees a manual caller waiting for capacity before draining the handlers")
    void shutdownReleasesWaitingCaller() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        registry.register("block", context -> release.await());
        for (int i = 0; i < CONCURRENCY; i++) {
            store.insert(JobSubmission.of("block", "{}"), clock.instant());
        }
        try {
            pool.dispatchOnce();
            pool.dispatchOnce();
            assertThat(pool.availablePermits()).isZero();

            // The running jobs wait for the caller. Waiting for them first would deadlock.
            var result = new FutureTask<>(() -> {
                try {
                    return pool.dispatchOnce();
                } finally {
                    release.countDown();
                }
            });
            Thread caller = Thread.ofPlatform().daemon().start(result);
            await().atMost(Duration.ofSeconds(5)).until(() -> caller.getState() == Thread.State.WAITING);
            assertThat(pool.shutdown(Duration.ofSeconds(3))).isTrue();
            WorkerPool.DispatchResult stopped = result.get(5, TimeUnit.SECONDS);
            assertThat(stopped.isEmpty()).isTrue();
            assertThat(stopped.claimBudget()).isZero();
            assertThat(pool.availablePermits()).isEqualTo(CONCURRENCY);
        } finally {
            release.countDown();
            pool.close();
        }
    }

    @Test
    @DisplayName("a claim rejected during shutdown is counted but never reported as dispatched")
    void shutdownAfterClaim() throws Exception {
        JobRows rows = new InMemoryJobRows();
        JobStore observer = JobStore.over(rows);
        Job job = observer.insert(JobSubmission.of("record", "{}"), clock.instant());
        observer.insert(JobSubmission.of("record", "{}"), clock.instant());
        JobRows stopAfterCommit = new JobRows() {
            @Override
            public <R> R inExclusiveScope(Function<Scope, R> work) {
                R result = rows.inExclusiveScope(work);
                // Place shutdown exactly between committing the claim and handing it to the executor.
                pool.shutdown(Duration.ZERO);
                return result;
            }
        };
        QueueMetrics metrics = new QueueMetrics();
        pool = new WorkerPool(JobStore.over(stopAfterCommit), registry, RetryPolicy.immediate(),
                QueueConfig.builder().concurrency(CONCURRENCY).build(), metrics, clock);

        WorkerPool.DispatchResult result = pool.dispatchOnce();
        assertThat(result.dispatched()).isEmpty();
        assertThat(result.awaitCompletion(Duration.ZERO)).isTrue();
        assertThat(metrics.claimed()).isEqualTo(2);
        assertThat(pool.availablePermits()).isEqualTo(CONCURRENCY);
        Job orphan = observer.find(job.id()).orElseThrow();
        assertThat(orphan.state()).isEqualTo(JobState.RUNNING);
        assertThat(observer.reclaimExpiredLeases(orphan.lockedUntil(), 2).reclaimed()).isEqualTo(2);
    }

    @Test
    @DisplayName("a clean drain returns every permit")
    void cleanDrainConservesPermits() throws Exception {
        CountDownLatch allStarted = new CountDownLatch(CONCURRENCY);
        CountDownLatch releaseHandlers = new CountDownLatch(1);
        registry.register("block", context -> {
            allStarted.countDown();
            releaseHandlers.await();
        });
        for (int i = 0; i < CONCURRENCY; i++) {
            store.insert(new JobSubmission("block", "{}", 0, 3, null), clock.instant());
        }

        pool.start();
        assertThat(allStarted.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(pool.availablePermits()).as("saturated pool").isZero();

        releaseHandlers.countDown();
        boolean drained = pool.shutdown(Duration.ofSeconds(10));

        assertThat(drained).isTrue();
        assertThat(pool.availablePermits())
                .as("every reserved permit is returned across the shutdown race")
                .isEqualTo(CONCURRENCY);
    }

    @Test
    @DisplayName("stragglers interrupted at the drain deadline still return their permits")
    void interruptedStragglersConservePermits() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        registry.register("block", context -> {
            started.countDown();
            new CountDownLatch(1).await();
        });
        store.insert(new JobSubmission("block", "{}", 0, 3, null), clock.instant());

        pool.start();
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

        boolean drained = pool.shutdown(Duration.ofMillis(100));

        assertThat(drained).as("the blocked job cannot finish in time").isFalse();
        assertThat(pool.availablePermits())
                .as("the interrupted job's permit is released on its way out")
                .isEqualTo(CONCURRENCY);
    }
}
