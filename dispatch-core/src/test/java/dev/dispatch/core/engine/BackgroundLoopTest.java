package dev.dispatch.core.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.dispatch.core.store.JobStoreException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Background loop signals")
class BackgroundLoopTest {

    private static final Duration LONG_INTERVAL = Duration.ofHours(1);
    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    @Test
    @DisplayName("a wait inside an empty claim cannot consume a pending work notification")
    void wakeDuringClaim() throws InterruptedException {
        CountDownLatch claiming = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch nextClaim = new CountDownLatch(1);
        BackgroundLoop loop = new BackgroundLoop("claim", Duration.ZERO, LONG_INTERVAL, () -> {
            if (claiming.getCount() == 0) {
                nextClaim.countDown();
                return false;
            }
            claiming.countDown();
            release.await();
            // The driver or pool can use the thread's park permit before the claim returns.
            LockSupport.parkNanos(1);
            return false;
        });
        loop.start();
        try {
            assertThat(claiming.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            loop.wake();
            release.countDown();
            assertThat(nextClaim.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
        } finally {
            loop.stop();
            loop.awaitStopped(TIMEOUT);
        }
    }

    @Test
    @DisplayName("new submissions cannot shorten the delay after a failed claim")
    void wakeDuringBackoff() throws InterruptedException {
        Duration interval = Duration.ofMillis(150);
        AtomicLong failedAt = new AtomicLong();
        AtomicLong retriedAt = new AtomicLong();
        CountDownLatch retry = new CountDownLatch(1);
        BackgroundLoop loop = new BackgroundLoop("backoff", Duration.ZERO, interval, () -> {
            if (failedAt.compareAndSet(0, System.nanoTime())) {
                throw new JobStoreException("simulated failure");
            }
            retriedAt.compareAndSet(0, System.nanoTime());
            retry.countDown();
            return false;
        });
        loop.start();
        try {
            long start = System.nanoTime();
            while (!retry.await(5, TimeUnit.MILLISECONDS) && System.nanoTime() - start < TIMEOUT.toNanos()) {
                loop.wake();
            }
            assertThat(retry.getCount()).isZero();
            assertThat(Duration.ofNanos(retriedAt.get() - failedAt.get())).isGreaterThanOrEqualTo(interval);
        } finally {
            loop.stop();
            loop.awaitStopped(TIMEOUT);
        }
    }

    @Test
    @DisplayName("a store that clears the stop interrupt cannot send the loop back to sleep")
    void stopDuringClaim() throws InterruptedException {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        BackgroundLoop loop = new BackgroundLoop("stop", Duration.ZERO, LONG_INTERVAL, () -> {
            worker.set(Thread.currentThread());
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException stopped) {
                // Simulate a driver that handles interruption and returns an empty result.
                LockSupport.parkNanos(1);
            }
            return false;
        });
        loop.start();
        try {
            assertThat(entered.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
            loop.stop();
            loop.awaitStopped(TIMEOUT);
            assertThat(worker.get().isAlive()).isFalse();
        } finally {
            loop.stop();
            loop.awaitStopped(TIMEOUT);
        }
    }
}
