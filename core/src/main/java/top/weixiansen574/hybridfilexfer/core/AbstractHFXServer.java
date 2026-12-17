package top.weixiansen574.hybridfilexfer.core;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.core.callback.ClientCallBack;
import top.weixiansen574.hybridfilexfer.core.callback.ServerHandshakeCallback;
import top.weixiansen574.hybridfilexfer.core.callback.TransferFileCallback;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcDtos;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcV2Dtos;
import top.weixiansen574.hybridfilexfer.core.protocol.DataChannelHandshake;
import top.weixiansen574.hybridfilexfer.core.protocol.HmacAuth;
import top.weixiansen574.hybridfilexfer.core.protocol.ProtocolConstants;
import top.weixiansen574.hybridfilexfer.core.protocol.RailType;
import top.weixiansen574.hybridfilexfer.core.protocol.SessionAuthProvider;
import top.weixiansen574.hybridfilexfer.core.transport.SocketTuner;
import top.weixiansen574.nio.DataByteChannel;

/**
 * Pure Java HFX v4 server base (zero Android / UI dependencies).
 *
 * <p>Implements the v400 {@code HFXC} control handshake, optional HMAC-SHA256
 * peer verification, {@link Selector}-driven parallel {@code HFXD} data channel
 * registration by {@code (sessionToken, railId, streamIdx)}, and optional symmetric
 * peer command handling via {@link #startControlLoop(ClientCallBack)}.</p>
 */
public abstract class AbstractHFXServer extends HFXService {
    protected ServerSocketChannel serverSocketChannel;
    protected int remoteFileSystem;
    protected String remoteHomeDir;
    protected String connectedClientId;
    protected int preferredBlockSize = ProtocolConstants.DEFAULT_BLOCK_SIZE;
    protected int serverCapabilities = ProtocolConstants.ALL_V4_5_CAPS;
    protected SessionAuthProvider authProvider = SessionAuthProvider.NO_AUTH;
    private volatile List<ServerNetInterface> activeRails = Collections.emptyList();
    private final AtomicBoolean peerLoopExitNotified = new AtomicBoolean(false);

    public void setAuthProvider(SessionAuthProvider authProvider) {
        this.authProvider = authProvider != null ? authProvider : SessionAuthProvider.NO_AUTH;
    }

    public void setServerCapabilities(int serverCapabilities) {
        this.serverCapabilities = serverCapabilities;
    }

    @Override
    protected ByteBuffer allocateLazyBuffer(int size) {
        return createBuffer(size);
    }

    public List<IpcV2Dtos.QuickPath> fetchPeerQuickPaths() throws IOException {
        return fetchPeerQuickPathsInternal();
    }

    public void setPreferredBlockSize(int preferredBlockSize) {
        this.preferredBlockSize = ProtocolConstants.clampBlockSize(preferredBlockSize);
    }

    public int getBoundPort() {
        if (serverSocketChannel == null || !serverSocketChannel.isOpen()) {
            return -1;
        }
        try {
            return ((InetSocketAddress) serverSocketChannel.getLocalAddress()).getPort();
        } catch (IOException e) {
            return -1;
        }
    }

    public String getConnectedClientId() {
        return connectedClientId;
    }

    public int getRemoteFileSystem() {
        return remoteFileSystem;
    }

    public String getRemoteHomeDir() {
        return remoteHomeDir;
    }

    @Override
    public List<IpcDtos.RailStatusInfo> getRailStatusInfos(String state, String udcSpeed) {
        List<IpcDtos.RailStatusInfo> base = super.getRailStatusInfos(state, udcSpeed);
        List<ServerNetInterface> rails = this.activeRails;
        for (IpcDtos.RailStatusInfo info : base) {
            if (info.railId >= 0 && info.railId < rails.size()) {
                ServerNetInterface sni = rails.get(info.railId);
                if (sni.address != null) {
                    info.address = sni.address.getHostAddress();
                }
                if (sni.clientBindAddress != null) {
                    info.bindAddress = sni.clientBindAddress.getHostAddress();
                }
            }
        }
        return base;
    }

