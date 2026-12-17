package top.weixiansen574.hybridfilexfer.core.ipc;

/**
 * Unified IPC command method names shared by PC JSON-RPC 2.0 and Android AIDL/JSON-RPC bridges.
 */
public final class IpcMethods {
    // ---- v1 baseline methods (17) ----
    public static final String ENGINE_GET_SNAPSHOT = "engine.get_snapshot";
    public static final String ENGINE_REFRESH_NICS = "engine.refresh_nics";
    public static final String ENGINE_SHUTDOWN = "engine.shutdown";

    public static final String PAIR_START_QR = "pair.start_qr";
    public static final String PAIR_CANCEL = "pair.cancel";
    public static final String PAIR_SUBMIT_QR_URI = "pair.submit_qr_uri";

    public static final String PEERS_LIST = "peers.list";
    public static final String PEERS_REMOVE = "peers.remove";

    public static final String SERVER_START = "server.start";
    public static final String SERVER_STOP = "server.stop";

    public static final String SESSION_CONNECT = "session.connect";
    public static final String SESSION_DISCONNECT = "session.disconnect";

    public static final String FS_LIST = "fs.list";
    public static final String FS_MKDIR = "fs.mkdir";
    public static final String FS_DELETE = "fs.delete";

    public static final String TRANSFER_START = "transfer.start";
    public static final String TRANSFER_CANCEL = "transfer.cancel";

    // ---- v2 additive methods (13) ----
    public static final String ENGINE_NEGOTIATE = "engine.negotiate";

    public static final String DIAG_GET_EVENTS = "diag.get_events";
    public static final String DIAG_EXPORT_SANITIZED = "diag.export_sanitized";

    public static final String AUTH_GET_PATH_REPORT = "auth.get_path_report";

    public static final String POLICY_GET = "policy.get";
    public static final String POLICY_SET = "policy.set";
    public static final String POLICY_APPLY_RECOMMENDATION = "policy.apply_recommendation";
    public static final String POLICY_EMERGENCY_ROLLBACK = "policy.emergency_rollback";

    public static final String ROUTING_GET_DIAGNOSTICS = "routing.get_diagnostics";

    public static final String FS_QUICK_PATHS_LIST = "fs.quick_paths.list";
    public static final String FS_BOOKMARKS_PUT = "fs.bookmarks.put";
    public static final String FS_BOOKMARKS_REMOVE = "fs.bookmarks.remove";

    public static final String SESSION_SET_RECONNECT_POLICY = "session.set_reconnect_policy";

    private IpcMethods() {
    }
}
