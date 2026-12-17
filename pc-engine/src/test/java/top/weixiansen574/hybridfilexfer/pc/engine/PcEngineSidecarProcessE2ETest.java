package top.weixiansen574.hybridfilexfer.pc.engine;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Stream;

import top.weixiansen574.hybridfilexfer.core.AbstractHFXServer;
import top.weixiansen574.hybridfilexfer.core.ReadFileCall;
import top.weixiansen574.hybridfilexfer.core.WriteFileCall;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.core.callback.ServerHandshakeCallback;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcFrameLimits;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcError;
import top.weixiansen574.hybridfilexfer.core.protocol.RailType;
import top.weixiansen574.hybridfilexfer.jdkcore.JdkReadFileCall;
import top.weixiansen574.hybridfilexfer.jdkcore.JdkWriteFileCall;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Exercises H01-H11 through the packaged engine's actual process boundary. */
public class PcEngineSidecarProcessE2ETest {
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test(timeout = 120000L)
    public void h01ThroughH11OverRealSidecarStdio() throws Exception {
        Path local = temporaryFolder.newFolder("local").toPath();
        Path remote = temporaryFolder.newFolder("remote").toPath();
        Path downloads = temporaryFolder.newFolder("downloads").toPath();
        Path unicode = temporaryFolder.newFolder("资料-测试").toPath();
        Path trusted = temporaryFolder.newFolder("trust").toPath().resolve("peers.json");
        Path qr = temporaryFolder.newFolder("qr").toPath();
        Path stderr = temporaryFolder.newFile("sidecar.stderr").toPath();
        String javaExe = Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();
        Process child = new ProcessBuilder(javaExe, "-jar", findEngineJar().toString(),
                "--ipc=stdio", "--no-mdns", "--trusted-peers=" + trusted, "--qr-dir=" + qr)
                .redirectError(stderr.toFile()).start();
        try (SidecarClient rpc = new SidecarClient(child)) {
            // H01: negotiate [1, 2], exclude reserved hotplug, and fetch v2 snapshot.
            JsonObject negotiation = rpc.ok("engine.negotiate", object(
                    "minIpcSchemaVersion", 1, "maxIpcSchemaVersion", 2));
            assertEquals(2, negotiation.get("ipcSchemaVersion").getAsInt());
            assertFalse(negotiation.getAsJsonArray("capabilities").asList().stream()
                    .anyMatch(value -> "rail.hotplug.v1".equals(value.getAsString())));
            JsonObject initial = rpc.ok("engine.get_snapshot");
            assertEquals(2, initial.get("ipcSchemaVersion").getAsInt());
            assertEquals("IDLE", initial.get("state").getAsString());

            // H02: real PC auth projection.
            JsonObject auth = rpc.ok("auth.get_path_report");
            assertNotNull(auth.get("effectiveTier"));
            assertNotNull(auth.getAsJsonArray("channels"));

            // H03: CAS policy mutation and three atomic rejection paths.
            JsonObject config = rpc.ok("policy.get").getAsJsonObject("config");
            long originalRevision = config.get("revision").getAsLong();
            rpc.ok("policy.set", object("expectedRevision", originalRevision,
                    "patch", object("usbAdbEnabled", false)));
            JsonObject disabled = rpc.ok("policy.get").getAsJsonObject("config");
            assertFalse(disabled.get("usbAdbEnabled").getAsBoolean());
            assertTrue(disabled.get("revision").getAsLong() > originalRevision);
            rpc.reason("policy.set", object("patch",
                    object("usbAdbEnabled", true, "unknownField", true)), "INVALID_POLICY_FIELD");
            assertEquals(disabled, rpc.ok("policy.get").getAsJsonObject("config"));
            rpc.reason("policy.set", object("expectedRevision", originalRevision,
                    "patch", object("usbAdbEnabled", true)), "STALE_POLICY_REVISION");
            rpc.reason("policy.set", object("expectedRevision", disabled.get("revision"),
                    "patch", object("usbRuntimeTuningEnabled", true)), "CONFIRMATION_REQUIRED");
            assertEquals(disabled, rpc.ok("policy.get").getAsJsonObject("config"));

            // H04: bounded diagnostic page and independently parseable export.
            JsonObject events = rpc.ok("diag.get_events", object("limit", 2));
            assertTrue(events.getAsJsonArray("events").size() <= 2);
            assertDiagnostics(rpc);

            JsonObject connected;
            try (RunningServer server = new RunningServer()) {
                // H05: a single handshake keeps L2 alive while ADB is policy-disabled.
                connected = connect(rpc, server, local);
                JsonObject degraded = rpc.event("rail.degraded", params ->
                        "ADB_POLICY_DISABLED".equals(params.get("reasonCode").getAsString()));
                assertTrue(degraded.get("controlSessionAlive").getAsBoolean());
                assertEquals(Arrays.asList("wlan0"), server.server.getDistinctRailNames());
                assertEquals(1, server.handshakes.get());
                assertEquals(0, connected.getAsJsonObject("reconnectStatus").get("attempt").getAsInt());
                assertDiagnostics(rpc);

                // H06: routing is an explicitly unknown RFC1918-only observation.
                JsonObject routing = rpc.ok("routing.get_diagnostics").getAsJsonObject("report");
                assertEquals("RFC1918_ONLY", routing.get("scope").getAsString());
                assertEquals("UNKNOWN", routing.get("confidence").getAsString());

                // H07: Unicode path survives the external UTF-8 stdio boundary.
                rpc.ok("fs.quick_paths.list", object("side", "local"));
                rpc.ok("fs.bookmarks.put", object("side", "local", "path", unicode.toString()));
                JsonObject added = rpc.event("fs.quick_paths_changed", params -> hasPath(params, unicode.toString()));
                JsonObject favorite = added.getAsJsonArray("quickPaths").asList().stream()
                        .map(JsonElement::getAsJsonObject)
                        .filter(path -> unicode.toString().equals(path.get("path").getAsString()))
                        .findFirst().orElseThrow();
                assertEquals("资料-测试", favorite.get("labelKey").getAsString());
                assertTrue(hasPath(rpc.ok("fs.quick_paths.list", object("side", "local")), unicode.toString()));
                rpc.ok("fs.bookmarks.remove", object("id", favorite.get("id")));
                rpc.event("fs.quick_paths_changed", params -> "local".equals(
                        params.get("side").getAsString()) && !hasPath(params, unicode.toString()));
                assertFalse(hasPath(rpc.ok("fs.quick_paths.list", object("side", "local")), unicode.toString()));

                // H08: explicit reconnect policy and graceful disconnect.
                JsonObject reconnect = rpc.ok("session.set_reconnect_policy", object("reconnectPolicy",
                        object("enabled", false, "maxAttempts", 0, "jitterRatio", 0.0)));
                assertFalse(reconnect.getAsJsonObject("reconnectPolicy").get("enabled").getAsBoolean());
                rpc.event("session.reconnect_changed", params ->
                        "IDLE".equals(params.getAsJsonObject("reconnectStatus").get("phase").getAsString()));
                rpc.ok("session.disconnect");
                assertEquals("IDLE", rpc.ok("engine.get_snapshot").get("state").getAsString());
            }

            // H09: repeated rollback is complete and does not mutate policy twice.
            JsonObject firstRollback = rpc.ok("policy.emergency_rollback");
            assertEquals("COMPLETE", firstRollback.get("rollbackState").getAsString());
            rpc.event("policy.rollback_completed", params ->
                    firstRollback.get("operationId").equals(params.get("operationId")));
            JsonObject secondRollback = rpc.ok("policy.emergency_rollback");
            assertEquals("COMPLETE", secondRollback.get("rollbackState").getAsString());
            assertEquals(firstRollback.getAsJsonObject("policy").get("config"),
                    secondRollback.getAsJsonObject("policy").get("config"));
            rpc.event("policy.rollback_completed", params ->
                    secondRollback.get("operationId").equals(params.get("operationId")));

            // H10: reconnect to a fresh loopback server, preserving monotonic revisions.
            JsonObject idle = rpc.ok("engine.get_snapshot");
            assertTrue(idle.get("snapshotRevision").getAsLong() > connected.get("snapshotRevision").getAsLong());
            try (RunningServer server = new RunningServer()) {
                JsonObject reconnected = connect(rpc, server, local);
                assertEquals(initial.get("deviceId"), reconnected.get("deviceId"));
                assertNotEquals(connected.get("sessionId"), reconnected.get("sessionId"));
                assertTrue(reconnected.get("snapshotRevision").getAsLong() > idle.get("snapshotRevision").getAsLong());
                JsonObject refetched = rpc.ok("engine.get_snapshot");
                assertEquals(reconnected.get("sessionId"), refetched.get("sessionId"));
                assertEquals(reconnected.get("state"), refetched.get("state"));
                assertTrue(refetched.get("snapshotRevision").getAsLong() >= reconnected.get("snapshotRevision").getAsLong());

                // H11: real filesystem operations, bidirectional bytes and bounded clean exit.
                exerciseFilesAndTransfers(rpc, local, remote, downloads);
                long started = System.nanoTime();
                assertTrue(rpc.ok("engine.shutdown").get("ok").getAsBoolean());
                long remaining = TimeUnit.MILLISECONDS.toNanos(3500) - (System.nanoTime() - started);
                assertTrue("Sidecar shutdown exceeded 3500ms", remaining > 0
                        && child.waitFor(remaining, TimeUnit.NANOSECONDS));
                assertEquals("Sidecar must exit successfully", 0, child.exitValue());
                rpc.assertCleanEof();
            }
        } finally {
            child.destroyForcibly();
            assertTrue("Sidecar must not survive test cleanup", child.waitFor(5, TimeUnit.SECONDS));
        }
    }

