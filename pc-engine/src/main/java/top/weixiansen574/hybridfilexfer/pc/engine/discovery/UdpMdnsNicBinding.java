package top.weixiansen574.hybridfilexfer.pc.engine.discovery;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.MembershipKey;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.concurrent.atomic.AtomicBoolean;

/** One IPv4 multicast membership and one daemon receiver per eligible physical NIC. */
public final class UdpMdnsNicBinding implements MdnsManager.MdnsNicBinding {
    private final String nicIp;
    private final MdnsManager.ServiceObservationSink sink;
    private final DatagramChannel channel;
    private final Selector selector;
    private final MembershipKey membership;
    private final InetSocketAddress destination;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Thread receiver;

    public UdpMdnsNicBinding(String nicIp, MdnsManager.ServiceObservationSink sink) throws IOException {
        this(nicIp, sink, new InetSocketAddress(5353), true);
    }

    // The same receiver/codec can be exercised over an isolated real UDP endpoint in tests.
    UdpMdnsNicBinding(String nicIp, MdnsManager.ServiceObservationSink sink,
                      InetSocketAddress endpoint, boolean multicast) throws IOException {
        this.nicIp = nicIp;
        this.sink = sink;
        DatagramChannel opened = DatagramChannel.open(StandardProtocolFamily.INET);
        Selector selected = null;
        MembershipKey joined = null;
        try {
            opened.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            if (multicast) {
                NetworkInterface nic = NetworkInterface.getByInetAddress(InetAddress.getByName(nicIp));
                if (nic == null || !nic.isUp() || !nic.supportsMulticast()) {
                    throw new IOException("NIC does not support IPv4 multicast");
                }
                opened.setOption(StandardSocketOptions.IP_MULTICAST_IF, nic);
                opened.setOption(StandardSocketOptions.IP_MULTICAST_TTL, 255);
                opened.bind(endpoint);
                joined = opened.join(InetAddress.getByName("224.0.0.251"), nic);
            } else {
                opened.bind(endpoint);
            }
            opened.configureBlocking(false);
            selected = Selector.open();
            opened.register(selected, SelectionKey.OP_READ);
        } catch (IOException | RuntimeException e) {
            if (joined != null) {
                joined.drop();
            }
            opened.close();
            if (selected != null) {
                selected.close();
            }
            throw e;
        }
        channel = opened;
        selector = selected;
        membership = joined;
        destination = multicast ? new InetSocketAddress("224.0.0.251", 5353) : null;
        receiver = new Thread(this::receive, "hfx-mdns-" + nicIp);
        receiver.setDaemon(true);
        receiver.start();
    }

    InetSocketAddress localAddress() throws IOException {
        return (InetSocketAddress) channel.getLocalAddress();
    }

    boolean isReceiverAlive() {
        return receiver.isAlive();
    }

    private void receive() {
        MdnsWireCodec codec = new MdnsWireCodec();
        ByteBuffer buffer = ByteBuffer.allocate(65535);
        long nextQuery = 0L;
        try {
            while (!closed.get()) {
                long now = System.nanoTime();
                if (destination != null && now >= nextQuery) {
                    channel.send(ByteBuffer.wrap(MdnsWireCodec.query(MdnsWireCodec.SERVICE, 12)), destination);
                    for (byte[] query : codec.followupQueries()) {
                        channel.send(ByteBuffer.wrap(query), destination);
                    }
                    nextQuery = now + 5000000000L;
                }
                selector.select(250L);
                selector.selectedKeys().clear();
                buffer.clear();
                if (channel.receive(buffer) != null) {
                    buffer.flip();
                    byte[] packet = new byte[buffer.remaining()];
                    buffer.get(packet);
                    try {
                        codec.accept(packet, nicIp, sink);
                    } catch (IOException ignored) {
                        // Untrusted multicast datagrams are atomic: malformed packets change no state.
                    }
                }
                codec.sweepExpired(nicIp, sink);
            }
        } catch (IOException | RuntimeException ignored) {
            // Socket closure wakes select/receive during bounded teardown.
        } finally {
            closeResources();
        }
    }

    @Override
    public String getBoundIp() {
        return nicIp;
    }

    private void closeResources() {
        closed.set(true);
        if (membership != null) {
            membership.drop();
        }
        try {
            channel.close();
        } catch (IOException ignored) {
        }
        try {
            selector.close();
        } catch (IOException ignored) {
        }
    }

    @Override
    public void close() {
        closeResources();
        if (Thread.currentThread() != receiver) {
            try {
                receiver.join(250L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
