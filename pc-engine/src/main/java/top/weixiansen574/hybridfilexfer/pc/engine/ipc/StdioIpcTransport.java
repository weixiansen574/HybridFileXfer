package top.weixiansen574.hybridfilexfer.pc.engine.ipc;

import java.io.BufferedInputStream;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import top.weixiansen574.hybridfilexfer.core.ipc.IpcFrameLimits;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcJson;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcError;
import top.weixiansen574.hybridfilexfer.core.ipc.JsonRpcResponse;

/**
 * Sidecar NDJSON JSON-RPC 2.0 transport over {@code stdin}/{@code stdout}.
 *
 * <p>Guarantees that only single-line UTF-8 JSON-RPC 2.0 response and notification frames
 * within {@link IpcFrameLimits#MAX_FRAME_BYTES} (128 KiB) are written to the output stream,
 * serialized under a write lock so async events never interleave with command responses.</p>
 */
public class StdioIpcTransport implements AutoCloseable {

    private final JsonRpcDispatcher dispatcher;
    private final InputStream inputStream;
    private final OutputStream outputStream;
    private final Object writeLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile BufferedWriter activeWriter;

    public StdioIpcTransport(JsonRpcDispatcher dispatcher, InputStream inputStream, OutputStream outputStream) {
        if (dispatcher == null || inputStream == null || outputStream == null) {
            throw new IllegalArgumentException("dispatcher, inputStream, and outputStream must not be null");
        }
        this.dispatcher = dispatcher;
        this.inputStream = inputStream;
        this.outputStream = outputStream;
    }

    /**
     * Runs the bounded NDJSON read/dispatch loop on the calling thread until EOF or {@code engine.shutdown}.
     */
    public void runBlocking() throws IOException {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("StdioIpcTransport is already running");
        }
        BufferedInputStream in = new BufferedInputStream(inputStream, 8192);
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(outputStream, StandardCharsets.UTF_8));
        this.activeWriter = writer;

        JsonRpcDispatcher.EventSink sink = this::writeLineQuietly;
        dispatcher.addSubscriber(sink);
        try {
            ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(256);
            while (running.get()) {
                BoundedLineOutcome outcome = readBoundedUtf8Line(in, lineBuf, IpcFrameLimits.MAX_FRAME_BYTES);
                if (outcome.eof && !outcome.hasData) {
                    break;
                }
                if (outcome.tooLarge) {
                    JsonRpcResponse err = JsonRpcResponse.error(null, new JsonRpcError(
                            JsonRpcError.INVALID_REQUEST,
                            "IPC JSON frame exceeds " + IpcFrameLimits.MAX_FRAME_BYTES + " byte limit",
                            IpcFrameLimits.reasonData(IpcFrameLimits.REASON_FRAME_TOO_LARGE)));
                    writeLine(writer, IpcJson.toJson(err));
                    if (outcome.eof) {
                        break;
                    }
                    continue;
                }
                String trimmed = outcome.line != null ? outcome.line.trim() : "";
                if (trimmed.isEmpty()) {
                    if (outcome.eof) {
                        break;
                    }
                    continue;
                }
                JsonRpcDispatcher.DispatchResult result = dispatcher.dispatchLine(trimmed);
                writeLine(writer, result.toJsonLine());
                if (result.shutdownRequested || outcome.eof) {
                    break;
                }
            }
        } finally {
            running.set(false);
            dispatcher.removeSubscriber(sink);
            this.activeWriter = null;
        }
    }

    private static final class BoundedLineOutcome {
        final String line;
        final boolean eof;
        final boolean hasData;
        final boolean tooLarge;

        BoundedLineOutcome(String line, boolean eof, boolean hasData, boolean tooLarge) {
            this.line = line;
            this.eof = eof;
            this.hasData = hasData;
            this.tooLarge = tooLarge;
        }
    }

    private static BoundedLineOutcome readBoundedUtf8Line(InputStream in,
                                                          ByteArrayOutputStream buf,
                                                          int maxBytes) throws IOException {
        buf.reset();
        boolean overflow = false;
        int seen = 0;
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (overflow) {
                    return new BoundedLineOutcome(null, true, true, true);
                }
                if (seen == 0) {
                    return new BoundedLineOutcome(null, true, false, false);
                }
                return new BoundedLineOutcome(extractLine(buf), true, true, false);
            }
            if (b == '\n') {
                if (overflow) {
                    return new BoundedLineOutcome(null, false, true, true);
                }
                return new BoundedLineOutcome(extractLine(buf), false, true, false);
            }
            seen++;
            if (seen > maxBytes) {
                overflow = true;
                buf.reset();
            } else if (!overflow) {
                buf.write(b);
            }
        }
    }

    private static String extractLine(ByteArrayOutputStream buf) {
        byte[] raw = buf.toByteArray();
        int len = raw.length;
        if (len > 0 && raw[len - 1] == '\r') {
            len--;
        }
        return new String(raw, 0, len, StandardCharsets.UTF_8);
    }

    private void writeLineQuietly(String line) {
        BufferedWriter writer = this.activeWriter;
        if (writer == null || !running.get()) {
            return;
        }
        try {
            writeLine(writer, line);
        } catch (IOException ignored) {
        }
    }

    private void writeLine(BufferedWriter writer, String line) throws IOException {
        synchronized (writeLock) {
            writer.write(line);
            writer.newLine();
            writer.flush();
        }
    }

    @Override
    public void close() {
        running.set(false);
    }
}
