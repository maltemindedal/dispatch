package dev.dispatch.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import dev.dispatch.core.job.Job;
import dev.dispatch.core.job.JobSubmission;
import dev.dispatch.core.store.JobSelection;
import dev.dispatch.core.store.JobStore;
import dev.dispatch.core.store.JobStoreException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The JDBC adapter's exclusive scope is all or nothing, and reports the failure that matters.
 *
 * <p>Changing auto-commit inside a transaction commits it. Check visibility as well as the
 * exception chain, including when a second failure prevents rollback.
 *
 * <p>Run against both JDBC databases. The shared store contract covers in-memory rollback.
 */
abstract class JdbcScopeAtomicityTest {

    /** A pooled data source over an empty, schema-initialised database. */
    protected abstract DataSource dataSource();

    private static Job newJob() {
        return Job.newJob(UUID.randomUUID(), JobSubmission.of("send-email", "{}"), Instant.now());
    }

    private boolean visible(JdbcJobRows rows, Job job) {
        Optional<Job> found = rows.inExclusiveScope(scope -> scope.read(job.id()));
        return found.isPresent();
    }

    @Test
    @DisplayName("maintenance holds rows without fetching payloads and leaves the full payload for claims")
    void maintenanceSkipsPayloads() {
        JdbcJobRows rows = new JdbcJobRows(dataSource());
        JobStore store = JobStore.over(rows);
        store.deleteAll();
        Instant now = Instant.EPOCH;
        String payload = "x".repeat(1024 * 1024);
        Job job = store.insert(JobSubmission.delayed("test", payload, Duration.ofSeconds(1), now), now);
        Instant due = now.plusSeconds(1);
        rows.inExclusiveScope(scope -> {
            Job held = scope.matching(JobSelection.DUE, due, 1).getFirst();
            assertThat(held.id()).isEqualTo(job.id());
            assertThat(held.payload() == null).as("promotion omitted the payload").isTrue();
            return null;
        });
        store.promoteDueJobs(due, 1);
        Job running = store.claim("worker", 1, Duration.ofSeconds(1), due).getFirst();
        assertThat(running.payload()).isEqualTo(payload);
        Instant expiry = running.lockedUntil();
        rows.inExclusiveScope(scope -> {
            Job held = scope.matching(JobSelection.EXPIRED_LEASE, expiry, 1).getFirst();
            assertThat(held.lease()).isEqualTo(running.lease());
            assertThat(held.payload() == null).as("reclaim omitted the payload").isTrue();
            return null;
        });
        store.reclaimExpiredLeases(expiry, 1);
        assertThat(store.find(job.id()).orElseThrow().payload()).isEqualTo(payload);
    }

    @Test
    @DisplayName("a RuntimeException inside the scope rolls the write back")
    void runtimeExceptionRollsBack() {
        JdbcJobRows rows = new JdbcJobRows(dataSource());
        Job job = newJob();

        Throwable thrown = catchThrowable(() -> rows.inExclusiveScope(scope -> {
            scope.insert(job);
            throw new IllegalStateException("boom");
        }));

        assertThat(thrown).isInstanceOf(IllegalStateException.class).hasMessage("boom");
        assertThat(visible(rows, job)).isFalse();
    }

    @Test
    @DisplayName("an Error inside the scope rolls the write back too, instead of committing it")
    void errorRollsBack() {
        JdbcJobRows rows = new JdbcJobRows(dataSource());
        Job job = newJob();

        Throwable thrown = catchThrowable(() -> rows.inExclusiveScope(scope -> {
            scope.insert(job);
            throw new AssertionError("an Error after the write, before the scope finished");
        }));

        assertThat(thrown).isInstanceOf(AssertionError.class);
        assertThat(visible(rows, job)).isFalse();
    }

    @Test
    @DisplayName("a failed commit is reported as the cause, with later failures suppressed under it")
    void failedCommitIsNotMaskedBySecondaryFailures() {
        JdbcJobRows rows = new JdbcJobRows(connectionsThatFail("commit", "setAutoCommit(true)"));

        Throwable thrown = catchThrowable(() -> rows.inExclusiveScope(scope -> {
            scope.insert(newJob());
            return null;
        }));

        assertThat(thrown).isInstanceOf(JobStoreException.class)
                .hasMessageContaining("commit failed");
        assertThat(thrown.getCause().getSuppressed())
                .extracting(Throwable::getMessage)
                .containsExactly("setAutoCommit(true) failed");
    }

    @Test
    @DisplayName("a failing rollback does not replace the exception that made it necessary")
    void failedRollbackKeepsTheOriginalFailure() {
        JdbcJobRows rows = new JdbcJobRows(
                connectionsThatFail("rollback", "abort", "setAutoCommit(true)"));

        Throwable thrown = catchThrowable(() -> rows.inExclusiveScope(scope -> {
            scope.insert(newJob());
            throw new IllegalStateException("boom");
        }));

        assertThat(thrown).isInstanceOf(IllegalStateException.class).hasMessage("boom");
        assertThat(thrown.getSuppressed()).extracting(Throwable::getMessage)
                .containsExactly("rollback failed", "abort failed");
    }

