package top.weixiansen574.hybridfilexfer.core.ipc;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * IPC schema versions and per-engine capability identifiers for {@code engine.negotiate}.
 */
public final class IpcCapabilities {
    public static final int SCHEMA_VERSION_V1 = 1;
    public static final int SCHEMA_VERSION_V2 = 2;

    public static final String DIAG_EVENTS_V1 = "diag.events.v1";
    public static final String POLICY_V1 = "policy.v1";
    public static final String AUTH_REPORT_V1 = "auth.report.v1";
    public static final String ROUTING_DIAGNOSTICS_V1 = "routing.diagnostics.v1";
    public static final String ROUTING_GUIDANCE_V1 = "routing.guidance.v1";
    public static final String FS_QUICK_PATHS_V1 = "fs.quick_paths.v1";
    public static final String FS_BOOKMARKS_V1 = "fs.bookmarks.v1";
    public static final String SESSION_RECONNECT_V1 = "session.reconnect.v1";
    public static final String RAIL_DEGRADED_V1 = "rail.degraded.v1";

    /**
     * Reserved for v4.5-b dynamic rail hotplug (DECOUP-03). MUST NOT be advertised in v4.5-0 or v4.5-a.
     */
    public static final String RAIL_HOTPLUG_V1 = "rail.hotplug.v1";

    public static final String RAIL_EDIT_LOCKED_REASON_V4_5_0 = "HOTPLUG_RESERVED_V4_5_B";

    public static final List<Integer> SUPPORTED_SCHEMA_VERSIONS =
            Collections.unmodifiableList(Arrays.asList(SCHEMA_VERSION_V1, SCHEMA_VERSION_V2));

    public static final List<String> DEFAULT_V2_CAPABILITIES = Collections.unmodifiableList(Arrays.asList(
            DIAG_EVENTS_V1,
            POLICY_V1,
            AUTH_REPORT_V1,
            ROUTING_DIAGNOSTICS_V1,
            ROUTING_GUIDANCE_V1,
            FS_QUICK_PATHS_V1,
            FS_BOOKMARKS_V1,
            SESSION_RECONNECT_V1,
            RAIL_DEGRADED_V1
    ));

    private IpcCapabilities() {
    }
}
