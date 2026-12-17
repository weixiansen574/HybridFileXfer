package top.weixiansen574.hybridfilexfer;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import top.weixiansen574.hybridfilexfer.core.Utils;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcCapabilities;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcDtos;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcEvents;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcJson;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcMethods;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcPayloads;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcV2Dtos;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcNotification;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcRequest;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcResponse;
import top.weixiansen574.hybridfilexfer.core.ipc.SessionState;
import top.weixiansen574.hybridfilexfer.core.protocol.ProtocolConstants;
import top.weixiansen574.hybridfilexfer.pc.engine.PcEngineRuntime;
import top.weixiansen574.hybridfilexfer.pc.engine.adb.AdbManager;
import top.weixiansen574.hybridfilexfer.pc.engine.ipc.JsonRpcDispatcher;

/**
 * Thin backwards-compatible CLI shell driving headless {@link PcEngineRuntime} exclusively
 * through {@link JsonRpcDispatcher} (zero direct business/filesystem mutations in the shell).
 */
public class Main {

    private static final AtomicInteger RPC_ID = new AtomicInteger(1);

    public static void main(String[] args) throws Exception {
        CliOptions opts;
        try {
            opts = CliOptions.parse(args);
        } catch (CliOptions.ParseException e) {
            Strings.printf(e.messageKey, e.detail);
            Strings.printf("see_help");
            System.exit(1);
            return;
        }

        if (opts.showVersion) {
            System.out.println("HybridFileXfer v" + ProtocolConstants.ENGINE_VERSION
                    + " (protocol " + ProtocolConstants.VERSION_CODE + ")");
            return;
        }

        if (opts.showHelp) {
            Strings.printf("help_pages");
            return;
        }

        boolean zeroConfigMode = opts.pairMode || opts.autoMode || (opts.emptyArgs && opts.connect == null);
        if (!zeroConfigMode && (opts.connect == null || opts.connect.isEmpty())) {
            System.err.println(Strings.get("control_chanel_null"));
            Strings.printf("see_help");
            return;
        }

        PcEngineRuntime.EngineConfig engineConfig = new PcEngineRuntime.EngineConfig();
        engineConfig.adbConfig = buildAdbConfig(opts);
        engineConfig.defaultAutoSubnetBind = !opts.disableAutoBind;
        engineConfig.enableMdns = zeroConfigMode;

        int exitCode = 0;
        try (PcEngineRuntime runtime = new PcEngineRuntime(engineConfig)) {
            JsonRpcDispatcher dispatcher = new JsonRpcDispatcher(runtime, null);
            Thread cliShutdownHook = new Thread(
                    () -> dispatchIpc(dispatcher, IpcMethods.ENGINE_SHUTDOWN, null),
                    "hfx-cli-shutdown");
            Runtime.getRuntime().addShutdownHook(cliShutdownHook);
            try {
                negotiateSchema(dispatcher);
                if (zeroConfigMode) {
                    exitCode = runZeroConfigOrPairMode(dispatcher, runtime, opts);
                } else {
                    JsonRpcDispatcher.EventSink sink =
                            line -> handleNdjsonEvent(line, opts.noToast);
                    dispatcher.addSubscriber(sink);
                    try {
                        IpcPayloads.SessionConnectParams connectParams = buildDirectConnectParams(opts);
                        Strings.printf("connecting_control_channel",
                                "adb".equals(connectParams.mode) ? "127.0.0.1 (ADB)" : connectParams.host);

                        JsonRpcResponse connectResp = dispatchIpc(dispatcher, IpcMethods.SESSION_CONNECT, connectParams);
                        if (!connectResp.isSuccess()) {
                            String errMsg = connectResp.error != null ? connectResp.error.message : "Connection failed";
                            System.err.println("[ERROR] " + errMsg);
                            exitCode = 1;
                        } else {
                            JsonRpcResponse snapResp = dispatchIpc(dispatcher, IpcMethods.ENGINE_GET_SNAPSHOT, null);
                            if (snapResp.isSuccess() && snapResp.result != null) {
                                IpcDtos.EngineSnapshot snap = IpcJson.fromJson(
                                        snapResp.result, IpcDtos.EngineSnapshot.class);
                                if ("adb".equals(connectParams.mode) && snap != null
                                        && snap.adb != null && snap.adb.available) {
                                    int effStreams = opts.adbStreams != null
                                            ? opts.adbStreams : snap.adb.recommendedStreams;
                                    System.out.printf("ADB: %s (v%s, libusb=%s, delayed_ack=%s, streams=%d)%n",
                                            snap.adb.adbPath, snap.adb.version, snap.adb.hasLibusb,
                                            snap.adb.hasDelayedAck, effStreams);
                                    System.out.println(Strings.get("adb_forward_succeed"));
                                }
                            }
                            Strings.printf("connect_success");
                            runtime.awaitSessionEnd();
                        }
                    } finally {
                        dispatcher.removeSubscriber(sink);
                    }
                }
            } finally {
                removeShutdownHookQuietly(cliShutdownHook);
            }
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            exitCode = 1;
        }

        // P0-BUG-01: Explicitly terminate JVM after graceful PcEngineRuntime.close() so
        // leaked non-daemon JmDNS 3.5.9 threads cannot hang DestroyJavaVM or hold JAR locks.
        System.out.flush();
        System.err.flush();
        System.exit(exitCode);
    }

