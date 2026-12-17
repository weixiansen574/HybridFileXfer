package top.weixiansen574.hybridfilexfer.core.ipc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * CI-L0 golden fixture compatibility, forward-projection, and strict policy validation suite
 * covering all 44 golden JSON fixtures under {@code core/src/test/resources/ipc/{v1,v2}/*.json}.
 */
public class IpcSchemaGoldenFixtureTest {

    private static final List<String> ALL_44_FIXTURES = Collections.unmodifiableList(Arrays.asList(
            "v1/request-session-connect.json",
            "v1/request-server-start.json",
            "v1/response-engine-snapshot-pc.json",
            "v1/response-engine-snapshot-android.json",
            "v1/event-session-state-changed.json",
            "v1/event-transfer-progress.json",
            "v2/request-engine-negotiate.json",
            "v2/response-engine-negotiate.json",
            "v2/error-schema-unsupported.json",
            "v2/response-engine-snapshot-pc.json",
            "v2/response-engine-snapshot-android.json",
            "v2/response-engine-snapshot-unknown-fields.json",
            "v2/response-diag-get-events.json",
            "v2/response-diag-export-sanitized.json",
            "v2/response-auth-path-report.json",
            "v2/response-policy-get.json",
            "v2/request-policy-set.json",
            "v2/response-policy-set.json",
            "v2/request-policy-apply-recommendation.json",
            "v2/response-policy-apply-recommendation.json",
            "v2/response-policy-emergency-rollback.json",
            "v2/response-routing-get-diagnostics.json",
            "v2/response-routing-get-diagnostics-unknown.json",
            "v2/response-fs-quick-paths-list.json",
            "v2/request-fs-bookmarks-put.json",
            "v2/response-fs-bookmarks-put.json",
            "v2/request-fs-bookmarks-remove.json",
            "v2/response-fs-bookmarks-remove.json",
            "v2/response-fs-quick-paths-unavailable.json",
            "v2/request-session-set-reconnect-policy.json",
            "v2/response-session-set-reconnect-policy.json",
            "v2/event-session-reconnect-changed.json",
            "v2/event-rail-degraded.json",
            "v2/reserved-event-rail-added.json",
            "v2/reserved-event-rail-removed.json",
            "v2/event-diag-events-available.json",
            "v2/event-policy-changed.json",
            "v2/event-policy-rollback-completed.json",
            "v2/event-routing-diagnostics-updated.json",
            "v2/event-fs-quick-paths-changed.json",
            "v2/error-stale-policy.json",
            "v2/error-confirmation-required.json",
            "v2/error-unsupported-capability.json",
            "v2/error-invalid-policy-field.json"
    ));

    /**
     * Frozen v1 snapshot reader (exact v4.0.0-alpha.4 fields only) proving v1 shells can parse
     * v2 snapshots and unknown future fields without failing or mutating v1 semantics.
     */
    public static final class FrozenV1EngineSnapshot {
        public String engineRole;
        public int protocolVersion;
        public String engineVersion;
        public SessionState state = SessionState.IDLE;
        public String deviceId;
        public String deviceName;
        public String udcSpeed;
        public boolean vpnActive;
        public IpcDtos.AdbCapabilityInfo adb;
        public List<IpcDtos.NicInfo> nics = new ArrayList<>();
        public List<FrozenV1RailStatusInfo> rails = new ArrayList<>();
        public List<IpcDtos.PeerInfo> trustedPeers = new ArrayList<>();
        public List<IpcDtos.PeerInfo> discoveredPeers = new ArrayList<>();
        public String remoteHomeDir;
        public int remoteFileSystem;
    }

    public static final class FrozenV1RailStatusInfo {
        public int railId;
        public String name;
        public String type;
        public String address;
        public String bindAddress;
        public int streamCount;
        public String state;
        public String udcSpeed;
        public String lastError;
    }

    @Test
    public void testAll44GoldenFixturesExistAndAreSanitizedValidJsonUnderFrameLimit() throws Exception {
        assertEquals(44, ALL_44_FIXTURES.size());
        for (String rel : ALL_44_FIXTURES) {
            String raw = loadFixture(rel);
            assertFalse("Fixture exceeds 128 KiB frame cap: " + rel,
                    IpcFrameLimits.exceedsMaxFrameBytes(raw));
            assertFalse("Fixture must not leak real QR pairing URI: " + rel,
                    raw.contains("hfx://pair?"));
            JsonElement parsed = IpcJson.parse(raw);
            assertTrue("Fixture root must be JSON object: " + rel, parsed.isJsonObject());
            JsonObject root = parsed.getAsJsonObject();
            assertEquals("2.0", root.get("jsonrpc").getAsString());
            boolean hasResult = root.has("result") && !root.get("result").isJsonNull();
            boolean hasError = root.has("error") && !root.get("error").isJsonNull();
            assertFalse("JSON-RPC result and error must be mutually exclusive: " + rel,
                    hasResult && hasError);
        }
    }

    @Test
    public void testV1FixturesRoundTripAndLogicalSchemaVersionAbsence() throws Exception {
        JsonRpcRequest connectReq = parseFixture("v1/request-session-connect.json", JsonRpcRequest.class);
        assertEquals(IpcMethods.SESSION_CONNECT, connectReq.method);
        IpcPayloads.SessionConnectParams connectParams =
                IpcJson.fromJson(connectReq.params, IpcPayloads.SessionConnectParams.class);
        assertEquals("direct", connectParams.mode);
        assertEquals("192.168.50.20", connectParams.host);
        assertTrue(connectParams.autoSubnetBind);

        JsonRpcRequest startReq = parseFixture("v1/request-server-start.json", JsonRpcRequest.class);
        assertEquals(IpcMethods.SERVER_START, startReq.method);
        IpcPayloads.ServerStartParams startParams =
                IpcJson.fromJson(startReq.params, IpcPayloads.ServerStartParams.class);
        assertEquals(5740, startParams.port);
        assertEquals(1, startParams.selectedRails.size());

        JsonRpcResponse pcResp = parseFixture("v1/response-engine-snapshot-pc.json", JsonRpcResponse.class);
        assertTrue(pcResp.isSuccess());
        IpcDtos.EngineSnapshot pcSnap = IpcJson.fromJson(pcResp.result, IpcDtos.EngineSnapshot.class);
        assertEquals("pc", pcSnap.engineRole);
        assertEquals(400, pcSnap.protocolVersion);
        assertNull("v1 snapshot must have absent ipcSchemaVersion (logical v1)", pcSnap.ipcSchemaVersion);
        assertEquals(SessionState.CONNECTED, pcSnap.state);

        JsonRpcResponse andResp = parseFixture("v1/response-engine-snapshot-android.json", JsonRpcResponse.class);
        assertTrue(andResp.isSuccess());
        IpcDtos.EngineSnapshot andSnap = IpcJson.fromJson(andResp.result, IpcDtos.EngineSnapshot.class);
        assertEquals("android", andSnap.engineRole);
        assertNull(andSnap.ipcSchemaVersion);
        assertEquals(SessionState.DISCOVERING, andSnap.state);

        JsonRpcNotification stateEv = parseFixture("v1/event-session-state-changed.json", JsonRpcNotification.class);
        assertEquals(IpcEvents.SESSION_STATE_CHANGED, stateEv.method);
        IpcPayloads.SessionStateChangedPayload sc =
                IpcJson.fromJson(stateEv.params, IpcPayloads.SessionStateChangedPayload.class);
        assertEquals(SessionState.CONNECTING, sc.prev);
        assertEquals(SessionState.CONNECTED, sc.current);
        assertNull(sc.snapshotRevision);

        JsonRpcNotification progEv = parseFixture("v1/event-transfer-progress.json", JsonRpcNotification.class);
        assertEquals(IpcEvents.TRANSFER_PROGRESS, progEv.method);
        IpcPayloads.TransferProgressPayload prog =
                IpcJson.fromJson(progEv.params, IpcPayloads.TransferProgressPayload.class);
        assertEquals("upload", prog.direction);
        assertEquals(104857600L, prog.totalBytes);
    }

    @Test
    public void testFrozenV1ReaderParsesV2AndUnknownFieldSnapshotsSafely() throws Exception {
        String[] snapshotFixtures = new String[]{
                "v2/response-engine-snapshot-pc.json",
                "v2/response-engine-snapshot-android.json",
                "v2/response-engine-snapshot-unknown-fields.json"
        };
        for (String rel : snapshotFixtures) {
            JsonRpcResponse resp = parseFixture(rel, JsonRpcResponse.class);
            assertTrue(resp.isSuccess());

            // 1) Frozen v1 client reads common v1 fields cleanly while ignoring v2 & unknown fields
            FrozenV1EngineSnapshot v1View = IpcJson.fromJson(resp.result, FrozenV1EngineSnapshot.class);
            assertNotNull(v1View.engineRole);
            assertEquals(400, v1View.protocolVersion);
            assertEquals(SessionState.CONNECTED, v1View.state);

            // 2) v2 client reads all v2 fields cleanly & never advertises rail.hotplug.v1
            IpcDtos.EngineSnapshot v2View = IpcJson.fromJson(resp.result, IpcDtos.EngineSnapshot.class);
            assertEquals(Integer.valueOf(2), v2View.ipcSchemaVersion);
            assertNotNull(v2View.capabilities);
            assertFalse("v4.5-0/v4.5-a must NOT advertise rail.hotplug.v1",
                    v2View.capabilities.contains(IpcCapabilities.RAIL_HOTPLUG_V1));
            assertEquals(v1View.deviceId, v2View.deviceId);
            assertEquals(v1View.remoteHomeDir, v2View.remoteHomeDir);
            assertEquals(v1View.rails.size(), v2View.rails.size());
        }
    }

    @Test
    public void testAllV2RequestsResponsesEventsAndErrorsSemanticRoundTrip() throws Exception {
        // Negotiate
        JsonRpcRequest negReq = parseFixture("v2/request-engine-negotiate.json", JsonRpcRequest.class);
        assertEquals(IpcMethods.ENGINE_NEGOTIATE, negReq.method);
        IpcV2Dtos.IpcNegotiationRequest negParams =
                IpcJson.fromJson(negReq.params, IpcV2Dtos.IpcNegotiationRequest.class);
        assertEquals(Integer.valueOf(1), negParams.minIpcSchemaVersion);
        assertEquals(Integer.valueOf(2), negParams.maxIpcSchemaVersion);

        JsonRpcResponse negResp = parseFixture("v2/response-engine-negotiate.json", JsonRpcResponse.class);
        IpcV2Dtos.IpcNegotiationResult negRes =
                roundTrip(negResp.result, IpcV2Dtos.IpcNegotiationResult.class);
        assertEquals(2, negRes.ipcSchemaVersion);
        assertFalse(negRes.capabilities.contains(IpcCapabilities.RAIL_HOTPLUG_V1));

        assertErrorFixture("v2/error-schema-unsupported.json",
                JsonRpcError.INVALID_PARAMS, IpcFrameLimits.REASON_SCHEMA_UNSUPPORTED);

        // Diagnostics
        JsonRpcResponse diagEvents = parseFixture("v2/response-diag-get-events.json", JsonRpcResponse.class);
        IpcV2Dtos.DiagnosticEventsPage page = roundTrip(diagEvents.result, IpcV2Dtos.DiagnosticEventsPage.class);
        assertEquals(1, page.events.size());
        assertEquals(Long.valueOf(101L), page.nextSequence);
        assertEquals(Long.valueOf(12L), page.droppedCount);

        JsonRpcResponse diagExport = parseFixture("v2/response-diag-export-sanitized.json", JsonRpcResponse.class);
        IpcV2Dtos.SanitizedDiagnosticExport exp =
                roundTrip(diagExport.result, IpcV2Dtos.SanitizedDiagnosticExport.class);
        assertEquals("application/x-ndjson", exp.mimeType);
        assertEquals(Integer.valueOf(1), exp.redactionVersion);
        assertTrue(exp.content.contains("[REDACTED]"));

        // Auth & Policy
        JsonRpcResponse authResp = parseFixture("v2/response-auth-path-report.json", JsonRpcResponse.class);
        IpcV2Dtos.AuthPathReport auth = roundTrip(authResp.result, IpcV2Dtos.AuthPathReport.class);
        assertEquals("T1", auth.effectiveTier);
        assertEquals("T1", auth.derivedTier);
        assertEquals(1, auth.channels.size());

        JsonRpcResponse polGet = parseFixture("v2/response-policy-get.json", JsonRpcResponse.class);
        IpcV2Dtos.PolicyView polView = roundTrip(polGet.result, IpcV2Dtos.PolicyView.class);
        assertEquals(Long.valueOf(2L), polView.config.revision);
        assertEquals(1, polView.recommendations.size());

        JsonRpcRequest polSetReq = parseFixture("v2/request-policy-set.json", JsonRpcRequest.class);
        IpcV2Dtos.TransferPolicyPatch validPatch =
                IpcV2PolicyValidator.validateAndParsePatch(polSetReq.params.getAsJsonObject("patch"));
        assertEquals("MANUAL_OVERRIDE", validPatch.mode);
        assertEquals(Boolean.FALSE, validPatch.usbAdbEnabled);

        JsonRpcResponse polSetResp = parseFixture("v2/response-policy-set.json", JsonRpcResponse.class);
        assertTrue(roundTrip(polSetResp.result, IpcV2Dtos.PolicyMutationResult.class).ok);

        JsonRpcRequest applyRecReq = parseFixture("v2/request-policy-apply-recommendation.json", JsonRpcRequest.class);
        IpcV2Dtos.PolicyApplyRecommendationParams applyRecParams =
                IpcJson.fromJson(applyRecReq.params, IpcV2Dtos.PolicyApplyRecommendationParams.class);
        assertEquals("rec-socket-buffer-auto", applyRecParams.recommendationId);

        JsonRpcResponse applyRecResp = parseFixture("v2/response-policy-apply-recommendation.json", JsonRpcResponse.class);
        assertTrue(roundTrip(applyRecResp.result, IpcV2Dtos.PolicyMutationResult.class).ok);

        JsonRpcResponse rollbackResp = parseFixture("v2/response-policy-emergency-rollback.json", JsonRpcResponse.class);
        IpcV2Dtos.PolicyMutationResult rb = roundTrip(rollbackResp.result, IpcV2Dtos.PolicyMutationResult.class);
        assertEquals("COMPLETE", rb.rollbackState);

        // Routing
        JsonRpcResponse rtResp = parseFixture("v2/response-routing-get-diagnostics.json", JsonRpcResponse.class);
        IpcV2Dtos.RoutingView rtView = roundTrip(rtResp.result, IpcV2Dtos.RoutingView.class);
        assertEquals("RFC1918_ONLY", rtView.report.scope);
        assertEquals("FAKE_IP", rtView.report.dnsClassification);
        assertEquals(2, rtView.report.directions.size());
        assertEquals(1, rtView.guidanceCards.size());

        JsonRpcResponse rtUnknownResp =
                parseFixture("v2/response-routing-get-diagnostics-unknown.json", JsonRpcResponse.class);
        IpcV2Dtos.RoutingView rtUnknown = roundTrip(rtUnknownResp.result, IpcV2Dtos.RoutingView.class);
        assertEquals("UNKNOWN", rtUnknown.report.confidence);
        assertEquals("UNKNOWN", rtUnknown.report.directions.get(0).observedPath);

        // Quick paths & Bookmarks
        JsonRpcResponse qpListResp = parseFixture("v2/response-fs-quick-paths-list.json", JsonRpcResponse.class);
        IpcV2Dtos.QuickPathsListResult qpList = roundTrip(qpListResp.result, IpcV2Dtos.QuickPathsListResult.class);
        assertEquals(4, qpList.quickPaths.size());
        assertEquals("HOME_OVERRIDE", qpList.quickPaths.get(0).kind);
        assertEquals("DESKTOP", qpList.quickPaths.get(1).kind);
        assertEquals("DOWNLOADS", qpList.quickPaths.get(2).kind);
        assertEquals("FAVORITE", qpList.quickPaths.get(3).kind);

        JsonRpcRequest bmPutReq = parseFixture("v2/request-fs-bookmarks-put.json", JsonRpcRequest.class);
        assertEquals(IpcMethods.FS_BOOKMARKS_PUT, bmPutReq.method);
        assertEquals("D:\\Projects", IpcJson.fromJson(bmPutReq.params, IpcV2Dtos.BookmarksPutParams.class).path);

        JsonRpcResponse bmPutResp = parseFixture("v2/response-fs-bookmarks-put.json", JsonRpcResponse.class);
        assertTrue(roundTrip(bmPutResp.result, IpcV2Dtos.BookmarksMutationResult.class).ok);

        JsonRpcRequest bmRemReq = parseFixture("v2/request-fs-bookmarks-remove.json", JsonRpcRequest.class);
        assertEquals(IpcMethods.FS_BOOKMARKS_REMOVE, bmRemReq.method);
        assertEquals("fav-0123456789abcdef",
                IpcJson.fromJson(bmRemReq.params, IpcV2Dtos.BookmarksRemoveParams.class).id);

        JsonRpcResponse bmRemResp = parseFixture("v2/response-fs-bookmarks-remove.json", JsonRpcResponse.class);
        assertEquals(3, roundTrip(bmRemResp.result, IpcV2Dtos.BookmarksMutationResult.class).quickPaths.size());

        JsonRpcResponse qpUnavail = parseFixture("v2/response-fs-quick-paths-unavailable.json", JsonRpcResponse.class);
        IpcV2Dtos.QuickPathsListResult unavailList =
                roundTrip(qpUnavail.result, IpcV2Dtos.QuickPathsListResult.class);
        assertEquals(Boolean.FALSE, unavailList.quickPaths.get(0).available);
        assertEquals("PEER_CAPABILITY_ABSENT", unavailList.quickPaths.get(0).unavailableReason);

        // Reconnect policy
        JsonRpcRequest rcReq = parseFixture("v2/request-session-set-reconnect-policy.json", JsonRpcRequest.class);
        IpcV2Dtos.SessionSetReconnectPolicyParams rcParams =
                IpcJson.fromJson(rcReq.params, IpcV2Dtos.SessionSetReconnectPolicyParams.class);
        assertEquals(Boolean.TRUE, rcParams.reconnectPolicy.enabled);

        JsonRpcResponse rcResp = parseFixture("v2/response-session-set-reconnect-policy.json", JsonRpcResponse.class);
        IpcV2Dtos.SessionSetReconnectPolicyResult rcRes =
                roundTrip(rcResp.result, IpcV2Dtos.SessionSetReconnectPolicyResult.class);
        assertEquals("IDLE", rcRes.reconnectStatus.phase);

        // All 9 new v2 events (7 active + 2 reserved)
        JsonRpcNotification rcEv = parseFixture("v2/event-session-reconnect-changed.json", JsonRpcNotification.class);
        assertEquals(IpcEvents.SESSION_RECONNECT_CHANGED, rcEv.method);
        assertEquals("WAITING",
                roundTrip(rcEv.params, IpcV2Dtos.SessionReconnectChangedPayload.class).reconnectStatus.phase);

        JsonRpcNotification degEv = parseFixture("v2/event-rail-degraded.json", JsonRpcNotification.class);
        assertEquals(IpcEvents.RAIL_DEGRADED, degEv.method);
        IpcV2Dtos.RailChangePayload deg = roundTrip(degEv.params, IpcV2Dtos.RailChangePayload.class);
        assertEquals(Boolean.TRUE, deg.controlSessionAlive);
        assertEquals("ADB_DEVICE_UNAVAILABLE", deg.reasonCode);

        JsonRpcNotification addEv = parseFixture("v2/reserved-event-rail-added.json", JsonRpcNotification.class);
        assertEquals(IpcEvents.RAIL_ADDED, addEv.method);
        assertEquals("HOTPLUG_ATTACHED", roundTrip(addEv.params, IpcV2Dtos.RailChangePayload.class).reasonCode);

        JsonRpcNotification remEv = parseFixture("v2/reserved-event-rail-removed.json", JsonRpcNotification.class);
        assertEquals(IpcEvents.RAIL_REMOVED, remEv.method);
        assertEquals("USB_UNPLUGGED", roundTrip(remEv.params, IpcV2Dtos.RailChangePayload.class).reasonCode);

        JsonRpcNotification diagAvailEv = parseFixture("v2/event-diag-events-available.json", JsonRpcNotification.class);
        assertEquals(IpcEvents.DIAG_EVENTS_AVAILABLE, diagAvailEv.method);
        assertEquals(Long.valueOf(101L),
                roundTrip(diagAvailEv.params, IpcV2Dtos.DiagEventsAvailablePayload.class).latestSequence);

        JsonRpcNotification polChgEv = parseFixture("v2/event-policy-changed.json", JsonRpcNotification.class);
        assertEquals(IpcEvents.POLICY_CHANGED, polChgEv.method);
        assertTrue(roundTrip(polChgEv.params, IpcV2Dtos.PolicyMutationResult.class).ok);

        JsonRpcNotification rbDoneEv = parseFixture("v2/event-policy-rollback-completed.json", JsonRpcNotification.class);
        assertEquals(IpcEvents.POLICY_ROLLBACK_COMPLETED, rbDoneEv.method);
        assertEquals("COMPLETE", roundTrip(rbDoneEv.params, IpcV2Dtos.PolicyMutationResult.class).rollbackState);

        JsonRpcNotification rtUpdEv = parseFixture("v2/event-routing-diagnostics-updated.json", JsonRpcNotification.class);
        assertEquals(IpcEvents.ROUTING_DIAGNOSTICS_UPDATED, rtUpdEv.method);
        assertEquals("FAKE_IP", roundTrip(rtUpdEv.params, IpcV2Dtos.RoutingView.class).report.dnsClassification);

        JsonRpcNotification qpChgEv = parseFixture("v2/event-fs-quick-paths-changed.json", JsonRpcNotification.class);
        assertEquals(IpcEvents.FS_QUICK_PATHS_CHANGED, qpChgEv.method);
        assertEquals(4, roundTrip(qpChgEv.params, IpcV2Dtos.FsQuickPathsChangedPayload.class).quickPaths.size());

        // Error fixtures
        assertErrorFixture("v2/error-stale-policy.json",
                JsonRpcError.INVALID_STATE, IpcFrameLimits.REASON_STALE_POLICY_REVISION);
        assertErrorFixture("v2/error-confirmation-required.json",
                JsonRpcError.INVALID_STATE, IpcFrameLimits.REASON_CONFIRMATION_REQUIRED);
        assertErrorFixture("v2/error-unsupported-capability.json",
                JsonRpcError.METHOD_NOT_FOUND, IpcFrameLimits.REASON_UNSUPPORTED_CAPABILITY);
        assertErrorFixture("v2/error-invalid-policy-field.json",
                JsonRpcError.INVALID_PARAMS, IpcFrameLimits.REASON_INVALID_POLICY_FIELD);
    }

    @Test
    public void testContractEngineRejectsUnknownPolicyKeysZeroMutationAndHandlesOverflowAndReconnectClock()
            throws Exception {
        final List<String> emittedEvents = new CopyOnWriteArrayList<>();
        final AtomicLong fakeClock = new AtomicLong(1_765_900_000_000L);
        IpcV2ContractEngine engine = new IpcV2ContractEngine(
                "pc", "pc-test", IpcCapabilities.DEFAULT_V2_CAPABILITIES,
                new IpcV2ContractEngine.EventEmitter() {
                    @Override
                    public void emit(String eventName, Object payload) {
                        emittedEvents.add(eventName);
                    }
                });
        engine.setClock(new IpcV2ContractEngine.Clock() {
            @Override
            public long currentTimeMillis() {
                return fakeClock.get();
            }
        });

        // 1) Unknown policy patch key MUST fail validation with ZERO state mutation
        long revBefore = engine.getPolicyView().config.revision;
        JsonObject badParams = new JsonObject();
        badParams.addProperty("expectedRevision", revBefore);
        JsonObject badPatch = new JsonObject();
        badPatch.addProperty("usbAdbEnabled", false);
        badPatch.addProperty("rawSysfsCmd", "echo 1 > /sys/forbidden");
        badParams.add("patch", badPatch);
        try {
            engine.setPolicy(badParams);
            fail("Expected unknown policy patch key to fail validation");
        } catch (IpcV2ContractEngine.ContractException expected) {
            assertEquals(JsonRpcError.INVALID_PARAMS, expected.code);
            assertEquals(IpcFrameLimits.REASON_INVALID_POLICY_FIELD,
                    expected.data.get("reasonCode").getAsString());
        }
        assertEquals("Policy revision must remain untouched after rejected patch",
                Long.valueOf(revBefore), engine.getPolicyView().config.revision);
        assertEquals("usbAdbEnabled must remain untouched after rejected patch",
                Boolean.TRUE, engine.getPolicyView().config.usbAdbEnabled);

        // 2) Diagnostic ring overflow (>1024) + secret redaction + bounded NDJSON export
        for (int i = 0; i < IpcFrameLimits.DIAG_RING_CAPACITY + 25; i++) {
            Map<String, String> attrs = Collections.singletonMap("pairUri", "hfx://pair?v=1&t=secret" + i);
            engine.recordDiagnosticEvent("INFO", "test", "DIAG_" + i,
                    "Checking token=abc" + i + " uri=hfx://pair?v=1&t=xyz", 0, 100L, attrs);
        }
        IpcV2Dtos.DiagnosticEventsQuery q = new IpcV2Dtos.DiagnosticEventsQuery();
        q.afterSequence = 0L;
        q.limit = 50;
        IpcV2Dtos.DiagnosticEventsPage page = engine.getDiagnosticEvents(q);
        assertEquals(50, page.events.size());
        assertEquals(Long.valueOf(25L), page.droppedCount);
        assertEquals(Long.valueOf(26L), page.oldestSequence);
        assertTrue(page.hasMore);
        assertFalse("Redacted message must never retain secret token",
                page.events.get(0).message.contains("abc25"));
        assertFalse("Redacted message must never retain pair URI params",
                page.events.get(0).message.contains("t=xyz"));
        assertEquals("[REDACTED]", page.events.get(0).attributes.get("pairUri"));

        IpcV2Dtos.SanitizedExportParams expParams = new IpcV2Dtos.SanitizedExportParams();
        expParams.afterSequence = 0L;
        expParams.limit = 100;
        expParams.format = "ndjson";
        IpcV2Dtos.SanitizedDiagnosticExport exp = engine.exportSanitizedDiagnostics(expParams);
        assertEquals("application/x-ndjson", exp.mimeType);
        assertFalse(IpcFrameLimits.exceedsMaxFrameBytes(exp.content));

        // 3) Fake-clock deterministic reconnect backoff & exhaustion
        IpcV2Dtos.SessionSetReconnectPolicyParams rpParams = new IpcV2Dtos.SessionSetReconnectPolicyParams();
        rpParams.reconnectPolicy = new IpcV2Dtos.ReconnectPolicy();
        rpParams.reconnectPolicy.enabled = Boolean.TRUE;
        rpParams.reconnectPolicy.trustedPeersOnly = Boolean.TRUE;
        rpParams.reconnectPolicy.initialBackoffMs = 1000L;
        rpParams.reconnectPolicy.maxBackoffMs = 4000L;
        rpParams.reconnectPolicy.multiplier = 2.0d;
        rpParams.reconnectPolicy.jitterRatio = 0.0d;
        rpParams.reconnectPolicy.maxAttempts = 2;
        engine.setReconnectPolicy(rpParams);

        IpcV2Dtos.ReconnectStatus s1 = engine.recordReconnectBackoff("CONTROL_EOF");
        assertEquals("WAITING", s1.phase);
        assertEquals(Integer.valueOf(1), s1.attempt);
        assertEquals(Long.valueOf(1000L), s1.currentBackoffMs);
        assertEquals(Long.valueOf(fakeClock.get() + 1000L), s1.nextRetryAtEpochMs);

        fakeClock.addAndGet(1000L);
        IpcV2Dtos.ReconnectStatus s2 = engine.recordReconnectBackoff("CONTROL_EOF");
        assertEquals("WAITING", s2.phase);
        assertEquals(Integer.valueOf(2), s2.attempt);
        assertEquals(Long.valueOf(2000L), s2.currentBackoffMs);

        IpcV2Dtos.ReconnectStatus s3 = engine.recordReconnectBackoff("CONTROL_EOF");
        assertEquals("EXHAUSTED", s3.phase);
        assertTrue(emittedEvents.contains(IpcEvents.SESSION_RECONNECT_CHANGED));
    }

    private static void assertErrorFixture(String rel, int expectedCode, String expectedReasonCode) throws Exception {
        JsonRpcResponse resp = parseFixture(rel, JsonRpcResponse.class);
        assertFalse(resp.isSuccess());
        assertNotNull(resp.error);
        assertEquals(expectedCode, resp.error.code);
        assertNotNull(resp.error.data);
        assertEquals(expectedReasonCode, resp.error.data.getAsJsonObject().get("reasonCode").getAsString());
    }

    private static <T> T roundTrip(JsonElement tree, Class<T> clazz) {
        T decoded = IpcJson.fromJson(tree, clazz);
        assertNotNull(decoded);
        JsonElement reEncoded = IpcJson.toJsonTree(decoded);
        assertEquals("Semantic tree mismatch after DTO round-trip for " + clazz.getSimpleName(),
                tree, reEncoded);
        return decoded;
    }

    private static <T> T parseFixture(String rel, Class<T> clazz) throws IOException {
        return IpcJson.fromJson(loadFixture(rel), clazz);
    }

    private static String loadFixture(String rel) throws IOException {
        String resourcePath = "/ipc/" + rel;
        try (InputStream is = IpcSchemaGoldenFixtureTest.class.getResourceAsStream(resourcePath)) {
            assertNotNull("Missing golden fixture resource: " + resourcePath, is);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