    private static void assertDiagnostics(SidecarClient rpc) throws Exception {
        JsonObject export = rpc.ok("diag.export_sanitized", object("format", "ndjson", "limit", 2));
        assertEquals("application/x-ndjson", export.get("mimeType").getAsString());
        String content = export.get("content").getAsString();
        assertTrue(content.getBytes(StandardCharsets.UTF_8).length <= IpcFrameLimits.MAX_EXPORT_CONTENT_BYTES);
        List<String> lines = content.lines().toList();
        assertTrue(lines.size() <= 2);
        for (String line : lines) {
            assertTrue(JSON.fromJson(line, JsonElement.class).isJsonObject());
        }
    }

    private static JsonObject connect(SidecarClient rpc, RunningServer server, Path local) throws Exception {
        rpc.ok("session.connect", object("mode", "direct", "host", "127.0.0.1",
                "port", server.server.getBoundPort(), "homeDir", local.toString(), "autoSubnetBind", false));
        assertTrue(server.controlLoop.await(5, TimeUnit.SECONDS));
        server.assertHealthy();
        JsonObject snapshot = rpc.ok("engine.get_snapshot");
        assertEquals("CONNECTED", snapshot.get("state").getAsString());
        assertFalse(snapshot.getAsJsonArray("rails").isEmpty());
        return snapshot;
    }