    static IpcPayloads.SessionConnectParams buildDirectConnectParams(CliOptions opts) {
        IpcPayloads.SessionConnectParams connectParams = new IpcPayloads.SessionConnectParams();
        if ("adb".equalsIgnoreCase(opts.connect)) {
            connectParams.mode = "adb";
            connectParams.serial = opts.device;
            connectParams.adbPath = opts.adbPath;
            connectParams.adbLegacy = opts.adbLegacy;
            connectParams.adbStreams = opts.adbStreams;
        } else {
            connectParams.mode = "direct";
            connectParams.host = opts.connect;
        }
        connectParams.port = ProtocolConstants.DEFAULT_CONTROL_PORT;
        connectParams.homeDir = (opts.homeDir != null && !opts.homeDir.trim().isEmpty())
                ? opts.homeDir.trim() : "/";
        connectParams.autoSubnetBind = !opts.disableAutoBind;
        return connectParams;
    }

    static JsonRpcResponse dispatchIpc(JsonRpcDispatcher dispatcher, String method, Object paramsObj) {
        JsonObject params = paramsObj != null ? IpcJson.toJsonObject(paramsObj) : new JsonObject();
        JsonRpcRequest req = new JsonRpcRequest(new JsonPrimitive(RPC_ID.getAndIncrement()), method, params);
        return dispatcher.dispatchRequest(req).response;
    }

    private static void negotiateSchema(JsonRpcDispatcher dispatcher) {
        IpcV2Dtos.IpcNegotiationRequest negReq = new IpcV2Dtos.IpcNegotiationRequest();
        negReq.minIpcSchemaVersion = IpcCapabilities.SCHEMA_VERSION_V1;
        negReq.maxIpcSchemaVersion = IpcCapabilities.SCHEMA_VERSION_V2;
        dispatchIpc(dispatcher, IpcMethods.ENGINE_NEGOTIATE, negReq);
    }

