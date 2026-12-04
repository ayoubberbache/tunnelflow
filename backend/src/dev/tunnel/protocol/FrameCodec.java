package dev.tunnel.protocol;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe buffered binary encoder/decoder for the 9-byte header + payload frame format.
 * Uses 64 KiB buffers so headers and payloads coalesce cleanly into minimal socket writes.
 */
public final class FrameCodec {
    private static final int IO_BUFFER_SIZE = 64 * 1024;

    private final DataInputStream in;
    private final DataOutputStream out;
    private final ReentrantLock writeLock = new ReentrantLock();

    public FrameCodec(InputStream in, OutputStream out) {
        this.in = new DataInputStream(new BufferedInputStream(in, IO_BUFFER_SIZE));
        this.out = new DataOutputStream(new BufferedOutputStream(out, IO_BUFFER_SIZE));
    }

    /**
     * Reads the next frame from the stream, or returns null on clean EOF.
     */
    public Frame readFrame() throws IOException {
        int streamId;
        try {
            streamId = in.readInt();
        } catch (EOFException e) {
            return null;
        }
        byte typeCode = in.readByte();
        int length = in.readInt();
        if (length < 0 || length > Frame.MAX_PAYLOAD_SIZE) {
            throw new IOException("Invalid frame payload length: " + length);
        }
        byte[] payload = length == 0 ? Frame.EMPTY_PAYLOAD : in.readNBytes(length);
        if (payload.length != length) {
            throw new EOFException("Truncated frame payload: expected " + length + ", got " + payload.length);
        }
        return new Frame(streamId, FrameType.fromCode(typeCode), payload);
    }

    public void writeFrame(Frame frame) throws IOException {
        writeLock.lock();
        try {
            out.writeInt(frame.streamId());
            out.writeByte(frame.type().code());
            byte[] payload = frame.payload();
            out.writeInt(payload.length);
            if (payload.length > 0) {
                out.write(payload);
            }
            out.flush();
        } finally {
            writeLock.unlock();
        }
    }
}
