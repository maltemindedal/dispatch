package dev.dispatch.core.store.memory;

import dev.dispatch.core.job.Job;
import dev.dispatch.core.job.JobState;
import dev.dispatch.core.store.JobFilter;
import dev.dispatch.core.store.JobRows;
import dev.dispatch.core.store.JobSelection;
import dev.dispatch.core.store.JobStoreException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Job rows in a map, for tests and single-process use.
 *
 * <p>One {@link ReentrantLock} spans the whole scope. Reads see earlier writes in that
 * scope. If it throws, restore the original rows before releasing the lock.
 *
 * <p>Reads take the same lock as writes. Selections scan and sort the map, so claims
 * take O(n log n) time and compete with listings.
 */
public final class InMemoryJobRows implements JobRows {

    private final Map<UUID, Job> jobs = new HashMap<>();
    private final ReentrantLock lock = new ReentrantLock();

    @Override
    public <R> R inExclusiveScope(Function<Scope, R> work) {
        MapScope scope = new MapScope();
        lock.lock();
        try {
            return work.apply(scope);
        } catch (Throwable failure) {
            scope.rollback();
            throw failure;
        } finally {
            lock.unlock();
        }
    }

    private final class MapScope implements Scope {

        // A null value records an id absent at the first write. Keep it across later writes.
        private final Map<UUID, Job> originals = new HashMap<>();

        private void remember(UUID id) {
            if (!originals.containsKey(id)) {
                originals.put(id, jobs.get(id));
            }
        }

        private void rollback() {
            originals.forEach((id, original) -> {
                if (original == null) {
                    jobs.remove(id);
                } else {
                    jobs.put(id, original);
                }
            });
        }

        @Override
        public void insert(Job job) {
            remember(job.id());
            if (jobs.putIfAbsent(job.id(), job) != null) {
                throw new JobStoreException("A job with id " + job.id() + " already exists");
            }
        }

        @Override
        public Optional<Job> byId(UUID id) {
            // Nothing to wait for: the scope already holds the only lock there is.
            return read(id);
        }

        @Override
        public Optional<Job> read(UUID id) {
            return Optional.ofNullable(jobs.get(id));
        }

        @Override
        public List<Job> matching(JobSelection selection, Instant now, int limit) {
            // Nothing to skip: no other scope can be holding rows while this one runs.
            return jobs.values().stream()
                    .filter(job -> selection.matches(job, now))
                    .sorted(selection.comparator())
                    .limit(limit)
                    .toList();
        }

        @Override
        public void write(List<Job> updated) {
            for (Job update : updated) {
                Job stored = jobs.get(update.id());
                if (stored == null) {
                    continue;
                }
                remember(stored.id());
                // Only the transition fields are writable. A sweep can even omit the payload.
                jobs.put(stored.id(), new Job(
                        stored.id(), stored.type(), stored.payload(), stored.priority(), stored.maxRetries(),
                        update.attempt(), update.state(), update.scheduledAt(), stored.createdAt(),
                        update.updatedAt(), update.lockedUntil(), update.lockedBy(), update.leaseId(),
                        update.lastError()));
            }
        }

        @Override
        public void delete(UUID id) {
            remember(id);
            jobs.remove(id);
        }

        @Override
        public void list(JobFilter filter, Consumer<Job> visitor) {
            Stream<Job> stream = jobs.values().stream();
            if (filter.state() != null) {
                stream = stream.filter(job -> job.state() == filter.state());
            }
            if (filter.type() != null) {
                stream = stream.filter(job -> job.type().equals(filter.type()));
            }
            stream
                    .sorted(JobSelection.comparatorFor(JobSelection.LISTING_ORDER))
                    .skip(filter.offset())
                    .limit(filter.limit())
                    .forEachOrdered(visitor);
        }

        @Override
        public Map<JobState, Long> countsByState() {
            Map<JobState, Long> counts = JobState.zeroCounts();
            jobs.values().forEach(job -> counts.merge(job.state(), 1L, Long::sum));
            return counts;
        }

        @Override
        public void deleteAll() {
            jobs.keySet().forEach(this::remember);
            jobs.clear();
        }
    }
}
