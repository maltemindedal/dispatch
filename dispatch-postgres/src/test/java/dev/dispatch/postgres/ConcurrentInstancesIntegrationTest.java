package dev.dispatch.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.zaxxer.hikari.HikariDataSource;
import dev.dispatch.core.engine.JobQueue;
import dev.dispatch.core.engine.QueueConfig;
import dev.dispatch.core.handler.InMemoryJobHandlerRegistry;
import dev.dispatch.core.job.Job;
import dev.dispatch.core.job.JobActionResult;
import dev.dispatch.core.job.JobState;
import dev.dispatch.core.job.JobSubmission;
import dev.dispatch.core.retry.RetryPolicy;
import dev.dispatch.core.store.JobSelection;
import dev.dispatch.core.store.JobStore;
import dev.dispatch.core.store.JobStoreException;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.slf4j.LoggerFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The test this whole design exists to pass: two application instances, one database, and no job
 * ever processed twice.
 *
 * <p>Except for the crash test, the two instances run inside one JVM. Each has its own connection
 * pool, store, worker id, dispatcher and sweeper. The only thing they
 * share is the {@code jobs} table, which is exactly the production arrangement: two containers
 * behind a load balancer, one PostgreSQL.
 *
 * <p>Nothing coordinates them. There is no leader, no lock service, no partitioning of work.
 * {@code FOR UPDATE SKIP LOCKED} is the entire mutual exclusion mechanism.
 */
@Testcontainers
@DisplayName("Two instances sharing one PostgreSQL database")
class ConcurrentInstancesIntegrationTest {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(PostgresTestSupport.IMAGE)
                    .withDatabaseName("dispatch")
                    .withUsername("dispatch")
                    .withPassword("dispatch");

    /** job id -> the worker(s) that executed it. Any list longer than one is a double-process. */
    private final Map<UUID, List<String>> executions = new ConcurrentHashMap<>();

    /** Payloads in the order handlers started them, across both instances. */
    private final List<String> executionOrder = new CopyOnWriteArrayList<>();

    private final List<Instance> instances = new ArrayList<>();

    /** One simulated application instance: its own pool, its own store, its own workers. */
    private record Instance(String workerId, HikariDataSource dataSource, JobStore store,
            JobQueue queue) {
    }

    @BeforeEach
    void setUp() {
        HikariDataSource bootstrap = PostgresTestSupport.pool(POSTGRES, 2);
        try {
            JobSchema.initialize(bootstrap);
            JobStore.over(new JdbcJobRows(bootstrap)).deleteAll();
        } finally {
            bootstrap.close();
        }
        executions.clear();
        executionOrder.clear();
    }

    @AfterEach
    void tearDown() {
        instances.forEach(instance -> {
            instance.queue().shutdown(Duration.ofSeconds(20));
            instance.dataSource().close();
        });
        instances.clear();
    }

    private Instance startInstance(String workerId, Duration visibilityTimeout) {
        HikariDataSource dataSource = PostgresTestSupport.pool(POSTGRES, 8);
        JobStore store = JobStore.over(new JdbcJobRows(dataSource));

        InMemoryJobHandlerRegistry registry = new InMemoryJobHandlerRegistry();
        registry.register("shared-work", context -> {
            executions.computeIfAbsent(context.jobId(), id -> new CopyOnWriteArrayList<>())
                    .add(workerId);
            executionOrder.add(context.payload());
            // A little real work, so the claim windows genuinely overlap.
            Thread.sleep(5);
        });

        JobQueue queue = JobQueue.builder()
                .store(store)
                .registry(registry)
                .clock(Clock.systemUTC())
                .retryPolicy(RetryPolicy.fixed(Duration.ofSeconds(1)))
                .config(QueueConfig.builder()
                        .workerId(workerId)
                        .concurrency(8)
                        .claimBatchSize(4)
                        .pollInterval(Duration.ofMillis(25))
                        .maintenanceInterval(Duration.ofMillis(100))
                        .visibilityTimeout(visibilityTimeout)
                        .build())
                .build()
                .start();

        Instance instance = new Instance(workerId, dataSource, store, queue);
        instances.add(instance);
        return instance;
    }

