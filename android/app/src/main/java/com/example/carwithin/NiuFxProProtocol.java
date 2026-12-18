package com.example.carwithin;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/** Wire format verified against an FX Pro 5-inch instrument on TCP 11119. */
public final class NiuFxProProtocol {
    public static final int VIDEO_PORT = 11119;
    public static final int CHUNK = 4096;
    private static final byte[] MAGIC = {0x5A, (byte) 0xA5};
    /** When false, the video-frame trailer is written as 00 00 (some firmware ignores it). Control frames always use real CRC. */
    private static volatile boolean videoCrc = true;

    private NiuFxProProtocol() {}

    public static void setVideoCrc(boolean enabled) { videoCrc = enabled; }

    public static int crc16(byte[] data, int offset, int length) {
        int crc = 0xFFFF;
        for (int index = offset; index < offset + length; index++) {
            crc ^= data[index] & 0xFF;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc >>> 1) ^ ((crc & 1) != 0 ? 0xE32A : 0);
            }
        }
        return crc & 0xFFFF;
    }

    public static byte[] frame(byte[] body) {
        return frame(body, true);
    }

    public static byte[] frame(byte[] body, boolean checksum) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(body.length + 7);
        out.write(MAGIC[0]);
        out.write(MAGIC[1]);
        int length = body.length + 3;
        out.write((length >>> 8) & 0xFF);
        out.write(length & 0xFF);
        out.write(body, 0, body.length);
        byte[] prefix = out.toByteArray();
        int crc = checksum ? crc16(prefix, 0, prefix.length) : 0;
        out.write((crc >>> 8) & 0xFF);
        out.write(crc & 0xFF);
        out.write(0x96);
        return out.toByteArray();
    }

    /**
     * Video-channel control frame.  The body is always three bytes: the 05
     * marker followed by the command and its sub-command.  The instrument
     * ignores a frame whose body is not exactly {@code 05 <cmd> <sub>}.
     */
    public static byte[] control(int command, int subcommand) {
        return frame(new byte[]{5, (byte) command, (byte) subcommand});
    }

    /**
     * Session heartbeat captured after the official app sends 05 08.  The FX
     * Pro keeps the display in cast mode until it has received this heartbeat
     * and answered with 06 08, so the socket cannot be closed immediately.
     */
    public static byte[] heartbeat() {
        return frame(new byte[]{5, 9, 0, 0, 0, 0, 1});
    }

    public static void sendUnit(OutputStream out, byte[] annexB, long unixSeconds)
            throws IOException {
        if (annexB.length == 0) return;
        int count = (annexB.length + CHUNK - 1) / CHUNK;
        for (int index = 0; index < count; index++) {
            int offset = index * CHUNK;
            int size = Math.min(CHUNK, annexB.length - offset);
            ByteArrayOutputStream body = new ByteArrayOutputStream(13 + size);
            body.write(3);
            body.write(5);
            body.write(index);
            write32(body, unixSeconds);
            write32(body, annexB.length);
            write16(body, count - index - 1);
            body.write(annexB, offset, size);
            out.write(frame(body.toByteArray(), videoCrc));
        }
    }

    private static void write16(ByteArrayOutputStream out, int value) {
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void write32(ByteArrayOutputStream out, long value) {
        out.write((int) (value >>> 24) & 0xFF);
        out.write((int) (value >>> 16) & 0xFF);
        out.write((int) (value >>> 8) & 0xFF);
        out.write((int) value & 0xFF);
    }
}
