package top.weixiansen574.hybridfilexfer.core.callback;

import top.weixiansen574.hybridfilexfer.core.protocol.RailType;

/**
 * Pure Java server startup and handshake callback (no Android / UI dependencies).
 */
public interface ServerHandshakeCallback {
    void onBindFailed(int port);

    void onServerStarted();

    default void onAuthFailed(String clientId, String reason) {
    }

    default void onAuthSucceeded(String clientId) {
    }

    void onRailAccepted(String name, int railId, int streamIndex, int streamCount);

    void onAcceptFailed(String name);

    default void onHandshakeAborted(String reason) {
    }

    /**
     * Zero-retry structured degradation notice emitted under {@code CAP_DECOUPLED_DATA_RAILS} /
     * {@code CAP_RAIL_DEGRADED_EVENT} while the L2 control session stays alive.
     */
    default void onRailDegraded(int railId,
                                String name,
                                RailType railType,
                                String reasonCode,
                                String detail) {
    }

    void onRemoteOOM();

    void onLocalOOM(int created, int localBufferCount);

    void onConnectSuccess();
}
