package top.weixiansen574.hybridfilexfer.core.lifecycle;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import top.weixiansen574.hybridfilexfer.core.lifecycle.BoundedShutdownCoordinator.ShutdownReport;
import top.weixiansen574.hybridfilexfer.core.lifecycle.BoundedShutdownCoordinator.Task;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BoundedShutdownCoordinatorTest {
    @Test
    public void serialFlushPrecedesParallelTeardownAndRecordsFailures() {
        List<String> order = new CopyOnWriteArrayList<>();
        CountDownLatch bothStarted = new CountDownLatch(2);
        Runnable teardown = () -> {
            assertTrue(Thread.currentThread().isDaemon());
            assertEquals(Arrays.asList("flush", "cancel"), order);
            bothStarted.countDown();
            try {
                assertTrue(bothStarted.await(500L, TimeUnit.MILLISECONDS));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        };
        ShutdownReport report = new BoundedShutdownCoordinator().shutdown(Arrays.asList(
                new Task("flush", () -> order.add("flush")),
                new Task("cancel", () -> order.add("cancel"))), Arrays.asList(
                new Task("socket", teardown), new Task("worker", teardown),
                new Task("failure", () -> { throw new IllegalStateException("injected"); })));
        assertTrue(report.timedOutTasks.isEmpty());
        assertEquals(Collections.singletonList("failure"), report.failedTasks);
        assertEquals(0L, bothStarted.getCount());
    }

    @Test
    public void tenSecondHungPhaseOneIsBoundedAndPhaseTwoStillRuns() throws Exception {
        verifyHungPhase(true);
    }

    @Test
    public void tenSecondHungPhaseTwoIsBoundedAndOtherTeardownStillRuns() throws Exception {
        verifyHungPhase(false);
    }

    private static void verifyHungPhase(boolean first) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        CountDownLatch healthy = new CountDownLatch(1);
        Task hung = new Task("hung", () -> {
            try {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (release.getCount() != 0 && System.nanoTime() < end) {
                    try {
                        release.await(10L, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignored) {
                        // Model a teardown that ignores cancellation.
                    }
                }
            } finally {
                stopped.countDown();
            }
        });
        try {
            long start = System.nanoTime();
            ShutdownReport report = new BoundedShutdownCoordinator().shutdown(
                    first ? Collections.singletonList(hung) : Collections.emptyList(),
                    first ? Collections.singletonList(new Task("healthy", healthy::countDown))
                            : Arrays.asList(hung, new Task("healthy", healthy::countDown)));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) <= 3500L);
            assertEquals(Collections.singletonList("hung"), report.timedOutTasks);
            assertEquals(0L, healthy.getCount());
            assertTrue(report.failedTasks.isEmpty());
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread.getName().startsWith("hfx-shutdown-")) {
                    assertTrue(thread.isDaemon());
                }
            }
        } finally {
            release.countDown();
            assertTrue(stopped.await(1L, TimeUnit.SECONDS));
        }
    }

    @Test
    public void preservesCallerInterruptAndStillTearsDown() {
        Thread.currentThread().interrupt();
        try {
            ShutdownReport report = new BoundedShutdownCoordinator().shutdown(
                    Collections.emptyList(), Collections.singletonList(new Task("close", () -> { })));
            assertTrue(Thread.currentThread().isInterrupted());
            assertFalse(report.elapsedMs > 3500L);
        } finally {
            Thread.interrupted();
        }
    }
}
