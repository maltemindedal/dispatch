package dev.dispatch.core.engine;

import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * One permit per job in flight. A cycle waits for room for at least one job, then takes
 * up to a batch in one step. The pool owns the decision to stop claiming. Shutdown wakes
 * every waiter so a manual caller need not wait for a running handler to finish.
 *
 * <p>Every reserved permit comes back through {@link #release}, either from the cycle
 * itself or from a worker. Waking a waiter never adds permits.
 */
final class ClaimCapacity {

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final BooleanSupplier mayClaim;
    private int available;

    ClaimCapacity(int concurrency, BooleanSupplier mayClaim) {
        if (concurrency < 1) {
            throw new IllegalArgumentException("concurrency must be >= 1: " + concurrency);
        }
        this.available = concurrency;
        this.mayClaim = mayClaim;
    }

    /** Returns zero if the pool stopped. Interruption while waiting takes no permits. */
    int reserve(int maxBatch) throws InterruptedException {
        if (maxBatch < 1) {
            throw new IllegalArgumentException("maxBatch must be >= 1: " + maxBatch);
        }
        lock.lockInterruptibly();
        try {
            while (available == 0 && mayClaim.getAsBoolean()) {
                changed.await();
            }
            if (!mayClaim.getAsBoolean()) {
                return 0;
            }
            int taken = Math.min(maxBatch, available);
            available -= taken;
            return taken;
        } finally {
            lock.unlock();
        }
    }

    /** Returns unused or finished permits. */
    void release(int n) {
        if (n < 0) {
            throw new IllegalArgumentException("cannot release a negative permit count: " + n);
        }
        if (n == 0) {
            return;
        }
        lock.lock();
        try {
            available += n;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** Called after the pool publishes STOPPING. The lock closes the gap between check and wait. */
    void wakeWaiters() {
        lock.lock();
        try {
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    int available() {
        lock.lock();
        try {
            return available;
        } finally {
            lock.unlock();
        }
    }
}
