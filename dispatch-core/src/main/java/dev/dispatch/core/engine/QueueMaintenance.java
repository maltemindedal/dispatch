package dev.dispatch.core.engine;

import dev.dispatch.core.store.JobStore;
import dev.dispatch.core.store.JobStoreException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The background sweeper. Two jobs, both essential, both easy to overlook:
 *
 * <ol>
 *   <li><b>Promote due jobs.</b> SCHEDULED and FAILED rows carry a future {@code scheduledAt};
 *       moving them to PENDING when that time arrives is what actually makes delayed jobs run and
 *       retry backoff expire.</li>
 *   <li><b>Reclaim expired leases.</b> A worker that was killed mid-job leaves its row RUNNING
 *       forever. Returning rows whose visibility lease has lapsed to PENDING is the entire
 *       crash-recovery story, except that a job whose lapsed attempt was its last permitted one is
 *       dead-lettered instead of retried.</li>
 * </ol>
 *
 * <p>Every instance runs this against the shared store, and that is fine. The operations are
 * idempotent and atomic, so overlapping sweeps just find less to do.
 */
public final class QueueMaintenance implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(QueueMaintenance.class);

    private final JobStore store;
    private final QueueConfig config;
    private final QueueMetrics metrics;
    private final Clock clock;
    private final Runnable onWorkPromoted;

    private final AtomicReference<BackgroundLoop> sweeper = new AtomicReference<>();

    public QueueMaintenance(
            JobStore store,
            QueueConfig config,
            QueueMetrics metrics,
            Clock clock,
            Runnable onWorkPromoted) {
        this.store = Objects.requireNonNull(store, "store");
        this.config = Objects.requireNonNull(config, "config");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.onWorkPromoted = Objects.requireNonNull(onWorkPromoted, "onWorkPromoted");
    }

    public void start() {
        BackgroundLoop loop = new BackgroundLoop(config.workerId() + "-maintenance",
                config.maintenanceInterval(), config.maintenanceInterval(), () -> {
                    sweep();
                    return false;
                });
        // Publish before starting so a concurrent close can stop even an unstarted loop.
        if (!sweeper.compareAndSet(null, loop)) {
            throw new IllegalStateException("QueueMaintenance already started");
        }
        loop.start();
        log.debug("Maintenance sweeper started, every {}", config.maintenanceInterval());
    }

    /**
     * Runs one sweep immediately. Exposed so tests can advance the world deterministically instead
     * of waiting for the sweeper thread.
     *
     * @return promoted and reclaimed counts
     * @throws JobStoreException if either operation failed. The other can still commit.
     */
    public SweepResult sweep() {
        Instant now = clock.instant();
        int promoted;
        try {
            promoted = store.promoteDueJobs(now, config.maintenanceBatchSize());
        } catch (JobStoreException failure) {
            // Promotion and lease recovery use separate transactions. A broken promotion
            // must not strand expired leases. Honour a stop interrupt before starting more work.
            if (Thread.currentThread().isInterrupted()) {
                throw failure;
            }
            try {
                reclaim(now);
            } catch (JobStoreException second) {
                if (failure != second) {
                    failure.addSuppressed(second);
                }
            }
            throw failure;
        }
        if (promoted > 0) {
            log.debug("Promoted {} due job(s) to PENDING", promoted);
            onWorkPromoted.run();
        }
        return new SweepResult(promoted, reclaim(now));
    }

    private int reclaim(Instant now) {
        JobStore.ReclaimResult result = store.reclaimExpiredLeases(now, config.maintenanceBatchSize());
        if (result.reclaimed() > 0) {
            metrics.leasesReclaimed(result);
            log.warn("Reclaimed {} job(s) from workers that never reported back", result.reclaimed());
        }
        if (result.reclaimed() > result.deadLettered()) {
            onWorkPromoted.run();
        }
        return result.reclaimed();
    }

    @Override
    public void close() {
        BackgroundLoop loop = sweeper.getAndSet(null);
        if (loop != null) {
            loop.stop();
        }
    }

    /** @param promoted jobs moved SCHEDULED/FAILED -> PENDING
     *  @param reclaimed jobs moved RUNNING -> PENDING or DEAD after their lease expired */
    public record SweepResult(int promoted, int reclaimed) {
    }
}
