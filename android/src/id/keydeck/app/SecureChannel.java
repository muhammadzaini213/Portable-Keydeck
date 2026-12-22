package id.keydeck.app;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Phone side of the encrypted protocol (v2), mirroring the server's secure.rs.
 *
 * <pre>
 * server -> phone  "KDS1" || ns[16]
 * phone  -> server "KDC1" || nc[16] || HMAC(token, "keydeck-auth-c" || ns || nc)
 * server -> phone  "KDS2" ||          HMAC(token, "keydeck-auth-s" || ns || nc)
 * </pre>
 *
 * Keys: HKDF-SHA256(salt = ns || nc, ikm = token), info "keydeck v2 c2s" /
 * "keydeck v2 s2c". Data frames: AES-256-GCM with nonce 0u32 || counter u64
 * (big-endian), one counter per direction starting at 0, not sent.
 * The pairing token itself never leaves the phone.
 */
final class SecureChannel {

    static final int NONCE_LEN = 16;
    static final int MAC_LEN = 32;
    static final byte[] SERVER_HELLO = {'K', 'D', 'S', '1'};
    static final byte[] CLIENT_AUTH = {'K', 'D', 'C', '1'};
    static final byte[] SERVER_PROOF = {'K', 'D', 'S', '2'};
    /** Close codes the receiver sends instead of a proof. */
    static final int CLOSE_BAD_TOKEN = 4401;
    static final int CLOSE_BUSY = 4409;

    private static final byte[] LABEL_CLIENT = ascii("keydeck-auth-c");
    private static final byte[] LABEL_SERVER = ascii("keydeck-auth-s");
    private static final byte[] LABEL_DISCOVER = ascii("keydeck-discover");
    private static final byte[] INFO_C2S = ascii("keydeck v2 c2s");
    private static final byte[] INFO_S2C = ascii("keydeck v2 s2c");

    private final Cipher sendCipher;
    private final Cipher recvCipher;
    private final SecretKeySpec sendKey;
    private final SecretKeySpec recvKey;
    private long sendCounter = 0;
    private long recvCounter = 0;

    private SecureChannel(byte[] token, byte[] ns, byte[] nc) throws GeneralSecurityException {
        byte[] salt = concat(ns, nc);
        sendKey = new SecretKeySpec(hkdf(salt, token, INFO_C2S), "AES");
        recvKey = new SecretKeySpec(hkdf(salt, token, INFO_S2C), "AES");
        sendCipher = Cipher.getInstance("AES/GCM/NoPadding");
        recvCipher = Cipher.getInstance("AES/GCM/NoPadding");
    }

    /** Session keys once the server's proof checked out. */
    static SecureChannel phone(byte[] token, byte[] ns, byte[] nc) throws GeneralSecurityException {
        return new SecureChannel(token, ns, nc);
    }

    /** The phone's answer to the server hello: "KDC1" || nc || proof. */
    static byte[] clientAuth(byte[] token, byte[] ns, byte[] nc) throws GeneralSecurityException {
        return concat(CLIENT_AUTH, nc, hmac(token, LABEL_CLIENT, ns, nc));
    }

    /** True when {@code proof} is the receiver's valid "KDS2" frame. */
    static boolean serverProofValid(byte[] token, byte[] ns, byte[] nc, byte[] proof)
            throws GeneralSecurityException {
        if (proof.length != SERVER_PROOF.length + MAC_LEN || !startsWith(proof, SERVER_PROOF)) {
            return false;
        }
        byte[] mac = new byte[MAC_LEN];
        System.arraycopy(proof, SERVER_PROOF.length, mac, 0, MAC_LEN);
        return MessageDigest.isEqual(mac, hmac(token, LABEL_SERVER, ns, nc));
    }

    /** Encrypts the next phone -> PC frame. Call from one thread at a time. */
    synchronized byte[] seal(byte[] plaintext) throws GeneralSecurityException {
        sendCipher.init(Cipher.ENCRYPT_MODE, sendKey, new GCMParameterSpec(128, nonce(sendCounter++)));
        return sendCipher.doFinal(plaintext);
    }

    /** Decrypts the next PC -> phone frame; throws if it was modified or out of order. */
    synchronized byte[] open(byte[] sealed) throws GeneralSecurityException {
        recvCipher.init(Cipher.DECRYPT_MODE, recvKey, new GCMParameterSpec(128, nonce(recvCounter++)));
        return recvCipher.doFinal(sealed);
    }

    /** The receiver's discovery answer for this request nonce (first 16 bytes of the MAC). */
    static byte[] discoveryProof(byte[] token, byte[] nonce) throws GeneralSecurityException {
        byte[] mac = hmac(token, LABEL_DISCOVER, nonce);
        byte[] out = new byte[16];
        System.arraycopy(mac, 0, out, 0, out.length);
        return out;
    }

    /** Constant-time comparison. */
    static boolean equal(byte[] a, byte[] b) {
        return MessageDigest.isEqual(a, b);
    }

    /** The 16 raw bytes of the 32-character hex pairing token. */
    static byte[] tokenBytes(String hex) {
        if (hex == null || hex.length() != 32) throw new IllegalArgumentException("bad token");
        byte[] out = new byte[16];
        for (int i = 0; i < 16; i++) {
            int hi = Character.digit(hex.charAt(2 * i), 16);
            int lo = Character.digit(hex.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) throw new IllegalArgumentException("bad token");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) return false;
        }
        return true;
    }

    private static byte[] nonce(long counter) {
        byte[] nonce = new byte[12];
        for (int i = 0; i < 8; i++) {
            nonce[4 + i] = (byte) (counter >>> (56 - 8 * i));
        }
        return nonce;
    }

    private static byte[] hmac(byte[] key, byte[]... parts) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] part : parts) mac.update(part);
        return mac.doFinal();
    }

    /** HKDF-SHA256 (RFC 5869) for one 32-byte block. */
    private static byte[] hkdf(byte[] salt, byte[] ikm, byte[] info) throws GeneralSecurityException {
        byte[] prk = hmac(salt, ikm);
        return hmac(prk, info, new byte[]{1});
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) length += part.length;
        byte[] out = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, offset, part.length);
            offset += part.length;
        }
        return out;
    }

    private static byte[] ascii(String text) {
        byte[] out = new byte[text.length()];
        for (int i = 0; i < out.length; i++) out[i] = (byte) text.charAt(i);
        return out;
    }
}
