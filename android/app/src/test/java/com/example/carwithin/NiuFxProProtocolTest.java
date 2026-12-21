package com.example.carwithin;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class NiuFxProProtocolTest {
    @Test
    public void videoProfileMatchesOfficialEncoderLog() {
        StreamProfile profile = StreamProfile.niuFxPro();
        assertEquals(800, profile.width());
        assertEquals(336, profile.height());
        assertEquals(15, profile.fps());
        assertEquals(1_000_000, profile.bitrate());
        assertEquals(StreamProfile.Transport.NIU_FXPRO_TCP, profile.transport());
    }

    @Test
    public void controlFramesMatchOfficialFxProCapture() {
        assertEquals("5aa50006050700346896",
            NiuBleAuth.toHex(NiuFxProProtocol.control(7, 0)));
        assertEquals("5aa5000605080060b296",
            NiuBleAuth.toHex(NiuFxProProtocol.control(8, 0)));
        assertEquals("5aa5000a050900000000011cd396",
            NiuBleAuth.toHex(NiuFxProProtocol.heartbeat()));
    }
}