    @Test
    @DisplayName("a driver repeating the commit failure on rollback still gets an abort request")
    void repeatedRollbackFailureStillAborts() {
        SQLException lost = new SQLException("connection lost");
        SQLException abort = new SQLException("abort failed");
        JdbcJobRows rows = new JdbcJobRows(connectionsThatFail(Map.of(
                "commit", lost, "rollback", lost, "abort", abort)));
        Job job = newJob();

        Throwable thrown = catchThrowable(() -> rows.inExclusiveScope(scope -> {
            scope.insert(job);
            return null;
        }));

        assertThat(thrown).isInstanceOf(JobStoreException.class);
        assertThat(thrown.getCause()).isSameAs(lost);
        assertThat(lost.getSuppressed()).containsExactly(abort);
        assertThat(visible(new JdbcJobRows(dataSource()), job)).isFalse();
    }

    @Test
    @DisplayName("an abort that repeats the commit failure preserves the distinct rollback failure")
    void repeatedAbortFailure() {
        SQLException lost = new SQLException("connection lost");
        SQLException rollback = new SQLException("rollback failed");
        JdbcJobRows rows = new JdbcJobRows(connectionsThatFail(Map.of(
                "commit", lost, "rollback", rollback, "abort", lost)));

        Throwable thrown = catchThrowable(() -> rows.inExclusiveScope(scope -> null));

        assertThat(thrown).isInstanceOf(JobStoreException.class);
        assertThat(thrown.getCause()).isSameAs(lost);
        assertThat(lost.getSuppressed()).containsExactly(rollback);
    }

    @Test
    @DisplayName("restoring auto-commit can repeat the commit failure without hiding it")
    void repeatedRestoreFailure() {
        SQLException lost = new SQLException("connection lost");
        JdbcJobRows rows = new JdbcJobRows(connectionsThatFail(Map.of(
                "commit", lost, "setAutoCommit(true)", lost)));

        Throwable thrown = catchThrowable(() -> rows.inExclusiveScope(scope -> null));

        assertThat(thrown).isInstanceOf(JobStoreException.class);
        assertThat(thrown.getCause()).isSameAs(lost);
        assertThat(lost.getSuppressed()).isEmpty();
    }

    @Test
    @DisplayName("a failed rollback leaves no committed row and the pool can still serve writes")
    void failedRollbackDoesNotCommit() throws SQLException {
        JdbcJobRows rows = new JdbcJobRows(connectionsThatFail("rollback"));
        Job job = newJob();
        try (Connection reader = dataSource().getConnection();
                var statement = reader.prepareStatement("SELECT id FROM jobs WHERE id = ?")) {
            Throwable thrown = catchThrowable(() -> rows.inExclusiveScope(scope -> {
                scope.insert(job);
                throw new IllegalStateException("boom");
            }));

            assertThat(thrown).isInstanceOf(IllegalStateException.class).hasMessage("boom");
            // Some pools also report the aborted connection on close.
            assertThat(thrown.getSuppressed()).extracting(Throwable::getMessage)
                    .startsWith("rollback failed");
            statement.setObject(1, job.id());
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).as("failed insert visible to another connection").isFalse();
            }

            JdbcJobRows healthy = new JdbcJobRows(dataSource());
            healthy.inExclusiveScope(scope -> {
                scope.insert(job);
                return null;
            });
            assertThat(visible(healthy, job)).isTrue();
        }
    }

    /**
     * Data source whose connections throw a {@link SQLException} from the named calls
     * ({@code "commit"}, {@code "rollback"}, {@code "abort"} or {@code "setAutoCommit(true)"})
     * and otherwise behave.
     * The message is the call's name plus " failed".
     */
    private DataSource connectionsThatFail(String... failingCalls) {
        Map<String, SQLException> failures = new HashMap<>();
        for (String name : failingCalls) {
            failures.put(name, new SQLException(name + " failed"));
        }
        return connectionsThatFail(failures);
    }

    private DataSource connectionsThatFail(Map<String, SQLException> failures) {
        DataSource real = dataSource();
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    Object result = invoke(real, method, args);
                    if (!method.getName().equals("getConnection")) {
                        return result;
                    }
                    Connection connection = (Connection) result;
                    return Proxy.newProxyInstance(
                            Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                            (p, call, callArgs) -> {
                                String name = call.getName().equals("setAutoCommit")
                                        && Boolean.TRUE.equals(callArgs[0])
                                        ? "setAutoCommit(true)" : call.getName();
                                SQLException failure = failures.get(name);
                                if (failure != null) {
                                    throw failure;
                                }
                                return invoke(connection, call, callArgs);
                            });
                });
    }

    private static Object invoke(Object target, Method method, Object[] args)
            throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