    private static void exerciseFilesAndTransfers(SidecarClient rpc, Path local, Path remote, Path downloads)
            throws Exception {
        rpc.ok("fs.mkdir", object("side", "remote", "parent", remote.toString(), "child", "uploaded"));
        Path destination = remote.resolve("uploaded");
        assertTrue(Files.isDirectory(destination));
        JsonObject listing = rpc.ok("fs.list", object("side", "remote", "path", remote.toString()));
        assertTrue(listing.getAsJsonArray("entries").asList().stream().map(JsonElement::getAsJsonObject)
                .anyMatch(entry -> "uploaded".equals(entry.get("name").getAsString())
                        && entry.get("directory").getAsBoolean()));
        byte[] bytes = new byte[2 * 1024 * 1024 + 4321];
        new Random(5711L).nextBytes(bytes);
        Path source = local.resolve("payload.bin");
        Files.write(source, bytes);
        rpc.ok("fs.list", object("side", "local", "path", local.toString()));
        transfer(rpc, "upload", source, local, destination, bytes.length);
        Path uploaded = destination.resolve(source.getFileName());
        assertSha256(source, uploaded);
        transfer(rpc, "download", uploaded, destination, downloads, bytes.length);
        assertSha256(source, downloads.resolve(source.getFileName()));
        rpc.ok("fs.delete", object("side", "remote", "path", uploaded.toString()));
        assertFalse(Files.exists(uploaded));
        rpc.ok("fs.delete", object("side", "remote", "path", destination.toString()));
        assertFalse(Files.exists(destination));
    }

