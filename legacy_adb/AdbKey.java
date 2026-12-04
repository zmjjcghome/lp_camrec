package com.shf.camrec;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;

/**
 * Builds an ADB "android_pubkey" blob from an RSA public key.
 *
 * ADB does not use a standard X.509 SubjectPublicKeyInfo here; adb_keys and
 * AUTH_RSAPUBLICKEY carry this 524-byte Montgomery-flavoured struct, base64'd:
 *
 *   uint32 modulus_size_words   (64 for RSA-2048)
 *   uint32 n0inv                (-n0^-1 mod 2^32, n0 = low word of modulus)
 *   uint8  modulus[words*4]     little-endian
 *   uint8  rr[words*4]          R^2 mod n, R = 2^(32*words), little-endian
 *   uint32 exponent             (65537)
 *
 * Pure Java, no Android classes. Keeping this self-generated means the APK
 * carries NO secret material at all - no user adbkey, no private key on disk.
 */
public final class AdbKey {

    private static final BigInteger TWO32 = BigInteger.ONE.shiftLeft(32);

    private AdbKey() {
    }

    public static KeyPair generate() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        return g.generateKeyPair();
    }

    /** base64(android_pubkey) + " camrec@c11" - exactly what adbd expects. */
    public static String adbPublicKey(RSAPublicKey pub) {
        BigInteger n = pub.getModulus();
        int words = (n.bitLength() + 31) / 32;
        int size = words * 4;

        BigInteger n0 = n.mod(TWO32);
        BigInteger n0inv = n0.modInverse(TWO32).negate().mod(TWO32);

        BigInteger r = BigInteger.ONE.shiftLeft(32 * words);
        BigInteger rr = r.multiply(r).mod(n);

        byte[] blob = new byte[8 + size * 2 + 4];
        ByteBuffer b = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(words);
        b.putInt(n0inv.intValue());
        b.put(le(n, size));
        b.put(le(rr, size));
        b.putInt(pub.getPublicExponent().intValue());

        return b64(blob) + " camrec@c11";
    }

    private static byte[] le(BigInteger v, int size) {
        byte[] be = v.toByteArray();
        int skip = 0;
        while (skip < be.length - 1 && be[skip] == 0) skip++;
        int len = be.length - skip;
        byte[] out = new byte[size];
        for (int i = 0; i < len && i < size; i++) out[i] = be[be.length - 1 - i];
        return out;
    }

    /** Tiny platform-independent base64 (no java.util.Base64 / android.util.Base64 dependency). */
    private static String b64(byte[] in) {
        final char[] T = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < in.length; i += 3) {
            int v = (in[i] & 0xff) << 16;
            if (i + 1 < in.length) v |= (in[i + 1] & 0xff) << 8;
            if (i + 2 < in.length) v |= (in[i + 2] & 0xff);
            s.append(T[(v >>> 18) & 63]).append(T[(v >>> 12) & 63]);
            s.append(i + 1 < in.length ? T[(v >>> 6) & 63] : '=');
            s.append(i + 2 < in.length ? T[v & 63] : '=');
        }
        return s.toString();
    }
}
