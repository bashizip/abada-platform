package com.abada.engine.api;

import com.abada.engine.entity.EntityReader;
import com.abada.engine.entity.EntitySigningKeys;
import com.abada.engine.persistence.entity.ProjectMemberEntity;
import com.abada.engine.persistence.entity.ProjectMemberEntity.Role;
import com.abada.engine.project.ProjectAccessService;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Business Entities of a project (ADR-004, task B2), read-only. Entities are
 * created by sealing processes and, from B4, changed by change requests: there
 * is no direct write route.
 *
 * <p>Any project member may list, read and verify. {@code pii} fields are
 * returned decrypted only to members holding OPERATOR, MAINTAINER or OWNER;
 * others see the stored {@code {"$pii": "…"}} ciphertext, which is also what
 * the hashes cover.
 */
@RestController
@RequestMapping("/v1/projects/{projectId}/entities")
public class ProjectEntityController {
    private static final Role[] READERS = Role.values();
    private static final Set<Role> PII_READERS = Set.of(Role.OPERATOR, Role.MAINTAINER, Role.OWNER);

    private final EntityReader entities;
    private final EntitySigningKeys keys;
    private final ProjectAccessService access;

    public ProjectEntityController(EntityReader entities, EntitySigningKeys keys, ProjectAccessService access) {
        this.entities = entities;
        this.keys = keys;
        this.access = access;
    }

    @GetMapping
    public List<EntityReader.EntitySummary> list(@PathVariable String projectId,
            @RequestParam(required = false) String type, @RequestParam(required = false) String key,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size) {
        access.require(projectId, READERS);
        return entities.list(projectId, type, key, Math.max(page, 0), Math.min(Math.max(size, 1), 100));
    }

    @GetMapping("/{entityId}")
    public EntityReader.EntitySummary get(@PathVariable String projectId, @PathVariable String entityId) {
        access.require(projectId, READERS);
        return entities.find(projectId, entityId).orElseThrow(() -> notFound("Entity not found: " + entityId));
    }

    @GetMapping("/{entityId}/versions/{version}")
    public EntityReader.EntityVersion version(@PathVariable String projectId, @PathVariable String entityId,
            @PathVariable int version) {
        access.require(projectId, READERS);
        return entities.version(projectId, entityId, version, mayReadPii(projectId))
                .orElseThrow(() -> notFound("Entity version not found: " + entityId + " v" + version));
    }

    /** Recomputes hashes, chain and signatures of every version from what is stored. */
    @GetMapping("/{entityId}/verify")
    public EntityReader.Verification verify(@PathVariable String projectId, @PathVariable String entityId) {
        access.require(projectId, READERS);
        return entities.verify(projectId, entityId).orElseThrow(() -> notFound("Entity not found: " + entityId));
    }

    /** The public signing keys, for verifiers outside Abada. Private parts never leave the engine. */
    @GetMapping("/signing-keys")
    public List<EntitySigningKeys.PublicSigningKey> signingKeys(@PathVariable String projectId) {
        access.require(projectId, READERS);
        return keys.publicKeys();
    }

    private boolean mayReadPii(String projectId) {
        ProjectMemberEntity member = access.membership(projectId);
        return member != null && member.getRoles().stream().anyMatch(PII_READERS::contains);
    }

    private static ApiException notFound(String message) {
        return new ApiException(HttpStatus.NOT_FOUND, ApiErrorCode.RESOURCE_NOT_FOUND, message);
    }
}