    public void startServer(int port,
                            List<ServerNetInterface> interfaceList,
                            int localBufferCount,
                            int remoteBufferCount,
                            ServerHandshakeCallback callback) throws IOException {
        if (interfaceList == null || interfaceList.isEmpty()) {
            throw new IllegalArgumentException("interfaceList must not be empty");
        }
        ServerSocketChannel ssc;
        try {
            ssc = ServerSocketChannel.open();
            SocketTuner.tuneServerSocket(ssc);
            ssc.bind(new InetSocketAddress(port));
        } catch (IOException e) {
            callback.onBindFailed(port);
            return;
        }
        this.serverSocketChannel = ssc;
        this.activeRails = Collections.unmodifiableList(new ArrayList<>(interfaceList));
        callback.onServerStarted();

        while (true) {
            SocketChannel controlSocket = ssc.accept();
            DataByteChannel ctrl = null;
            List<TransferConnection> dataConns = null;
            boolean committed = false;
            try {
                SocketTuner.tune(controlSocket);
                ctrl = new DataByteChannel(controlSocket);
                byte[] magic = new byte[4];
                ctrl.readFully(magic);
                if (!Arrays.equals(ProtocolConstants.MAGIC_CONTROL_BYTES, magic)) {
                    ctrl.writeBytes("protocol error\n");
                    continue;
                }

                int clientVersion = ctrl.readInt();
                if (clientVersion != VERSION_CODE) {
                    ctrl.writeBoolean(false);
                    ctrl.writeInt(VERSION_CODE);
                    continue;
                }

                int clientCaps = ctrl.readInt();
                String clientId = ctrl.readUTF();
                byte[] nonceC = new byte[ProtocolConstants.NONCE_LENGTH];
                ctrl.readFully(nonceC);
                int requestedAdbStreams = ctrl.readUnsignedByte();

                int negCaps = clientCaps & this.serverCapabilities;
                boolean decoupled = (negCaps & ProtocolConstants.CAP_DECOUPLED_DATA_RAILS) != 0;
                boolean authRequired = authProvider.isAuthRequired();

                ctrl.writeBoolean(true);
                ctrl.writeInt(VERSION_CODE);
                ctrl.writeInt(negCaps);
                ctrl.writeBoolean(authRequired);

                if (authRequired) {
                    byte[] nonceS = HmacAuth.generateRandomBytes(ProtocolConstants.NONCE_LENGTH);
                    ctrl.write(nonceS);
                    byte[] clientHmac = new byte[ProtocolConstants.HMAC_LENGTH];
                    ctrl.readFully(clientHmac);
                    byte[] secret = authProvider.lookupPairSecret(clientId);
                    boolean authOk = HmacAuth.verifyHandshakeHmac(secret, nonceC, nonceS, clientId, clientHmac);
                    ctrl.writeBoolean(authOk);
                    if (!authOk) {
                        callback.onAuthFailed(clientId, secret == null ? "unknown_client" : "invalid_hmac");
                        continue;
                    }
                    authProvider.onAuthSucceeded(clientId);
                    callback.onAuthSucceeded(clientId);
                }

                byte[] sessionToken = HmacAuth.generateRandomBytes(ProtocolConstants.SESSION_TOKEN_LENGTH);
                int chosenBlockSize = ((negCaps & ProtocolConstants.CAP_DYNAMIC_BLOCK) != 0)
                        ? ProtocolConstants.clampBlockSize(preferredBlockSize)
                        : ProtocolConstants.DEFAULT_BLOCK_SIZE;

                boolean excludeAdbRail = (clientCaps & ProtocolConstants.CAP_EXCLUDE_ADB_RAIL) != 0;
                List<ServerNetInterface> sessionInterfaces = filterSessionInterfaces(interfaceList, excludeAdbRail);

                int[] effectiveStreamCounts = new int[sessionInterfaces.size()];
                int totalStreams = 0;
                for (int i = 0; i < sessionInterfaces.size(); i++) {
                    ServerNetInterface rail = sessionInterfaces.get(i);
                    int sc = rail.streamCount;
                    if (rail.railType == RailType.ADB && requestedAdbStreams > 0) {
                        sc = ProtocolConstants.clampStreamCount(requestedAdbStreams);
                    } else {
                        sc = ProtocolConstants.clampStreamCount(sc);
                    }
                    effectiveStreamCounts[i] = sc;
                    totalStreams += sc;
                }

                // Write sessionToken + blockSize + rail list
                ctrl.write(sessionToken);
                ctrl.writeInt(chosenBlockSize);
                ctrl.writeInt(sessionInterfaces.size());
                for (int i = 0; i < sessionInterfaces.size(); i++) {
                    ServerNetInterface netInterface = sessionInterfaces.get(i);
                    byte[] address = netInterface.address.getAddress();
                    ctrl.writeUTF(netInterface.name);
                    ctrl.writeByte(netInterface.railType.code);
                    ctrl.writeByte(effectiveStreamCounts[i]);
                    ctrl.writeByte(address.length);
                    ctrl.write(address);
                    if (netInterface.clientBindAddress == null) {
                        ctrl.writeByte(0);
                    } else {
                        byte[] bAddress = netInterface.clientBindAddress.getAddress();
                        ctrl.writeByte(bAddress.length);
                        ctrl.write(bAddress);
                    }
                }

                List<DegradedRailRecord> degradedList = Collections.emptyList();
                if (decoupled) {
                    DecoupledAcceptOutcome outcome = acceptDataChannelsDecoupled(
                            ssc, controlSocket, ctrl, sessionInterfaces, effectiveStreamCounts,
                            totalStreams, sessionToken, callback);
                    if (outcome == null) {
                        continue;
                    }
                    dataConns = outcome.connections;
                    degradedList = outcome.degradedRails;
                    ctrl.writeBoolean(true);
                } else {
                    dataConns = acceptDataChannelsParallel(
                            ssc, controlSocket, ctrl, sessionInterfaces, effectiveStreamCounts,
                            totalStreams, sessionToken, callback);
                    if (dataConns == null) {
                        continue;
                    }

                    // Confirm handshake completion on control channel
                    boolean clientReady = ctrl.readBoolean();
                    if (!clientReady) {
                        String failedRail = "unknown";
                        try {
                            failedRail = ctrl.readUTF();
                        } catch (IOException ignored) {
                        }
                        callback.onAcceptFailed(failedRail);
                        continue;
                    }
                    ctrl.writeBoolean(true);
                }

                this.activeRails = Collections.unmodifiableList(new ArrayList<>(sessionInterfaces));
                this.negotiatedCapabilities = negCaps;
                this.negotiatedBlockSize = chosenBlockSize;
                this.connectedClientId = clientId;
                // Buffer budget exchange: lazy under CAP_DECOUPLED_DATA_RAILS, eager for legacy v400 peers
                ctrl.writeInt(remoteBufferCount);
                if (!ctrl.readBoolean()) {
                    callback.onRemoteOOM();
                    closeQuietly(ssc);
                    return;
                }

                if (decoupled) {
                    this.plannedLocalBufferCount = Math.max(16, localBufferCount);
                    ctrl.writeBoolean(true);
                } else {
                    this.plannedLocalBufferCount = 0;
                    for (int i = 0; i < localBufferCount; i++) {
                        ByteBuffer buffer = createBuffer(negotiatedBlockSize);
                        if (buffer != null) {
                            buffers.add(buffer);
                        } else {
                            freeBuffers();
                            ctrl.writeBoolean(false);
                            closeQuietly(ssc);
                            callback.onLocalOOM(i, localBufferCount);
                            return;
                        }
                    }
                    ctrl.writeBoolean(true);
                }

                this.remoteFileSystem = ctrl.readInt();
                this.remoteHomeDir = ctrl.readUTF();
                this.ctChannel = ctrl;
                this.connections = dataConns;
                this.degradedRails = Collections.unmodifiableList(new ArrayList<>(degradedList));
                this.peerLoopExitNotified.set(false);
                for (DegradedRailRecord d : degradedList) {
                    callback.onRailDegraded(d.railId, d.name, d.railType, d.reasonCode, d.detail);
                }
                callback.onConnectSuccess();
                committed = true;
                return;
            } catch (IOException e) {
                if (!ssc.isOpen()) {
                    throw e;
                }
            } finally {
                if (!committed) {
                    closeConnections(dataConns);
                    closeQuietly(ctrl);
                    closeQuietly(controlSocket);
                    freeBuffers();
                    this.ctChannel = null;
                    this.connections = Collections.emptyList();
                    this.connectedClientId = null;
                    callback.onHandshakeAborted("handshake_aborted");
                }
            }
        }
    }

