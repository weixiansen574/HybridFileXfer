package top.weixiansen574.hybridfilexfer.pc.engine.discovery;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import top.weixiansen574.hybridfilexfer.core.ipc.IpcDtos;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class SchemeBMdnsCodecAndBindingTest {
    private static final String INSTANCE = "phone." + MdnsWireCodec.SERVICE;

    private static final class Sink implements MdnsManager.ServiceObservationSink {
        final LinkedBlockingQueue<MdnsManager.ObservedService> resolved = new LinkedBlockingQueue<>();
        final LinkedBlockingQueue<String> removed = new LinkedBlockingQueue<>();

        @Override public void onServiceResolved(MdnsManager.ObservedService service) { resolved.add(service); }
        @Override public void onServiceRemoved(String ip, String key) { removed.add(key); }
    }

    @Test
    public void realUdpResolvesCompressedPtrSrvTxtAAndGoodbyeWithoutResidualSocketOrThread() throws Exception {
        Sink sink = new Sink();
        UdpMdnsNicBinding binding = new UdpMdnsNicBinding("192.168.50.10", sink,
                new InetSocketAddress("127.0.0.1", 0), false);
        InetSocketAddress endpoint = binding.localAddress();
        try (DatagramChannel sender = DatagramChannel.open()) {
            sender.send(ByteBuffer.wrap(announcement(120)), endpoint);
            MdnsManager.ObservedService service = sink.resolved.poll(2, TimeUnit.SECONDS);
            assertNotNull(service);
            assertEquals("device-id", service.deviceId);
            assertEquals("Phone Name", service.deviceName);
            assertEquals("ack-token", service.pairAck);
            assertEquals("ncm", service.usbType);
            assertEquals(5740, service.port);
            assertEquals(Arrays.asList("192.168.50.20", "10.1.2.3"), service.ips);
            sender.send(ByteBuffer.wrap(announcement(0)), endpoint);
            assertEquals("phone", sink.removed.poll(2, TimeUnit.SECONDS));
        } finally {
            binding.close();
        }
        assertFalse(binding.isReceiverAlive());
        try (DatagramChannel probe = DatagramChannel.open()) {
            probe.bind(endpoint);
            assertTrue(probe.isOpen());
        }
    }

    @Test
    public void truncatedAndCompressionLoopPacketsAreRejectedAtomically() throws Exception {
        byte[] valid = announcement(120);
        for (int length = 0; length < valid.length; length++) {
            expectMalformed(Arrays.copyOf(valid, length));
        }
        byte[] loop = new byte[18];
        loop[5] = 1;
        loop[12] = (byte) 0xc0;
        loop[13] = 12;
        expectMalformed(loop);
        // A malformed datagram after a valid response must not delete the existing service.
        MdnsWireCodec codec = new MdnsWireCodec();
        Sink sink = new Sink();
        codec.accept(valid, "10.0.0.1", sink);
        try {
            codec.accept(Arrays.copyOf(announcement(0), valid.length - 1), "10.0.0.1", sink);
            fail("Truncated goodbye accepted");
        } catch (IOException expected) {
            assertTrue(sink.removed.isEmpty());
        }
        codec.expire("10.0.0.1", sink);
        assertTrue(sink.removed.isEmpty());
    }

    @Test
    public void recordsResolveAcrossPacketsAndGoodbyeInvalidatesService() throws Exception {
        byte[] full = announcement(120);
        // First question + compressed PTR; remaining SRV/TXT/A arrive in a separate response.
        int ptrEnd = 12 + name(MdnsWireCodec.SERVICE).length + 4 + 12 + 8;
        byte[] ptr = Arrays.copyOf(full, ptrEnd);
        ptr[7] = 1;
        byte[] rest = new byte[12 + full.length - ptrEnd];
        rest[2] = (byte) 0x84;
        rest[7] = 3;
        System.arraycopy(full, ptrEnd, rest, 12, full.length - ptrEnd);
        MdnsWireCodec codec = new MdnsWireCodec();
        Sink sink = new Sink();
        codec.accept(ptr, "10.0.0.1", sink);
        assertTrue(sink.resolved.isEmpty());
        assertEquals(2, codec.followupQueries().size());
        codec.accept(rest, "10.0.0.1", sink);
        assertNotNull(sink.resolved.poll());
        byte[] goodbye = ptr.clone();
        int ttlOffset = 12 + name(MdnsWireCodec.SERVICE).length + 4 + 6;
        Arrays.fill(goodbye, ttlOffset, ttlOffset + 4, (byte) 0);
        codec.accept(goodbye, "10.0.0.1", sink);
        assertEquals("phone", sink.removed.poll());
    }

    @Test
    public void identicalAnnouncementsDoNotFloodEventsAndExpiredRecordsAreLost() throws Exception {
        MdnsWireCodec codec = new MdnsWireCodec();
        Sink sink = new Sink();
        codec.accept(announcement(1), "10.0.0.1", sink);
        assertNotNull(sink.resolved.poll());
        codec.accept(announcement(1), "10.0.0.1", sink);
        codec.expire("10.0.0.1", sink);
        assertTrue(sink.resolved.isEmpty());
        Thread.sleep(1050L);
        codec.expire("10.0.0.1", sink);
        assertEquals("phone", sink.removed.poll());
        codec.expire("10.0.0.1", sink);
        assertTrue(sink.removed.isEmpty());
    }

    @Test
    public void bindConflictIsObservableAndRemainingNicStillBinds() {
        IpcDtos.NicInfo bad = new IpcDtos.NicInfo();
        bad.ip = "192.168.1.10";
        IpcDtos.NicInfo good = new IpcDtos.NicInfo();
        good.ip = "192.168.1.11";
        NicSelector selector = new NicSelector() {
            @Override public java.util.List<IpcDtos.NicInfo> selectLocalNics() {
                return Arrays.asList(bad, good);
            }
        };
        AtomicInteger closed = new AtomicInteger();
        MdnsManager manager = new MdnsManager(selector, null, "test", (nic, host, sink) -> {
            if (nic == bad) {
                throw new BindException("dnscache owns UDP 5353");
            }
            return new MdnsManager.MdnsNicBinding() {
                @Override public String getBoundIp() { return nic.ip; }
                @Override public void close() { closed.incrementAndGet(); }
            };
        });
        LinkedBlockingQueue<String> warnings = new LinkedBlockingQueue<>();
        manager.addListener(new MdnsManager.PeerDiscoveryListener() {
            @Override public void onPeerDiscovered(IpcDtos.PeerInfo peer, String ack) { }
            @Override public void onPeerLost(IpcDtos.PeerInfo peer) { }
            @Override public void onDiagnosticWarning(String code, String message) { warnings.add(code); }
        });
        try {
            manager.start();
            assertEquals("MDNS_BIND_DEGRADED", warnings.poll());
            assertEquals(Collections.singletonList(good.ip), manager.getBoundNicIps());
        } finally {
            manager.close();
        }
        assertEquals(1, closed.get());
        assertEquals(0, manager.getBoundNicCount());
    }

    @Test
    public void filtersLoopbackLinkLocalFakeIpAndMalformedTxtAddressesWithoutDnsLookup() {
        for (String ip : Arrays.asList("127.0.0.1", "169.254.1.2", "198.18.0.1", "198.19.255.254",
                "224.0.0.251", "0.0.0.0", "localhost", "1.2.3.999", "1.2.3", "::1")) {
            assertFalse(ip, MdnsWireCodec.usableIpv4(ip));
        }
        assertTrue(MdnsWireCodec.usableIpv4("192.168.1.2"));
        assertTrue(MdnsWireCodec.usableIpv4("198.20.0.1"));
    }

    @Test
    public void forwardCompressionPointerIsRejectedWithoutChangingCachedState() throws Exception {
        AtomicLong clock = new AtomicLong();
        MdnsWireCodec codec = new MdnsWireCodec(clock::get);
        Sink sink = new Sink();
        codec.accept(announcement(120), "10.0.0.1", sink);
        assertNotNull(sink.resolved.poll());
        byte[] forward = new byte[23];
        forward[5] = 1;
        forward[12] = (byte) 0xc0;
        forward[13] = 18;
        forward[18] = 0;
        expectMalformed(forward);
        try {
            codec.accept(forward, "10.0.0.1", sink);
            fail("Forward compression pointer accepted");
        } catch (IOException expected) {
            codec.sweepExpired("10.0.0.1", sink);
            codec.accept(announcement(120), "10.0.0.1", sink);
            assertTrue(sink.resolved.isEmpty());
            assertTrue(sink.removed.isEmpty());
            assertEquals(0, codec.followupQueries().size());
        }
    }

    @Test
    public void cacheFlushReplacementHonorsGraceAndImmediatelyExpiresOldRecords() throws Exception {
        for (long age : new long[] {0L, 999999999L, 1000000000L, 2000000000L}) {
            AtomicLong clock = new AtomicLong();
            MdnsWireCodec codec = new MdnsWireCodec(clock::get);
            Sink sink = new Sink();
            codec.accept(announcement(120, false), "10.0.0.1", sink);
            assertEquals(Collections.singletonList("192.168.50.20"), sink.resolved.remove().ips);
            clock.set(age);
            codec.accept(addresses(true, 120, 21), "10.0.0.1", sink);
            assertEquals(age < 1000000000L ? Arrays.asList("192.168.50.20", "192.168.50.21")
                    : Collections.singletonList("192.168.50.21"), sink.resolved.remove().ips);
            if (age < 1000000000L) {
                clock.addAndGet(999999999L);
                codec.sweepExpired("10.0.0.1", sink);
                assertTrue(sink.resolved.isEmpty());
                clock.incrementAndGet();
                codec.sweepExpired("10.0.0.1", sink);
                assertEquals(Collections.singletonList("192.168.50.21"), sink.resolved.remove().ips);
            }
            assertTrue(sink.removed.isEmpty());
        }
    }

    @Test
    public void samePacketCacheFlushAddressesSurviveAndNonFlushDoesNotEvict() throws Exception {
        AtomicLong clock = new AtomicLong();
        MdnsWireCodec codec = new MdnsWireCodec(clock::get);
        Sink sink = new Sink();
        codec.accept(announcement(120, false), "10.0.0.1", sink);
        sink.resolved.remove();
        clock.set(2000000000L);
        codec.accept(addresses(true, 120, 21, 22), "10.0.0.1", sink);
        assertEquals(Arrays.asList("192.168.50.21", "192.168.50.22"), sink.resolved.remove().ips);
        clock.addAndGet(2000000000L);
        codec.sweepExpired("10.0.0.1", sink);
        assertTrue(sink.resolved.isEmpty());
        codec.accept(addresses(false, 120, 23), "10.0.0.1", sink);
        assertEquals(Arrays.asList("192.168.50.21", "192.168.50.22", "192.168.50.23"),
                sink.resolved.remove().ips);
        clock.addAndGet(2000000000L);
        codec.sweepExpired("10.0.0.1", sink);
        assertTrue(sink.resolved.isEmpty());
        assertTrue(sink.removed.isEmpty());
    }

    private static byte[] addresses(boolean flush, int ttl, int... lastOctets) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(0);
        out.writeShort(0x8400);
        out.writeShort(0);
        out.writeShort(lastOctets.length);
        out.writeInt(0);
        for (int octet : lastOctets) {
            out.write(name("phone.local."));
            out.writeShort(1);
            out.writeShort(flush ? 0x8001 : 1);
            out.writeInt(ttl);
            out.writeShort(4);
            out.write(new byte[] {(byte) 192, (byte) 168, 50, (byte) octet});
        }
        return bytes.toByteArray();
    }

    private static void expectMalformed(byte[] packet) throws Exception {
        Sink sink = new Sink();
        try {
            new MdnsWireCodec().accept(packet, "10.0.0.1", sink);
            fail("Malformed packet accepted, length=" + packet.length);
        } catch (IOException expected) {
            assertTrue(sink.resolved.isEmpty());
            assertTrue(sink.removed.isEmpty());
        }
    }

    private static byte[] name(String value) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (String label : value.split("\\.")) {
            byte[] encoded = label.getBytes(StandardCharsets.UTF_8);
            bytes.write(encoded.length);
            bytes.write(encoded);
        }
        bytes.write(0);
        return bytes.toByteArray();
    }

    private static void record(DataOutputStream out, byte[] owner, int type, int ttl, byte[] data) throws Exception {
        out.write(owner);
        out.writeShort(type);
        out.writeShort(0x8001);
        out.writeInt(ttl);
        out.writeShort(data.length);
        out.write(data);
    }

    private static byte[] announcement(int ttl) throws Exception {
        return announcement(ttl, true);
    }

    private static byte[] announcement(int ttl, boolean includeTxtIps) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(0);
        out.writeShort(0x8400);
        out.writeShort(1);
        out.writeShort(4);
        out.writeInt(0);
        out.write(name(MdnsWireCodec.SERVICE));
        out.writeShort(12);
        out.writeShort(1);
        record(out, new byte[] {(byte) 0xc0, 12}, 12, ttl,
                new byte[] {5, 'p', 'h', 'o', 'n', 'e', (byte) 0xc0, 12});
        ByteArrayOutputStream srvBytes = new ByteArrayOutputStream();
        DataOutputStream srv = new DataOutputStream(srvBytes);
        srv.writeInt(0);
        srv.writeShort(5740);
        srv.write(name("phone.local."));
        record(out, name(INSTANCE), 33, ttl, srvBytes.toByteArray());
        ByteArrayOutputStream txt = new ByteArrayOutputStream();
        for (String value : Arrays.asList("v=4", "id=device-id", "n=Phone Name", "usb=ncm",
                includeTxtIps ? "ips=10.1.2.3,127.0.0.1,169.254.1.2,198.18.0.1,198.19.0.1,localhost" : "ips=",
                "pair_ack=ack-token")) {
            byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
            txt.write(encoded.length);
            txt.write(encoded);
        }
        record(out, name(INSTANCE), 16, ttl, txt.toByteArray());
        record(out, name("phone.local."), 1, ttl, new byte[] {(byte) 192, (byte) 168, 50, 20});
        return bytes.toByteArray();
    }
}
