package com.argutus.market.event.nostr;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * BIP-340 Schnorr over secp256k1, implemented directly on
 * BigInteger (SPEC §M9): Nostr signatures need exactly this and
 * nothing else, and a hand-rolled, test-covered implementation
 * keeps the plugin dependency-free. Affine point arithmetic —
 * not the fastest, but signing a market event is not a hot path.
 *
 * Correctness anchors (tests): the generator-multiple pubkeys
 * (3·G's x is a published constant), sign/verify round-trips,
 * and rejection of tampered messages and signatures.
 */
public final class Schnorr {
    private Schnorr() {}

    static final BigInteger P = new BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16);
    static final BigInteger N = new BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16);
    static final BigInteger GX = new BigInteger("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798", 16);
    static final BigInteger GY = new BigInteger("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8", 16);

    private record Point(BigInteger x, BigInteger y) {
        static final Point INF = new Point(null, null);
        boolean isInf() { return x == null; }
    }

    private static final Point G = new Point(GX, GY);

    // ------------------------------------------------------------ point arithmetic

    private static Point add(Point a, Point b) {
        if (a.isInf()) return b;
        if (b.isInf()) return a;
        BigInteger m;
        if (a.x().equals(b.x())) {
            if (!a.y().equals(b.y()) || a.y().signum() == 0) return Point.INF;
            m = a.x().pow(2).multiply(BigInteger.valueOf(3))
                    .multiply(a.y().multiply(BigInteger.TWO).modInverse(P)).mod(P);
        } else {
            m = b.y().subtract(a.y())
                    .multiply(b.x().subtract(a.x()).mod(P).modInverse(P)).mod(P);
        }
        BigInteger x = m.pow(2).subtract(a.x()).subtract(b.x()).mod(P);
        BigInteger y = m.multiply(a.x().subtract(x)).subtract(a.y()).mod(P);
        return new Point(x, y);
    }

    private static Point mul(Point p, BigInteger k) {
        Point r = Point.INF;
        Point addend = p;
        BigInteger kk = k.mod(N);
        for (int i = 0; i < 256; i++) {
            if (kk.testBit(i)) r = add(r, addend);
            addend = add(addend, addend);
        }
        return r;
    }

    private static Point liftX(BigInteger x) {
        if (x.compareTo(P) >= 0) return null;
        BigInteger ySq = x.pow(3).add(BigInteger.valueOf(7)).mod(P);
        BigInteger y = ySq.modPow(P.add(BigInteger.ONE).divide(BigInteger.valueOf(4)), P);
        if (!y.pow(2).mod(P).equals(ySq)) return null;
        return new Point(x, y.testBit(0) ? P.subtract(y) : y); // even y
    }

    // ------------------------------------------------------------ hashes

    private static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] part : parts) md.update(part);
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static byte[] taggedHash(String tag, byte[]... parts) {
        byte[] tagHash = sha256(tag.getBytes(StandardCharsets.UTF_8));
        byte[][] all = new byte[parts.length + 2][];
        all[0] = tagHash;
        all[1] = tagHash;
        System.arraycopy(parts, 0, all, 2, parts.length);
        return sha256(all);
    }

    private static byte[] bytes32(BigInteger v) {
        byte[] raw = v.toByteArray();
        byte[] out = new byte[32];
        int srcPos = Math.max(0, raw.length - 32);
        int len = Math.min(raw.length, 32);
        System.arraycopy(raw, srcPos, out, 32 - len, len);
        return out;
    }

    private static BigInteger intOf(byte[] b) { return new BigInteger(1, b); }

    // ------------------------------------------------------------ BIP-340

    /** The 32-byte x-only public key for a 32-byte secret key. */
    public static byte[] pubkey(byte[] seckey) {
        BigInteger d = intOf(seckey);
        if (d.signum() == 0 || d.compareTo(N) >= 0) throw new IllegalArgumentException("secret key out of range");
        return bytes32(mul(G, d).x());
    }

    /** Sign a 32-byte message (a Nostr event id). Returns the 64-byte signature. */
    public static byte[] sign(byte[] msg32, byte[] seckey, byte[] auxRand32) {
        if (msg32.length != 32) throw new IllegalArgumentException("BIP-340 signs 32-byte messages");
        BigInteger d0 = intOf(seckey);
        if (d0.signum() == 0 || d0.compareTo(N) >= 0) throw new IllegalArgumentException("secret key out of range");
        Point pPoint = mul(G, d0);
        BigInteger d = pPoint.y().testBit(0) ? N.subtract(d0) : d0;
        byte[] t = xor(bytes32(d), taggedHash("BIP0340/aux", auxRand32));
        byte[] rand = taggedHash("BIP0340/nonce", t, bytes32(pPoint.x()), msg32);
        BigInteger k0 = intOf(rand).mod(N);
        if (k0.signum() == 0) throw new IllegalStateException("generated nonce is zero (astronomically unlikely)");
        Point rPoint = mul(G, k0);
        BigInteger k = rPoint.y().testBit(0) ? N.subtract(k0) : k0;
        byte[] eBytes = taggedHash("BIP0340/challenge", bytes32(rPoint.x()), bytes32(pPoint.x()), msg32);
        BigInteger e = intOf(eBytes).mod(N);
        byte[] sig = new byte[64];
        System.arraycopy(bytes32(rPoint.x()), 0, sig, 0, 32);
        System.arraycopy(bytes32(k.add(e.multiply(d)).mod(N)), 0, sig, 32, 32);
        if (!verify(msg32, bytes32(pPoint.x()), sig)) throw new IllegalStateException("self-verification of a fresh signature failed");
        return sig;
    }

    /** Sign with fresh randomness as the aux input. */
    public static byte[] sign(byte[] msg32, byte[] seckey) {
        byte[] aux = new byte[32];
        new SecureRandom().nextBytes(aux);
        return sign(msg32, seckey, aux);
    }

    public static boolean verify(byte[] msg32, byte[] pubkey32, byte[] sig64) {
        try {
            if (msg32.length != 32 || pubkey32.length != 32 || sig64.length != 64) return false;
            Point pPoint = liftX(intOf(pubkey32));
            if (pPoint == null) return false;
            BigInteger r = intOf(Arrays.copyOfRange(sig64, 0, 32));
            BigInteger s = intOf(Arrays.copyOfRange(sig64, 32, 64));
            if (r.compareTo(P) >= 0 || s.compareTo(N) >= 0) return false;
            BigInteger e = intOf(taggedHash("BIP0340/challenge", bytes32(r), pubkey32, msg32)).mod(N);
            Point rPoint = add(mul(G, s), mul(pPoint, N.subtract(e))); // s·G − e·P
            return !rPoint.isInf() && !rPoint.y().testBit(0) && rPoint.x().equals(r);
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private static byte[] xor(byte[] a, byte[] b) {
        byte[] out = new byte[a.length];
        for (int i = 0; i < a.length; i++) out[i] = (byte) (a[i] ^ b[i]);
        return out;
    }

    /**
     * ECDH for NIP-44: the x-coordinate of (seckey · lift_x(pubkey)).
     * Package-visible for the Nostr crypto classes only.
     */
    public static byte[] ecdhX(byte[] seckey, byte[] pubkeyX32) {
        Point p = liftX(intOf(pubkeyX32));
        if (p == null) throw new IllegalArgumentException("invalid x-only pubkey");
        Point shared = mul(p, intOf(seckey));
        if (shared.isInf()) throw new IllegalArgumentException("ECDH produced the point at infinity");
        return bytes32(shared.x());
    }
}
