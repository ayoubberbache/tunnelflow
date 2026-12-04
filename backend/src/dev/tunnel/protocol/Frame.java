package dev.tunnel.protocol;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Binary frame:
 *   StreamID (4 bytes) | FrameType (1 byte) | Length (4 bytes) | Payload (Length bytes)
 */
public record Frame(int streamId, FrameType type, byte[] payload) {
    public static final byte[] EMPTY_PAYLOAD = new byte[0];
    public static final int HEADER_SIZE = 9;
    public static final int MAX_PAYLOAD_SIZE = 4 * 1024 * 1024; // 4 MiB safety cap

    public Frame {
        if (payload == null) {
            payload = EMPTY_PAYLOAD;
        }
        if (payload.length > MAX_PAYLOAD_SIZE) {
            throw new IllegalArgumentException("Payload exceeds max frame size: " + payload.length);
        }
    }

    public static Frame ofText(int streamId, FrameType type, String text) {
        return new Frame(streamId, type, text == null ? EMPTY_PAYLOAD : text.getBytes(StandardCharsets.UTF_8));
    }

    public static Frame windowUpdate(int streamId, int increment) {
        byte[] buf = ByteBuffer.allocate(4).putInt(increment).array();
        return new Frame(streamId, FrameType.WINDOW_UPDATE, buf);
    }

    public static Frame ping(long timestampNanos) {
        byte[] buf = ByteBuffer.allocate(8).putLong(timestampNanos).array();
        return new Frame(0, FrameType.PING, buf);
    }

    public static Frame pong(byte[] echoPayload) {
        return new Frame(0, FrameType.PONG, echoPayload);
    }

    public String payloadAsText() {
        return new String(payload, StandardCharsets.UTF_8);
    }

    public int payloadAsInt() {
        if (payload.length < 4) {
            throw new IllegalStateException("Expected >= 4 bytes for int payload, got " + payload.length);
        }
        return ByteBuffer.wrap(payload).getInt();
    }

    public long payloadAsLong() {
        if (payload.length < 8) {
            throw new IllegalStateException("Expected >= 8 bytes for long payload, got " + payload.length);
        }
        return ByteBuffer.wrap(payload).getLong();
    }
}
