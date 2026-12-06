package com.abada.engine.entity;

import com.abada.engine.security.AesEncryption;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Encrypts the {@code pii} fields of a Business Entity with a key of its own
 * (ADR-004 decision 9). The entity's data key is stored encrypted with
 * {@code ABADA_ENCRYPTION_KEY} in {@code entity_data_keys}; version hashes are
 * computed over the ciphertext, so destroying that key later (B5) erases the
 * personal data without breaking the hash chain.
 *
 * <p>Each value is AES-256-GCM with a random IV; the entity id and field name
 * are bound as associated data, so a ciphertext cannot be moved to another
 * field or entity. Stored form: base64 of IV followed by ciphertext and tag.
 */
@Component
public class PiiCipher {
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AesEncryption master;

    public PiiCipher(AesEncryption master) {
        this.master = master;
    }

    /** A fresh data key, and the same key wrapped with the master key for storage. */
    public record DataKey(byte[] key, String wrapped) {}

    public DataKey newDataKey() {
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        return new DataKey(key, master.encrypt(Base64.getEncoder().encodeToString(key)));
    }

    public byte[] unwrap(String wrapped) {
        return Base64.getDecoder().decode(master.decrypt(wrapped));
    }

    public String encrypt(byte[] dataKey, String entityId, String field, String plaintext) {
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, dataKey, iv, entityId, field);
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(iv.length + sealed.length)
                    .put(iv).put(sealed).array());
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Cannot encrypt a pii field", exception);
        }
    }

    public String decrypt(byte[] dataKey, String entityId, String field, String encoded) {
        try {
            byte[] all = Base64.getDecoder().decode(encoded);
            byte[] iv = java.util.Arrays.copyOfRange(all, 0, IV_BYTES);
            Cipher cipher = cipher(Cipher.DECRYPT_MODE, dataKey, iv, entityId, field);
            return new String(cipher.doFinal(all, IV_BYTES, all.length - IV_BYTES), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw new IllegalStateException("Cannot decrypt pii field '" + field + "'", exception);
        }
    }

    private static Cipher cipher(int mode, byte[] key, byte[] iv, String entityId, String field)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD((entityId + "/" + field).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }
}