    @Test
    @DisplayName("every job is processed exactly once across both instances")
    void noJobIsProcessedTwice() {
        Instance alpha = startInstance("instance-alpha", Duration.ofMinutes(5));
        Instance beta = startInstance("instance-beta", Duration.ofMinutes(5));

        int jobCount = 300;
        List<UUID> submitted = new ArrayList<>();
        for (int i = 0; i < jobCount; i++) {
            // Submitted through whichever instance the load balancer happened to pick.
            JobQueue submitter = (i % 2 == 0 ? alpha : beta).queue();
            submitted.add(submitter.submit(
                    new JobSubmission("shared-work", "{\"n\":" + i + "}", 0, 3, null)).id());
        }

        await().atMost(Duration.ofSeconds(90)).untilAsserted(() ->
                assertThat(alpha.store().countsByState().get(JobState.COMPLETED))
                        .isEqualTo(jobCount));

        // The assertion that matters: no job ran more than once.
        assertThat(executions).hasSize(jobCount);
        assertThat(executions.values()).allSatisfy(runners ->
                assertThat(runners).as("job executed by more than one worker").hasSize(1));
        assertThat(executions.keySet()).containsExactlyInAnyOrderElementsOf(submitted);

        // And both instances actually did work, so this is not passing because one sat idle.
        List<String> allRunners = executions.values().stream().flatMap(List::stream).toList();
        assertThat(allRunners).hasSize(jobCount);
        assertThat(allRunners).contains("instance-alpha");
        assertThat(allRunners).contains("instance-beta");
        assertThat(alpha.queue().metrics().claimed() + beta.queue().metrics().claimed())
                .isEqualTo(jobCount);

        assertThat(alpha.store().countsByState())
                .containsEntry(JobState.PENDING, 0L)
                .containsEntry(JobState.RUNNING, 0L)
                .containsEntry(JobState.FAILED, 0L)
                .containsEntry(JobState.DEAD, 0L);
    }

    @Test
    @DisplayName("claims are disjoint: the two instances never hold the same row")
    void claimsAreDisjoint() {
        HikariDataSource poolA = PostgresTestSupport.pool(POSTGRES, 4);
        HikariDataSource poolB = PostgresTestSupport.pool(POSTGRES, 4);
        try {
            JobStore storeA = JobStore.over(new JdbcJobRows(poolA));
            JobStore storeB = JobStore.over(new JdbcJobRows(poolB));
            Instant now = Instant.now();
            for (int i = 0; i < 20; i++) {
                storeA.insert(new JobSubmission("shared-work", "{}", 0, 3, null), now);
            }

            List<Job> claimedByA = storeA.claim("a", 10, Duration.ofMinutes(5), now);
            List<Job> claimedByB = storeB.claim("b", 10, Duration.ofMinutes(5), now);

            assertThat(claimedByA).hasSize(10);
            assertThat(claimedByB).hasSize(10);
            assertThat(claimedByA).extracting(Job::id)
                    .doesNotContainAnyElementsOf(claimedByB.stream().map(Job::id).toList());
            assertThat(storeA.claim("a", 10, Duration.ofMinutes(5), now)).isEmpty();
        } finally {
            poolA.close();
            poolB.close();
        }
    }

    @Test
    @DisplayName("a peer skips a claim in progress but cancellation waits for its committed state")
    void claimSkipsWhileCancelWaits() throws Exception {
        try (var pool = PostgresTestSupport.pool(POSTGRES, 3);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            JdbcJobRows rows = new JdbcJobRows(pool);
            JobStore store = JobStore.over(rows);
            Instant now = Instant.parse("2026-01-01T00:00:00Z");
            Duration lease = Duration.ofMinutes(5);
            Job first = store.insert(new JobSubmission("shared-work", "{}", 10, 3, null), now);
            Job next = store.insert(new JobSubmission("shared-work", "{}", 0, 3, null), now);

            Future<JobActionResult> cancellation = rows.inExclusiveScope(scope -> {
                Job held = scope.matching(JobSelection.CLAIMABLE, now, 1).getFirst();
                assertThat(held.id()).isEqualTo(first.id());
                scope.write(List.of(held.claimedBy("a", UUID.randomUUID(), now, lease)));

                // A blocking claim must fail the test before this transaction releases the row.
                List<Job> peer = CompletableFuture
                        .supplyAsync(() -> store.claim("b", 1, lease, now), executor)
                        .orTimeout(10, TimeUnit.SECONDS).join();
                assertThat(peer).extracting(Job::id).containsExactly(next.id());

                Future<JobActionResult> cancel = executor.submit(() -> store.cancel(first.id()));
                await().atMost(Duration.ofSeconds(10))
                        .failFast("cancel returned before the claim committed", cancel::isDone)
                        .until(() -> hasBlockedSession(pool));
                return cancel;
            });

            assertThat(cancellation.get(10, TimeUnit.SECONDS))
                    .isInstanceOfSatisfying(JobActionResult.WrongState.class, refusal -> {
                        assertThat(refusal.observed().id()).isEqualTo(first.id());
                        assertThat(refusal.observed().state()).isEqualTo(JobState.RUNNING);
                    });
        }
    }

