package top.weixiansen574.hybridfilexfer.core.callback;

import java.net.InetAddress;
import java.util.List;

import top.weixiansen574.hybridfilexfer.core.protocol.RailType;

public interface ConnectServerCallback {
    void onConnectingControlChannel(String address, int port);

    void onVersionMismatch(int localVersion, int remoteVersion);

    void onConnectControlFailed();

    default void onAuthFailed(String reason) {
        onConnectControlFailed();
    }

    void onConnectingTransferChannel(
            String name,
            InetAddress inetAddress,
            InetAddress bindAddress);

    void onConnectTransferChannelFailed(String name, InetAddress inetAddress, Exception e);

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

    void onOOM(
            int createdBuffers,
            int requiredBuffers,
            long maxMemoryMB,
            String osArch);

    void onRemoteOOM();

    void onConnectSuccess(List<String> channelNames);
}
