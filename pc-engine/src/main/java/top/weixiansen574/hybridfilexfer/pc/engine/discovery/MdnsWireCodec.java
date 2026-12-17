package top.weixiansen574.hybridfilexfer.pc.engine.discovery;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/** Bounded DNS reader and per-interface DNS-SD record cache. No address resolution is performed. */
public final class MdnsWireCodec {
    static final String SERVICE = "_hfx._tcp.local.";
    private static final int MAX_RECORDS = 1024;
    private final Map<String, Record> cache = new LinkedHashMap<>();
    private final Map<String, List<Object>> published = new LinkedHashMap<>();
    private final LongSupplier clock;
    private long packetSeq;

    public MdnsWireCodec() {
        this(System::nanoTime);
    }

    MdnsWireCodec(LongSupplier clock) {
        this.clock = clock;
    }

    private static final class Record {
        String name;
        int type;
        long ttl;
        long expires;
        boolean cacheFlush;
        long receivedAtNanos;
        long packetSeq;
        String target;
        int port;
        Map<String, String> txt = Collections.emptyMap();
        String address;

        String key() {
            return name + "|" + type + "|" + (type == 12 ? target : type == 1 ? address : "");
        }
    }

    private static final class Reader {
        final byte[] data;
        int pos;

        Reader(byte[] data) {
            this.data = data;
        }

        int u8() throws IOException {
            if (pos >= data.length) {
                throw new IOException("Truncated DNS packet");
            }
            return data[pos++] & 255;
        }

        int u16() throws IOException {
            return (u8() << 8) | u8();
        }

        long u32() throws IOException {
            return ((long) u16() << 16) | u16();
        }

        String name() throws IOException {
            StringBuilder result = new StringBuilder();
            Set<Integer> visited = new HashSet<>();
            int cursor = pos;
            int resume = -1;
            int expanded = 0;
            while (true) {
                if (cursor >= data.length || !visited.add(cursor) || visited.size() > 128) {
                    throw new IOException("Invalid DNS compression pointer");
                }
                int pointerPos = cursor;
                int length = data[cursor++] & 255;
                if ((length & 192) == 192) {
                    if (cursor >= data.length) {
                        throw new IOException("Truncated DNS pointer");
                    }
                    int target = ((length & 63) << 8) | (data[cursor++] & 255);
                    if (target >= pointerPos) {
                        throw new IOException("DNS compression pointer must point backward");
                    }
                    if (resume < 0) {
                        resume = cursor;
                    }
                    cursor = target;
                } else if (length == 0) {
                    pos = resume < 0 ? cursor : resume;
                    return result.toString().toLowerCase(Locale.ROOT);
                } else {
                    if ((length & 192) != 0 || cursor + length > data.length
                            || (expanded += length + 1) > 255) {
                        throw new IOException("Invalid DNS label");
                    }
                    result.append(new String(data, cursor, length, StandardCharsets.UTF_8)).append('.');
                    cursor += length;
                }
            }
        }
    }

    /** Parses the entire datagram before changing state, so malformed input has no side effects. */
    public void accept(byte[] packet, String nicIp, MdnsManager.ServiceObservationSink sink) throws IOException {
        List<Record> records = parse(packet);
        long now = clock.getAsLong();
        long currentPacketSeq = ++packetSeq;
        for (Record record : records) {
            if (record.ttl == 0L) {
                cache.remove(record.key());
            } else {
                if (record.cacheFlush) {
                    for (Record existing : cache.values()) {
                        if (existing.packetSeq < currentPacketSeq && existing.type == record.type
                                && existing.name.equals(record.name)) {
                            existing.expires = now - existing.receivedAtNanos >= 1000000000L
                                    ? now : Math.min(existing.expires, now + 1000000000L);
                        }
                    }
                }
                record.receivedAtNanos = now;
                record.packetSeq = currentPacketSeq;
                record.expires = now + Math.min(record.ttl, 86400L) * 1000000000L;
                cache.put(record.key(), record);
                while (cache.size() > MAX_RECORDS) {
                    cache.remove(cache.keySet().iterator().next());
                }
            }
        }
        publish(nicIp, sink, now);
    }

    public void expire(String nicIp, MdnsManager.ServiceObservationSink sink) {
        sweepExpired(nicIp, sink);
    }

    public void sweepExpired(String nicIp, MdnsManager.ServiceObservationSink sink) {
        publish(nicIp, sink, clock.getAsLong());
    }