    private static int runZeroConfigOrPairMode(JsonRpcDispatcher dispatcher,
                                               PcEngineRuntime runtime,
                                               CliOptions opts) throws Exception {
        final CountDownLatch flowDone = new CountDownLatch(1);
        final AtomicBoolean connected = new AtomicBoolean(false);
        final AtomicBoolean postPairConnectFailed = new AtomicBoolean(false);

        JsonRpcDispatcher.EventSink sink = line -> {
            JsonRpcNotification notif = parseNotificationQuietly(line);
            if (notif == null || notif.method == null) {
                return;
            }
            handleNotification(notif, opts.noToast);
            if (IpcEvents.SESSION_STATE_CHANGED.equals(notif.method)) {
                IpcPayloads.SessionStateChangedPayload sc = IpcJson.fromJson(
                        notif.params, IpcPayloads.SessionStateChangedPayload.class);
                if (sc != null && sc.current == SessionState.CONNECTED) {
                    connected.set(true);
                    flowDone.countDown();
                }
            } else if (IpcEvents.PAIR_EXPIRED.equals(notif.method) || IpcEvents.PAIR_FAILED.equals(notif.method)) {
                if (!connected.get()) {
                    flowDone.countDown();
                }
            } else if (IpcEvents.DIAGNOSTIC_WARNING.equals(notif.method)) {
                IpcPayloads.DiagnosticWarningPayload warn = IpcJson.fromJson(
                        notif.params, IpcPayloads.DiagnosticWarningPayload.class);
                if (warn != null && "POST_PAIR_CONNECT_FAILED".equals(warn.code) && !connected.get()) {
                    postPairConnectFailed.set(true);
                    flowDone.countDown();
                }
            }
        };
        dispatcher.addSubscriber(sink);

        try {
            String rawHomeDir = (opts.homeDir != null && !opts.homeDir.trim().isEmpty())
                    ? opts.homeDir.trim() : "/";
            boolean autoConnected = false;

            if (!opts.pairMode) {
                System.out.println("[mDNS] Searching for trusted devices on local USB/LAN interfaces...");
                IpcPayloads.SessionConnectParams autoParams = new IpcPayloads.SessionConnectParams();
                autoParams.mode = "auto";
                autoParams.serial = opts.device;
                autoParams.adbPath = opts.adbPath;
                autoParams.adbLegacy = opts.adbLegacy;
                autoParams.adbStreams = opts.adbStreams;
                autoParams.homeDir = rawHomeDir;
                autoParams.autoSubnetBind = !opts.disableAutoBind;
                JsonRpcResponse autoResp = dispatchIpc(dispatcher, IpcMethods.SESSION_CONNECT, autoParams);
                if (autoResp.isSuccess()) {
                    autoConnected = true;
                    connected.set(true);
                    Strings.printf("connect_success");
                } else {
                    String msg = autoResp.error != null ? autoResp.error.message : null;
                    if (msg != null && !msg.contains("No trusted peer discovered")) {
                        System.err.println("[WARN] mDNS auto-connect failed: " + msg);
                    }
                    System.out.println("[mDNS] No trusted device discovered nearby; starting PNG QR pairing...");
                }
            }

            if (!autoConnected) {
                IpcPayloads.PairStartParams pairParams = new IpcPayloads.PairStartParams();
                pairParams.ttlSeconds = ProtocolConstants.DEFAULT_PAIR_TTL_SECONDS;
                pairParams.pngSize = ProtocolConstants.DEFAULT_QR_PNG_SIZE;
                JsonRpcResponse pairResp = dispatchIpc(dispatcher, IpcMethods.PAIR_START_QR, pairParams);
                if (!pairResp.isSuccess()) {
                    String errMsg = pairResp.error != null ? pairResp.error.message : "Failed to start QR pairing";
                    System.err.println("[ERROR] " + errMsg);
                    return 1;
                }
                flowDone.await();
            }

            if (connected.get()) {
                runtime.awaitSessionEnd();
                return 0;
            }
            return postPairConnectFailed.get() ? 1 : 0;
        } finally {
            dispatcher.removeSubscriber(sink);
        }
    }

    private static void handleNdjsonEvent(String ndjsonLine, boolean noToast) {
        JsonRpcNotification notif = parseNotificationQuietly(ndjsonLine);
        if (notif != null && notif.method != null) {
            handleNotification(notif, noToast);
        }
    }

