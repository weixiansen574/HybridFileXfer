package top.weixiansen574.hybridfilexfer.core.protocol;

import java.nio.charset.StandardCharsets;

public final class ProtocolConstants {
    public static final String ENGINE_VERSION = "4.0.0";
    public static final int VERSION_CODE = 400;

    public static final String MAGIC_CONTROL = "HFXC";
    public static final String MAGIC_DATA = "HFXD";
    public static final byte[] MAGIC_CONTROL_BYTES = MAGIC_CONTROL.getBytes(StandardCharsets.US_ASCII);
    public static final byte[] MAGIC_DATA_BYTES = MAGIC_DATA.getBytes(StandardCharsets.US_ASCII);

    public static final int DEFAULT_CONTROL_PORT = 5740;
    public static final int DEFAULT_PAIR_PORT = 5741;
    public static final String MDNS_SERVICE_TYPE = "_hfx._tcp.local.";
    public static final String MDNS_ANDROID_SERVICE_TYPE = "_hfx._tcp.";
    public static final String PAIR_HTTP_PATH = "/hfx/pair";
    public static final int DEFAULT_PAIR_TTL_SECONDS = 120;
    public static final int DEFAULT_QR_PNG_SIZE = 480;

    public static final int MIN_BLOCK_SIZE = 256 * 1024;          // 256 KB
    public static final int DEFAULT_BLOCK_SIZE = 1024 * 1024;     // 1 MB
    public static final int HIGH_SPEED_BLOCK_SIZE = 2 * 1024 * 1024; // 2 MB
    public static final int MAX_BLOCK_SIZE = 4 * 1024 * 1024;     // 4 MB

    public static final int NONCE_LENGTH = 16;
    public static final int SESSION_TOKEN_LENGTH = 16;
    public static final int HMAC_LENGTH = 32;
    public static final int DATA_HELLO_LENGTH = 4 + SESSION_TOKEN_LENGTH + 2 + 1; // 23 bytes

    public static final int CAP_MULTI_STREAM = 1 << 0;
    public static final int CAP_AUTH_HMAC = 1 << 1;
    public static final int CAP_V4_FRAME_COALESCE = 1 << 2;
    public static final int CAP_DYNAMIC_BLOCK = 1 << 3;
    /**
     * Client-advisory capability bit sent on legacy v400 fallback retry when a PC direct/mDNS
     * connection cannot establish an ADB port forward for {@link RailType#ADB}.
     */
    public static final int CAP_EXCLUDE_ADB_RAIL = 1 << 4;

    /**
     * v4.5-0 (DECOUP-01): decouples L2 control session and lazy transfer buffer allocation from L3
     * data-rail availability, allowing partial or zero data rails while L2 stays {@code CONNECTED}.
     */
    public static final int CAP_DECOUPLED_DATA_RAILS = 1 << 5;

    /**
     * v4.5-0 (DECOUP-02): enables zero-retry structured {@code rail.degraded} reporting during L3
     * rail attachment instead of tearing down and retrying L2 handshake.
     */
    public static final int CAP_RAIL_DEGRADED_EVENT = 1 << 6;

    /**
     * v4.5-0 (UX-02): enables bounded read-only {@code peer.quick_paths.v1} catalog exchange over
     * the L2 control channel without bumping {@link #VERSION_CODE}.
     */
    public static final int CAP_PEER_QUICK_PATHS_V1 = 1 << 7;

    public static final int ALL_V4_CAPS =
            CAP_MULTI_STREAM | CAP_AUTH_HMAC | CAP_V4_FRAME_COALESCE | CAP_DYNAMIC_BLOCK;

    public static final int ALL_V4_5_CAPS =
            ALL_V4_CAPS | CAP_DECOUPLED_DATA_RAILS | CAP_RAIL_DEGRADED_EVENT | CAP_PEER_QUICK_PATHS_V1;

    public static final String USB_ADB_RAIL_NAME = "USB_ADB";
    public static final int MAX_STREAMS_PER_RAIL = 8;
    public static final int DATA_HANDSHAKE_TIMEOUT_MS = 20_000;
    public static final int DATA_HELLO_READ_TIMEOUT_MS = 5_000;
    public static final int SOCKET_CONNECT_TIMEOUT_MS = 10_000;
    public static final int DECOUPLED_RAIL_CONNECT_TIMEOUT_MS = 3_000;
    public static final int DECOUPLED_TEARDOWN_BUDGET_MS = 3_500;

    private ProtocolConstants() {
    }

    public static int clampBlockSize(int requested) {
        if (requested <= 0) {
            return DEFAULT_BLOCK_SIZE;
        }
        return Math.max(MIN_BLOCK_SIZE, Math.min(MAX_BLOCK_SIZE, requested));
    }

    public static int clampStreamCount(int requested) {
        if (requested <= 0) {
            return 1;
        }
        return Math.max(1, Math.min(MAX_STREAMS_PER_RAIL, requested));
    }
}
