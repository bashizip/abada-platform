package com.abada.engine.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.abada.engine.AbadaEngineApplication;
import com.abada.engine.core.AbadaEngine;
import com.abada.engine.core.TaskManager;
import com.abada.engine.dto.ProjectTreeNodeDTO;
import com.abada.engine.persistence.entity.PrincipalEntity;
import com.abada.engine.persistence.entity.ProjectResourceEntity;
import com.abada.engine.persistence.repository.PrincipalRepository;
import com.abada.engine.project.ProjectService;
import com.abada.engine.project.ProjectTreeService;
import com.abada.engine.security.Identity;
import com.abada.engine.security.IdentityContext;
import com.abada.engine.util.DatabaseTestHelper;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * PostgreSQL is the reference for Business Entities (B2): sealing commits with
 * the completing command, {@code entity_versions}, {@code entity_types} and
 * {@code entity_links} refuse UPDATE and DELETE for every role, and an entity
 * still verifies after an engine restart (signing key read back from the
 * database, pii decrypted with the stored data key).
 */
@Testcontainers
class PostgresEntityTest {
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("abada_entities").withUsername("abada").withPassword("abada");

    @Test
    void aSealedEntityIsAppendOnlyAndVerifiesAfterARestart() throws Exception {
        String projectId;
        String entityId;
        try (ConfigurableApplicationContext context = start()) {
            context.getBean(DatabaseTestHelper.class).cleanup();
            PrincipalEntity alice = new PrincipalEntity();
            alice.setId("alice-id");
            alice.setIssuer("test");
            alice.setSubjectId("alice-id");
            alice.setUsername("alice");
            alice.setFirstSeenAt(Instant.now());
            alice.setLastSeenAt(Instant.now());
            context.getBean(PrincipalRepository.class).save(alice);
            IdentityContext.set(new Identity("alice-id", "alice", List.of("abada-admin")));
            try {
                projectId = context.getBean(ProjectService.class).create("kyc", "KYC", "").getId();
                ProjectTreeService trees = context.getBean(ProjectTreeService.class);
                String resources = trees.tree(projectId).stream()
                        .filter(node -> "FOLDER".equals(node.kind()) && "resources".equals(node.name()))
                        .map(ProjectTreeNodeDTO::id).findFirst().orElseThrow();
                trees.createResource(projectId, resources, "customer_kyc.entity.yaml", "application/yaml",
                        ProjectResourceEntity.Kind.ENTITY_TYPE, resource("entity/customer_kyc.entity.yaml"));
                AbadaEngine engine = context.getBean(AbadaEngine.class);
                engine.deploy(projectId, new ByteArrayInputStream(resource("apl/kyc-onboarding.apl.yaml")));
                String instanceId = engine.startProcess(projectId, "kyc_onboarding", "alice", Map.of("applicant",
                        Map.of("name", "Amina Kabila", "country", "CD", "address",
                                Map.of("street", "12 avenue du Fleuve", "city", "Kinshasa")))).getId();
                String taskId = context.getBean(TaskManager.class).getTasksForProcessInstance(instanceId)
                        .getFirst().getId();
                engine.completeTask(taskId, "alice", List.of("kyc"), Map.of("risk_level", "medium"));
            } finally {
                IdentityContext.clear();
            }
            EntityReader reader = context.getBean(EntityReader.class);
            EntityReader.EntitySummary entity = reader.list(projectId, "customer_kyc", null, 0, 10).getFirst();
            assertThat(entity.businessKey()).isEqualTo("KYC-CD-000001");
            entityId = entity.id();
            assertThat(reader.verify(projectId, entityId).orElseThrow().valid()).isTrue();

            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            String id = entityId;
            assertThatThrownBy(() -> jdbc.update("UPDATE entity_versions SET reason = 'edited' WHERE entity_id = ?", id))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
            assertThatThrownBy(() -> jdbc.update("DELETE FROM entity_versions WHERE entity_id = ?", id))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
            assertThatThrownBy(() -> jdbc.update("DELETE FROM entity_types WHERE type_key = 'customer_kyc'"))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
            assertThatThrownBy(() -> jdbc.update("UPDATE entity_links SET role = 'READ_BY' WHERE entity_id = ?", id))
                    .isInstanceOf(DataAccessException.class).hasStackTraceContaining("append-only");
        }

        try (ConfigurableApplicationContext context = start()) {
            EntityReader reader = context.getBean(EntityReader.class);
            assertThat(reader.verify(projectId, entityId).orElseThrow().valid()).isTrue();
            assertThat(reader.version(projectId, entityId, 1, true).orElseThrow().content()
                    .path("data").path("full_name").asText()).isEqualTo("Amina Kabila");
        }
    }

    private ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(AbadaEngineApplication.class)
                .web(WebApplicationType.SERVLET)
                .initializers(context -> TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                        "server.port=0",
                        "spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "spring.datasource.username=" + POSTGRES.getUsername(),
                        "spring.datasource.password=" + POSTGRES.getPassword(),
                        "spring.datasource.driver-class-name=org.postgresql.Driver",
                        "spring.datasource.hikari.maximum-pool-size=3",
                        "spring.datasource.hikari.minimum-idle=1",
                        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                        "spring.jpa.hibernate.ddl-auto=validate",
                        "spring.flyway.enabled=true",
                        "spring.task.scheduling.enabled=false",
                        "abada.outbox.dispatcher.enabled=false",
                        "abada.security.mode=disabled",
                        "abada.insight.llm.base-url=http://llm.test.invalid/v1",
                        "abada.insight.llm.api-key=test-key",
                        "otel.sdk.disabled=true",
                        "management.tracing.enabled=false",
                        "management.otlp.metrics.export.enabled=false"))
                .run("--spring.profiles.active=test");
    }

    private static byte[] resource(String name) throws Exception {
        try (InputStream in = PostgresEntityTest.class.getClassLoader().getResourceAsStream(name)) {
            return in.readAllBytes();
        }
    }
}
