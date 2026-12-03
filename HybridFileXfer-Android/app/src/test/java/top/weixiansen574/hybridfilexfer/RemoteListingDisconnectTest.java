package top.weixiansen574.hybridfilexfer;

import org.junit.Test;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import top.weixiansen574.hybridfilexfer.droidcore.HFXServer;
import top.weixiansen574.nio.DataByteChannel;

import static org.junit.Assert.*;

public class RemoteListingDisconnectTest {
    private static class ListingServer extends HFXServer {
        ListingServer(ServerSocketChannel listener, SocketChannel control) {
            super(null);
            serverSocketChannel = listener;
            ctChannel = new DataByteChannel(control);
        }
    }

    @Test public void listingEofClosesListenerAndNotifiesOwnerOnce() throws Exception {
        try (ServerSocketChannel listener = ServerSocketChannel.open();
             ServerSocketChannel nextListener = ServerSocketChannel.open()) {
            listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            try (SocketChannel peer = SocketChannel.open(listener.getLocalAddress());
                 SocketChannel control = listener.accept()) {
                ListingServer server = new ListingServer(listener, control);
                AtomicReference<ListingServer> current = new AtomicReference<>(server);
                AtomicInteger disconnects = new AtomicInteger();
                server.setDisconnectListener(() -> {
                    assertFalse(listener.isOpen());
                    current.get().close();
                    disconnects.incrementAndGet();
                });

                // 协议用 -1 表示目录无法列出，连接仍可处理下一次请求。
                new DataByteChannel(peer).writeInt(-1);
                assertNull(server.listClientFiles("/"));
                assertTrue(listener.isOpen());
                assertEquals(0, disconnects.get());

                peer.shutdownOutput();
                assertThrows(EOFException.class, () -> server.listClientFiles("/"));
                assertEquals(1, disconnects.get());

                nextListener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
                try (SocketChannel nextPeer = SocketChannel.open(nextListener.getLocalAddress());
                     SocketChannel nextControl = nextListener.accept()) {
                    ListingServer next = new ListingServer(nextListener, nextControl);
                    current.set(next);
                    // 旧浏览器迟到的请求不能再次通知所有者并关闭新连接。
                    assertThrows(IOException.class, () -> server.listClientFiles("/"));
                    new DataByteChannel(nextPeer).writeInt(0);
                    assertTrue(next.listClientFiles("/").isEmpty());
                    assertEquals(1, disconnects.get());
                }
            }
        }
    }
}
