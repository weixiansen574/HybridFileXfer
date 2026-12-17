package top.weixiansen574.hybridfilexfer.pc.engine.discovery;

import com.google.gson.JsonObject;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import top.weixiansen574.hybridfilexfer.core.ipc.IpcDtos;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcJson;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcResponse;
import top.weixiansen574.hybridfilexfer.pc.engine.PcEngineMain;
import top.weixiansen574.hybridfilexfer.pc.engine.PcEngineRuntime;
import top.weixiansen574.hybridfilexfer.pc.engine.ipc.JsonRpcDispatcher;
import top.weixiansen574.hybridfilexfer.pc.engine.ipc.StdioIpcTransport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression suite for P0-BUG-01:
 * verifies that Scheme B mDNS-enabled {@code hfx-engine --ipc=stdio} subprocesses terminate
 * deterministically within {@code <= 3500ms} with {@code exitCode == 0} on both
 * {@code engine.shutdown} and raw {@code stdin} EOF, leaving zero OS file locks on the engine JAR,
 * and that {@link MdnsManager#close()} closes bindings in parallel with a bounded timeout.
 */
public class MdnsExitRegressionTest {

    private static final long MAX_EXIT_WAIT_MS = 3500L;

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    @Test
    public void testMdnsManagerCloseRunsInParallelWithBoundedTimeout() throws Exception {
        NicSelector selector = new NicSelector();
        List<NicSelector.RawNic> rawNics = Arrays.asList(
                new NicSelector.RawNic("usb0", "USB NCM Host Device",
                        (Inet4Address) InetAddress.getByName("10.94.81.203"), 24, true, false, false, false),
                new NicSelector.RawNic("eth0", "Realtek 2.5GbE",
                        (Inet4Address) InetAddress.getByName("192.168.50.10"), 24, true, false, false, false),
                new NicSelector.RawNic("wlan0", "Intel Wi-Fi 7 BE200",
                        (Inet4Address) InetAddress.getByName("192.168.50.236"), 24, true, false, false, false)
        );
        List<IpcDtos.NicInfo> cleaned = selector.select(rawNics);
        assertEquals(3, cleaned.size());

        CountDownLatch allClosesStarted = new CountDownLatch(3);
        CountDownLatch unblockStuckCloses = new CountDownLatch(1);
        MdnsManager.MdnsBindingFactory slowFactory = (nic, hostName, sink) -> new MdnsManager.MdnsNicBinding() {
            @Override
            public String getBoundIp() {
                return nic.ip;
            }

            @Override
            public void close() {
                allClosesStarted.countDown();
                try {
                    unblockStuckCloses.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };

        Path storeFile = tempFolder.newFolder("parallel_close_store").toPath().resolve("trusted_peers.json");
        TrustedPeerStore peerStore = new TrustedPeerStore(storeFile);

        long startMs;
        long elapsedMs;
        try {
            MdnsManager mdns = new MdnsManager(selector, peerStore, "OMEN", slowFactory, 400L);
            mdns.start();
            mdns.refreshBindings(cleaned);
            assertEquals(3, mdns.getBoundNicCount());

            startMs = System.currentTimeMillis();
            mdns.close();
            elapsedMs = System.currentTimeMillis() - startMs;

            assertTrue("All 3 binding close() calls should have started in parallel",
                    allClosesStarted.await(1, TimeUnit.SECONDS));
            assertTrue("MdnsManager.close() must return near bounded timeout (400ms), took " + elapsedMs + "ms",
                    elapsedMs < 1800L);
            assertEquals(0, mdns.getBoundNicCount());
        } finally {
            unblockStuckCloses.countDown();
        }
    }

    @Test
    public void testRealJmDnsStdioProcessExitsOnShutdownWithin5sAndReleasesJarLock() throws Exception {
        runSubprocessRealMdnsExitCheck("shutdown", true, false);
    }

    @Test
    public void testRealJmDnsStdioProcessExitsOnStdinEofWithin5sAndReleasesJarLock() throws Exception {
        runSubprocessRealMdnsExitCheck("stdin_eof", false, false);
    }

    @Test
    public void testSchemeBTcpShutdownExitsNaturallyWithin3500ms() throws Exception {
        runSubprocessRealMdnsExitCheck("tcp_shutdown", true, true);
    }

    @Test
    public void testSchemeBTcpStdinEofExitsNaturallyWithin3500ms() throws Exception {
        runSubprocessRealMdnsExitCheck("tcp_eof", false, true);
    }

    private void runSubprocessRealMdnsExitCheck(String label, boolean sendShutdownRpc, boolean tcp) throws Exception {
        runSubprocessRealMdnsExitCheck(label, sendShutdownRpc, tcp, false);
    }

    @Test
    public void activeRuntimeExitsNaturallyOnShutdownAndReleasesJar() throws Exception {
        runSubprocessRealMdnsExitCheck("active_shutdown", true, false, true);
    }

    @Test
    public void activeRuntimeExitsNaturallyOnEofAndReleasesJar() throws Exception {
        runSubprocessRealMdnsExitCheck("active_eof", false, false, true);
    }

    /** Runs the production runtime and UDP binding, then returns naturally from main. */
    public static final class ActiveRuntimeChild {
        public static void main(String[] args) throws Exception {
            PcEngineMain.EngineArgs parsed = PcEngineMain.EngineArgs.parse(args);
            PcEngineRuntime.EngineConfig config = new PcEngineRuntime.EngineConfig();
            config.trustedPeersPath = parsed.trustedPeersPath;
            config.qrTempDir = parsed.qrTempDir;
            try (PcEngineRuntime runtime = new PcEngineRuntime(config)) {
                int boundNicCount = runtime.getMdnsManager().getBoundNicCount();
                if (boundNicCount < 1) {
                    throw new IllegalStateException("Expected at least one real UDP mDNS binding");
                }
                boolean active = false;
                for (Thread thread : Thread.getAllStackTraces().keySet()) {
                    if (thread.getName().startsWith("hfx-mdns-") && thread.isAlive() && thread.isDaemon()) {
                        active = true;
                    }
                }
                if (!active) {
                    throw new IllegalStateException("Expected active hfx-mdns daemon receiver");
                }
                System.err.println("ACTIVE_MDNS boundNicCount=" + boundNicCount + " daemonAlive=true");
                System.err.flush();
                try (StdioIpcTransport transport = new StdioIpcTransport(
                        new JsonRpcDispatcher(runtime, null), System.in, System.out)) {
                    runtime.setShutdownHandler(transport::close);
                    transport.runBlocking();
                }
            }
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                if (thread != Thread.currentThread() && thread.isAlive() && !thread.isDaemon()) {
                    throw new IllegalStateException("Residual non-daemon thread: " + thread.getName());
                }
            }
        }
    }

    private void runSubprocessRealMdnsExitCheck(String label, boolean sendShutdownRpc,
                                               boolean tcp, boolean activeRuntime) throws Exception {
        Path workDir = tempFolder.newFolder("mdns_exit_" + label).toPath();
        Path engineJar = workDir.resolve("hfx-engine-lockcheck-" + label + ".jar");
        Path trustedPeers = workDir.resolve("trusted_peers.json");
        Path qrDir = workDir.resolve("qr");

        Path pcEngineClassesRoot = Paths.get(PcEngineMain.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI()).toAbsolutePath().normalize();
        assertTrue("Expected compiled :pc-engine classes directory: " + pcEngineClassesRoot,
                Files.isDirectory(pcEngineClassesRoot));

        buildClassesJar(pcEngineClassesRoot, engineJar);
        assertTrue("Temporary engine JAR must exist", Files.isRegularFile(engineJar));

        String childClasspath = buildChildClasspathWithTempJar(engineJar, pcEngineClassesRoot);
        String javaBin = resolveJavaExecutable();

        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-cp");
        cmd.add(childClasspath);
        cmd.add(activeRuntime ? ActiveRuntimeChild.class.getName() : PcEngineMain.class.getName());
        Path ipcInfo = workDir.resolve("ipc.json");
        cmd.add(tcp ? "--ipc=tcp://127.0.0.1:0" : "--ipc=stdio");
        if (tcp) {
            cmd.add("--no-token-auth");
            cmd.add("--ipc-info=" + ipcInfo.toAbsolutePath());
        }
        // IMPORTANT: intentionally do NOT pass --no-mdns so Scheme B mDNS starts!
        cmd.add("--trusted-peers=" + trustedPeers.toAbsolutePath());
        cmd.add("--qr-dir=" + qrDir.toAbsolutePath());

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir.toFile());
        Process proc = pb.start();

        StringBuilder stderrBuf = new StringBuilder();
        Thread stderrDrainer = new Thread(() -> {
            try (BufferedReader err = new BufferedReader(
                    new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = err.readLine()) != null) {
                    synchronized (stderrBuf) {
                        stderrBuf.append(line).append('\n');
                    }
                }
            } catch (IOException ignored) {
            }
        }, "hfx-test-stderr-" + label);
        stderrDrainer.setDaemon(true);
        stderrDrainer.start();

        java.net.Socket socket = null;
        try {
            if (tcp) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20L);
                while (!Files.exists(ipcInfo) && proc.isAlive() && System.nanoTime() < deadline) {
                    Thread.sleep(10L);
                }
                assertTrue("TCP IPC file missing, stderr=" + stderrBuf, Files.exists(ipcInfo));
                JsonObject info = IpcJson.fromJson(new String(Files.readAllBytes(ipcInfo),
                        StandardCharsets.UTF_8), JsonObject.class);
                java.net.URI endpoint = java.net.URI.create(info.get("endpoint").getAsString());
                socket = new java.net.Socket(endpoint.getHost(), endpoint.getPort());
                socket.setSoTimeout(20000);
            }
            BufferedWriter stdin = new BufferedWriter(
                    new OutputStreamWriter(tcp ? socket.getOutputStream() : proc.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader stdout = new BufferedReader(
                    new InputStreamReader(tcp ? socket.getInputStream() : proc.getInputStream(), StandardCharsets.UTF_8));

            // 1) Wait for engine (with Scheme B mDNS started) to respond to engine.get_snapshot
            stdin.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"engine.get_snapshot\"}");
            stdin.newLine();
            stdin.flush();

            String snapLine = readResponseLineWithTimeout(stdout, 1, 20_000L);
            assertNotNull("Expected engine.get_snapshot response from child JVM (stderr=" + stderrBuf + ")", snapLine);
            JsonRpcResponse snapResp = IpcJson.fromJson(snapLine, JsonRpcResponse.class);
            assertTrue("engine.get_snapshot must succeed", snapResp.isSuccess());
            IpcDtos.EngineSnapshot snapshot = IpcJson.fromJson(snapResp.result, IpcDtos.EngineSnapshot.class);
            assertEquals("pc", snapshot.engineRole);
            assertNotNull("Snapshot must contain NIC selection", snapshot.nics);
            if (!new NicSelector().selectLocalNics().isEmpty()) {
                assertFalse("Eligible NICs must appear in child snapshot", snapshot.nics.isEmpty());
                // A retry makes startup bind failures observable after the IPC subscriber is attached.
                stdin.write("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"engine.refresh_nics\"}");
                stdin.newLine();
                stdin.flush();
                StringBuilder events = new StringBuilder();
                String refreshed = readResponseLineWithTimeout(stdout, 3, 20_000L, events);
                assertNotNull("NIC refresh must respond", refreshed);
                assertTrue("NIC refresh must succeed",
                        IpcJson.fromJson(refreshed, JsonRpcResponse.class).isSuccess());
                int degraded = events.toString().split("MDNS_BIND_DEGRADED", -1).length - 1;
                assertTrue("Every eligible NIC degraded: " + events, degraded < snapshot.nics.size());
            }
            if (activeRuntime) {
                long readyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2L);
                boolean ready = false;
                while (!ready && System.nanoTime() < readyDeadline) {
                    synchronized (stderrBuf) {
                        ready = stderrBuf.indexOf("ACTIVE_MDNS boundNicCount=") >= 0
                                && stderrBuf.indexOf("daemonAlive=true") >= 0;
                    }
                    if (!ready) { Thread.sleep(10L); }
                }
                assertTrue("Child must prove active UDP mDNS before shutdown: " + stderrBuf, ready);
            }

            // 2) Trigger exit via either engine.shutdown RPC or raw stdin EOF
            long exitTriggerStartMs;
            if (sendShutdownRpc) {
                exitTriggerStartMs = System.currentTimeMillis();
                stdin.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"engine.shutdown\"}");
                stdin.newLine();
                stdin.flush();

                String shutLine = readResponseLineWithTimeout(stdout, 2, 5_000L);
                assertNotNull("Expected engine.shutdown response (stderr=" + stderrBuf + ")", shutLine);
                JsonRpcResponse shutResp = IpcJson.fromJson(shutLine, JsonRpcResponse.class);
                assertTrue("engine.shutdown must succeed", shutResp.isSuccess());
                JsonObject resObj = shutResp.result.getAsJsonObject();
                assertTrue("engine.shutdown ok must be true", resObj.get("ok").getAsBoolean());
            } else {
                exitTriggerStartMs = System.currentTimeMillis();
                proc.getOutputStream().close();
            }

            // 3) Assert child JVM exits completely within <= 3500ms with exitCode == 0
            long remainingMs = Math.max(100L, MAX_EXIT_WAIT_MS
                    - (System.currentTimeMillis() - exitTriggerStartMs));
            boolean exited = proc.waitFor(remainingMs, TimeUnit.MILLISECONDS);
            long totalExitMs = System.currentTimeMillis() - exitTriggerStartMs;
            assertTrue("Child JVM with Scheme B mDNS must exit within <= 3500ms (" + label + "), elapsed="
                    + totalExitMs + "ms, stderr=" + stderrBuf, exited);
            assertTrue("Shutdown exceeded budget: " + totalExitMs, totalExitMs <= MAX_EXIT_WAIT_MS);
            assertEquals("Child JVM must exit cleanly with code 0 (stderr=" + stderrBuf + ")",
                    0, proc.exitValue());

            // 4) Verify ZERO OS file lock residue on the engine JAR:
            //    exclusive rename + zip compression + delete must succeed immediately.
            Path renamedJar = workDir.resolve("hfx-engine-lockcheck-" + label + "-renamed.jar");
            Files.move(engineJar, renamedJar, StandardCopyOption.REPLACE_EXISTING);
            assertFalse("Original JAR path must no longer exist after rename", Files.exists(engineJar));
            assertTrue("Renamed JAR must exist", Files.isRegularFile(renamedJar));

            Path zipPath = workDir.resolve("hfx-engine-lockcheck-" + label + ".zip");
            try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
                zos.putNextEntry(new ZipEntry(renamedJar.getFileName().toString()));
                Files.copy(renamedJar, zos);
                zos.closeEntry();
            }
            assertTrue("Zipped JAR archive must be non-empty", Files.size(zipPath) > 0L);
            Files.delete(renamedJar);
            assertFalse("Renamed JAR must be cleanly deletable", Files.exists(renamedJar));
        } finally {
            if (socket != null) { socket.close(); }
            if (proc.isAlive()) {
                proc.destroyForcibly();
                proc.waitFor(3, TimeUnit.SECONDS);
            }
        }
    }

    private static String readResponseLineWithTimeout(BufferedReader reader,
                                                      int expectedId,
                                                      long timeoutMs) throws Exception {
        return readResponseLineWithTimeout(reader, expectedId, timeoutMs, new StringBuilder());
    }

    private static String readResponseLineWithTimeout(BufferedReader reader, int expectedId,
                                                      long timeoutMs, StringBuilder events) throws Exception {
        final String[] found = new String[1];
        final IOException[] error = new IOException[1];
        CountDownLatch done = new CountDownLatch(1);

        Thread t = new Thread(() -> {
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || !trimmed.startsWith("{")) {
                        continue;
                    }
                    JsonObject obj = IpcJson.parse(trimmed).getAsJsonObject();
                    events.append(trimmed).append('\n');
                    if (obj.has("id") && !obj.get("id").isJsonNull()
                            && obj.get("id").getAsInt() == expectedId) {
                        found[0] = trimmed;
                        return;
                    }
                }
            } catch (IOException e) {
                error[0] = e;
            } finally {
                done.countDown();
            }
        }, "hfx-test-stdout-reader-" + expectedId);
        t.setDaemon(true);
        t.start();

        boolean completed = done.await(timeoutMs, TimeUnit.MILLISECONDS);
        if (!completed) {
            return null;
        }
        if (error[0] != null) {
            throw error[0];
        }
        return found[0];
    }

    private static void buildClassesJar(Path classesDir, Path outputJar) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, PcEngineMain.class.getName());

        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(outputJar), manifest)) {
            Files.walk(classesDir).forEach(path -> {
                if (!Files.isRegularFile(path)) {
                    return;
                }
                String rel = classesDir.relativize(path).toString().replace('\\', '/');
                try {
                    JarEntry entry = new JarEntry(rel);
                    jos.putNextEntry(entry);
                    Files.copy(path, jos);
                    jos.closeEntry();
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    private static String buildChildClasspathWithTempJar(Path tempJar, Path excludedClassesRoot) {
        String currentCp = System.getProperty("java.class.path", "");
        String[] parts = currentCp.split(java.util.regex.Pattern.quote(File.pathSeparator));
        List<String> filtered = new ArrayList<>();
        filtered.add(tempJar.toAbsolutePath().toString());
        for (String p : parts) {
            if (p == null || p.trim().isEmpty()) {
                continue;
            }
            Path normalized = Paths.get(p).toAbsolutePath().normalize();
            if (normalized.equals(excludedClassesRoot)) {
                continue;
            }
            filtered.add(p);
        }
        return String.join(File.pathSeparator, filtered);
    }

    private static String resolveJavaExecutable() {
        Path javaHome = Paths.get(System.getProperty("java.home"));
        Path winExe = javaHome.resolve("bin").resolve("java.exe");
        if (Files.isRegularFile(winExe)) {
            return winExe.toAbsolutePath().toString();
        }
        return javaHome.resolve("bin").resolve("java").toAbsolutePath().toString();
    }
}