    /** In this private database only the cancel can be waiting on another transaction. */
    private static boolean hasBlockedSession(HikariDataSource pool) throws SQLException {
        try (var connection = pool.getConnection();
                var statement = connection.createStatement();
                var result = statement.executeQuery("""
                        SELECT 1 FROM pg_stat_activity
                        WHERE datname = current_database() AND cardinality(pg_blocking_pids(pid)) > 0
                        """)) {
            return result.next();
        }
    }

    @Test
    @DisplayName("a worker killed inside its handler leaves a committed lease for a restarted worker")
    void workerCrash(@TempDir Path directory) throws Exception {
        Job submitted;
        try (var pool = PostgresTestSupport.pool(POSTGRES, 1)) {
            submitted = JobStore.over(new JdbcJobRows(pool))
                    .insert(JobSubmission.of("shared-work", "{}"), Instant.EPOCH);
        }

        // Gradle runs tests in its own class loader. Pass just the child JVM's dependencies.
        List<String> paths = new ArrayList<>();
        for (Class<?> type : List.of(CrashWorker.class, JdbcJobRows.class, JobStore.class,
                PGSimpleDataSource.class, LoggerFactory.class)) {
            paths.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
        }
        Path started = directory.resolve("started");
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", String.join(File.pathSeparator, paths), CrashWorker.class.getName(),
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), started.toString());
        builder.environment().put("TEST_DATABASE_PASSWORD", POSTGRES.getPassword());
        Path log = directory.resolve("worker.log");
        Process worker = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            await().atMost(Duration.ofSeconds(30)).until(() -> Files.exists(started) || !worker.isAlive());
            if (!worker.isAlive()) {
                throw new AssertionError("Worker exited before the crash: " + Files.readString(log));
            }
        } finally {
            worker.destroyForcibly();
            assertThat(worker.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }

        try (var pool = PostgresTestSupport.pool(POSTGRES, 2)) {
            JobSchema.initialize(pool);
            JobStore store = JobStore.over(new JdbcJobRows(pool));
            Job orphan = store.find(submitted.id()).orElseThrow();
            assertThat(orphan.state()).isEqualTo(JobState.RUNNING);
            assertThat(orphan.attempt()).isOne();
            Instant expiry = orphan.lockedUntil();
            assertThat(store.reclaimExpiredLeases(expiry.minusNanos(1), 1).reclaimed()).isZero();
            assertThat(store.reclaimExpiredLeases(expiry, 1).reclaimed()).isOne();
            Job next = store.claim("restarted", 1, Duration.ofMinutes(1), expiry).getFirst();
            assertThat(next.attempt()).isEqualTo(2);
            assertThat(next.leaseId()).isNotEqualTo(orphan.leaseId());
            assertThat(store.complete(orphan.lease(), expiry)).isEmpty();
            assertThat(store.complete(next.lease(), expiry).orElseThrow().state()).isEqualTo(JobState.COMPLETED);
            assertThat(store.find(submitted.id()).orElseThrow().state()).isEqualTo(JobState.COMPLETED);
        }
    }

    @Test
    @DisplayName("losing the database session before commit rolls back and the pool replaces the connection")
    void databaseSessionLost() throws SQLException {
        try (var pool = PostgresTestSupport.pool(POSTGRES, 1);
                var control = PostgresTestSupport.pool(POSTGRES, 1);
                var admin = control.getConnection();
                var terminate = admin.prepareStatement("SELECT pg_terminate_backend(?, 5000)")) {
            // The one-connection pool gives the transaction the session we just identified.
            try (var connection = pool.getConnection();
                    var query = connection.createStatement();
                    var result = query.executeQuery("SELECT pg_backend_pid()")) {
                assertThat(result.next()).isTrue();
                terminate.setInt(1, result.getInt(1));
            }
            JdbcJobRows rows = new JdbcJobRows(pool);
            Job job = Job.newJob(UUID.randomUUID(), JobSubmission.of("shared-work", "{}"), Instant.EPOCH);
            assertThatThrownBy(() -> rows.inExclusiveScope(scope -> {
                scope.insert(job);
                try (var result = terminate.executeQuery()) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getBoolean(1)).isTrue();
                } catch (SQLException failure) {
                    throw new AssertionError(failure);
                }
                return null;
            })).isInstanceOf(JobStoreException.class).hasCauseInstanceOf(SQLException.class);

            JobStore store = JobStore.over(rows, job::id);
            assertThat(store.find(job.id())).isEmpty();
            store.insert(JobSubmission.of("shared-work", "{}"), Instant.EPOCH);
            assertThat(store.find(job.id())).contains(job);
        }
    }

    @Test
    @DisplayName("a job orphaned by one instance is recovered by the other")
    void orphanedJobIsRecoveredByPeer() {
        Duration visibilityTimeout = Duration.ofSeconds(2);

        // Simulate an instance that claimed a job and was then killed: the row is RUNNING, held
        // by a worker id that will never report a result. Stage it before the survivor starts,
        // a live instance's dispatcher would legitimately race the doomed claim for the row.
        Instant now = Instant.now();
        Job job;
        HikariDataSource staging = PostgresTestSupport.pool(POSTGRES, 2);
        try {
            JobStore stagingStore = JobStore.over(new JdbcJobRows(staging));
            job = stagingStore.insert(
                    new JobSubmission("shared-work", "{\"orphan\":true}", 0, 3, null), now);
            List<Job> stolen = stagingStore.claim("instance-doomed", 1, visibilityTimeout, now);
            assertThat(stolen).extracting(Job::id).containsExactly(job.id());
        } finally {
            staging.close();
        }

        Instance survivor = startInstance("instance-survivor", visibilityTimeout);

        // No coordination or failover protocol is needed. The surviving instance's sweeper notices
        // the lapsed lease and puts the job back.
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(survivor.store().find(job.id()).orElseThrow().state())
                    .isEqualTo(JobState.COMPLETED);
            assertThat(executions.get(job.id())).containsExactly("instance-survivor");
        });
        assertThat(survivor.store().find(job.id()).orElseThrow().attempt()).isEqualTo(2);
    }

    @Test
    @DisplayName("priority ordering holds across instances and within each instance")
    void priorityHoldsAcrossInstances() {
        // Load the whole backlog before anything is running, so no instance can get a head start
        // on the low-priority jobs and make the ordering claim untestable.
        HikariDataSource loader = PostgresTestSupport.pool(POSTGRES, 2);
        List<UUID> urgent = new ArrayList<>();
        try {
            JobStore store = JobStore.over(new JdbcJobRows(loader));
            Instant now = Instant.now();
            for (int i = 0; i < 40; i++) {
                store.insert(new JobSubmission("shared-work", "bulk-" + i, 0, 3, null), now);
            }
            for (int i = 0; i < 4; i++) {
                urgent.add(store.insert(
                        new JobSubmission("shared-work", "urgent-" + i, 100, 3, null), now).id());
            }
        } finally {
            loader.close();
        }

        Instance alpha = startInstance("instance-alpha", Duration.ofMinutes(5));
        startInstance("instance-beta", Duration.ofMinutes(5));

        await().atMost(Duration.ofSeconds(90)).untilAsserted(() ->
                assertThat(alpha.store().countsByState().get(JobState.COMPLETED)).isEqualTo(44));

        // Two instances claiming batches of four means the first claims cover the top eight rows
        // by priority. The four urgent jobs are in there, so they start well before the bulk of
        // the backlog even though they were queued last.
        assertThat(executionOrder).hasSize(44);
        assertThat(executionOrder.subList(0, 12))
                .contains("urgent-0", "urgent-1", "urgent-2", "urgent-3");
        assertThat(executions).hasSize(44);
        assertThat(executions.keySet()).containsAll(urgent);
        assertThat(executions.values()).allSatisfy(runners -> assertThat(runners).hasSize(1));
    }
}
