package top.weixiansen574.hybridfilexfer.core.lifecycle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/** Serial cancellation followed by parallel teardown, using one monotonic deadline per phase. */
public final class BoundedShutdownCoordinator {
    private static final AtomicInteger THREAD_ID = new AtomicInteger();

    public static final class Task {
        public final String name;
        private final Runnable action;

        public Task(String name, Runnable action) {
            if (name == null || action == null) {
                throw new IllegalArgumentException("Task name and action are required");
            }
            this.name = name;
            this.action = action;
        }
    }

    public static final class ShutdownReport {
        public final List<String> timedOutTasks;
        public final List<String> failedTasks;
        public final long elapsedMs;

        private ShutdownReport(List<String> timedOut, List<String> failed, long elapsedMs) {
            this.timedOutTasks = Collections.unmodifiableList(new ArrayList<>(timedOut));
            this.failedTasks = Collections.unmodifiableList(new ArrayList<>(failed));
            this.elapsedMs = elapsedMs;
        }
    }

    public ShutdownReport shutdown(List<Task> phaseOne, List<Task> phaseTwo) {
        long started = System.nanoTime();
        List<String> timedOut = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        boolean interrupted = Thread.interrupted();
        try {
            interrupted |= runPhase(phaseOne, false, 1000L, timedOut, failed);
            interrupted |= runPhase(phaseTwo, true, 2000L, timedOut, failed);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        return new ShutdownReport(timedOut, failed,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    private static boolean runPhase(List<Task> tasks, boolean parallel, long budgetMs,
                                    List<String> timedOut, List<String> failed) {
        if (tasks.isEmpty()) {
            return false;
        }
        ThreadFactory factory = action -> {
            Thread thread = new Thread(action, "hfx-shutdown-" + THREAD_ID.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        ExecutorService executor = parallel
                ? Executors.newFixedThreadPool(tasks.size(), factory)
                : Executors.newSingleThreadExecutor(factory);
        List<Future<?>> futures = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        boolean interrupted = false;
        try {
            for (Task task : tasks) {
                futures.add(executor.submit(task.action));
            }
            for (int i = 0; i < futures.size(); i++) {
                Future<?> future = futures.get(i);
                try {
                    future.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    timedOut.add(tasks.get(i).name);
                    future.cancel(true);
                } catch (InterruptedException e) {
                    interrupted = true;
                    timedOut.add(tasks.get(i).name);
                    future.cancel(true);
                } catch (ExecutionException e) {
                    failed.add(tasks.get(i).name);
                }
            }
        } finally {
            executor.shutdownNow();
        }
        return interrupted;
    }
}
