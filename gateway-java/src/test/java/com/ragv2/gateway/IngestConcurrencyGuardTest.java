package com.ragv2.gateway;

import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.service.IngestConcurrencyGuard;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class IngestConcurrencyGuardTest {

    /** Polls until the thread is parked inside semaphore acquisition (no fixed sleeps). */
    private static void awaitWaiting(Thread thread) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (thread.getState() == Thread.State.WAITING) {
                return;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("Thread " + thread.getName() + " never reached WAITING; state=" + thread.getState());
    }

    private static LimitsProperties limits(int maxConcurrent) {
        return new LimitsProperties(4000, 65536, 22020096, 100, maxConcurrent, 60, 10, 30);
    }

    @Test
    void tryAcquireHonorsMaxTwoSemantics() {
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(2));
        assertThat(guard.tryAcquire()).isTrue();
        assertThat(guard.tryAcquire()).isTrue();
        assertThat(guard.tryAcquire()).isFalse();

        guard.release();
        assertThat(guard.tryAcquire()).isTrue();
        assertThat(guard.tryAcquire()).isFalse();

        guard.release();
        guard.release();
        assertThat(guard.tryAcquire()).isTrue();
        guard.release();
    }

    @Test
    void acquireBlocksUntilReleaseThenHoldsPermit() throws Exception {
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(1));
        assertThat(guard.tryAcquire()).isTrue();
        assertThat(guard.tryAcquire()).isFalse();

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch acquired = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            started.countDown();
            try {
                guard.acquire();
                acquired.countDown();
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "guard-test-waiter");
        waiter.start();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        // Still blocked while the permit is held.
        assertThat(acquired.await(250, TimeUnit.MILLISECONDS)).isFalse();
        assertThat(waiter.isAlive()).isTrue();

        guard.release();
        assertThat(acquired.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(failure.get()).isNull();
        // The waiter now holds the only permit.
        assertThat(guard.tryAcquire()).isFalse();

        guard.release();
        assertThat(guard.tryAcquire()).isTrue();
        guard.release();
        waiter.join(5000);
        assertThat(waiter.isAlive()).isFalse();
    }

    @Test
    void acquireWaitersAreGrantedPermitsInFifoOrder() throws Exception {
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(1));
        assertThat(guard.tryAcquire()).isTrue();

        List<String> order = new CopyOnWriteArrayList<>();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        Thread first = new Thread(() -> {
            firstStarted.countDown();
            try {
                guard.acquire();
                order.add("first");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "guard-test-first");
        Thread second = new Thread(() -> {
            secondStarted.countDown();
            try {
                guard.acquire();
                order.add("second");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "guard-test-second");

        first.start();
        assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
        awaitWaiting(first);
        second.start();
        assertThat(secondStarted.await(5, TimeUnit.SECONDS)).isTrue();
        awaitWaiting(second);

        guard.release();
        // First waiter takes the permit; second still blocked.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (order.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(order).containsExactly("first");
        assertThat(guard.tryAcquire()).isFalse();

        guard.release();
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (order.size() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(order).containsExactly("first", "second");

        guard.release();
        first.join(5000);
        second.join(5000);
        assertThat(first.isAlive()).isFalse();
        assertThat(second.isAlive()).isFalse();
    }

    @Test
    void interruptedAcquireThrowsAndDoesNotLeakPermit() throws Exception {
        IngestConcurrencyGuard guard = new IngestConcurrencyGuard(limits(1));
        assertThat(guard.tryAcquire()).isTrue();

        CountDownLatch started = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);
        Thread waiter = new Thread(() -> {
            started.countDown();
            try {
                guard.acquire();
            } catch (InterruptedException e) {
                interrupted.set(true);
            }
        }, "guard-test-interrupted");
        waiter.start();
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        awaitWaiting(waiter);
        waiter.interrupt();
        waiter.join(5000);

        assertThat(waiter.isAlive()).isFalse();
        assertThat(interrupted.get()).isTrue();
        guard.release();
        assertThat(guard.tryAcquire()).isTrue();
        guard.release();
    }
}
