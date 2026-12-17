package top.weixiansen574.hybridfilexfer.pc.engine.ipc;

import com.google.gson.JsonElement;
import com.google.gson.JsonSyntaxException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.CopyOnWriteArrayList;

import top.weixiansen574.hybridfilexfer.core.ipc.IpcFrameLimits;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcJson;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcMethods;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcPayloads;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcV2ContractEngine;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcV2Dtos;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcError;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcRequest;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcResponse;
import top.weixiansen574.hybridfilexfer.pc.engine.PcEngineRuntime;

/**
 * Unified JSON-RPC 2.0 request router, token authenticator, and multi-subscriber event broadcaster.
 *
 * <p>Shared identically by {@link StdioIpcTransport} (Sidecar mode),
 * {@link LocalSocketIpcTransport} (Unix domain socket / Loopback + ephemeral token mode), and
 * the {@code pc-shell} thin CLI adapter.</p>
 */
public class JsonRpcDispatcher {

    /**
     * Event sink implemented by each connected transport client.
     */
    @FunctionalInterface
    public interface EventSink {
        void sendNotification(String ndjsonLine);
    }

    /**
     * Dispatch outcome indicating the serialized JSON-RPC response, whether {@code engine.shutdown}
     * was accepted, and whether token authentication succeeded for this request.
     */
    public static final class DispatchResult {
        public final JsonRpcResponse response;
        public final boolean shutdownRequested;
        public final boolean authenticated;

        public DispatchResult(JsonRpcResponse response, boolean shutdownRequested) {
            this(response, shutdownRequested, true);
        }

        public DispatchResult(JsonRpcResponse response, boolean shutdownRequested, boolean authenticated) {
            this.response = response;
            this.shutdownRequested = shutdownRequested;
            this.authenticated = authenticated;
        }

        public String toJsonLine() {
            return IpcJson.toJson(response);
        }
    }

    private final PcEngineRuntime runtime;
    private final String requiredToken;
    private final CopyOnWriteArrayList<EventSink> subscribers = new CopyOnWriteArrayList<>();

    public JsonRpcDispatcher(PcEngineRuntime runtime) {
        this(runtime, null);
    }

    public JsonRpcDispatcher(PcEngineRuntime runtime, String requiredToken) {
        if (runtime == null) {
            throw new IllegalArgumentException("runtime must not be null");
        }
        this.runtime = runtime;
        this.requiredToken = (requiredToken != null && !requiredToken.isEmpty()) ? requiredToken : null;
        this.runtime.addEventListener(this::broadcastEvent);
    }

    public PcEngineRuntime getRuntime() {
        return runtime;
    }

    public boolean isTokenAuthEnabled() {
        return requiredToken != null;
    }

    public void addSubscriber(EventSink sink) {
        if (sink != null) {
            subscribers.addIfAbsent(sink);
        }
    }

    public void removeSubscriber(EventSink sink) {
        if (sink != null) {
            subscribers.remove(sink);
        }
    }

    public int getSubscriberCount() {
        return subscribers.size();
    }

    public DispatchResult dispatchLine(String rawLine) {
        if (IpcFrameLimits.exceedsMaxFrameBytes(rawLine)) {
            return new DispatchResult(
                    JsonRpcResponse.error(null, new JsonRpcError(
                            JsonRpcError.INVALID_REQUEST,
                            "IPC JSON frame exceeds " + IpcFrameLimits.MAX_FRAME_BYTES + " byte limit",
                            IpcFrameLimits.reasonData(IpcFrameLimits.REASON_FRAME_TOO_LARGE))),
                    false,
                    false);
        }
        JsonRpcRequest req;
        try {
            req = IpcJson.fromJson(rawLine, JsonRpcRequest.class);
        } catch (JsonSyntaxException e) {
            return new DispatchResult(
                    JsonRpcResponse.error(null, JsonRpcError.PARSE_ERROR, "Malformed JSON: " + e.getMessage()),
                    false,
                    false);
        }
        if (req == null || req.method == null || req.method.trim().isEmpty()) {
            return new DispatchResult(
                    JsonRpcResponse.error(req != null ? req.id : null,
                            JsonRpcError.INVALID_REQUEST, "Missing JSON-RPC method"),
                    false,
                    false);
        }
        return dispatchRequest(req);
    }

