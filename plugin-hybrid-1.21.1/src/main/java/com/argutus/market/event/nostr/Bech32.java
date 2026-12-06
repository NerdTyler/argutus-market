package com.argutus.market.event.nostr;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Bech32 (BIP-173), encode + decode + bit conversion — just
 * enough for Nostr's npub / nsec key forms (SPEC §M9). Keys in
 * config may be given as raw hex or in bech32 form; the market
 * identity's public face is its npub.
 */
public final class Bech32 {
    private Bech32() {}

    private static final String CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l";
    private static final int[] REV = new int[128];

    static {
        java.util.Arrays.fill(REV, -1);
        for (int i = 0; i < CHARSET.length(); i++) REV[CHARSET.charAt(i)] = i;
    }

    private static int polymod(int[] values) {
        int chk = 1;
        int[] gen = {0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3};
        for (int v : values) {
            int top = chk >>> 25;
            chk = ((chk & 0x1ffffff) << 5) ^ v;
            for (int i = 0; i < 5; i++) if (((top >>> i) & 1) == 1) chk ^= gen[i];
        }
        return chk;
    }

    private static int[] hrpExpand(String hrp) {
        int[] out = new int[hrp.length() * 2 + 1];
        for (int i = 0; i < hrp.length(); i++) out[i] = hrp.charAt(i) >>> 5;
        out[hrp.length()] = 0;
        for (int i = 0; i < hrp.length(); i++) out[hrp.length() + 1 + i] = hrp.charAt(i) & 31;
        return out;
    }

    public static String encode(String hrp, byte[] data5bit) {
        int[] values = new int[hrpExpand(hrp).length + data5bit.length + 6];
        int[] expanded = hrpExpand(hrp);
        System.arraycopy(expanded, 0, values, 0, expanded.length);
        for (int i = 0; i < data5bit.length; i++) values[expanded.length + i] = data5bit[i] & 31;
        int mod = polymod(values) ^ 1;
        StringBuilder sb = new StringBuilder(hrp).append('1');
        for (byte b : data5bit) sb.append(CHARSET.charAt(b & 31));
        for (int i = 0; i < 6; i++) sb.append(CHARSET.charAt((mod >>> (5 * (5 - i))) & 31));
        return sb.toString();
    }

    public record Decoded(String hrp, byte[] data5bit) {}

    public static Decoded decode(String bech) {
        String s = bech.trim().toLowerCase(java.util.Locale.ROOT);
        int split = s.lastIndexOf('1');
        if (split < 1) throw new IllegalArgumentException("not bech32");
        String hrp = s.substring(0, split);
        String dataPart = s.substring(split + 1);
        if (dataPart.length() < 6) throw new IllegalArgumentException("bech32 data too short");
        int[] values = new int[dataPart.length()];
        for (int i = 0; i < dataPart.length(); i++) {
            char c = dataPart.charAt(i);
            if (c >= REV.length || REV[c] < 0) throw new IllegalArgumentException("bad bech32 character '" + c + "'");
            values[i] = REV[c];
        }
        int[] expanded = hrpExpand(hrp);
        int[] all = new int[expanded.length + values.length];
        System.arraycopy(expanded, 0, all, 0, expanded.length);
        System.arraycopy(values, 0, all, expanded.length, values.length);
        if (polymod(all) != 1) throw new IllegalArgumentException("bech32 checksum mismatch");
        byte[] data = new byte[values.length - 6];
        for (int i = 0; i < data.length; i++) data[i] = (byte) values[i];
        return new Decoded(hrp, data);
    }

    /** Convert between bit widths (8→5 for encoding keys, 5→8 for decoding), BIP-173 convertbits. */
    public static byte[] convertBits(byte[] data, int fromBits, int toBits, boolean pad) {
        int acc = 0, bits = 0;
        int maxv = (1 << toBits) - 1;
        List<Byte> out = new ArrayList<>();
        for (byte b : data) {
            int v = b & 0xFF;
            if ((v >>> fromBits) != 0) throw new IllegalArgumentException("value out of range for bit conversion");
            acc = (acc << fromBits) | v;
            bits += fromBits;
            while (bits >= toBits) {
                bits -= toBits;
                out.add((byte) ((acc >>> bits) & maxv));
            }
        }
        if (pad) {
            if (bits > 0) out.add((byte) ((acc << (toBits - bits)) & maxv));
        } else if (bits >= fromBits || ((acc << (toBits - bits)) & maxv) != 0) {
            throw new IllegalArgumentException("invalid incomplete group in bit conversion");
        }
        byte[] result = new byte[out.size()];
        for (int i = 0; i < out.size(); i++) result[i] = out.get(i);
        return result;
    }

    /** A key as npub (32-byte pubkey → bech32). */
    public static String npubOf(byte[] pubkey32) {
        return encode("npub", convertBits(pubkey32, 8, 5, true));
    }

    /** Parse a key given as hex (64 chars) or bech32 (nsec/npub) into its 32 bytes. */
    public static byte[] keyBytes(String text, String expectedHrp) {
        String t = text.trim();
        if (t.matches("[0-9a-fA-F]{64}")) {
            byte[] out = new byte[32];
            for (int i = 0; i < 32; i++) out[i] = (byte) Integer.parseInt(t.substring(i * 2, i * 2 + 2), 16);
            return out;
        }
        Decoded d = decode(t);
        if (!d.hrp().equals(expectedHrp)) throw new IllegalArgumentException("expected " + expectedHrp + ", got " + d.hrp());
        byte[] bytes = convertBits(d.data5bit(), 5, 8, false);
        if (bytes.length != 32) throw new IllegalArgumentException("key must be 32 bytes");
        return bytes;
    }
}