    /**
     * Starts an optional Selector-backed control loop so this server can serve peer-initiated
     * commands ({@code LIST_FILES}, {@code MKDIR}, {@code DELETE_FILE}, {@code REQUEST_RECEIVE},
     * {@code REQUEST_SEND}, {@code SHUTDOWN}) while simultaneously permitting local server-initiated
     * RPCs and transfers.
     */
    public void startControlLoop(final ClientCallBack peerCallback) {
        startControlLoop(peerCallback, null);
    }

    public void startControlLoop(final ClientCallBack peerCallback, Runnable onLoopStarted) {
        final ClientCallBack safeCallback = peerCallback != null ? peerCallback : NO_OP_PEER_CALLBACK;
        runPausableControlLoop(new ControlCommandHandler() {
            @Override
            public boolean handleCommand(short id) throws Exception {
                switch (id) {
                    case ControllerIdentifiers.LIST_FILES:
                        handlePeerListFiles();
                        return true;
                    case ControllerIdentifiers.DELETE_FILE:
                        handlePeerDeleteFile();
                        return true;
                    case ControllerIdentifiers.MKDIR:
                        handlePeerMkdir();
                        return true;
                    case ControllerIdentifiers.GET_QUICK_PATHS:
                        writePeerQuickPathsResponse();
                        return true;
                    case ControllerIdentifiers.REQUEST_RECEIVE:
                        safeCallback.onReceiving();
                        return receiveFiles(safeCallback);
                    case ControllerIdentifiers.REQUEST_SEND:
                        return handlePeerSendFiles(safeCallback);
                    case ControllerIdentifiers.SHUTDOWN:
                        handlePeerShutdown(safeCallback);
                        return false;
                    default:
                        throw new IOException("Unknown peer command id on server: " + id);
                }
            }

            @Override
            public void onLoopExit(Throwable error) {
                closeQuietly(ctChannel);
                closeQuietly(serverSocketChannel);
                closeConnections(connections);
                freeBuffers();
                if (peerLoopExitNotified.compareAndSet(false, true)) {
                    safeCallback.onExit();
                }
            }
        }, onLoopStarted);
    }

