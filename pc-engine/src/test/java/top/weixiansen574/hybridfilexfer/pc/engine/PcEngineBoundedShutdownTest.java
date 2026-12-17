package top.weixiansen574.hybridfilexfer.pc.engine;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import top.weixiansen574.hybridfilexfer.core.ipc.IpcPayloads;
import top.weixiansen574.hybridfilexfer.pc.engine.ipc.JsonRpcDispatcher;
import top.weixiansen574.hybridfilexfer.pc.engine.ipc.LocalSocketIpcTransport;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PcEngineBoundedShutdownTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private PcEngineRuntime.EngineConfig config() throws Exception {
        PcEngineRuntime.EngineConfig config = new PcEngineRuntime.EngineConfig();
        config.trustedPeersPath = temporary.newFolder().toPath().resolve("peers.json");
        config.qrTempDir = temporary.newFolder().toPath();
        config.enableMdns = false;
        return config;
    }

    @Test
    public void healthyShutdownAndSocketTerminationAreBoundedAndIdempotent() throws Exception {
        try (PcEngineRuntime runtime = new PcEngineRuntime(config());
             LocalSocketIpcTransport transport = new LocalSocketIpcTransport(
                     new JsonRpcDispatcher(runtime, null), "tcp://127.0.0.1:0", null,
                     temporary.newFolder().toPath().resolve("ipc.json"))) {
            transport.start();
            assertFalse(transport.awaitTermination(20L));
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread.getName().equals("hfx-ipc-accept")) {
                    assertTrue(thread.isDaemon());
                }
            }
            runtime.setShutdownHandler(transport::close);
            long start = System.nanoTime();
            assertTrue(runtime.shutdown().ok);
            assertTrue(transport.awaitTermination(500L));
            assertTrue(runtime.shutdown().ok);
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) <= 3500L);
        }
        assertNoNonDaemonBusinessThreads();
    }

    @Test
    public void hungCancellationAndTeardownRemainBounded() throws Exception {
        for (boolean phaseOne : new boolean[] {true, false}) {
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch stopped = new CountDownLatch(1);
            Runnable hung = () -> {
                try {
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
                    while (release.getCount() != 0 && System.nanoTime() < end) {
                        try { release.await(10L, TimeUnit.MILLISECONDS); }
                        catch (InterruptedException ignored) { }
                    }
                } finally { stopped.countDown(); }
            };
            try (PcEngineRuntime runtime = new PcEngineRuntime(config()) {
                @Override public IpcPayloads.OkResult cancelPairing() {
                    if (phaseOne) { hung.run(); }
                    return super.cancelPairing();
                }
            }) {
                if (!phaseOne) { runtime.setShutdownHandler(hung); }
                long start = System.nanoTime();
                assertTrue(runtime.shutdown().ok);
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) <= 3500L);
                assertNoNonDaemonBusinessThreads();
            } finally {
                release.countDown();
                assertTrue(stopped.await(1L, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    public void ciL0ThreadAndNaturalExitSourceGuards() throws Exception {
        Path root = Paths.get("..").toAbsolutePath().normalize();
        for (String relative : new String[] {
                "pc-engine/src/main/java/top/weixiansen574/hybridfilexfer/pc/engine",
                "HybridFileXfer-Android/app/src/main/java/top/weixiansen574/hybridfilexfer/engine"}) {
            try (java.util.stream.Stream<Path> paths = Files.walk(root.resolve(relative))) {
                for (Path path : (Iterable<Path>) paths.filter(p -> p.toString().endsWith(".java"))::iterator) {
                    String source = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
                    assertFalse(path.toString(), source.matches("(?s).*setDaemon\\s*\\(\\s*false\\s*\\).*"));
                    assertFalse(path.toString(), source.contains("Executors.newSingleThreadExecutor()"));
                    assertFalse(path.toString(), source.matches(
                            "(?s).*Executors\\.newFixedThreadPool\\(\\s*\\w+\\s*\\)\\s*;.*"));
                }
            }
        }
        for (String relative : new String[] {
                "pc-engine/src/main/java/top/weixiansen574/hybridfilexfer/pc/engine/PcEngineMain.java",
                "pc-shell/src/main/java/top/weixiansen574/hybridfilexfer/Main.java"}) {
            String source = new String(Files.readAllBytes(root.resolve(relative)), StandardCharsets.UTF_8);
            assertFalse(source.contains("System.exit(0)"));
            assertTrue(source.matches("(?s).*if \\(exitCode != 0\\) \\{\\s*System\\.exit\\(exitCode\\);.*"));
        }
    }

    private static void assertNoNonDaemonBusinessThreads() {
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith("hfx-")) {
                assertTrue(thread.getName(), thread.isDaemon());
            }
        }
    }
}
