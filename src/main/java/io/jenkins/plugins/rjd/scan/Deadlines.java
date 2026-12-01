package io.jenkins.plugins.rjd.scan;

import hudson.util.DaemonThreadFactory;
import hudson.util.NamingThreadFactory;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs tasks with bounded parallelism.
 * <ul>
 *   <li>Each task's deadline starts when its worker starts it; past it, the task is cancelled (interrupted).</li>
 *   <li>A task that ignores interruption keeps its worker. Once every worker is held by such a task, the tasks
 *       that never started fail immediately instead of waiting: nothing can run them.</li>
 *   <li>The whole batch also has a finite outer deadline.</li>
 *   <li>A gate slot is held until the task's thread really leaves it, abandoned tasks included, so callers can
 *       refuse to pile new work on top of stuck reads.</li>
 * </ul>
 */
final class Deadlines {
    record Outcome<V>(V value, Throwable error, boolean timedOut) {}

    /** No slot of the shared gate became free before the batch's wait for slots ended; the task never ran. */
    static final class NoCapacity extends Exception {
        NoCapacity() {
            super("no capacity");
        }
    }

    private static final long POLL_MILLIS = 50;
    private static final int RUNNING = 0;
    private static final int OVERDUE = 1;
    private static final int DONE = 2;

    private Deadlines() {}

    static <K, V> Map<K, Outcome<V>> run(Map<K, Callable<V>> tasks, int parallelism, long timeoutMillis, String name)
            throws InterruptedException {
        return run(tasks, parallelism, timeoutMillis, name, null, 0);
    }

    /**
     * @param gate shared slots (e.g. controller-wide reads), or null: a task takes one before its own deadline
     *     starts and gives it back when its thread leaves the task, past the deadline included
     * @param gateWaitMillis how long the whole batch may wait for slots; tasks still waiting after that fail
     *     with {@link NoCapacity} at once, instead of each waiting in turn
     */
    static <K, V> Map<K, Outcome<V>> run(
            Map<K, Callable<V>> tasks,
            int parallelism,
            long timeoutMillis,
            String name,
            java.util.concurrent.Semaphore gate,
            long gateWaitMillis)
            throws InterruptedException {
        long gateDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(gateWaitMillis);
        int workers = Math.max(1, parallelism);
        ExecutorService pool =
                Executors.newFixedThreadPool(workers, new NamingThreadFactory(new DaemonThreadFactory(), name));
        ScheduledExecutorService killer = Executors.newSingleThreadScheduledExecutor(
                new NamingThreadFactory(new DaemonThreadFactory(), name + " deadlines"));
        // a safety net, sized for one surviving worker: a stuck read must not cut short healthy ones run after it on
        // the others (when every worker is stuck, await stops waiting at once)
        long outerDeadline =
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis * (tasks.size() + 1L) + gateWaitMillis);
        // workers still running a task whose own deadline has passed
        AtomicInteger stuckWorkers = new AtomicInteger();
        Map<K, FutureTask<V>> futures = new LinkedHashMap<>();
        Map<K, java.util.concurrent.atomic.AtomicBoolean> started = new LinkedHashMap<>();
        Map<K, Outcome<V>> out = new LinkedHashMap<>();
        try {
            tasks.forEach((k, task) -> {
                AtomicReference<FutureTask<V>> self = new AtomicReference<>();
                java.util.concurrent.atomic.AtomicBoolean begun = new java.util.concurrent.atomic.AtomicBoolean();
                // RUNNING -> DONE (finished in time) or RUNNING -> OVERDUE -> DONE: one transition each, so a
                // finished task is never counted as stuck and an overdue one is uncounted exactly once
                AtomicInteger state = new AtomicInteger(RUNNING);
                FutureTask<V> f = new FutureTask<>(() -> {
                    if (gate != null
                            && !gate.tryAcquire(Math.max(0, gateDeadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                        throw new NoCapacity();
                    }
                    begun.set(true);
                    java.util.concurrent.ScheduledFuture<?> timer = null;
                    try {
                        // inside the try: if the batch is shutting down, scheduling throws and the count is undone
                        timer = killer.schedule(
                                () -> {
                                    if (state.compareAndSet(RUNNING, OVERDUE)) {
                                        stuckWorkers.incrementAndGet();
                                        self.get().cancel(true);
                                    }
                                },
                                timeoutMillis,
                                TimeUnit.MILLISECONDS);
                        return task.call();
                    } finally {
                        if (timer != null) {
                            timer.cancel(false);
                        }
                        if (!state.compareAndSet(RUNNING, DONE) && state.compareAndSet(OVERDUE, DONE)) {
                            stuckWorkers.decrementAndGet();
                        }
                        if (gate != null) {
                            gate.release(); // by the thread that took it, once, when it really leaves the task
                        }
                    }
                });
                self.set(f);
                futures.put(k, f);
                started.put(k, begun);
                pool.execute(f);
            });
            for (Map.Entry<K, FutureTask<V>> e : futures.entrySet()) {
                out.put(e.getKey(), await(e.getValue(), started.get(e.getKey()), stuckWorkers, workers, outerDeadline));
            }
        } finally {
            pool.shutdownNow();
            killer.shutdownNow();
        }
        return out;
    }

    static <V> Outcome<V> await(
            FutureTask<V> f,
            java.util.concurrent.atomic.AtomicBoolean started,
            AtomicInteger stuckWorkers,
            int workers,
            long outerDeadline)
            throws InterruptedException {
        while (true) {
            if (!started.get() && stuckWorkers.get() >= workers || System.nanoTime() >= outerDeadline) {
                // a task that never started will never run; one that already finished keeps its result (the get
                // below returns it at once, or reports the cancellation)
                f.cancel(true);
            }
            try {
                return new Outcome<>(f.get(POLL_MILLIS, TimeUnit.MILLISECONDS), null, false);
            } catch (TimeoutException x) {
                // keep waiting, re-checking whether any worker can still run it
            } catch (CancellationException x) {
                return new Outcome<>(null, null, true);
            } catch (ExecutionException x) {
                return new Outcome<>(null, x.getCause(), false);
            }
        }
    }
}