    private void handlePeerListFiles() throws Exception {
        String path = ctChannel.readUTF();
        List<RemoteFile> files = listLocalFilesForPeer(path);
        if (files != null) {
            ctChannel.writeInt(files.size());
            for (RemoteFile file : files) {
                ctChannel.writeUTF(file.getName());
                ctChannel.writeUTF(file.getPath());
                ctChannel.writeLong(file.lastModified());
                ctChannel.writeLong(file.getSize());
                ctChannel.writeBoolean(file.isDirectory());
            }
        } else {
            ctChannel.writeInt(-1);
        }
    }

    private void handlePeerDeleteFile() throws Exception {
        ctChannel.writeBoolean(deleteLocalFileForPeer(ctChannel.readUTF()));
    }

    private void handlePeerMkdir() throws Exception {
        String parent = ctChannel.readUTF();
        String child = ctChannel.readUTF();
        ctChannel.writeBoolean(createLocalDirForPeer(parent, child));
    }

    private boolean handlePeerSendFiles(ClientCallBack peerCallback) throws Exception {
        int listSize = ctChannel.readInt();
        List<RemoteFile> fileList = new ArrayList<>(listSize);
        for (int i = 0; i < listSize; i++) {
            fileList.add(resolveLocalFileForPeer(ctChannel.readUTF()));
        }
        Directory remoteDestDir = new Directory(ctChannel.readUTF(), ctChannel.readInt());
        Directory localSrcDir = new Directory(ctChannel.readUTF(), Directory.getCurrentFileSystem());
        if (peerCallback != null) {
            peerCallback.onSending();
        }
        return sendFiles(fileList, localSrcDir, remoteDestDir, peerCallback);
    }

    private void handlePeerShutdown(ClientCallBack peerCallback) {
        closeQuietly(ctChannel);
        closeQuietly(serverSocketChannel);
        closeConnections(connections);
        freeBuffers();
        if (peerCallback != null && peerLoopExitNotified.compareAndSet(false, true)) {
            peerCallback.onExit();
        }
    }

    /**
     * Hook invoked when a connected client issues {@code LIST_FILES} towards this server.
     * Subclasses (e.g. Android {@code HFXServer}) override to delegate to {@code IIOService}.
     */
    protected List<RemoteFile> listLocalFilesForPeer(String path) throws Exception {
        if (path == null || path.isEmpty() || "/".equals(path)) {
            File[] roots = File.listRoots();
            if (roots == null) {
                return null;
            }
            if (roots.length == 1 && "/".equals(roots[0].getAbsolutePath())) {
                return Utils.listRemoteFiles(roots[0].getPath());
            }
            List<RemoteFile> entries = new ArrayList<>(roots.length);
            for (File root : roots) {
                entries.add(new RemoteFile(root.getPath(), root.getPath(),
                        root.lastModified(), root.length(), root.isDirectory()));
            }
            return entries;
        }
        if (Directory.getCurrentFileSystem() == Directory.FILE_SYSTEM_WINDOWS
                && path.length() == 2 && Character.isLetter(path.charAt(0)) && path.charAt(1) == ':') {
            path = path + "\\";
        }
        return Utils.listRemoteFiles(path);
    }

    protected boolean createLocalDirForPeer(String parent, String child) throws Exception {
        return new File(parent, child).mkdirs();
    }

    protected boolean deleteLocalFileForPeer(String path) throws Exception {
        return deleteRecursiveDefault(new File(path));
    }

