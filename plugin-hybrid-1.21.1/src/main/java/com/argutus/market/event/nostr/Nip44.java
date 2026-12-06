package com.argutus.market.event.nostr;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * NIP-44 version-2 encrypted direct messages — the encryption
 * the NIP-46 bunker protocol (remote signing, SPEC §M10) speaks.
 * Implemented from the NIP: ECDH conversation key via HKDF
 * extract, per-message keys via HKDF expand, ChaCha20 stream,
 * HMAC-SHA256 authentication, length-prefixed padding.
 *
 * ChaCha20 is implemented directly (RFC 8439) — the JDK carries
 * it only inside TLS internals. Correctness anchors (tests):
 * encrypt/decrypt round-trips between two keypairs, and MAC
 * rejection of tampered or wrong-key payloads.
 */
public final class Nip44 {
    private Nip44() {}

    private static final int VERSION = 2;

    // ------------------------------------------------------------ keys

    private static byte[] hmacSha256(byte[] key, byte[]... parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (byte[] p : parts) mac.update(p);
            return mac.doFinal();
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static byte[] hkdfExtract(byte[] salt, byte[] ikm) {
        return hmacSha256(salt, ikm);
    }

    private static byte[] hkdfExpand(byte[] prk, byte[] info, int length) {
        byte[] out = new byte[length];
        byte[] t = new byte[0];
        int done = 0;
        byte counter = 1;
        while (done < length) {
            t = hmacSha256(prk, t, info, new byte[]{counter++});
            int n = Math.min(t.length, length - done);
            System.arraycopy(t, 0, out, done, n);
            done += n;
        }
        return out;
    }

    /** conversation_key = HKDF-Extract(salt="nip44-v2", ikm = ECDH shared x). */
    static byte[] conversationKey(byte[] seckey, byte[] pubkeyX32) {
        byte[] shared = Schnorr.ecdhX(seckey, pubkeyX32);
        return hkdfExtract("nip44-v2".getBytes(StandardCharsets.UTF_8), shared);
    }

    // ------------------------------------------------------------ padding (NIP-44 calcPaddedLen)

    static int calcPaddedLen(int len) {
        if (len <= 32) return 32;
        int nextPower = 1;
        while (nextPower < len) nextPower <<= 1; // smallest power of two >= len... per spec: 2^(floor(log2(len-1))+1)
        nextPower = 1 << (32 - Integer.numberOfLeadingZeros(len - 1));
        int chunk = nextPower > 256 ? 256 : nextPower / 8;
        if (chunk <= 0) chunk = 1;
        return chunk * (int) Math.ceil((double) len / chunk);
    }

    private static byte[] pad(byte[] plaintext) {
        int paddedLen = calcPaddedLen(plaintext.length);
        byte[] out = new byte[2 + paddedLen];
        out[0] = (byte) (plaintext.length >>> 8);
        out[1] = (byte) plaintext.length;
        System.arraycopy(plaintext, 0, out, 2, plaintext.length);
        return out;
    }

    private static byte[] unpad(byte[] padded) {
        if (padded.length < 2) throw new IllegalArgumentException("NIP-44 payload too short");
        int len = ((padded[0] & 0xFF) << 8) | (padded[1] & 0xFF);
        if (len > padded.length - 2) throw new IllegalArgumentException("NIP-44 length prefix out of range");
        return Arrays.copyOfRange(padded, 2, 2 + len);
    }

    // ------------------------------------------------------------ encrypt / decrypt

    public static String encrypt(String plaintext, byte[] seckey, byte[] recipientPubkeyX32) {
        byte[] conversation = conversationKey(seckey, recipientPubkeyX32);
        byte[] nonce = new byte[32];
        new SecureRandom().nextBytes(nonce);
        byte[] keys = hkdfExpand(conversation, nonce, 76);
        byte[] chachaKey = Arrays.copyOfRange(keys, 0, 32);
        byte[] chachaNonce = Arrays.copyOfRange(keys, 32, 44);
        byte[] hmacKey = Arrays.copyOfRange(keys, 44, 76);
        byte[] ciphertext = ChaCha20.xor(chachaKey, chachaNonce, 0, pad(plaintext.getBytes(StandardCharsets.UTF_8)));
        byte[] mac = hmacSha256(hmacKey, nonce, ciphertext);
        byte[] payload = new byte[1 + 32 + ciphertext.length + 32];
        payload[0] = VERSION;
        System.arraycopy(nonce, 0, payload, 1, 32);
        System.arraycopy(ciphertext, 0, payload, 33, ciphertext.length);
        System.arraycopy(mac, 0, payload, 33 + ciphertext.length, 32);
        return Base64.getEncoder().encodeToString(payload);
    }

    public static String decrypt(String payloadB64, byte[] seckey, byte[] senderPubkeyX32) {
        byte[] payload;
        try { payload = Base64.getDecoder().decode(payloadB64); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("NIP-44 payload is not base64"); }
        if (payload.length < 1 + 32 + 32) throw new IllegalArgumentException("NIP-44 payload too short");
        if (payload[0] != VERSION) throw new IllegalArgumentException("unsupported NIP-44 version " + payload[0]);
        byte[] nonce = Arrays.copyOfRange(payload, 1, 33);
        byte[] mac = Arrays.copyOfRange(payload, payload.length - 32, payload.length);
        byte[] ciphertext = Arrays.copyOfRange(payload, 33, payload.length - 32);
        byte[] conversation = conversationKey(seckey, senderPubkeyX32);
        byte[] keys = hkdfExpand(conversation, nonce, 76);
        byte[] expectedMac = hmacSha256(Arrays.copyOfRange(keys, 44, 76), nonce, ciphertext);
        if (!Arrays.equals(mac, expectedMac)) throw new IllegalArgumentException("NIP-44 MAC mismatch — tampered payload or wrong key");
        byte[] padded = ChaCha20.xor(Arrays.copyOfRange(keys, 0, 32), Arrays.copyOfRange(keys, 32, 44), 0, ciphertext);
        return new String(unpad(padded), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------ ChaCha20 (RFC 8439)

    static final class ChaCha20 {
        private ChaCha20() {}

        static byte[] xor(byte[] key32, byte[] nonce12, int counter, byte[] input) {
            byte[] out = new byte[input.length];
            byte[] block = new byte[64];
            int offset = 0;
            int ctr = counter;
            while (offset < input.length) {
                block(key32, nonce12, ctr++, block);
                int n = Math.min(64, input.length - offset);
                for (int i = 0; i < n; i++) out[offset + i] = (byte) (input[offset + i] ^ block[i]);
                offset += n;
            }
            return out;
        }

        private static void block(byte[] key, byte[] nonce, int counter, byte[] out) {
            int[] state = new int[16];
            state[0] = 0x61707865; state[1] = 0x3320646e; state[2] = 0x79622d32; state[3] = 0x6b206574;
            for (int i = 0; i < 8; i++) state[4 + i] = le32(key, i * 4);
            state[12] = counter;
            for (int i = 0; i < 3; i++) state[13 + i] = le32(nonce, i * 4);
            int[] work = state.clone();
            for (int round = 0; round < 10; round++) {
                quarterRound(work, 0, 4, 8, 12);
                quarterRound(work, 1, 5, 9, 13);
                quarterRound(work, 2, 6, 10, 14);
                quarterRound(work, 3, 7, 11, 15);
                quarterRound(work, 0, 5, 10, 15);
                quarterRound(work, 1, 6, 11, 12);
                quarterRound(work, 2, 7, 8, 13);
                quarterRound(work, 3, 4, 9, 14);
            }
            for (int i = 0; i < 16; i++) {
                int v = work[i] + state[i];
                out[i * 4] = (byte) v;
                out[i * 4 + 1] = (byte) (v >>> 8);
                out[i * 4 + 2] = (byte) (v >>> 16);
                out[i * 4 + 3] = (byte) (v >>> 24);
            }
        }

        private static int le32(byte[] b, int off) {
            return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
        }

        private static void quarterRound(int[] x, int a, int b, int c, int d) {
            x[a] += x[b]; x[d] ^= x[a]; x[d] = Integer.rotateLeft(x[d], 16);
            x[c] += x[d]; x[b] ^= x[c]; x[b] = Integer.rotateLeft(x[b], 12);
            x[a] += x[b]; x[d] ^= x[a]; x[d] = Integer.rotateLeft(x[d], 8);
            x[c] += x[d]; x[b] ^= x[c]; x[b] = Integer.rotateLeft(x[b], 7);
        }
    }
}
