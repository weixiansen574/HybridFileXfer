package top.weixiansen574.hybridfilexfer.core.ipc;

/**
 * Unified IPC server-push event names shared by PC JSON-RPC 2.0 and Android AIDL callbacks.
 */
public final class IpcEvents {
    // ---- v1 baseline events (14) ----
    public static final String PAIR_QR_READY = "pair.qr_ready";
    public static final String PAIR_SUCCEEDED = "pair.succeeded";
    public static final String PAIR_FAILED = "pair.failed";
    public static final String PAIR_EXPIRED = "pair.expired";

    public static final String MDNS_PEER_DISCOVERED = "mdns.peer_discovered";
    public static final String MDNS_PEER_LOST = "mdns.peer_lost";

    public static final String SESSION_STATE_CHANGED = "session.state_changed";
    public static final String RAIL_STATUS = "rail.status";
    public static final String RAIL_CONFLICT_RESOLVED = "rail.conflict_resolved";

    public static final String ADB_VERSION_WARNING = "adb.version_warning";
    public static final String DIAGNOSTIC_WARNING = "diagnostic.warning";

    public static final String TRANSFER_PROGRESS = "transfer.progress";
    public static final String TRANSFER_COMPLETED = "transfer.completed";
    public static final String TRANSFER_ERROR = "transfer.error";

    // ---- v2 additive events (7 active + 2 reserved for v4.5-b) ----
    public static final String DIAG_EVENTS_AVAILABLE = "diag.events_available";
    public static final String POLICY_CHANGED = "policy.changed";
    public static final String POLICY_ROLLBACK_COMPLETED = "policy.rollback_completed";
    public static final String ROUTING_DIAGNOSTICS_UPDATED = "routing.diagnostics_updated";
    public static final String FS_QUICK_PATHS_CHANGED = "fs.quick_paths_changed";
    public static final String SESSION_RECONNECT_CHANGED = "session.reconnect_changed";
    public static final String RAIL_DEGRADED = "rail.degraded";

    /**
     * Reserved for v4.5-b dynamic rail hotplug (DECOUP-03). Fixture-parsed only in v4.5-0/v4.5-a;
     * engines MUST NOT advertise {@link IpcCapabilities#RAIL_HOTPLUG_V1} until implemented.
     */
    public static final String RAIL_ADDED = "rail.added";

    /**
     * Reserved for v4.5-b dynamic rail hotplug (DECOUP-03). Fixture-parsed only in v4.5-0/v4.5-a;
     * engines MUST NOT advertise {@link IpcCapabilities#RAIL_HOTPLUG_V1} until implemented.
     */
    public static final String RAIL_REMOVED = "rail.removed";

    private IpcEvents() {
    }
}
