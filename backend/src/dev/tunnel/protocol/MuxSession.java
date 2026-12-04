package dev.tunnel.protocol;

import java.io.Closeable;
import java.io.IOException;
import java.net.Socket;
import java.net.SocketException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Multiplexed connection manager over a single persistent socket.
 * Supports bidirectional virtual streams on Java 21 Virtual Threads with
 * 512 KiB per-stream WINDOW_UPDATE flow control and PING/PONG RTT tracking.
 */
public final class MuxSession implements Closeable {
    public static final int INITIAL_WINDOW_SIZE = 512 * 1024; // 512 KiB per stream
    public static final int DATA_CHUNK_SIZE = 32 * 1024;      // 32 KiB max chunk

    @FunctionalInterface
    public interface StreamAcceptHandler {
        void onStreamOpen(MuxStream stream);
    }

    private final Socket socket;
    private final FrameCodec codec;
    private final StreamAcceptHandler acceptHandler;
    private final ConcurrentHashMap<Integer, MuxStream> streams = new ConcurrentHashMap<>();
    private final AtomicInteger nextStreamId;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicLong lastRttNanos = new AtomicLong(0);
    private final AtomicLong bytesIn = new AtomicLong(0);
    private final AtomicLong bytesOut = new AtomicLong(0);
    private final AtomicLong totalStreams = new AtomicLong(0);
    private volatile Runnable onCloseCallback;

