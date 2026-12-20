package dev.dispatch.core.engine;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A daemon platform thread that runs one cycle over and over. It is the one place the engine
 * decides what a background thread does with a failure. Any {@link Throwable} from a cycle,
 * {@link Error} included, is logged and the loop parks one interval before the next cycle. If it
 * ended the thread, the queue would go on reporting itself running while nothing was claimed or
 * swept again. An {@link InterruptedException}, or {@link #stop}, ends the loop.
 */
final class BackgroundLoop {

    private static final Logger log = LoggerFactory.getLogger(BackgroundLoop.class);

    /** One pass of the loop. */
    @FunctionalInterface
    interface Cycle {
        /** @return true when there was work, so the next cycle runs at once without parking */
        boolean run() throws InterruptedException;
    }

    private final Thread thread;
    // A store call can park the same thread. Keep work notifications separate from its park permit.
    private final Semaphore wakeUps = new Semaphore(0);
    private volatile boolean running = true;

    /**
     * Builds the loop without starting its thread, so the owner can publish the loop to the
     * threads that wake or stop it before the first cycle runs.
     *
     * @param initialDelay how long to park before the first cycle
     * @param interval how long to park after a cycle that found no work, or that failed
     */
    BackgroundLoop(String threadName, Duration initialDelay, Duration interval, Cycle cycle) {
        // TimeUnit saturates at Long.MAX_VALUE when a duration is too long for nanoseconds.
        long initialDelayNanos = TimeUnit.NANOSECONDS.convert(initialDelay);
        long intervalNanos = TimeUnit.NANOSECONDS.convert(interval);
        thread = new Thread(() -> loop(cycle, initialDelayNanos, intervalNanos), threadName);
        thread.setDaemon(true);
    }

    void start() {
        thread.start();
    }

    private void loop(Cycle cycle, long initialDelayNanos, long intervalNanos) {
        log.debug("{} running", thread.getName());
        delay(initialDelayNanos);
        while (running && !Thread.currentThread().isInterrupted()) {
            // This cycle covers all earlier signals. Keep any that arrive during the call.
            wakeUps.drainPermits();
            try {
                if (!cycle.run() && running) {
                    wakeUps.tryAcquire(intervalNanos, TimeUnit.NANOSECONDS);
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable failure) {
                log.error("{} hit an unexpected error; backing off", thread.getName(), failure);
                delay(intervalNanos);
            }
        }
        log.debug("{} stopped", thread.getName());
    }

    // Only stop can shorten the initial delay or a failed cycle's backoff. A driver may
    // have cleared the stop interrupt, so check the flag before going to sleep.
    private void delay(long nanos) {
        if (running) {
            try {
                TimeUnit.NANOSECONDS.sleep(nanos);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Wake an idle poll or request another cycle if a claim is still in progress. */
    void wake() {
        if (wakeUps.availablePermits() == 0) {
            wakeUps.release();
        }
    }

    /**
     * Ends the loop and interrupts a blocked or parked cycle. It does not wait for the thread.
     * A loop stopped before {@link #start} runs no cycle. Idempotent.
     */
    void stop() {
        running = false;
        thread.interrupt();
    }

    /** Waits up to {@code timeout} for a stopped loop's thread to end. */
    void awaitStopped(Duration timeout) {
        try {
            thread.join(timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
