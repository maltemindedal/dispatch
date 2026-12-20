package dev.dispatch.core.store;

import dev.dispatch.core.job.Job;
import dev.dispatch.core.job.JobState;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Storage operations for reading and updating job rows.
 *
 * <p>This is deliberately dumber than the {@link JobStore} above it. An adapter here answers
 * "hold these rows exclusively" and "write these rows back"; it decides nothing. Which rows are
 * claimable, what order they come in, when a cancel is refused, whether a worker still holds its
 * lease. {@link JobStore} owns all of that logic, stated once, so two adapters cannot disagree.
 * They used to, and did.
 *
 * <p>Two adapters exist: a map under a lock and SQL rows under {@code FOR UPDATE}. That is what
 * makes this a real seam rather than a hypothetical one.
 *
 * <h2>What an implementation must guarantee</h2>
 * <ol>
 *   <li><b>Exclusive updates.</b> A scope holds the rows returned by {@link Scope#byId}
 *       and {@link Scope#matching} against competing writes until it ends, even across
 *       processes sharing a database. Use these methods when a decision leads to a write.</li>
 *   <li><b>Observations.</b> {@link Scope#read}, {@link Scope#list} and
 *       {@link Scope#countsByState} do not promise a stable view across calls. Another
 *       transaction may commit a change between two reads in the same scope.</li>
 *   <li><b>All or nothing.</b> If the work throws, nothing it wrote is visible.</li>
 *   <li><b>One failure vocabulary.</b> Storage failures, such as a lost connection or broken
 *       schema, become {@link JobStoreException} values, whatever the underlying technology.</li>
 * </ol>
 */
public interface JobRows extends AutoCloseable {

    /**
     * Runs {@code work} as one unit. Only rows taken for update are guaranteed exclusive access.
     *
     * <p>Implementations acquire what they need, such as a lock or transaction, before the work runs
     * and release it after, committing on a normal return and discarding on a throw.
     */
    <R> R inExclusiveScope(Function<Scope, R> work);

    /**
     * The rows, for the duration of one exclusive scope. Every method is a primitive: it moves rows,
     * it never decides anything about them.
     *
     * <p>A scope is valid only inside the {@link #inExclusiveScope} call that produced it. Holding
     * one past that is a programming error, and an implementation may fail loudly rather than
     * quietly return stale rows.
     */
    interface Scope {

        /**
         * Stores a brand-new job. The caller has already built it.
         *
         * @throws JobStoreException if the id already exists. The existing job keeps its lease.
         */
        void insert(Job job);

        /**
         * Takes one row, if it exists.
         *
         * <p><b>Waits</b> for the row rather than skipping it: an operator action must answer about
         * the state a job is actually in, not report "not found" because someone else held it for a
         * moment.
         */
        Optional<Job> byId(UUID id);

        /**
         * Takes up to {@code limit} rows belonging to {@code selection} at {@code now}, in the
         * selection's order.
         *
         * <p>PostgreSQL skips rows held by another writer. H2 may return an empty batch
         * under contention. The in-memory adapter serializes whole scopes. Callers must
         * allow fewer rows than requested, even when more jobs match.
         *
         * <p>If the selection does not need payloads, the adapter may omit them. These snapshots
         * stay inside maintenance. Writing one must preserve the stored payload.
         *
         * @return the matching rows in {@code selection}'s order, possibly empty, never null
         */
        List<Job> matching(JobSelection selection, Instant now, int limit);

        /**
         * Updates existing rows by id. Missing rows are skipped. Type, payload, priority,
         * retry budget and creation time always come from the stored row.
         */
        void write(List<Job> jobs);

        /** Removes one row. */
        void delete(UUID id);

        /** Visits rows in listing order without taking them exclusively. Stop if the visitor throws. */
        void list(JobFilter filter, Consumer<Job> visitor);

        /** Reads one row without taking it exclusively. */
        Optional<Job> read(UUID id);

        /** Row count per state. Every state present; states with no rows map to zero. */
        Map<JobState, Long> countsByState();

        /** Removes every row, regardless of state. */
        void deleteAll();
    }

    @Override
    default void close() {
        // Most adapters hold nothing that needs releasing; the JDBC one does not own its DataSource.
    }
}
