package com.charlie.wallpanel;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The responder side of Noise_NNpsk0_25519_ChaChaPoly_SHA256, the handshake ESPHome's native API
 * uses when an encryption key is set (https://noiseprotocol.org/noise.html):
 *
 *   -> psk, e
 *   <- e, ee
 *
 * then two CipherStates: initiator->responder and responder->initiator.
 */
final class Noise {
    static final String PROTOCOL = "Noise_NNpsk0_25519_ChaChaPoly_SHA256";

    private final byte[] psk;
    private byte[] ck, h;
    private final CipherState cs = new CipherState();
    private byte[] re; // the initiator's ephemeral key

    Noise(byte[] psk, byte[] prologue) {
        this.psk = psk;
        h = sha256(PROTOCOL.getBytes(StandardCharsets.US_ASCII)); // the name is longer than 32 bytes
        ck = h.clone();
        mixHash(prologue);
    }

    /** First handshake message from the initiator: psk, e, then an (empty) encrypted payload. */
    byte[] readMessage1(byte[] msg) throws GeneralSecurityException {
        if (msg.length < 32) throw new GeneralSecurityException("short handshake");
        mixKeyAndHash(psk);
        re = Arrays.copyOfRange(msg, 0, 32);
        mixHash(re);
        mixKey(re); // psk handshakes also mix e into the key
        return decryptAndHash(Arrays.copyOfRange(msg, 32, msg.length));
    }

    /** Second handshake message: e, ee, then an (empty) encrypted payload. */
    byte[] writeMessage2(byte[] payload, SecureRandom rnd) throws GeneralSecurityException {
        byte[] e = X25519.newPrivateKey(rnd);
        byte[] epub = X25519.publicKey(e);
        mixHash(epub);
        mixKey(epub);
        mixKey(X25519.scalarMult(e, re));
        byte[] c = encryptAndHash(payload);
        byte[] out = new byte[32 + c.length];
        System.arraycopy(epub, 0, out, 0, 32);
        System.arraycopy(c, 0, out, 32, c.length);
        return out;
    }

    /** After the handshake: [0] decrypts what the client sends, [1] encrypts what we send. */
    CipherState[] split() throws GeneralSecurityException {
        byte[][] k = hkdf(ck, new byte[0], 2);
        CipherState in = new CipherState(), out = new CipherState();
        in.k = k[0];
        out.k = k[1];
        return new CipherState[]{in, out};
    }

    // ---------------------------------------------------------------- symmetric state

    private void mixHash(byte[] data) {
        MessageDigest d = sha();
        d.update(h);
        d.update(data);
        h = d.digest();
    }

    private void mixKey(byte[] ikm) throws GeneralSecurityException {
        byte[][] o = hkdf(ck, ikm, 2);
        ck = o[0];
        cs.k = o[1];
        cs.n = 0;
    }

    private void mixKeyAndHash(byte[] ikm) throws GeneralSecurityException {
        byte[][] o = hkdf(ck, ikm, 3);
        ck = o[0];
        mixHash(o[1]);
        cs.k = o[2];
        cs.n = 0;
    }

    private byte[] encryptAndHash(byte[] p) throws GeneralSecurityException {
        byte[] c = cs.encrypt(h, p);
        mixHash(c);
        return c;
    }

    private byte[] decryptAndHash(byte[] c) throws GeneralSecurityException {
        byte[] p = cs.decrypt(h, c);
        mixHash(c);
        return p;
    }

    private static byte[][] hkdf(byte[] chainingKey, byte[] ikm, int n) throws GeneralSecurityException {
        byte[] temp = hmac(chainingKey, ikm);
        byte[][] out = new byte[n][];
        byte[] prev = new byte[0];
        for (int i = 0; i < n; i++) {
            byte[] in = Arrays.copyOf(prev, prev.length + 1);
            in[prev.length] = (byte) (i + 1);
            prev = hmac(temp, in);
            out[i] = prev;
        }
        return out;
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m.doFinal(data);
    }

    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static byte[] sha256(byte[] d) { return sha().digest(d); }

    /** ChaCha20-Poly1305 with Noise's nonce: 4 zero bytes and a 64-bit little-endian counter. */
    static final class CipherState {
        byte[] k;
        long n;

        byte[] encrypt(byte[] ad, byte[] plain) throws GeneralSecurityException {
            Cipher c = cipher(Cipher.ENCRYPT_MODE);
            if (ad != null && ad.length > 0) c.updateAAD(ad);
            return c.doFinal(plain);
        }

        byte[] decrypt(byte[] ad, byte[] ct) throws GeneralSecurityException {
            Cipher c = cipher(Cipher.DECRYPT_MODE);
            if (ad != null && ad.length > 0) c.updateAAD(ad);
            return c.doFinal(ct);
        }

        private Cipher cipher(int mode) throws GeneralSecurityException {
            byte[] nonce = new byte[12];
            for (int i = 0; i < 8; i++) nonce[4 + i] = (byte) (n >>> (8 * i));
            n++;
            Cipher c;
            try {
                c = Cipher.getInstance("ChaCha20/Poly1305/NoPadding"); // Android (Conscrypt)
            } catch (GeneralSecurityException e) {
                c = Cipher.getInstance("ChaCha20-Poly1305");           // desktop JDK, for tests
            }
            c.init(mode, new SecretKeySpec(k, "ChaCha20"), new IvParameterSpec(nonce));
            return c;
        }
    }
}
