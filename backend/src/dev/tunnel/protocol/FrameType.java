package dev.tunnel.protocol;

/**
 * Compact 1-byte frame types for the multiplexed tunnel protocol.
 */
public enum FrameType {
    OPEN((byte) 0x01),
    DATA((byte) 0x02),
    CLOSE((byte) 0x03),
    PING((byte) 0x04),
    PONG((byte) 0x05),
    WINDOW_UPDATE((byte) 0x06),
    AUTH((byte) 0x07),
    AUTH_OK((byte) 0x08),
    AUTH_ERR((byte) 0x09);

    private final byte code;

    FrameType(byte code) {
        this.code = code;
    }

    public byte code() {
        return code;
    }

    public static FrameType fromCode(byte code) {
        return switch (code) {
            case 0x01 -> OPEN;
            case 0x02 -> DATA;
            case 0x03 -> CLOSE;
            case 0x04 -> PING;
            case 0x05 -> PONG;
            case 0x06 -> WINDOW_UPDATE;
            case 0x07 -> AUTH;
            case 0x08 -> AUTH_OK;
            case 0x09 -> AUTH_ERR;
            default -> throw new IllegalArgumentException("Unknown frame type: 0x" + Integer.toHexString(code & 0xFF));
        };
    }
}