    public MuxSession(Socket socket, boolean isClient, StreamAcceptHandler acceptHandler) throws IOException {
        this.socket = socket;
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
        } catch (SocketException ignored) {
        }
        this.codec = new FrameCodec(socket.getInputStream(), socket.getOutputStream());
        this.acceptHandler = acceptHandler;
        // Odd stream IDs for client-initiated, even for server-initiated (HTTP/2 convention)
        this.nextStreamId = new AtomicInteger(isClient ? 1 : 2);
    }

    public FrameCodec codec() { return codec; }
    public void setOnClose(Runnable callback) { this.onCloseCallback = callback; }
    public int activeStreamCount() { return streams.size(); }
    public long totalStreamsOpened() { return totalStreams.get(); }
    public double rttMillis() { return lastRttNanos.get() / 1_000_000.0; }
    public long bytesIn() { return bytesIn.get(); }
    public long bytesOut() { return bytesOut.get(); }
    public boolean isClosed() { return closed.get(); }

    public void start() {
        executor.submit(this::readLoop);
        executor.submit(this::heartbeatLoop);
    }

    public MuxStream openStream() throws IOException {
        if (closed.get()) {
            throw new IOException("MuxSession is closed");
        }
        int id = nextStreamId.getAndAdd(2);
        totalStreams.incrementAndGet();
        MuxStream stream = new MuxStream(id);
        streams.put(id, stream);
        codec.writeFrame(new Frame(id, FrameType.OPEN, Frame.EMPTY_PAYLOAD));
        return stream;
    }

    private void readLoop() {
        try {
            while (!closed.get()) {
                Frame frame = codec.readFrame();
                if (frame == null) {
                    break;
                }
                dispatchFrame(frame);
            }
        } catch (IOException ignored) {
        } finally {
            close();
        }
    }

    private void dispatchFrame(Frame frame) throws IOException {
        switch (frame.type()) {
            case PING -> codec.writeFrame(Frame.pong(frame.payload()));
            case PONG -> {
                if (frame.payload().length >= 8) {
                    long sent = frame.payloadAsLong();
                    lastRttNanos.set(Math.max(0, System.nanoTime() - sent));
                }
            }
            case OPEN -> {
                totalStreams.incrementAndGet();
                MuxStream stream = new MuxStream(frame.streamId());
                streams.put(frame.streamId(), stream);
                if (acceptHandler != null) {
                    executor.submit(() -> acceptHandler.onStreamOpen(stream));
                }
            }
            case DATA -> {
                MuxStream stream = streams.get(frame.streamId());
                if (stream != null) {
                    bytesIn.addAndGet(frame.payload().length);
                    stream.enqueueInbound(frame.payload());
                }
            }
            case WINDOW_UPDATE -> {
                MuxStream stream = streams.get(frame.streamId());
                if (stream != null) {
                    stream.replenishSendWindow(frame.payloadAsInt());
                }
            }
            case CLOSE -> {
                MuxStream stream = streams.remove(frame.streamId());
                if (stream != null) {
                    stream.markRemoteClosed();
                }
            }
            default -> {
            }
        }
    }

    private void heartbeatLoop() {
        try {
            while (!closed.get()) {
                Thread.sleep(5000);
                if (!closed.get()) {
                    codec.writeFrame(Frame.ping(System.nanoTime()));
                }
            }
        } catch (InterruptedException | IOException ignored) {
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        streams.values().forEach(MuxStream::markRemoteClosed);
        streams.clear();
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        executor.shutdownNow();
        Runnable cb = this.onCloseCallback;
        if (cb != null) {
            cb.run();
        }
    }

    /**
     * A single virtual bidirectional stream multiplexed over {@link MuxSession}.
     */
    public final class MuxStream implements Closeable {
        private static final byte[] EOF_MARKER = new byte[0];

        private final int streamId;
        private final BlockingQueue<byte[]> inboundQueue = new LinkedBlockingQueue<>();
        private final AtomicBoolean localClosed = new AtomicBoolean(false);
        private final AtomicBoolean remoteClosed = new AtomicBoolean(false);

        private final ReentrantLock windowLock = new ReentrantLock();
        private final Condition windowAvailable = windowLock.newCondition();
        private int sendWindow = INITIAL_WINDOW_SIZE;

        MuxStream(int streamId) {
            this.streamId = streamId;
        }

        public int id() {
            return streamId;
        }

        void enqueueInbound(byte[] data) {
            if (data.length > 0 && !remoteClosed.get()) {
                inboundQueue.offer(data);
            }
        }

        void markRemoteClosed() {
            if (remoteClosed.compareAndSet(false, true)) {
                inboundQueue.offer(EOF_MARKER);
                windowLock.lock();
                try {
                    windowAvailable.signalAll();
                } finally {
                    windowLock.unlock();
                }
            }
        }

        void replenishSendWindow(int increment) {
            if (increment <= 0) return;
            windowLock.lock();
            try {
                sendWindow += increment;
                windowAvailable.signalAll();
            } finally {
                windowLock.unlock();
            }
        }

        public byte[] readChunk() throws IOException {
            try {
                byte[] data = inboundQueue.take();
                if (data == EOF_MARKER) {
                    inboundQueue.offer(EOF_MARKER);
                    return null;
                }
                if (!closed.get() && !localClosed.get() && !remoteClosed.get()) {
                    try {
                        codec.writeFrame(Frame.windowUpdate(streamId, data.length));
                    } catch (IOException ignored) {
                    }
                }
                return data;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while reading stream " + streamId, e);
            }
        }

        public void write(byte[] data, int off, int len) throws IOException {
            int offset = off;
            int remaining = len;
            while (remaining > 0) {
                if (closed.get() || localClosed.get() || remoteClosed.get()) {
                    throw new IOException("Stream " + streamId + " is closed");
                }
                int chunk = Math.min(remaining, DATA_CHUNK_SIZE);
                int allowed = acquireSendWindow(chunk);
                if (allowed <= 0) {
                    throw new IOException("Stream " + streamId + " closed while waiting for flow control window");
                }
                byte[] slice = new byte[allowed];
                System.arraycopy(data, offset, slice, 0, allowed);
                codec.writeFrame(new Frame(streamId, FrameType.DATA, slice));
                bytesOut.addAndGet(allowed);
                offset += allowed;
                remaining -= allowed;
            }
        }

        private int acquireSendWindow(int desired) throws IOException {
            windowLock.lock();
            try {
                while (sendWindow <= 0) {
                    if (closed.get() || localClosed.get() || remoteClosed.get()) {
                        return 0;
                    }
                    try {
                        windowAvailable.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted waiting for WINDOW_UPDATE", e);
                    }
                }
                int granted = Math.min(desired, sendWindow);
                sendWindow -= granted;
                return granted;
            } finally {
                windowLock.unlock();
            }
        }

        @Override
        public void close() {
            if (!localClosed.compareAndSet(false, true)) {
                return;
            }
            streams.remove(streamId);
            if (!closed.get()) {
                try {
                    codec.writeFrame(new Frame(streamId, FrameType.CLOSE, Frame.EMPTY_PAYLOAD));
                } catch (IOException ignored) {
                }
            }
            windowLock.lock();
            try {
                windowAvailable.signalAll();
            } finally {
                windowLock.unlock();
            }
        }
    }
}