    public DispatchResult dispatchRequest(JsonRpcRequest req) {
        JsonElement id = req.id;
        if (requiredToken != null && !constantTimeEquals(requiredToken, req.token)) {
            return new DispatchResult(
                    JsonRpcResponse.error(id, JsonRpcError.UNAUTHORIZED, "Invalid or missing IPC token"),
                    false,
                    false);
        }

        String method = req.method.trim();
        try {
            switch (method) {
                case IpcMethods.ENGINE_NEGOTIATE: {
                    IpcV2Dtos.IpcNegotiationRequest params =
                            decodeParams(req, IpcV2Dtos.IpcNegotiationRequest.class);
                    return ok(id, runtime.negotiate(params), false);
                }

                case IpcMethods.ENGINE_GET_SNAPSHOT:
                    return ok(id, runtime.getSnapshot(), false);

                case IpcMethods.ENGINE_REFRESH_NICS:
                    return ok(id, runtime.refreshNics(), false);

                case IpcMethods.ENGINE_SHUTDOWN:
                    return ok(id, runtime.shutdown(), true);

                case IpcMethods.SESSION_CONNECT: {
                    IpcPayloads.SessionConnectParams params = decodeParams(req, IpcPayloads.SessionConnectParams.class);
                    return ok(id, runtime.connect(params), false);
                }

                case IpcMethods.SESSION_DISCONNECT:
                    return ok(id, runtime.disconnect(), false);

                case IpcMethods.SESSION_SET_RECONNECT_POLICY: {
                    IpcV2Dtos.SessionSetReconnectPolicyParams params =
                            decodeParams(req, IpcV2Dtos.SessionSetReconnectPolicyParams.class);
                    return ok(id, runtime.setReconnectPolicy(params), false);
                }

                case IpcMethods.FS_LIST: {
                    IpcPayloads.FsListParams params = decodeParams(req, IpcPayloads.FsListParams.class);
                    return ok(id, runtime.listFiles(params), false);
                }

                case IpcMethods.FS_MKDIR: {
                    IpcPayloads.FsMkdirParams params = decodeParams(req, IpcPayloads.FsMkdirParams.class);
                    return ok(id, runtime.mkdir(params), false);
                }

                case IpcMethods.FS_DELETE: {
                    IpcPayloads.FsDeleteParams params = decodeParams(req, IpcPayloads.FsDeleteParams.class);
                    return ok(id, runtime.deleteFile(params), false);
                }

                case IpcMethods.FS_QUICK_PATHS_LIST: {
                    IpcV2Dtos.QuickPathsListParams params =
                            decodeParams(req, IpcV2Dtos.QuickPathsListParams.class);
                    return ok(id, runtime.listQuickPaths(params), false);
                }

                case IpcMethods.FS_BOOKMARKS_PUT: {
                    IpcV2Dtos.BookmarksPutParams params =
                            decodeParams(req, IpcV2Dtos.BookmarksPutParams.class);
                    return ok(id, runtime.putBookmark(params), false);
                }

                case IpcMethods.FS_BOOKMARKS_REMOVE: {
                    IpcV2Dtos.BookmarksRemoveParams params =
                            decodeParams(req, IpcV2Dtos.BookmarksRemoveParams.class);
                    return ok(id, runtime.removeBookmark(params), false);
                }

                case IpcMethods.TRANSFER_START: {
                    IpcPayloads.TransferStartParams params = decodeParams(req, IpcPayloads.TransferStartParams.class);
                    return ok(id, runtime.startTransfer(params), false);
                }

                case IpcMethods.TRANSFER_CANCEL:
                    return ok(id, runtime.cancelTransfer(), false);

                case IpcMethods.PAIR_START_QR: {
                    IpcPayloads.PairStartParams params = decodeParams(req, IpcPayloads.PairStartParams.class);
                    return ok(id, runtime.startQrPairing(params), false);
                }

                case IpcMethods.PAIR_CANCEL:
                    return ok(id, runtime.cancelPairing(), false);

                case IpcMethods.PEERS_LIST:
                    return ok(id, runtime.listTrustedPeers(), false);

                case IpcMethods.PEERS_REMOVE: {
                    IpcPayloads.PeerRemoveParams params = decodeParams(req, IpcPayloads.PeerRemoveParams.class);
                    return ok(id, runtime.removeTrustedPeer(params), false);
                }

                case IpcMethods.DIAG_GET_EVENTS: {
                    IpcV2Dtos.DiagnosticEventsQuery params =
                            decodeParams(req, IpcV2Dtos.DiagnosticEventsQuery.class);
                    return ok(id, runtime.getDiagnosticEvents(params), false);
                }

                case IpcMethods.DIAG_EXPORT_SANITIZED: {
                    IpcV2Dtos.SanitizedExportParams params =
                            decodeParams(req, IpcV2Dtos.SanitizedExportParams.class);
                    return ok(id, runtime.exportSanitizedDiagnostics(params), false);
                }

                case IpcMethods.AUTH_GET_PATH_REPORT:
                    return ok(id, runtime.getAuthPathReport(), false);

                case IpcMethods.POLICY_GET:
                    return ok(id, runtime.getPolicyView(), false);

                case IpcMethods.POLICY_SET:
                    return ok(id, runtime.setPolicy(req.params), false);

                case IpcMethods.POLICY_APPLY_RECOMMENDATION: {
                    IpcV2Dtos.PolicyApplyRecommendationParams params =
                            decodeParams(req, IpcV2Dtos.PolicyApplyRecommendationParams.class);
                    return ok(id, runtime.applyPolicyRecommendation(params), false);
                }

                case IpcMethods.POLICY_EMERGENCY_ROLLBACK: {
                    IpcV2Dtos.PolicyEmergencyRollbackParams params =
                            decodeParams(req, IpcV2Dtos.PolicyEmergencyRollbackParams.class);
                    return ok(id, runtime.emergencyPolicyRollback(params), false);
                }

                case IpcMethods.ROUTING_GET_DIAGNOSTICS:
                    return ok(id, runtime.getRoutingDiagnostics(), false);

                case IpcMethods.PAIR_SUBMIT_QR_URI:
                case IpcMethods.SERVER_START:
                case IpcMethods.SERVER_STOP:
                    return new DispatchResult(
                            JsonRpcResponse.error(id, JsonRpcError.METHOD_NOT_FOUND,
                                    "Method is only supported on Android engine: " + method),
                            false,
                            true);

                default:
                    return new DispatchResult(
                            JsonRpcResponse.error(id, JsonRpcError.METHOD_NOT_FOUND, "Unknown method: " + method),
                            false,
                            true);
            }
        } catch (IpcV2ContractEngine.ContractException e) {
            return new DispatchResult(
                    JsonRpcResponse.error(id, new JsonRpcError(e.code, e.getMessage(), e.data)),
                    false,
                    true);
        } catch (PcEngineRuntime.EngineException e) {
            return new DispatchResult(JsonRpcResponse.error(id, e.errorCode, e.getMessage()), false, true);
        } catch (JsonSyntaxException e) {
            return new DispatchResult(
                    JsonRpcResponse.error(id, JsonRpcError.INVALID_PARAMS, "Invalid params: " + e.getMessage()),
                    false,
                    true);
        } catch (Exception e) {
            return new DispatchResult(
                    JsonRpcResponse.error(id, JsonRpcError.INTERNAL_ERROR,
                            e.getMessage() != null ? e.getMessage() : e.toString()),
                    false,
                    true);
        }
    }

