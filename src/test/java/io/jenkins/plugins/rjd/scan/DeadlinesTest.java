package io.jenkins.plugins.rjd.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DeadlinesTest {
    /** Each task's deadline starts when its worker starts. */
    @Test
    void secondParallelTaskPastItsOwnDeadlineTimesOut() throws Exception {
        Map<String, Callable<String>> tasks = new LinkedHashMap<>();
        tasks.put("a", () -> {
            Thread.sleep(900);
            return "a";
        });
        tasks.put("b", () -> {
            Thread.sleep(1600);
            return "b";
        });
        long start = System.nanoTime();
        Map<String, Deadlines.Outcome<String>> out = Deadlines.run(tasks, 2, 1000, "test");
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertEquals("a", out.get("a").value());
        assertFalse(out.get("a").timedOut());
        assertTrue(out.get("b").timedOut(), "b ran 1.6s against a 1s deadline");
        assertTrue(elapsedMs < 1500, "did not wait for b to finish: " + elapsedMs + " ms");
    }

    /** A stuck read leaves one worker: the healthy reads all run on it, each within its own deadline. */
    @Test
    void healthyReadsFinishBehindAStuckOne() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Map<String, Callable<String>> tasks = new LinkedHashMap<>();
        tasks.put("stuck", () -> {
            while (true) {
                try {
                    if (release.await(10, TimeUnit.SECONDS)) {
                        return "released";
                    }
                } catch (InterruptedException ignored) {
                    // ignores interruption on purpose
                }
            }
        });
        for (int i = 0; i < 9; i++) {
            tasks.put("healthy" + i, () -> {
                Thread.sleep(250);
                return "ok";
            });
        }
        try {
            Map<String, Deadlines.Outcome<String>> out = Deadlines.run(tasks, 2, 300, "test");
            assertTrue(out.get("stuck").timedOut());
            for (int i = 0; i < 9; i++) {
                assertEquals("ok", out.get("healthy" + i).value(), "healthy" + i);
            }
        } finally {
            release.countDown();
        }
    }

    /** A task ignoring interruption cannot block the batch; queued work is cancelled. */
    @Test
    void stuckTaskCannotBlockTheBatch() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger secondRan = new AtomicInteger();
        java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(1); // held while a task runs
        Map<String, Callable<String>> tasks = new LinkedHashMap<>();
        tasks.put("stuck", () -> {
            while (true) {
                try {
                    if (release.await(10, TimeUnit.SECONDS)) {
                        return "released";
                    }
                } catch (InterruptedException ignored) {
                    // ignores interruption on purpose
                }
            }
        });
        for (int i = 0; i < 50; i++) { // The wait must not grow with the queue length
            tasks.put("queued" + i, () -> {
                secondRan.incrementAndGet();
                return "queued";
            });
        }
        long start = System.nanoTime();
        Map<String, Deadlines.Outcome<String>> out = Deadlines.run(tasks, 1, 300, "test", gate, 0);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        try {
            assertTrue(elapsedMs < 2000, "outer deadline bounded the batch: " + elapsedMs + " ms");
            assertTrue(out.get("stuck").timedOut());
            assertTrue(out.get("queued0").timedOut(), "never started: cancelled and reported");
            assertTrue(out.get("queued49").timedOut());
            assertEquals(0, gate.availablePermits(), "the stuck read still holds its slot");
        } finally {
            release.countDown();
        }
        for (int i = 0; i < 50 && gate.availablePermits() == 0; i++) {
            Thread.sleep(20);
        }
        assertEquals(1, gate.availablePermits(), "given back once its thread ends");
        assertEquals(0, secondRan.get(), "cancelled work never runs");
    }

    /** A batch outlasting the timeout, made of reads that each finish in time, never times out. */
    @Test
    void finishedReadsAreNeverCountedAsStuck() throws Exception {
        Map<String, Callable<String>> tasks = new LinkedHashMap<>();
        for (int i = 0; i < 400; i++) {
            tasks.put("r" + i, () -> {
                Thread.sleep(3);
                return "ok";
            });
        }
        Map<String, Deadlines.Outcome<String>> out = Deadlines.run(tasks, 4, 100, "test");
        assertEquals(
                0, out.values().stream().filter(Deadlines.Outcome::timedOut).count());
    }

    @Test
    void errorsAreReported() throws Exception {
        Map<String, Callable<String>> tasks = Map.of("x", () -> {
            throw new IllegalStateException("boom");
        });
        Deadlines.Outcome<String> o = Deadlines.run(tasks, 1, 1000, "test").get("x");
        assertEquals("boom", o.error().getMessage());
    }

    /** A slot is held per read and given back when that read ends, never twice. */
    @Test
    void gateSlotsFollowEachRead() throws Exception {
        java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(2);
        java.util.concurrent.CountDownLatch slow = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch fastDone = new java.util.concurrent.CountDownLatch(1);
        Map<String, java.util.concurrent.Callable<String>> first = new java.util.LinkedHashMap<>();
        first.put("fast", () -> "fast");
        first.put("slow", () -> {
            slow.await();
            return "slow";
        });
        Thread a = new Thread(() -> {
            try {
                Deadlines.run(first, 2, 30_000, "a", gate, 1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        a.start();
        for (int i = 0; i < 100 && gate.availablePermits() != 1; i++) {
            Thread.sleep(20); // the fast read ended and gave its slot back while the slow one holds its own
        }
        assertEquals(1, gate.availablePermits());
        Map<String, Deadlines.Outcome<String>> other = Deadlines.run(Map.of("b", () -> "b"), 1, 1000, "b", gate, 1000);
        assertEquals("b", other.get("b").value(), "another batch used the slot freed by the finished read");
        // no slot at all: refused after one bounded wait, never started
        Map<String, Deadlines.Outcome<String>> none = Deadlines.run(
                Map.of("c", () -> "c", "d", () -> "d"), 2, 1000, "c", new java.util.concurrent.Semaphore(0), 200);
        assertTrue(none.values().stream().allMatch(o -> o.error() instanceof Deadlines.NoCapacity), none.toString());
        slow.countDown();
        a.join(10_000);
        assertEquals(2, gate.availablePermits(), "every slot given back exactly once");
    }

    /** A read that already finished is collected, even once the batch deadline passed. */
    @Test
    void finishedReadIsNotDiscardedAtTheDeadline() throws Exception {
        java.util.concurrent.FutureTask<String> done = new java.util.concurrent.FutureTask<>(() -> "read OK");
        done.run();
        Deadlines.Outcome<String> o = Deadlines.await(
                done,
                new java.util.concurrent.atomic.AtomicBoolean(true),
                new AtomicInteger(),
                1,
                System.nanoTime() - 1);
        assertEquals("read OK", o.value());
        assertTrue(!o.timedOut());
    }
}
