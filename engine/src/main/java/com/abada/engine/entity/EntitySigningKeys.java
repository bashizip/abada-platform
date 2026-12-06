package com.abada.engine.entity;

import com.abada.engine.security.AesEncryption;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The Ed25519 installation keys that sign Business Entity versions (ADR-004).
 *
 * <p>The first seal creates a key in its own short transaction, so a rolled-back
 * command never loses it. The private part is stored encrypted with
 * {@code ABADA_ENCRYPTION_KEY} (AES-256-GCM); the public part, in X.509
 * (SubjectPublicKeyInfo) DER, base64, is what verifiers use. Every version
 * stores the {@code key_id} that signed it, so retired keys keep verifying
 * old versions. Several engine nodes may each create a key on a fresh
 * database; all of them are valid and the oldest active one is used from then on.
 */
@Service
public class EntitySigningKeys {
    public static final String ALGORITHM = "Ed25519";

    private static final Logger log = LoggerFactory.getLogger(EntitySigningKeys.class);

    /** A signing key as verifiers see it. */
    public record PublicSigningKey(String keyId, String algorithm, String publicKey, String status,
            Instant createdAt, Instant retiredAt) {}

    private record Active(String keyId, PrivateKey privateKey) {}

    private final JdbcTemplate jdbc;
    private final AesEncryption encryption;
    private final TransactionTemplate ownTransaction;
    private final Map<String, PublicKey> publicKeys = new ConcurrentHashMap<>();
    private volatile Active active;

    public EntitySigningKeys(JdbcTemplate jdbc, AesEncryption encryption, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.encryption = encryption;
        this.ownTransaction = new TransactionTemplate(transactions);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** A signature of {@code message} and the id of the key that made it. */
    public record Signed(String keyId, String signature) {}

    public Signed sign(byte[] message) {
        Active key = active();
        try {
            Signature signer = Signature.getInstance(ALGORITHM);
            signer.initSign(key.privateKey());
            signer.update(message);
            return new Signed(key.keyId(), Base64.getEncoder().encodeToString(signer.sign()));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Cannot sign with entity key " + key.keyId(), exception);
        }
    }

    /** True when {@code signature} is a valid signature of {@code message} by {@code keyId}. */
    public boolean verify(String keyId, byte[] message, String signature) {
        PublicKey key = publicKey(keyId);
        if (key == null || signature == null) return false;
        try {
            Signature verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(key);
            verifier.update(message);
            return verifier.verify(Base64.getDecoder().decode(signature));
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            return false;
        }
    }

    public List<PublicSigningKey> publicKeys() {
        return jdbc.query("SELECT key_id, algorithm, public_key, status, created_at, retired_at"
                + " FROM entity_signing_keys ORDER BY created_at, key_id", (row, index) -> new PublicSigningKey(
                        row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                        row.getTimestamp(5).toInstant(),
                        row.getTimestamp(6) == null ? null : row.getTimestamp(6).toInstant()));
    }

    private PublicKey publicKey(String keyId) {
        PublicKey cached = publicKeys.get(keyId);
        if (cached != null) return cached;
        List<String> encoded = jdbc.queryForList("SELECT public_key FROM entity_signing_keys WHERE key_id = ?",
                String.class, keyId);
        if (encoded.isEmpty()) return null;
        PublicKey key = decodePublic(encoded.getFirst());
        publicKeys.put(keyId, key);
        return key;
    }

    private Active active() {
        Active current = active;
        if (current != null) return current;
        synchronized (this) {
            if (active != null) return active;
            Active loaded = loadActive();
            if (loaded == null) {
                ownTransaction.executeWithoutResult(status -> create());
                loaded = loadActive();
            }
            if (loaded == null) throw new IllegalStateException("No entity signing key could be created");
            active = loaded;
            return loaded;
        }
    }

    private Active loadActive() {
        List<Map<String, Object>> rows = ownTransaction.execute(status -> jdbc.queryForList(
                "SELECT key_id, private_key_enc FROM entity_signing_keys WHERE status = 'ACTIVE'"
                        + " ORDER BY created_at, key_id"));
        if (rows == null || rows.isEmpty()) return null;
        Map<String, Object> row = rows.getFirst();
        String keyId = (String) row.get("key_id");
        String privateKey = encryption.decrypt((String) row.get("private_key_enc"));
        try {
            return new Active(keyId, KeyFactory.getInstance(ALGORITHM)
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKey))));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Entity signing key " + keyId + " cannot be read", exception);
        }
    }

    private void create() {
        try {
            KeyPair pair = KeyPairGenerator.getInstance(ALGORITHM).generateKeyPair();
            String publicKey = Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
            String keyId = "ed25519-" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(pair.getPublic().getEncoded()), 0, 8);
            String privateKey = encryption.encrypt(Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
            jdbc.update("INSERT INTO entity_signing_keys (key_id, algorithm, public_key, private_key_enc, status,"
                    + " created_at) VALUES (?, ?, ?, ?, 'ACTIVE', ?)", keyId, ALGORITHM, publicKey, privateKey,
                    Timestamp.from(Instant.now()));
            if (encryption.isUsingDevKey()) {
                log.warn("Created entity signing key {} protected by the development encryption key: set"
                        + " ABADA_ENCRYPTION_KEY before sealing production entities", keyId);
            } else {
                log.info("Created entity signing key {}", keyId);
            }
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Cannot create an Ed25519 entity signing key", exception);
        }
    }

    private static PublicKey decodePublic(String encoded) {
        try {
            return KeyFactory.getInstance(ALGORITHM).generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(encoded)));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Stored entity public key cannot be read", exception);
        }
    }

    /** True when keys are protected by the public development key (no {@code ABADA_ENCRYPTION_KEY}). */
    public boolean protectedByDevelopmentKey() {
        return encryption.isUsingDevKey();
    }
}