    private static JsonRpcNotification parseNotificationQuietly(String line) {
        if (line == null || line.trim().isEmpty()) {
            return null;
        }
        try {
            return IpcJson.fromJson(line, JsonRpcNotification.class);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void handleNotification(JsonRpcNotification notif, boolean noToast) {
        String eventName = notif.method;
        if (IpcEvents.PAIR_QR_READY.equals(eventName)) {
            IpcPayloads.PairQrReadyPayload qr = IpcJson.fromJson(
                    notif.params, IpcPayloads.PairQrReadyPayload.class);
            if (qr == null) {
                return;
            }
            System.out.println("============================================================");
            System.out.println("  HybridFileXfer QR Pairing Ready (120s)");
            System.out.println("  QR PNG : " + qr.qrPngPath);
            System.out.println("  IPs    : " + String.join(", ", qr.ips));
            System.out.println("  Port   : " + qr.port);
            System.out.println("============================================================");
            if (!noToast && WinToastFallback.isWindows()) {
                String xml = WinToastFallback.buildQrToastXml(
                        qr.qrPngPath, qr.hostName, qr.ips, ProtocolConstants.DEFAULT_PAIR_TTL_SECONDS);
                boolean shown = WinToastFallback.showToastOnWindows(xml);
                if (shown) {
                    System.out.println("[Toast] Pushed Windows 11 notification with uncropped QR PNG.");
                } else {
                    System.out.println("[Hint] Open the PNG image above and scan it with the mobile app.");
                }
            } else {
                System.out.println("[Hint] Open the PNG image above and scan it with the mobile app.");
            }
        } else if (IpcEvents.PAIR_SUCCEEDED.equals(eventName)) {
            IpcPayloads.PairSucceededPayload ok = IpcJson.fromJson(
                    notif.params, IpcPayloads.PairSucceededPayload.class);
            if (ok == null) {
                return;
            }
            System.out.println("[PAIR] Paired with " + ok.peerName + " (" + ok.peerId
                    + ", viaFallbackMdns=" + ok.viaFallbackMdns + ")");
            if (!noToast && WinToastFallback.isWindows()) {
                WinToastFallback.showToastOnWindows(WinToastFallback.buildStatusToastXml(
                        "HybridFileXfer · 绑定成功",
                        "已绑定 " + ok.peerName + (ok.viaFallbackMdns ? "（mDNS 反向兜底）" : "")));
            }
        } else if (IpcEvents.PAIR_EXPIRED.equals(eventName) || IpcEvents.PAIR_FAILED.equals(eventName)) {
            IpcPayloads.PairErrorPayload err = IpcJson.fromJson(
                    notif.params, IpcPayloads.PairErrorPayload.class);
            if (err != null) {
                System.err.println("[PAIR][" + err.code + "] " + err.reason);
            }
        } else if (IpcEvents.MDNS_PEER_DISCOVERED.equals(eventName)) {
            IpcDtos.PeerInfo peer = IpcJson.fromJson(notif.params, IpcDtos.PeerInfo.class);
            if (peer != null) {
                System.out.println("[mDNS] Found " + peer.deviceName + " " + peer.ips
                        + " (trusted=" + peer.trusted + ")");
            }
        } else if (IpcEvents.ADB_VERSION_WARNING.equals(eventName)
                || IpcEvents.DIAGNOSTIC_WARNING.equals(eventName)) {
            IpcPayloads.DiagnosticWarningPayload warn = IpcJson.fromJson(
                    notif.params, IpcPayloads.DiagnosticWarningPayload.class);
            if (warn != null) {
                System.err.println("[WARN][" + warn.code + "] " + warn.message);
            }
        } else if (IpcEvents.RAIL_DEGRADED.equals(eventName)) {
            IpcV2Dtos.RailChangePayload deg = IpcJson.fromJson(
                    notif.params, IpcV2Dtos.RailChangePayload.class);
            if (deg != null) {
                String name = deg.rail != null ? deg.rail.name : ("rail#" + deg.railId);
                System.err.println("[RAIL_DEGRADED] " + name + " (" + deg.reasonCode
                        + ", controlAlive=" + deg.controlSessionAlive + ")");
            }
        } else if (IpcEvents.RAIL_STATUS.equals(eventName)) {
            IpcPayloads.RailStatusPayload rp = IpcJson.fromJson(
                    notif.params, IpcPayloads.RailStatusPayload.class);
            if (rp != null && rp.rails != null) {
                for (IpcDtos.RailStatusInfo rail : rp.rails) {
                    if ("CONNECTING".equals(rail.state)) {
                        Strings.printf("connecting_transfer_channel",
                                rail.name,
                                rail.address == null ? "unknown" : rail.address,
                                rail.bindAddress == null ? "null" : rail.bindAddress);
                    }
                }
            }
        } else if (IpcEvents.SESSION_STATE_CHANGED.equals(eventName)) {
            IpcPayloads.SessionStateChangedPayload sc = IpcJson.fromJson(
                    notif.params, IpcPayloads.SessionStateChangedPayload.class);
            if (sc != null) {
                if (sc.current == SessionState.TRANSFERRING) {
                    if (sc.detail != null && sc.detail.toLowerCase().contains("receiving")) {
                        Strings.printf("receiving_files");
                    } else {
                        Strings.printf("sending_files");
                    }
                } else if (sc.current == SessionState.IDLE && sc.prev != SessionState.IDLE
                        && sc.prev != SessionState.CONNECTING && sc.prev != SessionState.PAIRING
                        && sc.prev != SessionState.DISCOVERING && sc.prev != SessionState.ERROR) {
                    Strings.printf("client_exit");
                }
            }
        } else if (IpcEvents.TRANSFER_PROGRESS.equals(eventName)) {
            IpcPayloads.TransferProgressPayload prog = IpcJson.fromJson(
                    notif.params, IpcPayloads.TransferProgressPayload.class);
            if (prog != null && prog.aggregateBps > 0) {
                StringBuilder railsText = new StringBuilder();
                for (Map.Entry<String, Long> e : prog.perRailBps.entrySet()) {
                    if (railsText.length() > 0) {
                        railsText.append(", ");
                    }
                    railsText.append(e.getKey()).append("=").append(Utils.formatSpeed(e.getValue()));
                }
                System.out.printf("[%s] %s (%s) %s%n",
                        "upload".equals(prog.direction) ? "UP" : "DN",
                        Utils.formatSpeed(prog.aggregateBps),
                        railsText.length() > 0 ? railsText.toString() : "active",
                        prog.currentFile != null ? prog.currentFile : "");
            }
        } else if (IpcEvents.TRANSFER_COMPLETED.equals(eventName)) {
            IpcPayloads.TransferCompletedPayload done = IpcJson.fromJson(
                    notif.params, IpcPayloads.TransferCompletedPayload.class);
            if (done != null) {
                long safeTime = Math.max(1L, done.elapsedMs);
                if ("upload".equals(done.direction)) {
                    Strings.printf("upload_complete",
                            Utils.formatSpeed(done.totalBytes * 1000L / safeTime),
                            Utils.formatTime(done.elapsedMs),
                            Utils.formatFileSize(done.totalBytes));
                } else {
                    Strings.printf("download_complete",
                            Utils.formatSpeed(done.totalBytes * 1000L / safeTime),
                            Utils.formatTime(done.elapsedMs),
                            Utils.formatFileSize(done.totalBytes));
                }
            }
        } else if (IpcEvents.TRANSFER_ERROR.equals(eventName)) {
            IpcPayloads.TransferCompletedPayload err = IpcJson.fromJson(
                    notif.params, IpcPayloads.TransferCompletedPayload.class);
            System.err.println("[TRANSFER_ERROR] " + (err != null && err.error != null ? err.error : "unknown"));
            Strings.printf("transfer_failed");
        }
    }

    private static void removeShutdownHookQuietly(Thread hook) {
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException ignored) {
        }
    }

    static AdbManager.AdbConfig buildAdbConfig(CliOptions opts) {
        AdbManager.AdbConfig config = new AdbManager.AdbConfig();
        config.explicitAdbPath = opts.adbPath;
        config.adbLegacy = opts.adbLegacy;
        config.overrideStreams = opts.adbStreams;
        return config;
    }
}
