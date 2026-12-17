package top.weixiansen574.hybridfilexfer.core.ipc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;

/**
 * Shared IPC framing, pagination, and machine-readable error data helpers.
 */
public final class IpcFrameLimits {
    /**
     * Normative maximum UTF-8 JSON frame size across NDJSON and Binder bridges (128 KiB).
     */
    public static final int MAX_FRAME_BYTES = 131072;

    /**
     * Bounded diagnostic event ring capacity per engine instance.
     */
    public static final int DIAG_RING_CAPACITY = 1024;

    /**
     * Default and maximum page size for {@code diag.get_events}.
     */
    public static final int DEFAULT_DIAG_LIMIT = 100;
    public static final int MAX_DIAG_LIMIT = 500;

    /**
     * Maximum UTF-8 byte budget for {@code diag.export_sanitized} payload content so the
     * full JSON-RPC response remains strictly within {@link #MAX_FRAME_BYTES}.
     */
    public static final int MAX_EXPORT_CONTENT_BYTES = 96 * 1024;

    /**
     * Maximum quick paths exchanged over {@code peer.quick_paths.v1} or stored in catalog.
     */
    public static final int MAX_QUICK_PATHS = 128;

    public static final String REASON_FRAME_TOO_LARGE = "IPC_FRAME_TOO_LARGE";
    public static final String REASON_SCHEMA_UNSUPPORTED = "IPC_SCHEMA_UNSUPPORTED";
    public static final String REASON_STALE_POLICY_REVISION = "STALE_POLICY_REVISION";
    public static final String REASON_STALE_NETWORK_EPOCH = "STALE_NETWORK_EPOCH";
    public static final String REASON_CONFIRMATION_REQUIRED = "CONFIRMATION_REQUIRED";
    public static final String REASON_MANUAL_OVERRIDE_LOCKED = "MANUAL_OVERRIDE_LOCKED";
    public static final String REASON_UNSUPPORTED_CAPABILITY = "UNSUPPORTED_CAPABILITY";
    public static final String REASON_INVALID_POLICY_FIELD = "INVALID_POLICY_FIELD";
    public static final String REASON_INSUFFICIENT_TIER = "INSUFFICIENT_TIER";
    public static final String REASON_RECOMMENDATION_NOT_FOUND = "RECOMMENDATION_NOT_FOUND";

    private IpcFrameLimits() {
    }

    public static boolean exceedsMaxFrameBytes(String utf8Text) {
        if (utf8Text == null) {
            return false;
        }
        if (utf8Text.length() > MAX_FRAME_BYTES) {
            return true;
        }
        return utf8Text.getBytes(StandardCharsets.UTF_8).length > MAX_FRAME_BYTES;
    }

    public static int utf8ByteLength(String utf8Text) {
        if (utf8Text == null || utf8Text.isEmpty()) {
            return 0;
        }
        return utf8Text.getBytes(StandardCharsets.UTF_8).length;
    }

    public static JsonObject reasonData(String reasonCode) {
        JsonObject data = new JsonObject();
        if (reasonCode != null) {
            data.addProperty("reasonCode", reasonCode);
        }
        return data;
    }

    public static JsonObject reasonData(String reasonCode, String extraKey, JsonElement extraValue) {
        JsonObject data = reasonData(reasonCode);
        if (extraKey != null && extraValue != null) {
            data.add(extraKey, extraValue);
        }
        return data;
    }
}