    protected RemoteFile resolveLocalFileForPeer(String path) throws Exception {
        return new RemoteFile(new File(path));
    }

    private static boolean deleteRecursiveDefault(File file) {
        if (!file.exists()) {
            return false;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursiveDefault(child);
                }
            }
        }
        return file.delete();
    }

    private static final class DecoupledAcceptOutcome {
        final List<TransferConnection> connections;
        final List<DegradedRailRecord> degradedRails;

        DecoupledAcceptOutcome(List<TransferConnection> connections, List<DegradedRailRecord> degradedRails) {
            this.connections = connections;
            this.degradedRails = degradedRails;
        }
    }

    private DecoupledAcceptOutcome acceptDataChannelsDecoupled(
            ServerSocketChannel ssc,
            SocketChannel controlSocket,
            DataByteChannel ctrl,
            List<ServerNetInterface> interfaceList,
            int[] streamCounts,
            int totalStreams,
            byte[] sessionToken,
            ServerHandshakeCallback callback) throws IOException {

        TransferConnection[][] slots = new TransferConnection[interfaceList.size()][];
        for (int i = 0; i < interfaceList.size(); i++) {
            slots[i] = new TransferConnection[streamCounts[i]];
        }

        boolean handedOff = false;
        try {
            int accepted = 0;
            long deadline = System.currentTimeMillis() + ProtocolConstants.DATA_HANDSHAKE_TIMEOUT_MS;
            Selector selector = Selector.open();
            try {
                ssc.configureBlocking(false);
                controlSocket.configureBlocking(false);
                ssc.register(selector, SelectionKey.OP_ACCEPT);
                controlSocket.register(selector, SelectionKey.OP_READ);

                while (accepted < totalStreams) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        callback.onAcceptFailed("timeout");
                        return null;
                    }
                    selector.select(Math.min(remaining, 250));
                    Set<SelectionKey> keys = selector.selectedKeys();
                    boolean controlReadable = false;
                    for (SelectionKey key : keys) {
                        if (key.isValid() && key.isReadable() && key.channel() == controlSocket) {
                            controlReadable = true;
                            break;
                        }
                    }
                    if (controlReadable) {
                        keys.clear();
                        break;
                    }

                    Iterator<SelectionKey> it = keys.iterator();
                    while (it.hasNext()) {
                        SelectionKey key = it.next();
                        it.remove();
                        if (!key.isValid()) {
                            continue;
                        }
                        if (key.isAcceptable() && key.channel() == ssc) {
                            SocketChannel dataSc = ssc.accept();
                            if (dataSc == null) {
                                continue;
                            }
                            boolean socketHandedOff = false;
                            try {
                                DataChannelHandshake.DataHello hello =
                                        DataChannelHandshake.readClientHelloWithTimeout(
                                                dataSc, ProtocolConstants.DATA_HELLO_READ_TIMEOUT_MS);
                                boolean valid = DataChannelHandshake.tokenMatches(sessionToken, hello.sessionToken)
                                        && hello.railId >= 0
                                        && hello.railId < interfaceList.size()
                                        && hello.streamIndex >= 0
                                        && hello.streamIndex < streamCounts[hello.railId]
                                        && slots[hello.railId][hello.streamIndex] == null;
                                if (!valid) {
                                    try {
                                        DataChannelHandshake.writeServerAck(dataSc, false);
                                    } catch (IOException ignored) {
                                    }
                                    closeQuietly(dataSc);
                                    continue;
                                }
                                dataSc.configureBlocking(true);
                                SocketTuner.tune(dataSc);
                                DataChannelHandshake.writeServerAck(dataSc, true);

                                ServerNetInterface rail = interfaceList.get(hello.railId);
                                slots[hello.railId][hello.streamIndex] = new TransferConnection(
                                        hello.railId,
                                        hello.streamIndex,
                                        rail.name,
                                        rail.railType,
                                        new DataByteChannel(dataSc));
                                socketHandedOff = true;
                                accepted++;
                                callback.onRailAccepted(rail.name, hello.railId, hello.streamIndex, streamCounts[hello.railId]);
                            } catch (IOException e) {
                                closeQuietly(dataSc);
                            } finally {
                                if (!socketHandedOff) {
                                    closeQuietly(dataSc);
                                }
                            }
                        }
                    }
                }
            } finally {
                restoreBlocking(ssc, controlSocket, selector);
            }

            boolean commitOk;
            try {
                commitOk = ctrl.readBoolean();
            } catch (IOException e) {
                return null;
            }
            if (!commitOk) {
                String failedName = "aborted";
                try {
                    failedName = ctrl.readUTF();
                } catch (IOException ignored) {
                }
                callback.onAcceptFailed(failedName);
                return null;
            }

            int expectedStreams = ctrl.readInt();
            int degradedCount = ctrl.readInt();
            if (expectedStreams < 0 || degradedCount < 0 || degradedCount > 64) {
                return null;
            }
            Set<Integer> degradedIds = new HashSet<>();
            List<DegradedRailRecord> degradedList = new ArrayList<>(degradedCount);
            for (int i = 0; i < degradedCount; i++) {
                int rId = ctrl.readInt();
                String rName = ctrl.readUTF();
                String rReason = ctrl.readUTF();
                String rDetail = ctrl.readUTF();
                degradedIds.add(rId);
                ServerNetInterface sni = (rId >= 0 && rId < interfaceList.size()) ? interfaceList.get(rId) : null;
                RailType rType = sni != null ? sni.railType : RailType.inferFromInterfaceName(rName);
                String addr = (sni != null && sni.address != null) ? sni.address.getHostAddress() : null;
                String bind = (sni != null && sni.clientBindAddress != null) ? sni.clientBindAddress.getHostAddress() : null;
                int sc = (rId >= 0 && rId < streamCounts.length) ? streamCounts[rId] : 1;
                degradedList.add(new DegradedRailRecord(rId, rName, rType, addr, bind, sc, rReason, rDetail));
            }

            List<TransferConnection> ordered = new ArrayList<>(Math.max(0, expectedStreams));
            for (int r = 0; r < slots.length; r++) {
                if (degradedIds.contains(r)) {
                    for (int s = 0; s < slots[r].length; s++) {
                        if (slots[r][s] != null) {
                            slots[r][s].closeAbortively();
                            slots[r][s] = null;
                        }
                    }
                    continue;
                }
                for (int s = 0; s < slots[r].length; s++) {
                    if (slots[r][s] != null) {
                        ordered.add(slots[r][s]);
                    }
                }
            }
            DecoupledAcceptOutcome outcome = new DecoupledAcceptOutcome(ordered, degradedList);
            handedOff = true;
            return outcome;
        } finally {
            if (!handedOff) {
                closeSlots(slots);
            }
        }
    }

    private List<TransferConnection> acceptDataChannelsParallel(
            ServerSocketChannel ssc,
            SocketChannel controlSocket,
            DataByteChannel ctrl,
            List<ServerNetInterface> interfaceList,
            int[] streamCounts,
            int totalStreams,
            byte[] sessionToken,
            ServerHandshakeCallback callback) throws IOException {

        TransferConnection[][] slots = new TransferConnection[interfaceList.size()][];
        for (int i = 0; i < interfaceList.size(); i++) {
            slots[i] = new TransferConnection[streamCounts[i]];
        }

        boolean handedOff = false;
        try {
            int accepted = 0;
            long deadline = System.currentTimeMillis() + ProtocolConstants.DATA_HANDSHAKE_TIMEOUT_MS;
            Selector selector = Selector.open();
            try {
                ssc.configureBlocking(false);
                controlSocket.configureBlocking(false);
                ssc.register(selector, SelectionKey.OP_ACCEPT);
                controlSocket.register(selector, SelectionKey.OP_READ);

                while (accepted < totalStreams) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) {
                        callback.onAcceptFailed("timeout");
                        return null;
                    }
                    selector.select(Math.min(remaining, 250));
                    Set<SelectionKey> keys = selector.selectedKeys();
                    // Always check controlSocket abort/disconnect BEFORE accepting new sockets on ssc,
                    // so a rapid fallback retry connection queued on ssc is never consumed as a stale HFXD stream.
                    boolean controlAborted = false;
                    for (SelectionKey key : keys) {
                        if (key.isValid() && key.isReadable() && key.channel() == controlSocket) {
                            controlAborted = true;
                            break;
                        }
                    }
                    if (controlAborted) {
                        keys.clear();
                        restoreBlocking(ssc, controlSocket, selector);
                        String failedName = "aborted";
                        try {
                            boolean ok = ctrl.readBoolean();
                            if (!ok) {
                                failedName = ctrl.readUTF();
                            }
                        } catch (IOException ignored) {
                        }
                        callback.onAcceptFailed(failedName);
                        return null;
                    }

                    Iterator<SelectionKey> it = keys.iterator();
                    while (it.hasNext()) {
                        SelectionKey key = it.next();
                        it.remove();
                        if (!key.isValid()) {
                            continue;
                        }
                        if (key.isAcceptable() && key.channel() == ssc) {
                            SocketChannel dataSc = ssc.accept();
                            if (dataSc == null) {
                                continue;
                            }
                            boolean socketHandedOff = false;
                            try {
                                DataChannelHandshake.DataHello hello =
                                        DataChannelHandshake.readClientHelloWithTimeout(
                                                dataSc, ProtocolConstants.DATA_HELLO_READ_TIMEOUT_MS);
                                boolean valid = DataChannelHandshake.tokenMatches(sessionToken, hello.sessionToken)
                                        && hello.railId >= 0
                                        && hello.railId < interfaceList.size()
                                        && hello.streamIndex >= 0
                                        && hello.streamIndex < streamCounts[hello.railId]
                                        && slots[hello.railId][hello.streamIndex] == null;
                                if (!valid) {
                                    try {
                                        DataChannelHandshake.writeServerAck(dataSc, false);
                                    } catch (IOException ignored) {
                                    }
                                    closeQuietly(dataSc);
                                    continue;
                                }
                                dataSc.configureBlocking(true);
                                SocketTuner.tune(dataSc);
                                DataChannelHandshake.writeServerAck(dataSc, true);

                                ServerNetInterface rail = interfaceList.get(hello.railId);
                                slots[hello.railId][hello.streamIndex] = new TransferConnection(
                                        hello.railId,
                                        hello.streamIndex,
                                        rail.name,
                                        rail.railType,
                                        new DataByteChannel(dataSc));
                                socketHandedOff = true;
                                accepted++;
                                callback.onRailAccepted(rail.name, hello.railId, hello.streamIndex, streamCounts[hello.railId]);
                            } catch (IOException e) {
                                closeQuietly(dataSc);
                            } finally {
                                if (!socketHandedOff) {
                                    closeQuietly(dataSc);
                                }
                            }
                        }
                    }
                }
            } finally {
                restoreBlocking(ssc, controlSocket, selector);
            }

            List<TransferConnection> ordered = new ArrayList<>(totalStreams);
            for (int r = 0; r < slots.length; r++) {
                for (int s = 0; s < slots[r].length; s++) {
                    if (slots[r][s] == null) {
                        return null;
                    }
                    ordered.add(slots[r][s]);
                }
            }
            handedOff = true;
            return ordered;
        } finally {
            if (!handedOff) {
                closeSlots(slots);
            }
        }
    }

    private static List<ServerNetInterface> filterSessionInterfaces(List<ServerNetInterface> interfaceList,
                                                                    boolean excludeAdbRail) {
        if (!excludeAdbRail || interfaceList == null || interfaceList.size() <= 1) {
            return interfaceList;
        }
        List<ServerNetInterface> nonAdb = new ArrayList<>(interfaceList.size());
        for (ServerNetInterface rail : interfaceList) {
            if (rail == null) {
                continue;
            }
            boolean isAdb = rail.railType == RailType.ADB
                    || ProtocolConstants.USB_ADB_RAIL_NAME.equalsIgnoreCase(rail.name);
            if (!isAdb) {
                nonAdb.add(rail);
            }
        }
        return nonAdb.isEmpty() ? interfaceList : nonAdb;
    }

    private static void restoreBlocking(ServerSocketChannel ssc, SocketChannel controlSocket, Selector selector) {
        if (selector != null) {
            try {
                selector.close();
            } catch (IOException ignored) {
            }
        }
        if (ssc != null && ssc.isOpen()) {
            try {
                ssc.configureBlocking(true);
            } catch (IOException ignored) {
            }
        }
        if (controlSocket != null && controlSocket.isOpen()) {
            try {
                controlSocket.configureBlocking(true);
            } catch (IOException ignored) {
            }
        }
    }

    private static void closeSlots(TransferConnection[][] slots) {
        for (TransferConnection[] row : slots) {
            if (row == null) continue;
            for (TransferConnection conn : row) {
                if (conn != null) {
                    conn.closeAbortively();
                }
            }
        }
    }

    private static void closeConnections(List<TransferConnection> list) {
        if (list == null) return;
        for (TransferConnection conn : list) {
            if (conn != null) {
                conn.closeAbortively();
            }
        }
    }

    public void closeServerSocket() {
        stopControlLoop();
        closeQuietly(serverSocketChannel);
    }

    public boolean sendFilesToRemote(final List<RemoteFile> files, final Directory localDir, final Directory remoteDir,
                                     final TransferFileCallback callback) throws IOException {
        return executeWithControlLock(new ControlAction<Boolean>() {
            @Override
            public Boolean run() throws IOException {
                ensureTransferBuffersAllocated();
                ctChannel.writeShort(ControllerIdentifiers.REQUEST_RECEIVE);
                return sendFiles(files, localDir, remoteDir, callback);
            }
        });
    }

    public boolean sendFilesToShelf(final List<RemoteFile> files, final Directory localDir, final Directory remoteDir,
                                    final TransferFileCallback callback) throws IOException {
        return executeWithControlLock(new ControlAction<Boolean>() {
            @Override
            public Boolean run() throws IOException {
                ensureTransferBuffersAllocated();
                ctChannel.writeShort(ControllerIdentifiers.REQUEST_SEND);
                ctChannel.writeInt(files.size());
                for (RemoteFile file : files) {
                    ctChannel.writeUTF(file.getPath());
                }
                ctChannel.writeUTF(localDir.path);
                ctChannel.writeInt(localDir.fileSystem);
                ctChannel.writeUTF(remoteDir.path);
                return receiveFiles(callback);
            }
        });
    }

    public List<RemoteFile> listClientFiles(final String path) throws IOException {
        return executeWithControlLock(new ControlAction<List<RemoteFile>>() {
            @Override
            public List<RemoteFile> run() throws IOException {
                ctChannel.writeShort(ControllerIdentifiers.LIST_FILES);
                ctChannel.writeUTF(path);
                int listSize = ctChannel.readInt();
                if (listSize == -1) {
                    return null;
                }
                ArrayList<RemoteFile> remoteFiles = new ArrayList<>(listSize);
                for (int i = 0; i < listSize; i++) {
                    remoteFiles.add(new RemoteFile(
                            ctChannel.readUTF(),
                            ctChannel.readUTF(),
                            ctChannel.readLong(),
                            ctChannel.readLong(),
                            ctChannel.readBoolean()));
                }
                return remoteFiles;
            }
        });
    }

    public boolean deleteRemoteFile(final String file) throws IOException {
        return executeWithControlLock(new ControlAction<Boolean>() {
            @Override
            public Boolean run() throws IOException {
                ctChannel.writeShort(ControllerIdentifiers.DELETE_FILE);
                ctChannel.writeUTF(file);
                return ctChannel.readBoolean();
            }
        });
    }

    public boolean createRemoteDir(final String parent, final String child) throws IOException {
        return executeWithControlLock(new ControlAction<Boolean>() {
            @Override
            public Boolean run() throws IOException {
                ctChannel.writeShort(ControllerIdentifiers.MKDIR);
                ctChannel.writeUTF(parent);
                ctChannel.writeUTF(child);
                return ctChannel.readBoolean();
            }
        });
    }

    public List<String> getConnectionListINames() {
        return getDistinctRailNames();
    }

    public void disconnect() {
        boolean busyTransfer = isTransferInProgress();
        cancelActiveTransfer();
        if (!busyTransfer && ctChannel != null && ctChannel.isOpen()) {
            tryExecuteWithControlLock(new ControlAction<Void>() {
                @Override
                public Void run() throws IOException {
                    try {
                        ctChannel.writeShort(ControllerIdentifiers.SHUTDOWN);
                    } catch (IOException ignored) {
                    }
                    return null;
                }
            }, DEFAULT_SHUTDOWN_LOCK_TIMEOUT_MS);
        }
        stopControlLoop();
        closeConnections(connections);
        closeQuietly(ctChannel);
        closeQuietly(serverSocketChannel);
        awaitTransferThreadsQuietly(1000L);
        freeBuffers();
    }

    public void close() {
        cancelActiveTransfer();
        stopControlLoop();
        closeConnections(connections);
        closeQuietly(ctChannel);
        closeQuietly(serverSocketChannel);
        awaitTransferThreadsQuietly(1000L);
        freeBuffers();
    }

    protected abstract ByteBuffer createBuffer(int size);

    protected void freeBuffers() {
        buffers.clear();
    }

    protected static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final ClientCallBack NO_OP_PEER_CALLBACK = new ClientCallBack() {
        @Override public void onReceiving() {}
        @Override public void onSending() {}
        @Override public void onExit() {}
        @Override public void onFileUploading(String iName, String path, long targetSize, long totalSize) {}
        @Override public void onFileDownloading(String iName, String path, long targetSize, long totalSize) {}
        @Override public void onSpeedInfo(List<top.weixiansen574.hybridfilexfer.core.bean.TrafficInfo> trafficInfoList) {}
        @Override public void onChannelComplete(String iName, long traffic, long time) {}
        @Override public void onChannelError(String iName, int errorType, String message) {}
        @Override public void onReadFileError(String message) {}
        @Override public void onWriteFileError(String message) {}
        @Override public void onComplete(boolean isUpload, long traffic, long time) {}
        @Override public void onIncomplete() {}
    };
}
