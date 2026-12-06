package com.abada.engine.entity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HexFormat;

/**
 * The hash chain of a Business Entity (ADR-004 decision 6), the one formula
 * the engine, the verify endpoint and offline verifiers share:
 *
 * <pre>
 * content_sha256 = SHA-256( JCS(content) )
 * chain_sha256   = SHA-256( JCS({ "content_sha256": …, "entity_id": …,
 *                                 "prev_chain_sha256": … | null, "version": n }) )
 * signature      = Ed25519( the 32 bytes of chain_sha256 )
 * </pre>
 *
 * JCS is RFC 8785; hashes are lower-case hex; the signature is base64.
 */
public final class EntityChain {
    /** Version of the stored content layout ({@code format} in the content). */
    public static final String CONTENT_FORMAT = "abada.entity.v1";

    private static final ObjectMapper JSON = new ObjectMapper();

    private EntityChain() {}

    public static String chainSha256(String entityId, int version, String contentSha256, String prevChainSha256) {
        ObjectNode link = JSON.createObjectNode();
        link.put("content_sha256", contentSha256);
        link.put("entity_id", entityId);
        if (prevChainSha256 == null) {
            link.putNull("prev_chain_sha256");
        } else {
            link.put("prev_chain_sha256", prevChainSha256);
        }
        link.put("version", version);
        return CanonicalJson.sha256(link);
    }

    /** The bytes a version's signature covers. */
    public static byte[] signedBytes(String chainSha256) {
        return HexFormat.of().parseHex(chainSha256);
    }
}
