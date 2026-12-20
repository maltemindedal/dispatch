package dev.dispatch.core.engine;

import dev.dispatch.core.store.JobStore;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Counters for what this process has done since it started.
 *
 * <p>Scope matters when reading these: they are per-instance and reset on restart, unlike the
 * queue depths in {@link dev.dispatch.core.store.JobStore#countsByState()}, which come from shared
 * storage and describe the whole cluster. {@link QueueStats} carries both and labels which is which.
 */
public final class QueueMetrics {

    /** Starts every counter at zero. */
    public QueueMetrics() {}

    private final LongAdder submitted = new LongAdder();
    private final LongAdder claimed = new LongAdder();
    private final LongAdder succeeded = new LongAdder();
    private final LongAdder failedAttempts = new LongAdder();
    private final LongAdder retriesScheduled = new LongAdder();
    private final LongAdder deadLettered = new LongAdder();
    private final LongAdder leasesReclaimed = new LongAdder();
    private final LongAdder leasesLost = new LongAdder();
    private final AtomicInteger inFlight = new AtomicInteger();

    private final ReentrantLock timing = new ReentrantLock();
    private long runsFinished;
    private double meanMillis;

    void jobSubmitted() {
        submitted.increment();
    }

    void jobsClaimed(int count) {
        claimed.add(count);
    }

    void jobStarted() {
        inFlight.incrementAndGet();
    }

    /**
     * A run of the handler ended, however it ended. Time and count go in together, so the mean
     * over them stays a mean even for runs whose result could not be recorded (a lost lease).
     */
    void jobFinished(Duration elapsed) {
        inFlight.decrementAndGet();
        double millis = elapsed.getSeconds() * 1_000.0 + elapsed.getNano() / 1_000_000.0;
        timing.lock();
        try {
            // Update the mean directly. Total nanoseconds across all workers can overflow.
            runsFinished++;
            meanMillis += (millis - meanMillis) / runsFinished;
        } finally {
            timing.unlock();
        }
    }

    void jobSucceeded() {
        succeeded.increment();
    }

    void attemptFailed() {
        failedAttempts.increment();
    }

    void retryScheduled() {
        retriesScheduled.increment();
    }

    void jobDeadLettered() {
        deadLettered.increment();
    }

    void leasesReclaimed(JobStore.ReclaimResult result) {
        leasesReclaimed.add(result.reclaimed());
        deadLettered.add(result.deadLettered());
    }

    /** A result could not be recorded because another worker had taken the job over. */
    void leaseLost() {
        leasesLost.increment();
    }

    public long submitted() {
        return submitted.sum();
    }

    public long claimed() {
        return claimed.sum();
    }

    public long succeeded() {
        return succeeded.sum();
    }

    public long failedAttempts() {
        return failedAttempts.sum();
    }

    public long retriesScheduled() {
        return retriesScheduled.sum();
    }

    public long deadLettered() {
        return deadLettered.sum();
    }

    public long leasesReclaimed() {
        return leasesReclaimed.sum();
    }

    public long leasesLost() {
        return leasesLost.sum();
    }

    public int inFlight() {
        return inFlight.get();
    }

    /** Sample each counter once. Workers may keep updating the live counters during this read. */
    public Snapshot snapshot() {
        return new Snapshot(submitted(), claimed(), succeeded(), failedAttempts(), retriesScheduled(),
                deadLettered(), leasesReclaimed(), leasesLost(), inFlight(), averageExecutionMillis());
    }

    /** The instance values in one report. Derive the rate from the counts in that report. */
    public record Snapshot(
            long submitted,
            long claimed,
            long succeeded,
            long failedAttempts,
            long retriesScheduled,
            long deadLettered,
            long leasesReclaimed,
            long leasesLost,
            int inFlight,
            double averageExecutionMillis) {

        /** Each retry counts as another attempt. */
        public long attemptsFinished() {
            return succeeded + failedAttempts;
        }

        /** Two failures followed by one success give a failure rate of two thirds. */
        public double failureRate() {
            long total = attemptsFinished();
            return total == 0 ? 0.0 : (double) failedAttempts / total;
        }
    }

    /**
     * Mean wall time of a run: from the start of the attempt until its outcome was recorded (or
     * failed to be), so it includes the store round trip and not just the handler. Averaged over
     * every run that finished, whether or not its result was recorded.
     */
    public double averageExecutionMillis() {
        timing.lock();
        try {
            return meanMillis;
        } finally {
            timing.unlock();
        }
    }
}
