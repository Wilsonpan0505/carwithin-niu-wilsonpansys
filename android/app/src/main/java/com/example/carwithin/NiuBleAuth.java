package com.example.carwithin;

import java.security.SecureRandom;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * BLE handshake crypto for the NIU FX Pro five-inch instrument.
 *
 * <p>Wire frame: a 3-byte command prefix, a 16-byte AES-128-ECB block and a
 * 1-byte checksum, where the checksum is the sum of every preceding byte
 * modulo 256.  Every plaintext body ends with a reflected CRC-16 (poly 0xA1E8,
 * init 0xFFFF).
 *
 * <pre>
 *   013401  client token   AES(blePassword, random4 | unix+604800 | mac | crc)
 *   01b4    device challenge
 *   011400  answer 1       AES(r94, r94[8:16] | fresh | 12 zeros | crc)
 *   0194    device echoes `fresh`
 *   010500  ECU command    AES(r94, id | sendTs | expireTs | cmdCode)
 *   0125    second challenge
 *   01a500  answer 2       AES(r94, n_plain[:8] | 24 zeros)
 * </pre>
 *
 * <p>The key insight is that the session key is r94, the decrypted 01b4
 * challenge, not any of the cloud-issued secrets.  {@code blePassword} is used
 * exactly once, to build the first frame.
 */
public final class NiuBleAuth {
    public static final String CMD_V34 = "013401";
    public static final String CMD_A14 = "011400";
    public static final String CMD_A05 = "010500";
    public static final String CMD_A5 = "01a500";

    /** Ten-byte preamble that precedes the fields in every captured 133c frame. */
    private static final String WIFI_PREAMBLE = "09000001010c00000101";

    /**
     * Frames the official app sends before the Wi-Fi configuration.  The
     * instrument ignores a 133c frame that is not preceded by these, so they
     * are replayed verbatim.  All three are fixed plaintext constants with a
     * valid checksum.
     */
    public static final String WIFI_PREP_FRAME_1 = "5aa5000a027333829e49aaf8bc96";
    public static final String WIFI_PREP_FRAME_2 = "5aa5000901773338743350e296";
    public static final String WIFI_PREP_FRAME_3 = "5aa500180173338073343c74333b43333343333943333a43333fc096";

    /**
     * FX Pro uses the legacy BLE schema captured from the official app.  The
     * ten-byte request reads field {@code 100056}
     * ({@code db_wifi_projection_info}); the instrument answers with a
     * forty-byte {@code NW} structure containing its IPv4 address.
     */
    public static final String LEGACY_READ_TCP_HOST_FRAME =
        "5aa50006014333890596";
    private static final int WIFI_PROJECTION_LENGTH = 40;

    private static final SecureRandom RANDOM = new SecureRandom();

    private NiuBleAuth() {}