    private static void transfer(SidecarClient rpc, String direction, Path source, Path from, Path to, long size)
            throws Exception {
        rpc.ok("transfer.start", object("direction", direction, "files", List.of(source.toString()),
                "srcDir", from.toString(), "dstDir", to.toString()));
        JsonObject completed = rpc.event("transfer.completed", params ->
                direction.equals(params.get("direction").getAsString()));
        assertEquals(size, completed.get("totalBytes").getAsLong());
        assertTrue("Transfer must succeed", !completed.has("error") || completed.get("error").isJsonNull()
                || completed.get("error").getAsString().isEmpty());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            if ("CONNECTED".equals(rpc.ok("engine.get_snapshot").get("state").getAsString())) {
                return;
            }
            Thread.sleep(20L);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Transfer did not settle to CONNECTED");
    }

    private static void assertSha256(Path expected, Path actual) throws Exception {
        assertEquals(Files.size(expected), Files.size(actual));
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        assertArrayEquals(digest.digest(Files.readAllBytes(expected)), digest.digest(Files.readAllBytes(actual)));
    }

    private static boolean hasPath(JsonObject result, String path) {
        return result.getAsJsonArray("quickPaths").asList().stream().map(JsonElement::getAsJsonObject)
                .anyMatch(value -> path.equals(value.get("path").getAsString()));
    }

    private static JsonObject object(Object... pairs) {
        JsonObject object = new JsonObject();
        for (int i = 0; i < pairs.length; i += 2) {
            object.add((String) pairs[i], JSON.toJsonTree(pairs[i + 1]));
        }
        return object;
    }

    private static Path findEngineJar() throws IOException {
        Path libs = Path.of("build", "libs");
        try (Stream<Path> files = Files.list(libs)) {
            return files.filter(Files::isRegularFile).filter(path -> {
                String name = path.getFileName().toString();
                return name.startsWith("hfx-engine-") && name.endsWith(".jar") && !name.endsWith("-plain.jar");
            }).sorted(Comparator.<Path, Boolean>comparing(path ->
                    !path.getFileName().toString().endsWith("-all.jar")).thenComparing(Path::toString))
                    .findFirst().orElseThrow(() -> new AssertionError("Missing shadow JAR in " + libs))
                    .toAbsolutePath();
        }
    }

    private static final class SidecarClient implements AutoCloseable {
        private final BufferedWriter writer;
        private final Thread reader;
        private final BlockingQueue<JsonObject> responses = new LinkedBlockingQueue<>();
        private final BlockingQueue<JsonObject> notifications = new LinkedBlockingQueue<>();
        private final AtomicReference<Throwable> readerFailure = new AtomicReference<>();
        private int nextId;

        SidecarClient(Process process) {
            writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            reader = new Thread(() -> {
                try (BufferedReader stdout = new BufferedReader(new InputStreamReader(
                        process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = stdout.readLine()) != null) {
                        assertFalse("Blank stdout line violates NDJSON", line.isBlank());
                        assertTrue("Oversized stdout frame", line.getBytes(StandardCharsets.UTF_8).length
                                <= IpcFrameLimits.MAX_FRAME_BYTES);
                        JsonObject frame = JSON.fromJson(line, JsonObject.class);
                        assertNotNull("Null stdout frame", frame);
                        assertEquals("2.0", frame.get("jsonrpc").getAsString());
                        if (frame.has("id")) {
                            assertFalse(frame.get("id").isJsonNull());
                            assertTrue("Response must contain exactly one outcome",
                                    frame.has("result") ^ frame.has("error"));
                            responses.add(frame);
                        } else {
                            assertTrue(frame.get("method").getAsJsonPrimitive().isString());
                            assertTrue(frame.get("params").isJsonObject());
                            notifications.add(frame);
                        }
                    }
                } catch (Throwable failure) {
                    readerFailure.set(failure);
                }
            }, "sidecar-stdout-validator");
            reader.setDaemon(true);
            reader.start();
        }

        JsonObject ok(String method) throws Exception {
            return ok(method, new JsonObject());
        }

        JsonObject ok(String method, JsonObject params) throws Exception {
            JsonObject response = call(method, params);
            assertFalse(method + " returned an RPC error: " + response.get("error"), response.has("error"));
            return response.getAsJsonObject("result");
        }

        void reason(String method, JsonObject params, String expected) throws Exception {
            JsonObject error = call(method, params).getAsJsonObject("error");
            assertNotNull("Expected rejection for " + method, error);
            assertEquals("INVALID_POLICY_FIELD".equals(expected) ? JsonRpcError.INVALID_PARAMS
                    : JsonRpcError.INVALID_STATE, error.get("code").getAsInt());
            assertEquals(expected, error.getAsJsonObject("data").get("reasonCode").getAsString());
        }

