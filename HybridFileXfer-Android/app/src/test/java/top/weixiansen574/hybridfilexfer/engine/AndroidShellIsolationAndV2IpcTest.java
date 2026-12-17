package top.weixiansen574.hybridfilexfer.engine;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

import top.weixiansen574.hybridfilexfer.core.AbstractHFXServer;
import top.weixiansen574.hybridfilexfer.core.HFXClient;
import top.weixiansen574.hybridfilexfer.core.OpenFileHandle;
import top.weixiansen574.hybridfilexfer.core.ReadFileCall;
import top.weixiansen574.hybridfilexfer.core.Utils;
import top.weixiansen574.hybridfilexfer.core.WriteFileCall;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.callback.ConnectServerCallback;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcEvents;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcJson;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcError;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcResponse;
import top.weixiansen574.hybridfilexfer.core.ipc.SessionState;
import top.weixiansen574.hybridfilexfer.droidcore.HFXServer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.net.ServerSocket;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcFrameLimits;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcV2Dtos;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcDtos;
import top.weixiansen574.hybridfilexfer.core.protocol.DataChannelHandshake;
import top.weixiansen574.hybridfilexfer.core.protocol.ProtocolConstants;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcPayloads;


public class AndroidShellIsolationAndV2IpcTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void testBoundedAndroidShutdownNormalAndIdempotent() {
        try (HfxEngineController engine = controller()) {
            long start = System.nanoTime();
            assertTrue(engine.shutdown().ok);
            assertTrue(engine.shutdown().ok);
            assertTrue(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) <= 3500L);
        }
    }

    @Test public void testBoundedAndroidShutdownHungCancellationAndTeardown() throws Exception {
        for (boolean phaseOne : new boolean[] {true, false}) {
            java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch stopped = new java.util.concurrent.CountDownLatch(1);
            Runnable hung = () -> {
                try {
                    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10L);
                    while (release.getCount() != 0 && System.nanoTime() < deadline) {
                        try { release.await(10L, java.util.concurrent.TimeUnit.MILLISECONDS); }
                        catch (InterruptedException ignored) { }
                    }
                } finally { stopped.countDown(); }
            };
            try (HfxEngineController engine = new HfxEngineController(
                    "bounded-test", "Phone", new UsbNicAdvisor(), null) {
                @Override public IpcPayloads.OkResult cancelPairing() {
                    if (phaseOne) { hung.run(); }
                    return super.cancelPairing();
                }
                @Override public IpcPayloads.OkResult stopServer() {
                    if (!phaseOne) { hung.run(); }
                    return super.stopServer();
                }
            }) {
                long start = System.nanoTime();
                assertTrue(engine.shutdown().ok);
                assertTrue(java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) <= 3500L);
                for (Thread thread : Thread.getAllStackTraces().keySet()) {
                    if (thread.isAlive() && thread.getName().startsWith("hfx-")) {
                        assertTrue(thread.getName(), thread.isDaemon());
                    }
                }
            } finally {
                release.countDown();
                assertTrue(stopped.await(1L, java.util.concurrent.TimeUnit.SECONDS));
            }
        }
    }

    private static HfxEngineController controller() {
        HfxEngineController.ServerSessionBackend backend = new HfxEngineController.ServerSessionBackend() {
            @Override public AbstractHFXServer acquireServer(int mode) { return new LoopbackServer(); }
            @Override public void releaseServer(AbstractHFXServer server) { }
            @Override public List<RemoteFile> listLocalFiles(AbstractHFXServer server, String path) {
                return Utils.listRemoteFiles(path);
            }
            @Override public boolean createLocalDir(AbstractHFXServer server, String parent, String child) {
                return new File(parent, child).mkdirs();
            }
            @Override public boolean deleteLocalFile(AbstractHFXServer server, String path) { return new File(path).delete(); }
            @Override public RemoteFile resolveLocalFile(AbstractHFXServer server, String path) { return new RemoteFile(new File(path)); }
        };
        return new HfxEngineController("android-v2-test", "JVM phone", new UsbNicAdvisor(), backend);
    }

    private static JsonRpcResponse rpc(HfxEngineController c, String method, String params) {
        return IpcJson.fromJson(c.dispatchCommandJson(method, params), JsonRpcResponse.class);
    }

    private static JsonObject result(HfxEngineController c, String method, String params) {
        JsonRpcResponse response = rpc(c, method, params);
        assertTrue(method + ": " + IpcJson.toJson(response), response.isSuccess());
        return response.result.getAsJsonObject();
    }

    private static void reason(JsonRpcResponse response, int code, String expected) {
        assertFalse(response.isSuccess());
        assertNotNull(response.error);
        assertEquals(code, response.error.code);
        assertEquals(expected, response.error.data.getAsJsonObject().get("reasonCode").getAsString());
    }

    @Test public void negotiationRejectsUnsupportedSchemasAndNeverAdvertisesHotplug() throws Exception {
        try (HfxEngineController c = controller()) {
            JsonObject negotiated = result(c, "engine.negotiate", "{\"minIpcSchemaVersion\":1,\"maxIpcSchemaVersion\":2}");
            assertEquals(2, negotiated.get("ipcSchemaVersion").getAsInt());
            assertFalse(negotiated.getAsJsonArray("capabilities").toString().contains("rail.hotplug.v1"));
            reason(rpc(c, "engine.negotiate", "{\"minIpcSchemaVersion\":3,\"maxIpcSchemaVersion\":4}"),
                    JsonRpcError.INVALID_PARAMS, "IPC_SCHEMA_UNSUPPORTED");
        }
    }

    @Test public void diagnosticsSupportOmittedCursorAndReadProjections() throws Exception {
        try (HfxEngineController c = controller()) {
            c.getContractEngine().recordDiagnosticEvent("INFO", "test", "TEST_EVENT", "Synthetic diagnostic", null, null, null);
            JsonObject omitted = result(c, "diag.get_events", "{}");
            assertEquals(result(c, "diag.get_events", "{\"afterSequence\":0}"), omitted);
            assertEquals(1, omitted.getAsJsonArray("events").size());
            assertTrue(omitted.toString().contains("TEST_EVENT"));
            JsonObject exported = result(c, "diag.export_sanitized", "{}");
            assertEquals(result(c, "diag.export_sanitized", "{\"afterSequence\":0}"), exported);
            assertTrue(exported.toString().contains("TEST_EVENT"));
            assertNotNull(result(c, "auth.get_path_report", "{}").get("effectiveTier"));
            assertEquals("UNKNOWN", result(c, "routing.get_diagnostics", "{}")
                    .getAsJsonObject("report").get("confidence").getAsString());
        }
    }

    @Test public void policyValidationIsAtomicAndRollbackRestoresDefaults() throws Exception {
        try (HfxEngineController c = controller()) {
            JsonObject initial = result(c, "policy.get", "{}");
            long revision = initial.getAsJsonObject("config").get("revision").getAsLong();
            long snapshotRevision = c.getContractEngine().getSnapshotRevision();
            reason(rpc(c, "policy.set", "{\"patch\":{\"mode\":\"MANUAL_OVERRIDE\",\"unknown\":true}}"),
                    JsonRpcError.INVALID_PARAMS, "INVALID_POLICY_FIELD");
            assertEquals(initial, result(c, "policy.get", "{}"));
            assertEquals(snapshotRevision, c.getContractEngine().getSnapshotRevision());
            JsonObject changed = result(c, "policy.set", "{\"expectedRevision\":" + revision
                    + ",\"patch\":{\"mode\":\"MANUAL_OVERRIDE\"}}");
            assertEquals("MANUAL_OVERRIDE", changed.getAsJsonObject("policy").getAsJsonObject("config").get("mode").getAsString());
            JsonObject beforeRejected = result(c, "policy.get", "{}");
            reason(rpc(c, "policy.set", "{\"expectedRevision\":" + revision + ",\"patch\":{\"mode\":\"AUTO\"}}"),
                    JsonRpcError.INVALID_STATE, "STALE_POLICY_REVISION");
            reason(rpc(c, "policy.set", "{\"patch\":{\"usbRuntimeTuningEnabled\":true}}"),
                    JsonRpcError.INVALID_STATE, "CONFIRMATION_REQUIRED");
            assertEquals(beforeRejected, result(c, "policy.get", "{}"));
            JsonObject rollback = result(c, "policy.emergency_rollback", "{}");
            assertTrue(rollback.get("ok").getAsBoolean());
            assertEquals("COMPLETE", rollback.get("rollbackState").getAsString());
            JsonObject config = rollback.getAsJsonObject("policy").getAsJsonObject("config");
            assertEquals("AUTO", config.get("mode").getAsString());
            assertFalse(config.get("usbRuntimeTuningEnabled").getAsBoolean());
            assertFalse(config.get("wifiRuntimeTuningEnabled").getAsBoolean());
            assertFalse(config.get("proxyCoordinationEnabled").getAsBoolean());
        }
    }

    @Test public void bookmarksEmitCatalogChangesAndReconnectPolicyPersists() throws Exception {
        try (HfxEngineController c = controller()) {
            List<String> events = new CopyOnWriteArrayList<>();
            c.addEventListener((name, payload) -> events.add(name));
            JsonArray before = result(c, "fs.quick_paths.list", "{\"side\":\"local\"}").getAsJsonArray("quickPaths");
            String path = temporary.newFolder("bookmark").getAbsolutePath();
            JsonObject params = new JsonObject();
            params.addProperty("side", "local");
            params.addProperty("path", path);
            assertTrue(result(c, "fs.bookmarks.put", params.toString()).get("ok").getAsBoolean());
            JsonArray paths = result(c, "fs.quick_paths.list", "{\"side\":\"local\"}").getAsJsonArray("quickPaths");
            assertEquals(before.size() + 1, paths.size());
            JsonObject bookmark = paths.get(paths.size() - 1).getAsJsonObject();
            assertEquals(path, bookmark.get("path").getAsString());
            assertEquals("FAVORITE", bookmark.get("kind").getAsString());
            params = new JsonObject();
            params.addProperty("id", bookmark.get("id").getAsString());
            assertTrue(result(c, "fs.bookmarks.remove", params.toString()).get("ok").getAsBoolean());
            assertEquals(before, result(c, "fs.quick_paths.list", "{\"side\":\"local\"}").getAsJsonArray("quickPaths"));
            assertEquals(2, Collections.frequency(events, IpcEvents.FS_QUICK_PATHS_CHANGED));
            JsonObject reconnect = result(c, "session.set_reconnect_policy",
                    "{\"reconnectPolicy\":{\"enabled\":true,\"maxAttempts\":3,\"initialBackoffMs\":1000,\"maxBackoffMs\":4000,\"multiplier\":2,\"jitterRatio\":0}}");
            assertTrue(reconnect.getAsJsonObject("reconnectPolicy").get("enabled").getAsBoolean());
            assertEquals(3, reconnect.getAsJsonObject("reconnectPolicy").get("maxAttempts").getAsInt());
            assertTrue(events.contains(IpcEvents.SESSION_RECONNECT_CHANGED));
        }
    }

    @Test public void oversizedUtf8CommandAndRawFramesAreRejectedBeforeParsing() throws Exception {
        try (HfxEngineController c = controller()) {
            assertEquals(128 * 1024, IpcFrameLimits.MAX_FRAME_BYTES);
            char[] chars = new char[IpcFrameLimits.MAX_FRAME_BYTES / 2];
            Arrays.fill(chars, '\u754c');
            String oversized = new String(chars);
            assertTrue(oversized.getBytes(StandardCharsets.UTF_8).length > IpcFrameLimits.MAX_FRAME_BYTES);
            reason(rpc(c, "policy.set", oversized), JsonRpcError.INVALID_REQUEST, "IPC_FRAME_TOO_LARGE");
            reason(IpcJson.fromJson(c.dispatchRawJsonRpcLine(oversized), JsonRpcResponse.class),
                    JsonRpcError.INVALID_REQUEST, "IPC_FRAME_TOO_LARGE");
        }
    }

    @Test public void serverStartUsesEnginePrivilegeAndMemoryAuthority() throws Exception {
        try (HfxEngineController c = controller()) {
            c.setEnforceAuthReportOnStart(true);
            c.setMemoryAvailabilityProvider(() -> 512L);
            String params = "{\"ioMode\":2,\"localBufferCount\":16,\"selectedRails\":[{\"name\":\"USB_ADB\",\"ip\":\"127.0.0.1\",\"railType\":\"ADB\",\"streamCount\":1}]}";
            for (String failure : Arrays.asList("SHIZUKU_NOT_RUNNING", "SHIZUKU_PERMISSION_REQUIRED", "INSUFFICIENT_TIER")) {
                IpcV2Dtos.AuthPathReport report = new IpcV2Dtos.AuthPathReport();
                report.effectiveTier = "T0";
                report.failureCode = failure;
                report.requiresUserAction = !"INSUFFICIENT_TIER".equals(failure);
                c.getContractEngine().setAuthReportProvider(() -> report);
                reason(rpc(c, "server.start", params), JsonRpcError.INVALID_STATE, failure);
                assertEquals(SessionState.IDLE, c.getState());
            }
            c.setMemoryAvailabilityProvider(() -> 1L);
            reason(rpc(c, "server.start", params), JsonRpcError.INVALID_PARAMS, "INSUFFICIENT_MEMORY");
            reason(rpc(c, "server.start", "{\"selectedRails\":[null]}"), JsonRpcError.INVALID_PARAMS, "NO_RAILS_SELECTED");
            assertEquals(SessionState.IDLE, c.getState());
        }
    }

    @Test(timeout = 20000) public void degradedAdbKeepsControlAndPeerQuickPathsWithoutHandshakeRetry() throws Exception {
        File peerRoot = temporary.newFolder("peer");
        AtomicInteger preparations = new AtomicInteger();
        AtomicInteger controlAttempts = new AtomicInteger();
        AtomicInteger connections = new AtomicInteger();
        CountDownLatch listening = new CountDownLatch(1);
        CountDownLatch connected = new CountDownLatch(1);
        CountDownLatch degraded = new CountDownLatch(1);
        List<IpcV2Dtos.RailChangePayload> degradations = new CopyOnWriteArrayList<>();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        LoopbackClient client = null;
        Future<?> controlTask = null;
        try (HfxEngineController c = controller()) {
            c.addEventListener((name, payload) -> {
                if (IpcEvents.RAIL_STATUS.equals(name) && IpcJson.toJson(payload).contains("WAITING")) listening.countDown();
                if (IpcEvents.SESSION_STATE_CHANGED.equals(name) && c.getState() == SessionState.CONNECTED) connected.countDown();
                if (IpcEvents.RAIL_DEGRADED.equals(name)) {
                    degradations.add((IpcV2Dtos.RailChangePayload) payload);
                    degraded.countDown();
                }
            });
            int port;
            try (ServerSocket reservation = new ServerSocket(0)) { port = reservation.getLocalPort(); }
            result(c, "server.start", "{\"port\":" + port + ",\"localBufferCount\":16,\"remoteBufferCount\":16,"
                    + "\"selectedRails\":[{\"name\":\"USB_ADB\",\"ip\":\"127.0.0.1\",\"railType\":\"ADB\",\"streamCount\":1}]}");
            assertTrue("Server listening", listening.await(5, TimeUnit.SECONDS));
            client = new LoopbackClient("127.0.0.1", port, peerRoot.getAbsolutePath()) {
                @Override protected AdbRailPrepareResult prepareAdbRailBeforeDataConnect(List<ServerNetInterface> rails) {
                    preparations.incrementAndGet();
                    return AdbRailPrepareResult.failed("Synthetic unavailable ADB rail", true);
                }
            };
            IpcV2Dtos.QuickPath home = new IpcV2Dtos.QuickPath();
            home.id = "peer-home";
            home.path = peerRoot.getAbsolutePath();
            home.kind = "HOME_OVERRIDE";
            home.ownerDeviceId = "peer-test";
            home.available = true;
            client.setLocalQuickPathsProvider(() -> Collections.singletonList(home));
            assertTrue(client.connect(new NoOpConnectCallback() {
                @Override public void onConnectingControlChannel(String host, int value) { controlAttempts.incrementAndGet(); }
                @Override public void onConnectSuccess(List<String> names) { connections.incrementAndGet(); }
            }));
            final LoopbackClient connectedClient = client;
            controlTask = executor.submit(() -> { connectedClient.start(null); return null; });
            assertTrue("Controller connected", connected.await(5, TimeUnit.SECONDS));
            assertTrue("Degraded event", degraded.await(5, TimeUnit.SECONDS));
            assertEquals(1, preparations.get());
            assertEquals(1, controlAttempts.get());
            assertEquals(1, connections.get());
            assertEquals(1, degradations.size());
            JsonObject event = IpcJson.toJsonObject(degradations.get(0));
            assertNotNull("Degraded event must identify its session", event.get("sessionId"));
            assertFalse("Degraded sessionId must not be null", event.get("sessionId").isJsonNull());
            String sessionId = event.get("sessionId").getAsString();
            assertFalse("Degraded sessionId must not be empty", sessionId.trim().isEmpty());
            JsonObject snapshot = result(c, "engine.get_snapshot", "{}");
            assertEquals("CONNECTED", snapshot.get("state").getAsString());
            assertEquals(sessionId, snapshot.get("sessionId").getAsString());
            assertNotNull("Connected snapshot must retain degradedReason", snapshot.get("degradedReason"));
            assertFalse("Connected degradedReason must not be null", snapshot.get("degradedReason").isJsonNull());
            assertEquals(event.get("reasonCode").getAsString(), snapshot.get("degradedReason").getAsString());
            assertTrue(event.get("controlSessionAlive").getAsBoolean());
            assertTrue(event.toString().contains("ADB_DEVICE_UNAVAILABLE"));
            assertTrue(event.toString().contains("USB_ADB"));
            assertTrue(client.isControlSessionAlive());
            assertFalse(client.hasActiveDataRails());
            assertTrue(client.isPeerQuickPathsNegotiated());
            JsonArray paths = result(c, "fs.quick_paths.list", "{\"side\":\"remote\"}").getAsJsonArray("quickPaths");
            assertEquals(1, paths.size());
            JsonObject remote = paths.get(0).getAsJsonObject();
            assertEquals("peer-home", remote.get("id").getAsString());
            assertEquals(peerRoot.getAbsolutePath(), remote.get("path").getAsString());
            assertEquals("remote", remote.get("side").getAsString());
            assertEquals(SessionState.CONNECTED, c.getState());
            assertFalse("Client control loop must remain alive", controlTask.isDone());
        } finally {
            if (client != null) client.requestShutdown();
            executor.shutdownNow();
            assertTrue("Client executor must terminate", executor.awaitTermination(5, TimeUnit.SECONDS));
            if (controlTask != null) controlTask.get(1, TimeUnit.SECONDS);
        }
    }

    @Test(timeout = 20000)
    public void testAbortedHandshakeResetsSessionMetadataForNextAttempt() throws Exception {
        CountDownLatch listening = new CountDownLatch(1);
        CountDownLatch accepted = new CountDownLatch(1);
        CountDownLatch aborted = new CountDownLatch(1);
        CountDownLatch connected = new CountDownLatch(1);
        CountDownLatch degraded = new CountDownLatch(1);
        List<IpcV2Dtos.RailChangePayload> degradations = new CopyOnWriteArrayList<>();
        AtomicInteger connections = new AtomicInteger();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        LoopbackClient client = null;
        Future<?> controlTask = null;
        try (HfxEngineController c = controller()) {
            c.addEventListener((name, payload) -> {
                if (IpcEvents.RAIL_STATUS.equals(name)) {
                    String json = IpcJson.toJson(payload);
                    if (json.contains("WAITING")) listening.countDown();
                    if (json.contains("CONNECTED")) accepted.countDown();
                }
                if (IpcEvents.SESSION_STATE_CHANGED.equals(name)) {
                    if (c.getState() == SessionState.DISCOVERING && accepted.getCount() == 0) {
                        aborted.countDown();
                    }
                    if (c.getState() == SessionState.CONNECTED) {
                        connections.incrementAndGet();
                        connected.countDown();
                    }
                }
                if (IpcEvents.RAIL_DEGRADED.equals(name)) {
                    degradations.add((IpcV2Dtos.RailChangePayload) payload);
                    degraded.countDown();
                }
            });
            int port;
            try (ServerSocket reservation = new ServerSocket(0)) { port = reservation.getLocalPort(); }
            result(c, "server.start", "{\"port\":" + port + ",\"localBufferCount\":16,\"remoteBufferCount\":16,"
                    + "\"selectedRails\":[{\"name\":\"USB_ADB\",\"ip\":\"127.0.0.1\",\"railType\":\"ADB\",\"streamCount\":1}]}");
            assertTrue("Server listening", listening.await(5, TimeUnit.SECONDS));
            String firstSessionId;
            try (Socket control = new Socket("127.0.0.1", port);
                 Socket data = new Socket()) {
                authenticateFirstDataRail(control, data, port);
                assertTrue("First rail accepted", accepted.await(5, TimeUnit.SECONDS));
                JsonObject first = result(c, "engine.get_snapshot", "{}");
                assertEquals("CONNECTING", first.get("state").getAsString());
                assertNotNull(first.get("sessionId"));
                assertFalse(first.get("sessionId").isJsonNull());
                firstSessionId = first.get("sessionId").getAsString();
                assertFalse(firstSessionId.trim().isEmpty());
                assertEquals(0, connections.get());
                DataOutputStream out = new DataOutputStream(control.getOutputStream());
                out.writeBoolean(true);
                out.flush();
                // Truncate before expectedStreams/degradedCount, after the rail created a session.
                control.close();
                assertTrue("Aborted attempt returns to discovery", aborted.await(5, TimeUnit.SECONDS));
                IpcDtos.EngineSnapshot reset = IpcJson.fromJson(
                        result(c, "engine.get_snapshot", "{}"), IpcDtos.EngineSnapshot.class);
                assertEquals(SessionState.DISCOVERING, reset.state);
                assertNull("Aborted session ID must be cleared", reset.sessionId);
                assertNull("Aborted degradation must be cleared", reset.degradedReason);
                assertEquals(0, connections.get());
            }
            client = new LoopbackClient("127.0.0.1", port, temporary.newFolder("retry-peer").getAbsolutePath()) {
                @Override protected AdbRailPrepareResult prepareAdbRailBeforeDataConnect(List<ServerNetInterface> rails) {
                    return AdbRailPrepareResult.failed("Synthetic unavailable ADB rail", true);
                }
            };
            client.setClientCapabilities(ProtocolConstants.ALL_V4_5_CAPS);
            assertTrue("Second handshake succeeds on the same listener", client.connect(new NoOpConnectCallback()));
            final LoopbackClient connectedClient = client;
            controlTask = executor.submit(() -> { connectedClient.start(null); return null; });
            assertTrue("Recovery connected", connected.await(5, TimeUnit.SECONDS));
            assertTrue("Recovery degradation emitted", degraded.await(5, TimeUnit.SECONDS));
            assertEquals(1, connections.get());
            assertEquals(1, degradations.size());
            JsonObject event = IpcJson.toJsonObject(degradations.get(0));
            assertNotNull(event.get("sessionId"));
            assertFalse(event.get("sessionId").isJsonNull());
            String secondSessionId = event.get("sessionId").getAsString();
            assertFalse(secondSessionId.trim().isEmpty());
            assertFalse("Recovery must allocate a new session ID", firstSessionId.equals(secondSessionId));
            JsonObject snapshot = result(c, "engine.get_snapshot", "{}");
            assertEquals("CONNECTED", snapshot.get("state").getAsString());
            assertEquals(secondSessionId, snapshot.get("sessionId").getAsString());
            assertEquals("ADB_DEVICE_UNAVAILABLE", event.get("reasonCode").getAsString());
            assertEquals(event.get("reasonCode"), snapshot.get("degradedReason"));
            assertTrue(event.toString().contains("USB_ADB"));
            assertTrue(event.get("controlSessionAlive").getAsBoolean());
            assertTrue(client.isControlSessionAlive());
            assertFalse("Recovery control loop stays alive", controlTask.isDone());
        } finally {
            if (client != null) client.requestShutdown();
            executor.shutdownNow();
            assertTrue("Recovery client executor terminates", executor.awaitTermination(5, TimeUnit.SECONDS));
            if (controlTask != null) controlTask.get(1, TimeUnit.SECONDS);
        }
    }

    @Test public void shellSourcesAndV1AidlRemainIsolatedAndFrozen() throws Exception {
        String main = source("java/top/weixiansen574/hybridfilexfer/MainActivity.java");
        for (String forbidden : Arrays.asList("ClientActivity", "HFXServer", "HFXClient", "Shizuku.pingBinder",
                "Shizuku.getUid", "Shizuku.checkSelfPermission")) {
            assertFalse("MainActivity contains " + forbidden, main.contains(forbidden));
        }
    }

    @Test public void bookmarkUiAndManifestHaveNoLegacyDependencies() throws Exception {
        assertFalse(source("java/top/weixiansen574/hybridfilexfer/TransferActivity.java").contains("ConfigDB"));
        assertFalse(source("java/top/weixiansen574/hybridfilexfer/listadapter/BookmarkAdapter.java").contains("ConfigDB"));
        assertFalse(source("AndroidManifest.xml").contains(".ClientActivity"));
    }

    @Test public void v1AidlMethodOrderIsFrozen() throws Exception {
        Matcher methods = Pattern.compile("(?m)^\\s*(?:String|void)\\s+(\\w+)\\s*\\(")
                .matcher(source("aidl/top/weixiansen574/hybridfilexfer/aidl/IHfxEngine.aidl"));
        List<String> names = new ArrayList<>();
        while (methods.find()) names.add(methods.group(1));
        assertEquals(Arrays.asList("executeCommand", "getSnapshotJson", "refreshNicsJson", "startServer", "stopServer",
                "disconnect", "listFilesJson", "mkdir", "deleteFile", "startTransfer", "cancelTransfer", "registerCallback",
                "unregisterCallback"), names);
    }

    @Test public void controllerHasNoAndroidUiOrPrintStreamImports() throws Exception {
        Matcher imports = Pattern.compile("(?m)^import\\s+([^;]+);")
                .matcher(source("java/top/weixiansen574/hybridfilexfer/engine/HfxEngineController.java"));
        while (imports.find()) {
            String name = imports.group(1);
            assertFalse(name, name.startsWith("android.") || name.startsWith("androidx.")
                    || name.contains("PrintStream") || name.endsWith("Activity") || name.contains(".listadapter."));
        }
    }

    private static void authenticateFirstDataRail(Socket control, Socket data, int port) throws Exception {
        control.setSoTimeout(5000);
        DataOutputStream out = new DataOutputStream(control.getOutputStream());
        DataInputStream in = new DataInputStream(control.getInputStream());
        out.write(ProtocolConstants.MAGIC_CONTROL_BYTES);
        out.writeInt(ProtocolConstants.VERSION_CODE);
        out.writeInt(ProtocolConstants.ALL_V4_5_CAPS);
        out.writeUTF("truncated-handshake-test");
        out.write(new byte[ProtocolConstants.NONCE_LENGTH]);
        out.writeByte(1);
        out.flush();
        assertTrue("Control hello accepted", in.readBoolean());
        assertEquals(ProtocolConstants.VERSION_CODE, in.readInt());
        assertTrue("Decoupled rails negotiated",
                (in.readInt() & ProtocolConstants.CAP_DECOUPLED_DATA_RAILS) != 0);
        assertFalse("Loopback fixture requires no pairing", in.readBoolean());
        byte[] token = new byte[ProtocolConstants.SESSION_TOKEN_LENGTH];
        in.readFully(token);
        assertTrue(in.readInt() > 0);
        int railCount = in.readInt();
        assertTrue("At least one data rail required", railCount > 0);
        for (int i = 0; i < railCount; i++) {
            in.readUTF();
            in.readUnsignedByte();
            assertEquals("One stream per rail", 1, in.readUnsignedByte());
            in.readFully(new byte[in.readUnsignedByte()]);
            in.readFully(new byte[in.readUnsignedByte()]);
        }
        data.connect(new InetSocketAddress("127.0.0.1", port), 2000);
        data.setSoTimeout(2000);
        data.getOutputStream().write(DataChannelHandshake.encodeClientHello(token, 0, 0).array());
        data.getOutputStream().flush();
        assertEquals("Data hello authenticated", DataChannelHandshake.ACK_OK, data.getInputStream().read());
    }

    private static String source(String relative) throws IOException {
        File current = new File(System.getProperty("user.dir")).getAbsoluteFile();
        while (current != null) {
            for (String prefix : Arrays.asList("src/main", "HybridFileXfer-Android/app/src/main")) {
                File file = new File(new File(current, prefix), relative);
                if (file.isFile()) return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            }
            current = current.getParentFile();
        }
        throw new IOException("Required source unavailable: " + relative);
    }
    private static final class JvmWriteFileCall extends WriteFileCall {
        JvmWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount) {
            super(buffers, dequeCount);
        }

        @Override
        protected void createParentDirIfNotExists(String path) {
            File p = new File(path).getParentFile();
            if (p != null && !p.exists()) {
                p.mkdirs();
            }
        }

        @Override
        protected void tryMkdirs(String path) {
            new File(path).mkdirs();
        }

        @Override
        protected OpenFileHandle openWritableFile(String path, long totalSize, boolean preallocate) throws Exception {
            final RandomAccessFile raf = new RandomAccessFile(path, "rw");
            if (preallocate) {
                raf.setLength(totalSize);
            }
            final FileChannel ch = raf.getChannel();
            return new OpenFileHandle() {
                @Override public FileChannel getChannel() { return ch; }
                @Override public void close() throws IOException {
                    try { ch.close(); } finally { raf.close(); }
                }
            };
        }

        @Override
        protected boolean setFileLastModified(String path, long time) {
            return new File(path).setLastModified(time);
        }
    }

    private static final class JvmReadFileCall extends ReadFileCall {
        private RandomAccessFile raf;
        private FileChannel ch;

        JvmReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers, List<RemoteFile> files,
                        Directory localDir, Directory remoteDir, int threads, int blockSize) {
            super(buffers, files, localDir, remoteDir, threads, blockSize);
        }

        @Override protected boolean fileExists(String path) { return new File(path).exists(); }
        @Override protected List<RemoteFile> listFiles(String path) { return Utils.listRemoteFiles(path); }
        @Override protected FileChannel openFile(String path) throws Exception {
            raf = new RandomAccessFile(path, "r");
            ch = raf.getChannel();
            return ch;
        }
        @Override protected void closeFile() throws Exception {
            try { if (ch != null) ch.close(); } finally { if (raf != null) raf.close(); }
        }
    }

    private static final class LoopbackServer extends AbstractHFXServer {
        @Override protected ByteBuffer createBuffer(int size) { return ByteBuffer.allocateDirect(size); }
        @Override protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount) {
            return new JvmWriteFileCall(buffers, dequeCount);
        }
        @Override protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers,
                                                            List<RemoteFile> files, Directory localDir,
                                                            Directory remoteDir, int operateThreadCount) {
            return new JvmReadFileCall(buffers, files, localDir, remoteDir, operateThreadCount, negotiatedBlockSize);
        }
    }

    private static class LoopbackClient extends HFXClient {
        LoopbackClient(String host, int port, String homeDir) {
            super(host, port, homeDir);
        }

        @Override public ByteBuffer createBuffer(int size) { return ByteBuffer.allocateDirect(size); }
        @Override public long getAvailableMemoryMB() { return 512; }
        @Override protected boolean deleteLocalFile(String path) { return new File(path).delete(); }
        @Override protected boolean mkdir(String parent, String child) { return new File(parent, child).mkdirs(); }
        @Override protected List<RemoteFile> listFiles(String path) { return Utils.listRemoteFiles(path); }
        @Override protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount) {
            return new JvmWriteFileCall(buffers, dequeCount);
        }
        @Override protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers,
                                                            List<RemoteFile> files, Directory localDir,
                                                            Directory remoteDir, int operateThreadCount) {
            return new JvmReadFileCall(buffers, files, localDir, remoteDir, operateThreadCount, negotiatedBlockSize);
        }
    }

    private static class NoOpConnectCallback implements ConnectServerCallback {
        @Override public void onConnectingControlChannel(String address, int port) {}
        @Override public void onVersionMismatch(int localVersion, int remoteVersion) {}
        @Override public void onConnectControlFailed() {}
        @Override public void onConnectingTransferChannel(String name, InetAddress inetAddress, InetAddress bindAddress) {}
        @Override public void onConnectTransferChannelFailed(String name, InetAddress inetAddress, Exception e) {}
        @Override public void onOOM(int createdBuffers, int requiredBuffers, long maxMemoryMB, String osArch) {}
        @Override public void onRemoteOOM() {}
        @Override public void onConnectSuccess(List<String> channelNames) {}
    }
}
