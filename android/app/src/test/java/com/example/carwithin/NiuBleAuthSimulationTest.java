package com.example.carwithin;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** End-to-end simulation of all seven production BLE authentication frames. */
public class NiuBleAuthSimulationTest {
    private static final String BLE_PASSWORD = "yvfitpGW8lG8pFuE";
    private static final String TICKET =
        "pver=1&nver=1&manu=NiuPower&device=FX&did=5488FE31946B"
            + "&sver=C22QQV30&key=85c9246e46c7fac3925f7e5fd5eb0562"
            + "&sig=b0baf90af11bd2c5b4dd33171953decb&seed=CTLa8DXem7DoSpZC";

    @Test
    public void sevenFrameHandshakeMatchesFakeFxProInstrument() {
        String mac = "5488FE31946B";
        String[] token = NiuBleAuth.makeV34(BLE_PASSWORD, mac);
        String firstKey = token[1];
        String random1 = token[2];

        String v34Plain = NiuBleAuth.aesDecrypt(NiuBleAuth.payloadOf(token[0]), BLE_PASSWORD);
        assertEquals(random1, v34Plain.substring(0, 8));
        assertTrue(NiuBleAuth.crc16(
            NiuBleAuth.fromHex(v34Plain.substring(0, 28)), 0, 14
        ) == Integer.parseInt(v34Plain.substring(28), 16));

        String r94 = random1 + "102132435465768798a9bacb";
        String b4Cipher = NiuBleAuth.aesEncrypt(r94, firstKey);
        String b4 = notification("01b400", b4Cipher);
        assertEquals(r94, NiuBleAuth.parseB4(b4, firstKey));

        String[] answer = NiuBleAuth.makeA14(r94);
        String fresh = answer[1];
        String a14Plain = NiuBleAuth.aesDecrypt(NiuBleAuth.payloadOf(answer[0]), r94);
        assertEquals(fresh, a14Plain.substring(8, 16));
        String echo = notification("019400", NiuBleAuth.aesEncrypt(
            fresh + "000000000000000000000000", r94
        ));
        assertTrue(NiuBleAuth.checkFresh(echo, r94, fresh));

        long now = System.currentTimeMillis() / 1000L;
        String ecu = NiuBleAuth.makeA05("0000000f", now, now + 60, "0000000f", r94);
        assertEquals("0000000f", NiuBleAuth.aesDecrypt(
            NiuBleAuth.payloadOf(ecu), r94
        ).substring(0, 8));

        String challenge = "cafebabe000000000000000000000000";
        String n = notification("012500", NiuBleAuth.aesEncrypt(challenge, r94));
        String a5 = NiuBleAuth.makeA5(NiuBleAuth.parseN(n, r94), r94);
        assertEquals(
            challenge.substring(0, 8) + "000000000000000000000000",
            NiuBleAuth.aesDecrypt(NiuBleAuth.payloadOf(a5), r94)
        );
        assertTrue(TICKET.contains("did=" + mac));
    }

    @Test
    public void officialNiutestConfigurationFrameIsStable() {
        assertEquals(
            "5aa50024133c333334343f333334343d33333a817c88877886873e"
                + "33333b6b6b6b6b6b6b6b6bf296",
            NiuBleAuth.makeWifiFrame("NIUTEST", "88888888")
        );
    }

    private static String notification(String prefix, String encryptedPayload) {
        String head = prefix + encryptedPayload;
        return head + NiuBleAuth.checksum(head);
    }
}