    private void broadcastEvent(String eventName, Object payload) {
        if (subscribers.isEmpty()) {
            return;
        }
        String line = IpcJson.encodeEvent(eventName, payload);
        if (IpcFrameLimits.exceedsMaxFrameBytes(line)) {
            return;
        }
        for (EventSink sink : subscribers) {
            try {
                sink.sendNotification(line);
            } catch (Exception ignored) {
            }
        }
    }

    private static DispatchResult ok(JsonElement id, Object result, boolean shutdownRequested) {
        JsonRpcResponse resp = JsonRpcResponse.success(id, IpcJson.toJsonTree(result));
        String encoded = IpcJson.toJson(resp);
        if (IpcFrameLimits.exceedsMaxFrameBytes(encoded)) {
            return new DispatchResult(
                    JsonRpcResponse.error(id, new JsonRpcError(
                            JsonRpcError.INTERNAL_ERROR,
                            "IPC response exceeds " + IpcFrameLimits.MAX_FRAME_BYTES + " byte limit",
                            IpcFrameLimits.reasonData(IpcFrameLimits.REASON_FRAME_TOO_LARGE))),
                    shutdownRequested,
                    true);
        }
        return new DispatchResult(resp, shutdownRequested, true);
    }

    private static <T> T decodeParams(JsonRpcRequest req, Class<T> clazz) {
        if (req.params == null) {
            return null;
        }
        return IpcJson.fromJson(req.params, clazz);
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