        private JsonObject call(String method, JsonObject params) throws Exception {
            checkReader();
            int id = ++nextId;
            writer.write(JSON.toJson(object("jsonrpc", "2.0", "id", id, "method", method, "params", params)));
            writer.write(10);
            writer.flush();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < deadline) {
                JsonObject response = responses.poll(50, TimeUnit.MILLISECONDS);
                checkReader();
                if (response != null) {
                    assertEquals("Mismatched RPC response for " + method, id, response.get("id").getAsInt());
                    return response;
                }
                assertTrue("Sidecar stdout closed before response to " + method, reader.isAlive());
            }
            throw new AssertionError("Timed out waiting for " + method);
        }

        JsonObject event(String method, Predicate<JsonObject> predicate) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < deadline) {
                checkReader();
                for (JsonObject notification : notifications) {
                    if (method.equals(notification.get("method").getAsString())
                            && predicate.test(notification.getAsJsonObject("params"))) {
                        notifications.remove(notification);
                        return notification.getAsJsonObject("params");
                    }
                }
                Thread.sleep(10L);
            }
            throw new AssertionError("Timed out waiting for " + method);
        }

        private void checkReader() {
            if (readerFailure.get() != null) {
                throw new AssertionError("Sidecar emitted invalid stdout", readerFailure.get());
            }
        }

        void assertCleanEof() throws InterruptedException {
            reader.join(1000L);
            assertFalse("Stdout reader must reach EOF", reader.isAlive());
            checkReader();
            assertTrue("Unexpected trailing response", responses.isEmpty());
        }

        @Override
        public void close() throws IOException {
            writer.close();
        }
    }

    private static final class RunningServer implements AutoCloseable {
        final AbstractHFXServer server = new AbstractHFXServer() {
            @Override
            protected ByteBuffer createBuffer(int size) {
                return ByteBuffer.allocateDirect(size);
            }

            @Override
            protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int count) {
                return new JdkWriteFileCall(buffers, count);
            }

            @Override
            protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers, List<RemoteFile> files,
                    Directory local, Directory remote, int threads) {
                return new JdkReadFileCall(buffers, files, local, remote, threads, negotiatedBlockSize);
            }
        };
        final CountDownLatch bound = new CountDownLatch(1);
        final CountDownLatch controlLoop = new CountDownLatch(1);
        final AtomicInteger handshakes = new AtomicInteger();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread worker;

        RunningServer() throws Exception {
            server.setPreferredBlockSize(256 * 1024);
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            List<ServerNetInterface> rails = Arrays.asList(
                    new ServerNetInterface("wlan0", loopback, null, RailType.WIFI, 1),
                    new ServerNetInterface("USB_ADB", loopback, null, RailType.ADB, 1));
            worker = new Thread(() -> {
                try {
                    server.startServer(0, rails, 16, 16, new ServerHandshakeCallback() {
                        @Override public void onBindFailed(int port) {}
                        @Override public void onServerStarted() { bound.countDown(); }
                        @Override public void onRailAccepted(String name, int id, int index, int count) {}
                        @Override public void onAcceptFailed(String name) {}
                        @Override public void onRemoteOOM() {}
                        @Override public void onLocalOOM(int created, int count) {}
                        @Override public void onConnectSuccess() { handshakes.incrementAndGet(); }
                    });
                    if (server.isSessionActive()) {
                        server.startControlLoop(null, controlLoop::countDown);
                    }
                } catch (Throwable problem) {
                    failure.set(problem);
                }
            }, "sidecar-loopback-server");
            worker.setDaemon(true);
            worker.start();
            if (!bound.await(5, TimeUnit.SECONDS)) {
                server.close();
                worker.join(1000L);
                throw new AssertionError("Loopback server did not bind", failure.get());
            }
        }

        void assertHealthy() {
            if (failure.get() != null) {
                throw new AssertionError("Loopback server failed", failure.get());
            }
        }

        @Override
        public void close() throws InterruptedException {
            server.close();
            worker.join(2000L);
            assertFalse("Loopback server worker leaked", worker.isAlive());
        }
    }
}