    /** Reflected CRC-16 over {@code data}. */
    public static int crc16(byte[] data, int offset, int length) {
        int crc = 0xFFFF;
        for (int index = offset; index < offset + length; index++) {
            crc ^= data[index] & 0xFF;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc >>> 1) ^ ((crc & 1) != 0 ? 0xA1E8 : 0);
            }
        }
        return crc & 0xFFFF;
    }

    /** Sum of every byte pair, modulo 256. */
    public static String checksum(String hex) {
        int total = 0;
        for (int index = 0; index + 1 < hex.length(); index += 2) {
            total += Integer.parseInt(hex.substring(index, index + 2), 16);
        }
        return String.format(Locale.ROOT, "%02x", total % 256);
    }

    /** A 16-character key is used as ASCII, a 32-character key as hex. */
    private static byte[] aesKey(String key) {
        if (key.length() == 16) return key.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        if (key.length() == 32) return fromHex(key);
        throw new IllegalArgumentException("AES key must be 16 or 32 chars, got " + key.length());
    }

    public static String aesEncrypt(String plainHex, String key) {
        try {
            Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey(key), "AES"));
            return toHex(cipher.doFinal(fromHex(plainHex)));
        } catch (Exception error) {
            throw new IllegalStateException("AES encrypt failed", error);
        }
    }

    public static String aesDecrypt(String cipherHex, String key) {
        try {
            Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey(key), "AES"));
            return toHex(cipher.doFinal(fromHex(cipherHex)));
        } catch (Exception error) {
            throw new IllegalStateException("AES decrypt failed", error);
        }
    }

    private static String frame(String prefix, String payloadHex) {
        String head = prefix + payloadHex;
        return head + checksum(head);
    }

    private static String bodyWithCrc(String head28Hex) {
        byte[] bytes = fromHex(head28Hex);
        return head28Hex + String.format(Locale.ROOT, "%04x", crc16(bytes, 0, bytes.length));
    }

    /**
     * Returns the 16-byte AES block of a wire frame.  A bare 32-character block
     * is also accepted so captured samples can be replayed.
     */
    public static String payloadOf(String frameHex) {
        if (frameHex.length() == 32) return frameHex;
        if (frameHex.length() != 40) {
            throw new IllegalArgumentException("frame must be 32 or 40 hex chars, got " + frameHex.length());
        }
        if (!checksum(frameHex.substring(0, frameHex.length() - 2)).equals(frameHex.substring(frameHex.length() - 2).toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("frame checksum mismatch: " + frameHex);
        }
        return frameHex.substring(6, frameHex.length() - 2);
    }

    /** Client token.  Returns {wireFrame, firstKey, random1}. */
    public static String[] makeV34(String blePassword, String mac) {
        byte[] random = new byte[4];
        RANDOM.nextBytes(random);
        String random4 = toHex(random);
        long stamp = (System.currentTimeMillis() / 1000L) + 604800L;
        String macField = mac == null ? "" : mac.replace(":", "").toUpperCase(Locale.ROOT);
        if (macField.length() != 12) macField = "000000000000";
        String head = random4 + String.format(Locale.ROOT, "%08x", stamp & 0xFFFFFFFFL) + macField;
        String firstKey = aesEncrypt(bodyWithCrc(head), blePassword);
        return new String[]{frame(CMD_V34, firstKey), firstKey, random4};
    }

    /** Decrypt the 01b4 challenge into the session key r94. */
    public static String parseB4(String b4Frame, String firstKey) {
        return aesDecrypt(payloadOf(b4Frame), firstKey);
    }

    /** Answer the 01b4 challenge.  Returns {wireFrame, fresh}. */
    public static String[] makeA14(String r94) {
        byte[] nonce = new byte[4];
        RANDOM.nextBytes(nonce);
        String fresh = toHex(nonce);
        String head = r94.substring(8, 16) + fresh + "000000000000";
        return new String[]{frame(CMD_A14, aesEncrypt(bodyWithCrc(head), r94)), fresh};
    }

    /** The device must echo {@code fresh} in the first four bytes of its 0194 reply. */
    public static boolean checkFresh(String r94Frame, String r94, String fresh) {
        return aesDecrypt(payloadOf(r94Frame), r94).substring(0, 8).equalsIgnoreCase(fresh);
    }

    /** Decrypt the 0125 second challenge. */
    public static String parseN(String challengeFrame, String r94) {
        return aesDecrypt(payloadOf(challengeFrame), r94);
    }

    /** Answer the 0125 challenge. */
    public static String makeA5(String challengePlain, String r94) {
        String head = challengePlain.substring(0, 8) + "000000000000000000000000";
        return frame(CMD_A5, aesEncrypt(head, r94));
    }

    /** The 0105 ECU command frame. */
    public static String makeA05(String cmdId, long sendTs, long expireTs, String cmdCode, String r94) {
        String body = cmdId
            + String.format(Locale.ROOT, "%08x", sendTs & 0xFFFFFFFFL)
            + String.format(Locale.ROOT, "%08x", expireTs & 0xFFFFFFFFL)
            + cmdCode;
        return frame(CMD_A05, aesEncrypt(body, r94));
    }

    private static String encodeField(int fieldId, int length, String value) {
        String payload = toHex(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        int width = length * 2;
        if (payload.length() < width) {
            StringBuilder padded = new StringBuilder(payload);
            while (padded.length() < width) padded.append('0');
            payload = padded.toString();
        } else if (payload.length() > width) {
            payload = payload.substring(0, width);
        }
        return String.format(Locale.ROOT, "%02x%06x", fieldId, length) + payload;
    }

    /**
     * The 5aa5 / 133c Wi-Fi configuration frame.
     *
     * <pre>
     *   5aa5 | len(u16) | 13 | +0x33(body) | checksum | 96
     *   body = preamble | 0a len3 ssid | 0b len3 password
     * </pre>
     *
     * <p>Verified byte-for-byte against a captured official frame.
     */
    public static String makeWifiFrame(String ssid, String password) {
        StringBuilder body = new StringBuilder(WIFI_PREAMBLE);
        body.append(encodeField(0x0A, ssid.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, ssid));
        body.append(encodeField(0x0B, password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, password));
        byte[] raw = fromHex(body.toString());
        byte[] shifted = new byte[raw.length];
        for (int index = 0; index < raw.length; index++) {
            shifted[index] = (byte) ((raw[index] + 0x33) & 0xFF);
        }
        String data = toHex(shifted);
        String head = "5aa5" + String.format(Locale.ROOT, "%04x", data.length() / 2 + 3) + "13" + data;
        return head + checksum(head) + "96";
    }

    /** Official FX Pro legacy {@code read.tcpHost} request. */
    public static String makeReadTcpHostFrame() {
        return LEGACY_READ_TCP_HOST_FRAME;
    }

    /**
     * Pull the IPv4 address out of a {@code read.tcpHost} reply.
     *
     * <p>The FX Pro reply is a 47-byte BLE frame.  After the five-byte frame
     * header, the forty-byte field value is shifted by +0x33 and
     * starts with ASCII {@code NW}.  Its layout is:
     *
     * <pre>
     *   4e 57 xx | 01 IPv4[4] | 02 port[1] | 03..06 state[1]
     * </pre>
     *
     * <p>The bytes in field 1 are written as decimal octets by the official
     * app, so they are formatted directly rather than converted as a network
     * address.
     *
     * @return the address, or null when the reply does not contain one
     */
    public static String parseTcpHost(String frameHex) {
        if (frameHex == null || frameHex.length() < 12) return null;
        try {
            byte[] raw = fromHex(frameHex);
            if ((raw[0] & 0xFF) != 0x5A || (raw[1] & 0xFF) != 0xA5) return null;
            int length = ((raw[2] & 0xFF) << 8) | (raw[3] & 0xFF);
            // BLE length includes the command byte, payload checksum and one
            // reserved byte.  The variable payload therefore has len - 3
            // bytes and begins after the command at offset 5.
            int payloadLength = length - 3;
            if (payloadLength <= 0 || payloadLength > raw.length - 7) return null;
            int payloadEnd = 5 + payloadLength;
            if (payloadEnd + 2 > raw.length) return null;
            byte[] plain = new byte[payloadLength];
            for (int index = 0; index < plain.length; index++) {
                plain[index] = (byte) ((raw[5 + index] - 0x33) & 0xFF);
            }
            String structured = parseWifiProjection(plain);
            if (structured != null) return structured;

            // Keep a text fallback for firmware revisions that return the
            // address as an ASCII dotted quad instead of the NW structure.
            String shiftedText = new String(plain, java.nio.charset.StandardCharsets.US_ASCII);
            String textMatch = firstUsableAddress(IPV4.matcher(shiftedText));
            if (textMatch != null) return textMatch;
            String rawText = new String(raw, java.nio.charset.StandardCharsets.US_ASCII);
            return firstUsableAddress(IPV4.matcher(rawText));
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static String parseWifiProjection(byte[] plain) {
        for (int start = 0; start + WIFI_PROJECTION_LENGTH <= plain.length; start++) {
            if (plain[start] != 0x4E || plain[start + 1] != 0x57) continue;
            int end = start + WIFI_PROJECTION_LENGTH;
            int position = start + 3;
            byte[] address = null;
            fieldLoop:
            while (position < end) {
                int field = plain[position++] & 0xFF;
                int fieldLength;
                switch (field) {
                    case 1:
                        fieldLength = 4;
                        break;
                    case 2:
                    case 3:
                    case 4:
                    case 5:
                    case 6:
                        fieldLength = 1;
                        break;
                    default:
                        break fieldLoop;
                }
                if (position + fieldLength > end) break;
                if (field == 1) {
                    address = new byte[fieldLength];
                    System.arraycopy(plain, position, address, 0, fieldLength);
                }
                position += fieldLength;
            }
            if (address != null) {
                int first = address[0] & 0xFF;
                int second = address[1] & 0xFF;
                int third = address[2] & 0xFF;
                int fourth = address[3] & 0xFF;
                if (first != 0 && first != 255) {
                    return first + "." + second + "." + third + "." + fourth;
                }
            }
        }
        return null;
    }

    private static String firstUsableAddress(java.util.regex.Matcher matcher) {
        while (matcher.find()) {
            String candidate = matcher.group();
            if (isUsable(candidate)) return candidate;
        }
        return null;
    }

    private static final java.util.regex.Pattern IPV4 =
        java.util.regex.Pattern.compile("(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)");

    private static boolean isUsable(String address) {
        if (address.startsWith("0.") || address.startsWith("255.")) return false;
        return !address.equals("0.0.0.0");
    }

    public static byte[] fromHex(String hex) {
        int length = hex.length();
        if (length % 2 != 0) {
            throw new IllegalArgumentException("hex string must have an even length, got " + length);
        }
        byte[] out = new byte[length / 2];
        for (int index = 0; index < length; index += 2) {
            out[index / 2] = (byte) ((Character.digit(hex.charAt(index), 16) << 4)
                + Character.digit(hex.charAt(index + 1), 16));
        }
        return out;
    }

    public static String toHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) builder.append(String.format(Locale.ROOT, "%02x", value & 0xFF));
        return builder.toString();
    }
}