    private void publish(String nicIp, MdnsManager.ServiceObservationSink sink, long now) {
        Iterator<Record> it = cache.values().iterator();
        while (it.hasNext()) {
            if (it.next().expires <= now) {
                it.remove();
            }
        }
        Map<String, List<Object>> current = new LinkedHashMap<>();
        for (Record ptr : cache.values()) {
            if (ptr.type != 12 || !SERVICE.equals(ptr.name) || !ptr.target.endsWith("." + SERVICE)) {
                continue;
            }
            Record srv = cache.get(ptr.target + "|33|");
            Record txt = cache.get(ptr.target + "|16|");
            if (srv == null || txt == null || srv.port == 0) {
                continue;
            }
            String version = txt.txt.get("v");
            if (version == null || version.isEmpty()) {
                continue;
            }
            LinkedHashSet<String> ips = new LinkedHashSet<>();
            for (Record a : cache.values()) {
                if (a.type == 1 && a.name.equals(srv.target) && usableIpv4(a.address)) {
                    ips.add(a.address);
                }
            }
            for (String ip : txt.txt.getOrDefault("ips", "").split(",")) {
                if (usableIpv4(ip.trim())) {
                    ips.add(ip.trim());
                }
            }
            if (ips.isEmpty()) {
                continue;
            }
            String key = ptr.target.substring(0, ptr.target.length() - SERVICE.length() - 1);
            String id = txt.txt.getOrDefault("id", key).trim();
            if (id.isEmpty()) {
                continue;
            }
            String deviceName = txt.txt.getOrDefault("n", key);
            List<Object> signature = Arrays.asList(id, deviceName, new ArrayList<>(ips), srv.port,
                    txt.txt.get("usb"), txt.txt.get("pair_ack"));
            current.put(key, signature);
            if (!signature.equals(published.get(key))) {
                sink.onServiceResolved(new MdnsManager.ObservedService(nicIp, key, id,
                        deviceName, new ArrayList<>(ips), srv.port,
                        txt.txt.get("usb"), txt.txt.get("pair_ack")));
            }
        }
        for (String key : published.keySet()) {
            if (!current.containsKey(key)) {
                sink.onServiceRemoved(nicIp, key);
            }
        }
        published.clear();
        published.putAll(current);
    }

    static boolean usableIpv4(String ip) {
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        int[] bytes = new int[4];
        try {
            for (int i = 0; i < 4; i++) {
                if (!parts[i].matches("[0-9]{1,3}")) {
                    return false;
                }
                bytes[i] = Integer.parseInt(parts[i]);
                if (bytes[i] > 255) {
                    return false;
                }
            }
        } catch (NumberFormatException e) {
            return false;
        }
        return bytes[0] != 0 && bytes[0] != 127 && bytes[0] < 224
                && !(bytes[0] == 169 && bytes[1] == 254)
                && !(bytes[0] == 198 && (bytes[1] == 18 || bytes[1] == 19));
    }

    private static List<Record> parse(byte[] packet) throws IOException {
        if (packet.length < 12 || packet.length > 65535) {
            throw new IOException("Invalid DNS packet size");
        }
        Reader reader = new Reader(packet);
        reader.u16();
        int flags = reader.u16();
        if ((flags & 0x020f) != 0) {
            throw new IOException("Truncated or failed DNS response");
        }
        int questions = reader.u16();
        int count = reader.u16() + reader.u16() + reader.u16();
        if (questions + count > MAX_RECORDS) {
            throw new IOException("Too many DNS records");
        }
        for (int i = 0; i < questions; i++) {
            reader.name();
            reader.u16();
            reader.u16();
        }
        List<Record> records = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Record record = new Record();
            record.name = reader.name();
            record.type = reader.u16();
            int rawClass = reader.u16();
            int clazz = rawClass & 0x7fff;
            record.cacheFlush = (rawClass & 0x8000) != 0;
            record.ttl = reader.u32();
            int length = reader.u16();
            int end = reader.pos + length;
            if (end > packet.length) {
                throw new IOException("Truncated DNS record");
            }
            if (record.type == 12) {
                record.target = reader.name();
            } else if (record.type == 33) {
                reader.u16();
                reader.u16();
                record.port = reader.u16();
                record.target = reader.name();
            } else if (record.type == 16) {
                record.txt = new LinkedHashMap<>();
                while (reader.pos < end) {
                    int size = reader.u8();
                    if (reader.pos + size > end) {
                        throw new IOException("Truncated TXT string");
                    }
                    String value = new String(packet, reader.pos, size, StandardCharsets.UTF_8);
                    reader.pos += size;
                    int equals = value.indexOf('=');
                    if (equals > 0) {
                        record.txt.put(value.substring(0, equals).toLowerCase(Locale.ROOT), value.substring(equals + 1));
                    }
                }
            } else if (record.type == 1) {
                if (length != 4) {
                    throw new IOException("Invalid A record");
                }
                record.address = reader.u8() + "." + reader.u8() + "." + reader.u8() + "." + reader.u8();
            } else {
                reader.pos = end;
            }
            if (reader.pos != end) {
                throw new IOException("Invalid DNS record length");
            }
            if (clazz == 1 && Arrays.asList(1, 12, 16, 33).contains(record.type)) {
                records.add(record);
            }
        }
        return records;
    }

    static byte[] query(String name, int type) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(0);
        out.writeShort(0);
        out.writeShort(1);
        out.write(new byte[6]);
        for (String label : name.split("\\.")) {
            byte[] encoded = label.getBytes(StandardCharsets.UTF_8);
            if (encoded.length > 63) {
                throw new IOException("DNS label too long");
            }
            out.writeByte(encoded.length);
            out.write(encoded);
        }
        out.writeByte(0);
        out.writeShort(type);
        out.writeShort(1);
        return bytes.toByteArray();
    }

    List<byte[]> followupQueries() throws IOException {
        List<byte[]> queries = new ArrayList<>();
        for (Record record : cache.values()) {
            if (record.type == 12 && SERVICE.equals(record.name)) {
                if (!cache.containsKey(record.target + "|33|")) {
                    queries.add(query(record.target, 33));
                }
                if (!cache.containsKey(record.target + "|16|")) {
                    queries.add(query(record.target, 16));
                }
            } else if (record.type == 33 && record.name.endsWith("." + SERVICE)) {
                boolean found = false;
                for (Record address : cache.values()) {
                    found |= address.type == 1 && address.name.equals(record.target);
                }
                if (!found) {
                    queries.add(query(record.target, 1));
                }
            }
        }
        return queries;
    }
}
