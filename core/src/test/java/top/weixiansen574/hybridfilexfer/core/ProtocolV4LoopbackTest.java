package top.weixiansen574.hybridfilexfer.core;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.core.bean.TrafficInfo;
import top.weixiansen574.hybridfilexfer.core.callback.ClientCallBack;
import top.weixiansen574.hybridfilexfer.core.callback.ConnectServerCallback;
import top.weixiansen574.hybridfilexfer.core.callback.ServerHandshakeCallback;
import top.weixiansen574.hybridfilexfer.core.callback.TransferFileCallback;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcV2Dtos;
import top.weixiansen574.hybridfilexfer.core.protocol.Base64Url;
import top.weixiansen574.hybridfilexfer.core.protocol.DataChannelHandshake;
import top.weixiansen574.hybridfilexfer.core.protocol.HmacAuth;
import top.weixiansen574.hybridfilexfer.core.protocol.PairUriCodec;
import top.weixiansen574.hybridfilexfer.core.protocol.ProtocolConstants;
import top.weixiansen574.hybridfilexfer.core.protocol.RailType;
import top.weixiansen574.hybridfilexfer.core.protocol.SessionAuthProvider;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ProtocolV4LoopbackTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class LocalTestWriteFileCall extends WriteFileCall {
        LocalTestWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount) {
            super(buffers, dequeCount);
        }

        @Override
        protected void createParentDirIfNotExists(String path) throws Exception {
            File p = new File(path).getParentFile();
            if (p != null && !p.exists()) {
                p.mkdirs();
            }
        }

        @Override
        protected void tryMkdirs(String path) {
            new File(path).mkdirs();
        }

        @Override
        protected OpenFileHandle openWritableFile(String path, long totalSize, boolean preallocate) throws Exception {
            final RandomAccessFile raf = new RandomAccessFile(path, "rw");
            if (preallocate) {
                raf.setLength(totalSize);
            }
            final FileChannel ch = raf.getChannel();
            return new OpenFileHandle() {
                @Override public FileChannel getChannel() { return ch; }
                @Override public void close() throws IOException {
                    try { ch.close(); } finally { raf.close(); }
                }
            };
        }

        @Override
        protected boolean setFileLastModified(String path, long time) {
            return new File(path).setLastModified(time);
        }
    }

    private static final class LocalTestReadFileCall extends ReadFileCall {
        private RandomAccessFile raf;
        private FileChannel ch;

        LocalTestReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers, List<RemoteFile> files,
                              Directory localDir, Directory remoteDir, int threads, int blockSize) {
            super(buffers, files, localDir, remoteDir, threads, blockSize);
        }

        @Override protected boolean fileExists(String path) { return new File(path).exists(); }
        @Override protected List<RemoteFile> listFiles(String path) { return Utils.listRemoteFiles(path); }
        @Override protected FileChannel openFile(String path) throws Exception {
            raf = new RandomAccessFile(path, "r");
            ch = raf.getChannel();
            return ch;
        }
        @Override protected void closeFile() throws Exception {
            try { if (ch != null) ch.close(); } finally { if (raf != null) raf.close(); }
        }
    }

    private static final class TestServer extends AbstractHFXServer {
        @Override protected ByteBuffer createBuffer(int size) { return ByteBuffer.allocateDirect(size); }
        @Override protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount) {
            return new LocalTestWriteFileCall(buffers, dequeCount);
        }
        @Override protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers,
                                                            List<RemoteFile> files, Directory localDir,
                                                            Directory remoteDir, int operateThreadCount) {
            return new LocalTestReadFileCall(buffers, files, localDir, remoteDir, operateThreadCount, negotiatedBlockSize);
        }
    }

    private static class TestClient extends HFXClient {
        TestClient(String host, int port, String homeDir) {
            super(host, port, homeDir);
        }

        @Override public ByteBuffer createBuffer(int size) { return ByteBuffer.allocateDirect(size); }
        @Override public long getAvailableMemoryMB() { return 512; }
        @Override protected boolean deleteLocalFile(String path) { return new File(path).delete(); }
        @Override protected boolean mkdir(String parent, String child) { return new File(parent, child).mkdirs(); }
        @Override protected List<RemoteFile> listFiles(String path) { return Utils.listRemoteFiles(path); }
        @Override protected WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount) {
            return new LocalTestWriteFileCall(buffers, dequeCount);
        }
        @Override protected ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers,
                                                            List<RemoteFile> files, Directory localDir,
                                                            Directory remoteDir, int operateThreadCount) {
            return new LocalTestReadFileCall(buffers, files, localDir, remoteDir, operateThreadCount, negotiatedBlockSize);
        }
    }

    @Test
    public void testPairUriCodecAndHmacAuth() {
        byte[] token = HmacAuth.generateRandomBytes(16);
        PairUriCodec.PairPayload payload = new PairUriCodec.PairPayload(
                1, "pc1234567890", "暗影精灵 8 Plus", 5741,
                token, Arrays.asList("10.94.81.203", "192.168.50.236"), "OMEN-8P");

        String uri = PairUriCodec.encode(payload);
        assertTrue(uri.startsWith("hfx://pair?v=1&"));

        PairUriCodec.PairPayload decoded = PairUriCodec.decode(uri);
        assertEquals(1, decoded.version);
        assertEquals("pc1234567890", decoded.pcId);
        assertEquals("暗影精灵 8 Plus", decoded.hostName);
        assertEquals(5741, decoded.port);
        assertArrayEquals(token, decoded.token);
        assertEquals(Arrays.asList("10.94.81.203", "192.168.50.236"), decoded.ips);
        assertEquals("OMEN-8P", decoded.mdnsName);

        String ack = HmacAuth.computePairAckHash(token);
        assertEquals(16, ack.length());
        assertArrayEquals(token, Base64Url.decode(Base64Url.encode(token)));

        byte[] secret = HmacAuth.generateRandomBytes(32);
        byte[] nC = HmacAuth.generateRandomBytes(16);
        byte[] nS = HmacAuth.generateRandomBytes(16);
        byte[] mac = HmacAuth.computeHandshakeHmac(secret, nC, nS, "client-A");
        assertTrue(HmacAuth.verifyHandshakeHmac(secret, nC, nS, "client-A", mac));
        assertFalse(HmacAuth.verifyHandshakeHmac(secret, nC, nS, "client-B", mac));
        mac[0] ^= 0x01;
        assertFalse(HmacAuth.verifyHandshakeHmac(secret, nC, nS, "client-A", mac));
    }

    @Test
    public void testV400MultiStreamHmacHandshakeAndBidirectionalTransfer() throws Exception {
        final byte[] sharedSecret = HmacAuth.generateRandomBytes(32);
        final String trustedClientId = "pc-trusted-001";

        final TestServer server = new TestServer();
        server.setPreferredBlockSize(256 * 1024); // 256 KB to test dynamic block negotiation
        server.setAuthProvider(new SessionAuthProvider() {
            @Override public boolean isAuthRequired() { return true; }
            @Override public byte[] lookupPairSecret(String clientId) {
                return trustedClientId.equals(clientId) ? sharedSecret : null;
            }
        });

        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        // 2 physical rails: USB_ADB (client will negotiate 4 streams!) + ncm0 (2 streams) => 6 concurrent data streams
        final List<ServerNetInterface> rails = Arrays.asList(
                new ServerNetInterface("USB_ADB", loopback, null, RailType.ADB, 1),
                new ServerNetInterface("ncm0", loopback, null, RailType.USB_NIC, 2)
        );

        final CountDownLatch serverListening = new CountDownLatch(1);
        final CountDownLatch serverConnected = new CountDownLatch(1);
        final AtomicInteger authFailures = new AtomicInteger();
        final AtomicInteger acceptedStreams = new AtomicInteger();

        ExecutorService exec = Executors.newCachedThreadPool();
        Future<?> serverFuture = exec.submit(() -> {
            try {
                server.startServer(0, rails, 16, 16, new ServerHandshakeCallback() {
                    @Override public void onBindFailed(int port) {}
                    @Override public void onServerStarted() { serverListening.countDown(); }
                    @Override public void onAuthFailed(String clientId, String reason) { authFailures.incrementAndGet(); }
                    @Override public void onRailAccepted(String name, int railId, int streamIndex, int streamCount) {
                        acceptedStreams.incrementAndGet();
                    }
                    @Override public void onAcceptFailed(String name) {}
                    @Override public void onRemoteOOM() {}
                    @Override public void onLocalOOM(int created, int localBufferCount) {}
                    @Override public void onConnectSuccess() { serverConnected.countDown(); }
                });
            } catch (IOException ignored) {
            }
        });

        assertTrue("Server failed to start", serverListening.await(5, TimeUnit.SECONDS));
        int port = server.getBoundPort();
        assertTrue(port > 0);

        // 1) Wrong HMAC secret must be rejected cleanly and server must stay alive
        TestClient badClient = new TestClient("127.0.0.1", port, tempFolder.getRoot().getAbsolutePath());
        badClient.setClientId(trustedClientId);
        badClient.setPairSecret(HmacAuth.generateRandomBytes(32)); // wrong secret
        final AtomicBoolean authRejected = new AtomicBoolean(false);
        assertFalse(badClient.connect(new RecordingConnectCallback() {
            @Override public void onAuthFailed(String reason) { authRejected.set(true); }
        }));
        assertTrue("Server must reject wrong HMAC", authRejected.get());
        assertEquals(1, authFailures.get());

        // 2) Valid trusted client requesting 4 ADB streams + 2 ncm0 streams = 6 concurrent streams!
        File clientRoot = tempFolder.newFolder("client_fs");
        File serverRoot = tempFolder.newFolder("server_fs");

        TestClient goodClient = new TestClient("127.0.0.1", port, clientRoot.getAbsolutePath());
        goodClient.setClientId(trustedClientId);
        goodClient.setPairSecret(sharedSecret);
        goodClient.setRequestedAdbStreams(4);

        final AtomicReference<List<String>> reportedRails = new AtomicReference<>();
        assertTrue("Trusted client handshake must succeed", goodClient.connect(new RecordingConnectCallback() {
            @Override public void onConnectSuccess(List<String> channelNames) {
                reportedRails.set(channelNames);
            }
        }));
        assertTrue("Server did not finish connect", serverConnected.await(5, TimeUnit.SECONDS));

        assertEquals(256 * 1024, server.getNegotiatedBlockSize());
        assertEquals(256 * 1024, goodClient.getNegotiatedBlockSize());
        assertEquals("Expected 4 (USB_ADB) + 2 (ncm0) = 6 accepted data streams", 6, acceptedStreams.get());
        assertEquals(Arrays.asList("USB_ADB", "ncm0"), reportedRails.get());
        assertEquals(Arrays.asList("USB_ADB", "ncm0"), server.getDistinctRailNames());

        // Start client loop in background
        final CountDownLatch clientExited = new CountDownLatch(1);
        Future<?> clientLoop = exec.submit(() -> {
            try {
                goodClient.start(new RecordingClientCallback() {
                    @Override public void onExit() { clientExited.countDown(); }
                });
            } catch (Exception ignored) {
            }
        });

        // 3) Create test dataset on server (multi-MB binary + nested dir + empty file) and send Server -> Client
        File serverBatch = new File(serverRoot, "batch_s2c");
        File nestedDir = new File(serverBatch, "nested");
        assertTrue(nestedDir.mkdirs());
        File bigFile = new File(serverBatch, "large_3mb.bin");
        File emptyFile = new File(nestedDir, "empty.txt");
        File smallFile = new File(nestedDir, "small.bin");
        writeRandomFile(bigFile, 3 * 1024 * 1024 + 12345, 777L);
        writeRandomFile(emptyFile, 0, 888L);
        writeRandomFile(smallFile, 77777, 999L);

        Directory serverDir = new Directory(serverRoot.getAbsolutePath(), Directory.getCurrentFileSystem());
        Directory clientDir = new Directory(clientRoot.getAbsolutePath(), Directory.getCurrentFileSystem());
        final AtomicBoolean s2cDone = new AtomicBoolean(false);
        server.sendFilesToRemote(
                Collections.singletonList(new RemoteFile(serverBatch)),
                serverDir, clientDir,
                new RecordingTransferCallback() {
                    @Override public void onComplete(boolean isUpload, long traffic, long time) {
                        s2cDone.set(isUpload);
                    }
                });
        assertTrue("Server -> Client transfer must complete", s2cDone.get());

        // Verify SHA-256 of every transferred file
        assertFileSha256Equals(bigFile, new File(clientRoot, "batch_s2c/large_3mb.bin"));
        assertFileSha256Equals(emptyFile, new File(clientRoot, "batch_s2c/nested/empty.txt"));
        assertFileSha256Equals(smallFile, new File(clientRoot, "batch_s2c/nested/small.bin"));

        // 4) Send Client -> Server (download direction) and verify SHA-256!
        File serverDownloadDest = tempFolder.newFolder("server_download");
        Directory downloadDestDir = new Directory(serverDownloadDest.getAbsolutePath(), Directory.getCurrentFileSystem());
        final AtomicBoolean c2sDone = new AtomicBoolean(false);
        server.sendFilesToShelf(
                Collections.singletonList(new RemoteFile(new File(clientRoot, "batch_s2c"))),
                downloadDestDir, clientDir,
                new RecordingTransferCallback() {
                    @Override public void onComplete(boolean isUpload, long traffic, long time) {
                        c2sDone.set(!isUpload);
                    }
                });
        assertTrue("Client -> Server transfer must complete", c2sDone.get());

        assertFileSha256Equals(bigFile, new File(serverDownloadDest, "batch_s2c/large_3mb.bin"));
        assertFileSha256Equals(emptyFile, new File(serverDownloadDest, "batch_s2c/nested/empty.txt"));
        assertFileSha256Equals(smallFile, new File(serverDownloadDest, "batch_s2c/nested/small.bin"));

        // 5) Verify remote listFiles / mkdir / delete over v400 control channel
        assertTrue(server.createRemoteDir(clientRoot.getAbsolutePath(), "created_via_v4"));
        assertTrue(new File(clientRoot, "created_via_v4").isDirectory());
        List<RemoteFile> listed = server.listClientFiles(clientRoot.getAbsolutePath());
        assertTrue(listed != null && listed.size() >= 2);
        assertTrue(server.deleteRemoteFile(new File(clientRoot, "created_via_v4").getAbsolutePath()));

        // Clean disconnect
        server.disconnect();
        assertTrue("Client did not exit cleanly on SHUTDOWN", clientExited.await(5, TimeUnit.SECONDS));
        serverFuture.get(5, TimeUnit.SECONDS);
        clientLoop.get(5, TimeUnit.SECONDS);
        exec.shutdownNow();
    }

    @Test
    public void testDataChannelHandshakeCodecAndSpeedAggregation() throws Exception {
        byte[] token = HmacAuth.generateRandomBytes(ProtocolConstants.SESSION_TOKEN_LENGTH);
        ByteBuffer encoded = DataChannelHandshake.encodeClientHello(token, 3, 2);
        assertEquals(ProtocolConstants.DATA_HELLO_LENGTH, encoded.remaining());

        DataChannelHandshake.DataHello decoded = DataChannelHandshake.decodeClientHello(encoded);
        assertArrayEquals(token, decoded.sessionToken);
        assertEquals(3, decoded.railId);
        assertEquals(2, decoded.streamIndex);

        // Verify SpeedMonitorThread aggregates multiple streams of the same physical rail
        SocketChannel dummy1 = SocketChannel.open();
        SocketChannel dummy2 = SocketChannel.open();
        SocketChannel dummy3 = SocketChannel.open();
        try {
            TransferConnection adb0 = new TransferConnection(0, 0, "USB_ADB", RailType.ADB,
                    new top.weixiansen574.nio.DataByteChannel(dummy1));
            TransferConnection adb1 = new TransferConnection(0, 1, "USB_ADB", RailType.ADB,
                    new top.weixiansen574.nio.DataByteChannel(dummy2));
            TransferConnection ncm0 = new TransferConnection(1, 0, "ncm0", RailType.USB_NIC,
                    new top.weixiansen574.nio.DataByteChannel(dummy3));

            adb0.addUploadedBytes(500_000);
            adb1.addUploadedBytes(750_000);
            ncm0.addUploadedBytes(2_000_000);

            List<TrafficInfo> agg = SpeedMonitorThread.aggregateByRail(Arrays.asList(adb0, adb1, ncm0), 500L);
            assertEquals(2, agg.size());
            assertEquals("USB_ADB", agg.get(0).iName);
            assertEquals(2_500_000L, agg.get(0).uploadTraffic); // (1.25 MB / 0.5s) = 2.5 MB/s
            assertEquals("ncm0", agg.get(1).iName);
            assertEquals(4_000_000L, agg.get(1).uploadTraffic); // (2.0 MB / 0.5s) = 4.0 MB/s
        } finally {
            dummy1.close();
            dummy2.close();
            dummy3.close();
        }
    }

    @Test
    public void testExcludeAdbRailCapabilityDropsAdbAndPreservesSoleAdbRail() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        final List<ServerNetInterface> mixedRails = Arrays.asList(
                new ServerNetInterface("rndis0", loopback, null, RailType.USB_NIC, 1),
                new ServerNetInterface("wlan0", loopback, null, RailType.WIFI, 1),
                new ServerNetInterface(ProtocolConstants.USB_ADB_RAIL_NAME, loopback, null, RailType.ADB, 1)
        );

        final TestServer server = new TestServer();
        server.setPreferredBlockSize(256 * 1024);
        final CountDownLatch serverListening = new CountDownLatch(1);
        final CountDownLatch serverConnected = new CountDownLatch(1);
        final AtomicInteger acceptFailures = new AtomicInteger(0);

        ExecutorService exec = Executors.newCachedThreadPool();
        try {
            Future<?> serverFuture = exec.submit(() -> {
                try {
                    server.startServer(0, mixedRails, 16, 16, new ServerHandshakeCallback() {
                        @Override public void onBindFailed(int port) {}
                        @Override public void onServerStarted() { serverListening.countDown(); }
                        @Override public void onRailAccepted(String name, int railId, int streamIndex, int streamCount) {}
                        @Override public void onAcceptFailed(String name) { acceptFailures.incrementAndGet(); }
                        @Override public void onRemoteOOM() {}
                        @Override public void onLocalOOM(int created, int localBufferCount) {}
                        @Override public void onConnectSuccess() { serverConnected.countDown(); }
                    });
                } catch (IOException ignored) {
                }
            });

            assertTrue("Server must start", serverListening.await(5, TimeUnit.SECONDS));
            int port = server.getBoundPort();

            // Attempt 1 (legacy v400 peer without CAP_DECOUPLED_DATA_RAILS):
            // client fails ADB rail preparation -> aborts cleanly while flagging non-ADB alternatives
            TestClient attempt1 = new TestClient("127.0.0.1", port, tempFolder.getRoot().getAbsolutePath()) {
                @Override
                protected AdbRailPrepareResult prepareAdbRailBeforeDataConnect(List<ServerNetInterface> rails) {
                    return AdbRailPrepareResult.failed("No online ADB device", true);
                }
            };
            attempt1.setClientCapabilities(ProtocolConstants.ALL_V4_CAPS);
            assertFalse("Attempt 1 should abort when ADB prep fails",
                    attempt1.connect(new RecordingConnectCallback()));
            assertTrue("Must flag ADB failure with non-ADB alternatives",
                    attempt1.isAdbRailFailedWithNonAdbAlternatives());
            assertEquals("No online ADB device", attempt1.getLastAdbRailFailureReason());

            // Attempt 2: client retries with CAP_EXCLUDE_ADB_RAIL -> server drops USB_ADB and connects rndis0 + wlan0
            TestClient attempt2 = new TestClient("127.0.0.1", port, tempFolder.getRoot().getAbsolutePath());
            attempt2.setClientCapabilities(ProtocolConstants.ALL_V4_CAPS | ProtocolConstants.CAP_EXCLUDE_ADB_RAIL);
            final AtomicReference<List<String>> connectedNames = new AtomicReference<>();
            assertTrue("Attempt 2 with CAP_EXCLUDE_ADB_RAIL must succeed",
                    attempt2.connect(new RecordingConnectCallback() {
                        @Override public void onConnectSuccess(List<String> channelNames) {
                            connectedNames.set(channelNames);
                        }
                    }));
            assertTrue("Server must complete handshake on fallback attempt", serverConnected.await(5, TimeUnit.SECONDS));
            assertEquals(1, acceptFailures.get());
            assertEquals(Arrays.asList("rndis0", "wlan0"), connectedNames.get());
            assertEquals(Arrays.asList("rndis0", "wlan0"), server.getDistinctRailNames());

            attempt2.disconnectGracefully();
            server.disconnect();
            serverFuture.get(5, TimeUnit.SECONDS);

            // Verify sole USB_ADB rail is NEVER dropped even if CAP_EXCLUDE_ADB_RAIL is set
            final TestServer adbOnlyServer = new TestServer();
            adbOnlyServer.setPreferredBlockSize(256 * 1024);
            final CountDownLatch adbOnlyListening = new CountDownLatch(1);
            final CountDownLatch adbOnlyConnected = new CountDownLatch(1);
            Future<?> adbOnlyFuture = exec.submit(() -> {
                try {
                    adbOnlyServer.startServer(0,
                            Collections.singletonList(new ServerNetInterface(
                                    ProtocolConstants.USB_ADB_RAIL_NAME, loopback, null, RailType.ADB, 1)),
                            16, 16, new ServerHandshakeCallback() {
                                @Override public void onBindFailed(int port) {}
                                @Override public void onServerStarted() { adbOnlyListening.countDown(); }
                                @Override public void onRailAccepted(String name, int railId, int streamIndex, int streamCount) {}
                                @Override public void onAcceptFailed(String name) {}
                                @Override public void onRemoteOOM() {}
                                @Override public void onLocalOOM(int created, int localBufferCount) {}
                                @Override public void onConnectSuccess() { adbOnlyConnected.countDown(); }
                            });
                } catch (IOException ignored) {
                }
            });
            assertTrue(adbOnlyListening.await(5, TimeUnit.SECONDS));
            TestClient adbOnlyClient = new TestClient("127.0.0.1", adbOnlyServer.getBoundPort(),
                    tempFolder.getRoot().getAbsolutePath());
            adbOnlyClient.setClientCapabilities(ProtocolConstants.ALL_V4_CAPS | ProtocolConstants.CAP_EXCLUDE_ADB_RAIL);
            assertTrue("Sole ADB rail must be preserved", adbOnlyClient.connect(new RecordingConnectCallback()));
            assertTrue(adbOnlyConnected.await(5, TimeUnit.SECONDS));
            assertEquals(Collections.singletonList(ProtocolConstants.USB_ADB_RAIL_NAME),
                    adbOnlyServer.getDistinctRailNames());
            adbOnlyClient.disconnectGracefully();
            adbOnlyServer.disconnect();
            adbOnlyFuture.get(5, TimeUnit.SECONDS);
        } finally {
            exec.shutdownNow();
        }
    }

    @Test(timeout = 20000)
    public void testV45ZeroDataRailsKeepControlAndQuickPathsAliveWithoutBuffers() throws Exception {
        int closedPort;
        try (ServerSocket reservation = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = reservation.getLocalPort();
        }
        final int unavailablePort = closedPort;
        try (V45Session session = new V45Session(ProtocolConstants.ALL_V4_5_CAPS)) {
            TestClient client = new TestClient("127.0.0.1", session.server.getBoundPort(),
                    session.clientRoot.getAbsolutePath()) {
                @Override protected int resolveDataChannelPort(ServerNetInterface rail) {
                    return unavailablePort;
                }
            };
            session.connect(client);
            assertTrue(client.isControlSessionAlive() && session.server.isControlSessionAlive());
            assertTrue(client.isSessionActive() && session.server.isSessionActive());
            assertFalse(client.hasActiveDataRails());
            assertFalse(session.server.hasActiveDataRails());
            assertEquals(0, client.getAllocatedBufferCount());
            assertEquals(0, session.server.getAllocatedBufferCount());
            assertTrue(client.listRemoteFiles(session.serverRoot.getAbsolutePath()).isEmpty());
            assertTrue(client.isPeerQuickPathsNegotiated());
            List<IpcV2Dtos.QuickPath> paths = client.fetchPeerQuickPaths();
            assertEquals(1, paths.size());
            assertEquals("server-home", paths.get(0).id);
            assertEquals(session.serverRoot.getAbsolutePath(), paths.get(0).path);
            try {
                client.sendFilesToRemote(Collections.singletonList(new RemoteFile(session.clientRoot)),
                        session.clientDir(), session.serverDir(), new RecordingTransferCallback());
                org.junit.Assert.fail("Transfer without data rails must fail");
            } catch (IOException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("NO_ACTIVE_DATA_RAILS"));
            }
            assertTrue(client.isControlSessionAlive() && session.server.isControlSessionAlive());
            for (int i = 0; i < 20; i++) {
                assertEquals(1, client.fetchPeerQuickPaths().size());
                assertTrue(client.listRemoteFiles(session.serverRoot.getAbsolutePath()).isEmpty());
                assertTrue(session.server.listClientFiles(session.clientRoot.getAbsolutePath()).isEmpty());
            }
            assertTrue(client.isSessionActive() && session.server.isSessionActive());
            assertEquals(0, client.getAllocatedBufferCount());
            assertEquals(0, session.server.getAllocatedBufferCount());
        }
    }

    @Test(timeout = 20000)
    public void testV45ActiveRailsAllocateBuffersOnlyOnFirstBidirectionalTransfer() throws Exception {
        try (V45Session session = new V45Session(ProtocolConstants.ALL_V4_5_CAPS)) {
            session.connect(new TestClient("127.0.0.1", session.server.getBoundPort(),
                    session.clientRoot.getAbsolutePath()));
            assertTrue(session.client.hasActiveDataRails() && session.server.hasActiveDataRails());
            assertEquals(0, session.client.getAllocatedBufferCount());
            assertEquals(0, session.server.getAllocatedBufferCount());
            session.verifyBidirectionalTransfer();
            assertTrue(session.client.getAllocatedBufferCount() > 0);
            assertTrue(session.server.getAllocatedBufferCount() > 0);
        }
    }

    @Test(timeout = 20000)
    public void testV45AdbDegradesWithoutRetryAndWifiTransfersBothWays() throws Exception {
        try (V45Session session = new V45Session(ProtocolConstants.ALL_V4_5_CAPS)) {
            AtomicInteger preparations = new AtomicInteger();
            TestClient client = new TestClient("127.0.0.1", session.server.getBoundPort(),
                    session.clientRoot.getAbsolutePath()) {
                @Override protected AdbRailPrepareResult prepareAdbRailBeforeDataConnect(
                        List<ServerNetInterface> rails) {
                    preparations.incrementAndGet();
                    return AdbRailPrepareResult.failed("No online ADB device", true);
                }
            };
            session.connect(client);
            assertEquals(1, preparations.get());
            assertEquals(1, session.controlAttempts.get());
            assertEquals(1, session.handshakes.get());
            assertEquals(0, session.acceptFailures.get());
            assertEquals(Collections.singletonList("USB_ADB:ADB_DEVICE_UNAVAILABLE"), session.clientDegraded);
            assertEquals(session.clientDegraded, session.serverDegraded);
            assertEquals(Collections.singletonList("wlan0"), session.server.getDistinctRailNames());
            session.verifyBidirectionalTransfer();
        }
    }

    @Test(timeout = 20000)
    public void testV45ClientConnectsAndTransfersWithLegacyV4Server() throws Exception {
        try (V45Session session = new V45Session(ProtocolConstants.ALL_V4_CAPS)) {
            session.connect(new TestClient("127.0.0.1", session.server.getBoundPort(),
                    session.clientRoot.getAbsolutePath()));
            assertEquals(ProtocolConstants.ALL_V4_CAPS, session.client.getNegotiatedCapabilities());
            assertEquals(0, session.acceptFailures.get());
            session.verifyBidirectionalTransfer();
        }
    }

    @Test(timeout = 20000)
    public void testTruncatedDecoupledHandshakeClosesAcceptedDataSocketsAndRecoversNextAttempt() throws Exception {
        try (V45Session session = new V45Session(ProtocolConstants.ALL_V4_5_CAPS)) {
            int port = session.server.getBoundPort();
            try (Socket control = new Socket("127.0.0.1", port);
                 Socket data = new Socket()) {
                authenticateFirstDataRail(control, data, port);
                assertTrue("First data rail must be accepted before truncation",
                        session.railAccepted.await(5, TimeUnit.SECONDS));
                assertEquals("Truncated attempt must not connect", 0, session.handshakes.get());
                DataOutputStream out = new DataOutputStream(control.getOutputStream());
                out.writeBoolean(true);
                out.flush();
                // Deliberately omit expectedStreams and degradedCount: EOF inside commit parsing.
                data.setSoTimeout(2000);
                long abortedAt = System.nanoTime();
                control.close();
                try {
                    assertEquals("Accepted data socket must reach EOF", -1, data.getInputStream().read());
                } catch (SocketException expected) {
                    // Abortive server cleanup can reset the peer instead of delivering FIN.
                }
                assertTrue("Accepted data socket must close within 2000 ms",
                        System.nanoTime() - abortedAt <= TimeUnit.MILLISECONDS.toNanos(2000));
                assertTrue("Server must report the aborted handshake",
                        session.handshakeAborted.await(5, TimeUnit.SECONDS));
                assertEquals(0, session.handshakes.get());
            }
            session.connect(new TestClient("127.0.0.1", port, session.clientRoot.getAbsolutePath()));
            assertEquals(ProtocolConstants.ALL_V4_5_CAPS, session.client.getNegotiatedCapabilities());
            assertEquals("Only the recovery attempt may connect", 1, session.handshakes.get());
            assertEquals(1, session.controlAttempts.get());
            session.verifyBidirectionalTransfer();
        }
    }

    @Test(timeout = 20000)
    public void testClientClosesEstablishedDataSocketsWhenCommitAckEofs() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "commit-ack-eof-server");
            thread.setDaemon(true);
            return thread;
        });
        try (ServerSocket listener = new ServerSocket(0, 2, loopback)) {
            listener.setSoTimeout(5000);
            TestClient client = new TestClient("127.0.0.1", listener.getLocalPort(),
                    tempFolder.newFolder("commit-ack-eof-client").getAbsolutePath());
            Future<Void> server = executor.submit(() -> {
                try (Socket control = listener.accept()) {
                    control.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(control.getInputStream());
                    DataOutputStream out = new DataOutputStream(control.getOutputStream());
                    byte[] magic = new byte[ProtocolConstants.MAGIC_CONTROL_BYTES.length];
                    in.readFully(magic);
                    assertArrayEquals(ProtocolConstants.MAGIC_CONTROL_BYTES, magic);
                    assertEquals(ProtocolConstants.VERSION_CODE, in.readInt());
                    assertTrue((in.readInt() & ProtocolConstants.CAP_DECOUPLED_DATA_RAILS) != 0);
                    in.readUTF();
                    in.readFully(new byte[ProtocolConstants.NONCE_LENGTH]);
                    in.readUnsignedByte();
                    byte[] token = HmacAuth.generateRandomBytes(ProtocolConstants.SESSION_TOKEN_LENGTH);
                    out.writeBoolean(true);
                    out.writeInt(ProtocolConstants.VERSION_CODE);
                    out.writeInt(ProtocolConstants.ALL_V4_5_CAPS);
                    out.writeBoolean(false);
                    out.write(token);
                    out.writeInt(ProtocolConstants.DEFAULT_BLOCK_SIZE);
                    out.writeInt(1);
                    out.writeUTF("wlan0");
                    out.writeByte(RailType.WIFI.code);
                    out.writeByte(1);
                    out.writeByte(loopback.getAddress().length);
                    out.write(loopback.getAddress());
                    out.writeByte(0);
                    out.flush();
                    try (Socket data = listener.accept()) {
                        data.setSoTimeout(2000);
                        byte[] helloBytes = new byte[ProtocolConstants.DATA_HELLO_LENGTH];
                        new DataInputStream(data.getInputStream()).readFully(helloBytes);
                        DataChannelHandshake.DataHello hello =
                                DataChannelHandshake.decodeClientHello(ByteBuffer.wrap(helloBytes));
                        assertArrayEquals(token, hello.sessionToken);
                        assertEquals(0, hello.railId);
                        assertEquals(0, hello.streamIndex);
                        data.getOutputStream().write(DataChannelHandshake.ACK_OK);
                        data.getOutputStream().flush();
                        assertTrue("Client must submit its commit summary", in.readBoolean());
                        assertEquals("One authenticated data stream must be established", 1, in.readInt());
                        assertEquals("No data rail may be degraded", 0, in.readInt());
                        long abortedAt = System.nanoTime();
                        // All client bytes were consumed; omit only the final server commit ACK.
                        control.close();
                        try {
                            assertEquals("Uncommitted data socket must reach EOF", -1,
                                    data.getInputStream().read());
                        } catch (SocketException expected) {
                            // Client cleanup may reset the peer instead of delivering FIN.
                        }
                        assertTrue("Uncommitted data socket must close within 2000 ms",
                                System.nanoTime() - abortedAt <= TimeUnit.MILLISECONDS.toNanos(2000));
                    }
                }
                return null;
            });
            try {
                assertFalse("Commit ACK EOF must fail connect", client.connect(new RecordingConnectCallback()));
                // Observe peer closure before explicit client teardown, which could otherwise hide a leak.
                server.get(8, TimeUnit.SECONDS);
                assertFalse(client.hasActiveDataRails());
                assertTrue("No data connections may remain", client.connections == null || client.connections.isEmpty());
                assertEquals(0, client.getAllocatedBufferCount());
            } finally {
                client.disconnectGracefully();
            }
        } finally {
            executor.shutdownNow();
            assertTrue("Fake server must terminate", executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Test
    public void testClientClosesInterruptedDecoupledDataHandshake() throws Exception {
        assertInterruptedDataHandshakeCloses(ProtocolConstants.ALL_V4_5_CAPS);
    }

    @Test
    public void testClientClosesInterruptedLegacyParallelDataHandshake() throws Exception {
        assertInterruptedDataHandshakeCloses(ProtocolConstants.ALL_V4_CAPS);
    }

    private void assertInterruptedDataHandshakeCloses(int capabilities) throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        CountDownLatch helloReceived = new CountDownLatch(1);
        CountDownLatch releaseAck = new CountDownLatch(1);
        AtomicReference<Thread> connectingThread = new AtomicReference<>();
        AtomicBoolean interruptPreserved = new AtomicBoolean();
        long[] interruptedAt = new long[1];
        ExecutorService executor = Executors.newFixedThreadPool(2, task -> {
            Thread thread = new Thread(task, "interrupted-handshake-test");
            thread.setDaemon(true);
            return thread;
        });
        try (ServerSocket listener = new ServerSocket(0, 2, loopback)) {
            listener.setSoTimeout(5000);
            TestClient client = new TestClient("127.0.0.1", listener.getLocalPort(),
                    tempFolder.newFolder().getAbsolutePath());
            client.setClientCapabilities(capabilities);
            Future<Void> server = executor.submit(() -> {
                try (Socket control = listener.accept()) {
                    control.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(control.getInputStream());
                    DataOutputStream out = new DataOutputStream(control.getOutputStream());
                    byte[] magic = new byte[ProtocolConstants.MAGIC_CONTROL_BYTES.length];
                    in.readFully(magic);
                    assertArrayEquals(ProtocolConstants.MAGIC_CONTROL_BYTES, magic);
                    assertEquals(ProtocolConstants.VERSION_CODE, in.readInt());
                    assertEquals(capabilities, in.readInt());
                    in.readUTF();
                    in.readFully(new byte[ProtocolConstants.NONCE_LENGTH]);
                    in.readUnsignedByte();
                    byte[] token = HmacAuth.generateRandomBytes(ProtocolConstants.SESSION_TOKEN_LENGTH);
                    out.writeBoolean(true);
                    out.writeInt(ProtocolConstants.VERSION_CODE);
                    out.writeInt(capabilities);
                    out.writeBoolean(false);
                    out.write(token);
                    out.writeInt(ProtocolConstants.DEFAULT_BLOCK_SIZE);
                    out.writeInt(1);
                    out.writeUTF("wlan0");
                    out.writeByte(RailType.WIFI.code);
                    out.writeByte(1);
                    out.writeByte(loopback.getAddress().length);
                    out.write(loopback.getAddress());
                    out.writeByte(0);
                    out.flush();
                    try (Socket data = listener.accept()) {
                        data.setSoTimeout(2000);
                        byte[] helloBytes = new byte[ProtocolConstants.DATA_HELLO_LENGTH];
                        new DataInputStream(data.getInputStream()).readFully(helloBytes);
                        DataChannelHandshake.DataHello hello =
                                DataChannelHandshake.decodeClientHello(ByteBuffer.wrap(helloBytes));
                        assertArrayEquals(token, hello.sessionToken);
                        assertEquals(0, hello.railId);
                        assertEquals(0, hello.streamIndex);
                        helloReceived.countDown();
                        assertTrue("Test must release delayed ACK", releaseAck.await(5, TimeUnit.SECONDS));
                        Thread.sleep(100);
                        try {
                            data.getOutputStream().write(DataChannelHandshake.ACK_OK);
                            data.getOutputStream().flush();
                            assertEquals("Interrupted data socket must reach EOF", -1,
                                    data.getInputStream().read());
                        } catch (SocketException expected) {
                            // Aborted clients may reset the socket before the delayed ACK is written.
                        }
                        assertTrue("Interrupted data socket must close within 2000 ms",
                                System.nanoTime() - interruptedAt[0] <= TimeUnit.MILLISECONDS.toNanos(2000));
                        try {
                            assertEquals("Interrupted control socket must reach EOF", -1, in.read());
                        } catch (SocketException expected) {
                            // Closing control may deliver a reset instead of FIN.
                        }
                    }
                }
                return null;
            });
            Future<Boolean> connected = executor.submit(() -> {
                connectingThread.set(Thread.currentThread());
                try {
                    return client.connect(new RecordingConnectCallback());
                } finally {
                    interruptPreserved.set(Thread.currentThread().isInterrupted());
                }
            });
            try {
                assertTrue("Data handshake must be in flight", helloReceived.await(5, TimeUnit.SECONDS));
                interruptedAt[0] = System.nanoTime();
                connectingThread.get().interrupt();
                releaseAck.countDown();
                assertFalse("Interrupted handshake must fail connect", connected.get(2, TimeUnit.SECONDS));
                assertTrue("Connect must preserve interrupt status", interruptPreserved.get());
                // Verify peer closure before explicit teardown can conceal leaked sockets.
                server.get(3, TimeUnit.SECONDS);
                assertFalse(client.hasActiveDataRails());
                assertTrue("No data connections may remain", client.connections == null || client.connections.isEmpty());
                assertEquals(0, client.getAllocatedBufferCount());
            } finally {
                releaseAck.countDown();
                connected.cancel(true);
                client.disconnectGracefully();
            }
        } finally {
            executor.shutdownNow();
            assertTrue("Handshake test workers must terminate", executor.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    private static void authenticateFirstDataRail(Socket control, Socket data, int port) throws Exception {
        control.setSoTimeout(5000);
        DataOutputStream out = new DataOutputStream(control.getOutputStream());
        DataInputStream in = new DataInputStream(control.getInputStream());
        out.write(ProtocolConstants.MAGIC_CONTROL_BYTES);
        out.writeInt(ProtocolConstants.VERSION_CODE);
        out.writeInt(ProtocolConstants.ALL_V4_5_CAPS);
        out.writeUTF("truncated-handshake-test");
        out.write(new byte[ProtocolConstants.NONCE_LENGTH]);
        out.writeByte(1);
        out.flush();
        assertTrue("Control hello accepted", in.readBoolean());
        assertEquals(ProtocolConstants.VERSION_CODE, in.readInt());
        assertTrue("Decoupled rails negotiated",
                (in.readInt() & ProtocolConstants.CAP_DECOUPLED_DATA_RAILS) != 0);
        assertFalse("Loopback fixture requires no pairing", in.readBoolean());
        byte[] token = new byte[ProtocolConstants.SESSION_TOKEN_LENGTH];
        in.readFully(token);
        assertTrue(in.readInt() > 0);
        int railCount = in.readInt();
        assertTrue("At least one data rail required", railCount > 0);
        for (int i = 0; i < railCount; i++) {
            in.readUTF();
            in.readUnsignedByte();
            assertEquals("One stream per rail", 1, in.readUnsignedByte());
            in.readFully(new byte[in.readUnsignedByte()]);
            in.readFully(new byte[in.readUnsignedByte()]);
        }
        data.connect(new InetSocketAddress("127.0.0.1", port), 2000);
        data.setSoTimeout(2000);
        data.getOutputStream().write(DataChannelHandshake.encodeClientHello(token, 0, 0).array());
        data.getOutputStream().flush();
        assertEquals("Data hello authenticated", DataChannelHandshake.ACK_OK, data.getInputStream().read());
    }

    private final class V45Session implements AutoCloseable {
        final TestServer server = new TestServer();
        final File clientRoot = tempFolder.newFolder();
        final File serverRoot = tempFolder.newFolder();
        final AtomicInteger acceptFailures = new AtomicInteger();
        final AtomicInteger handshakes = new AtomicInteger();
        final AtomicInteger controlAttempts = new AtomicInteger();
        final List<String> serverDegraded = new ArrayList<>();
        final List<String> clientDegraded = new ArrayList<>();
        final CountDownLatch listening = new CountDownLatch(1);
        final CountDownLatch connected = new CountDownLatch(1);
        final CountDownLatch railAccepted = new CountDownLatch(1);
        final CountDownLatch handshakeAborted = new CountDownLatch(1);
        final CountDownLatch serverLoopStarted = new CountDownLatch(1);
        final CountDownLatch clientLoopStarted = new CountDownLatch(1);
        final ExecutorService executor = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "test-v45-session");
            thread.setDaemon(true);
            return thread;
        });
        final Future<?> serverTask;
        TestClient client;
        Future<?> clientTask;

        V45Session(int capabilities) throws Exception {
            server.setServerCapabilities(capabilities);
            server.setPreferredBlockSize(64 * 1024);
            IpcV2Dtos.QuickPath home = new IpcV2Dtos.QuickPath();
            home.id = "server-home";
            home.path = serverRoot.getAbsolutePath();
            server.setLocalQuickPathsProvider(() -> Collections.singletonList(home));
            InetAddress loopback = InetAddress.getByName("127.0.0.1");
            serverTask = executor.submit(() -> {
                server.startServer(0, Arrays.asList(
                        new ServerNetInterface("wlan0", loopback, null, RailType.WIFI, 1),
                        new ServerNetInterface("USB_ADB", loopback, null, RailType.ADB, 1)),
                        16, 16, new ServerHandshakeCallback() {
                            @Override public void onBindFailed(int port) {}
                            @Override public void onServerStarted() { listening.countDown(); }
                            @Override public void onRailAccepted(String name, int id, int index, int count) {
                                railAccepted.countDown();
                            }
                            @Override public void onHandshakeAborted(String reason) {
                                handshakeAborted.countDown();
                            }
                            @Override public void onAcceptFailed(String name) { acceptFailures.incrementAndGet(); }
                            @Override public void onRemoteOOM() {}
                            @Override public void onLocalOOM(int created, int count) {}
                            @Override public void onRailDegraded(int id, String name, RailType type,
                                                                 String reason, String detail) {
                                serverDegraded.add(name + ":" + reason);
                            }
                            @Override public void onConnectSuccess() {
                                handshakes.incrementAndGet();
                                connected.countDown();
                            }
                        });
                server.startControlLoop(new RecordingClientCallback(), serverLoopStarted::countDown);
                return null;
            });
            assertTrue("Server must listen", listening.await(5, TimeUnit.SECONDS));
        }

        void connect(TestClient candidate) throws Exception {
            client = candidate;
            client.setClientCapabilities(ProtocolConstants.ALL_V4_5_CAPS);
            assertTrue(client.connect(new RecordingConnectCallback() {
                @Override public void onConnectingControlChannel(String address, int port) {
                    controlAttempts.incrementAndGet();
                }
                @Override public void onRailDegraded(int id, String name, RailType type,
                                                     String reason, String detail) {
                    clientDegraded.add(name + ":" + reason);
                }
            }));
            assertTrue("Server must connect", connected.await(5, TimeUnit.SECONDS));
            clientTask = executor.submit(() -> {
                client.start(new RecordingClientCallback(), clientLoopStarted::countDown);
                return null;
            });
            assertTrue("Server control loop must start", serverLoopStarted.await(5, TimeUnit.SECONDS));
            assertTrue("Client control loop must start", clientLoopStarted.await(5, TimeUnit.SECONDS));
        }

        Directory clientDir() {
            return new Directory(clientRoot.getAbsolutePath(), Directory.getCurrentFileSystem());
        }

        Directory serverDir() {
            return new Directory(serverRoot.getAbsolutePath(), Directory.getCurrentFileSystem());
        }

        void verifyBidirectionalTransfer() throws Exception {
            File upload = new File(clientRoot, "upload.bin");
            File download = new File(serverRoot, "download.bin");
            writeRandomFile(upload, 512 * 1024 + 17, 1234L);
            writeRandomFile(download, 384 * 1024 + 31, 5678L);
            AtomicInteger completed = new AtomicInteger();
            RecordingTransferCallback callback = new RecordingTransferCallback() {
                @Override public void onComplete(boolean uploadDirection, long traffic, long time) {
                    completed.incrementAndGet();
                }
            };
            assertTrue(client.sendFilesToRemote(Collections.singletonList(new RemoteFile(upload)),
                    clientDir(), serverDir(), callback));
            assertTrue(client.sendFilesToShelf(Collections.singletonList(new RemoteFile(download)),
                    clientDir(), serverDir(), callback));
            assertEquals(2, completed.get());
            assertFileSha256Equals(upload, new File(serverRoot, upload.getName()));
            assertFileSha256Equals(download, new File(clientRoot, download.getName()));
        }

        @Override public void close() throws Exception {
            try {
                if (client != null) client.disconnectGracefully();
                server.disconnect();
                server.close();
                if (clientTask != null) clientTask.get(3, TimeUnit.SECONDS);
                serverTask.get(3, TimeUnit.SECONDS);
            } finally {
                server.close();
                executor.shutdownNow();
                assertTrue("Session workers must stop", executor.awaitTermination(3, TimeUnit.SECONDS));
            }
        }
    }

    private static void writeRandomFile(File file, int size, long seed) throws IOException {
        byte[] data = new byte[size];
        new Random(seed).nextBytes(data);
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(data);
        }
    }

    private static void assertFileSha256Equals(File expected, File actual) throws Exception {
        assertTrue("Expected file exists: " + expected, expected.exists());
        assertTrue("Actual file exists: " + actual, actual.exists());
        assertEquals("Size mismatch for " + actual.getName(), expected.length(), actual.length());
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] h1 = md.digest(Files.readAllBytes(expected.toPath()));
        byte[] h2 = md.digest(Files.readAllBytes(actual.toPath()));
        assertArrayEquals("SHA-256 mismatch for " + actual.getName(), h1, h2);
    }

    private static class RecordingConnectCallback implements ConnectServerCallback {
        @Override public void onConnectingControlChannel(String address, int port) {}
        @Override public void onVersionMismatch(int localVersion, int remoteVersion) {}
        @Override public void onConnectControlFailed() {}
        @Override public void onConnectingTransferChannel(String name, InetAddress inetAddress, InetAddress bindAddress) {}
        @Override public void onConnectTransferChannelFailed(String name, InetAddress inetAddress, Exception e) {}
        @Override public void onOOM(int createdBuffers, int requiredBuffers, long maxMemoryMB, String osArch) {}
        @Override public void onRemoteOOM() {}
        @Override public void onConnectSuccess(List<String> channelNames) {}
    }

    private static class RecordingTransferCallback implements TransferFileCallback {
        @Override public void onFileUploading(String iName, String path, long targetSize, long totalSize) {}
        @Override public void onFileDownloading(String iName, String path, long targetSize, long totalSize) {}
        @Override public void onSpeedInfo(List<TrafficInfo> trafficInfoList) {}
        @Override public void onChannelComplete(String iName, long traffic, long time) {}
        @Override public void onChannelError(String iName, int errorType, String message) {}
        @Override public void onReadFileError(String message) {}
        @Override public void onWriteFileError(String message) {}
        @Override public void onComplete(boolean isUpload, long traffic, long time) {}
        @Override public void onIncomplete() {}
    }

    private static class RecordingClientCallback extends RecordingTransferCallback implements ClientCallBack {
        @Override public void onReceiving() {}
        @Override public void onSending() {}
        @Override public void onExit() {}
    }
}
