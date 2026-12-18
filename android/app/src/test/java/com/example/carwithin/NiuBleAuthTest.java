package com.example.carwithin;

import org.junit.Test;

import java.io.ByteArrayOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class NiuBleAuthTest {
    @Test
    public void legacyReadTcpHostFrameMatchesOfficialCapture() {
        assertEquals("5aa50006014333890596", NiuBleAuth.makeReadTcpHostFrame());
    }

    @Test
    public void parsesOfficialNwProjectionReply() {
        byte[] value = new byte[40];
        value[0] = 0x4e;
        value[1] = 0x57;
        value[2] = 1;
        value[3] = 1;
        value[4] = 10;
        value[5] = 86;
        value[6] = 38;
        value[7] = (byte) 225;
        value[8] = 2;
        value[9] = 0x67;
        value[10] = 3;
        value[11] = 0;
        value[12] = 4;
        value[13] = 0;

        assertEquals("10.86.38.225", NiuBleAuth.parseTcpHost(bleFrame(value)));
        assertNull(NiuBleAuth.parseTcpHost("5aa50006014333890596"));
    }

    private static String bleFrame(byte[] payload) {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        head.write(0x5a);
        head.write(0xa5);
        int length = payload.length + 3;
        head.write((length >>> 8) & 0xff);
        head.write(length & 0xff);
        head.write(0x11);
        for (byte value : payload) head.write((value + 0x33) & 0xff);
        byte[] beforeChecksum = head.toByteArray();
        int sum = 0;
        for (byte value : beforeChecksum) sum = (sum + (value & 0xff)) & 0xff;

        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(beforeChecksum, 0, beforeChecksum.length);
        frame.write(sum);
        frame.write(0x96);
        return NiuBleAuth.toHex(frame.toByteArray());
    }
}
